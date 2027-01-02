package com.nuvio.app.features.player

import co.touchlab.kermit.Logger
import com.nuvio.app.core.analytics.AppAnalytics
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.addons.enabledAddons
import com.nuvio.app.features.debrid.DebridSettingsRepository
import com.nuvio.app.features.debrid.DirectDebridPlayableResult
import com.nuvio.app.features.debrid.DirectDebridPlaybackResolver
import com.nuvio.app.features.streams.StreamAutoPlaySelector
import com.nuvio.app.features.streams.StreamItem
import kotlinx.coroutines.flow.first
import com.nuvio.app.features.streams.AutoPlayRanking
import com.nuvio.app.features.streams.StreamAutoPlayMode
import com.nuvio.app.features.streams.StreamAutoPlaySource
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.TimeSource

private const val SOURCE_FALLBACK_SEARCH_TIMEOUT_MS = 45_000L

private const val USER_SWITCH_MIN_FALLBACK_SOURCES = 5

private val log = Logger.withTag("PlayerSourceFallback")

/**
 * Plays [stream] at [url] in place of the current source. Before playback has started the
 * pending resume position is kept, otherwise playback continues from the current position.
 */
internal fun PlayerScreenRuntime.playReplacementSource(
    stream: StreamItem,
    url: String,
    videoId: String,
    resumePositionMs: Long? = null,
) {
    if (playerSettingsUiState.streamReuseLastLinkEnabled) {
        saveDirectStreamForReuse(stream, url, videoId, activeSeasonNumber, activeEpisodeNumber)
    }
    if (activeSourceUrl == autoSelectedSourceUrl) autoSelectedSourceUrl = url
    if (activeSourceUrl == userSwitchedSourceUrl) userSwitchedSourceUrl = url
    if (resumePositionMs != null || initialLoadCompleted) {
        activeInitialPositionMs = resumePositionMs ?: playbackSnapshot.positionMs.coerceAtLeast(0L)
        activeInitialProgressFraction = null
        initialSeekApplied = activeInitialPositionMs == 0L
    }
    flushWatchProgress()
    stopActiveP2pStream()
    externalSubtitles = stream.externalSubtitles
    activeSourceUrl = url
    activeSourceAudioUrl = null
    activeSourceHeaders = sanitizePlaybackHeaders(stream.behaviorHints.proxyHeaders?.request)
    activeSourceResponseHeaders = sanitizePlaybackResponseHeaders(stream.behaviorHints.proxyHeaders?.response)
    activeStreamType = stream.streamType
    activeSourceIdentityKey = stream.playerSourceIdentityKey() ?: activeSourceIdentityKey
    activeSourceFilename = stream.behaviorHints.filename
    activeStreamTitle = stream.streamLabel
    activeStreamSubtitle = stream.streamSubtitle
    activeStreamFilename = streamPlaybackFilename(stream, url)
    activeProviderName = stream.addonName
    activeProviderAddonId = stream.addonId
    activeStream = stream
    currentStreamBingeGroup = stream.behaviorHints.bingeGroup
    activeSubtitleExtras = SubtitleRequestExtras.from(stream.behaviorHints, url)
    currentStreamFilename = stream.behaviorHints.filename
    currentStreamInfoHash = stream.infoHash
    showSourcesPanel = false
    controlsVisible = true
}

/** Shows [message] as the playback error unless the next matching source is tried instead. */
internal fun PlayerScreenRuntime.showErrorUnlessSourceFallback(message: String?) {
    if (tryFallbackToNextSourceAfterError(message)) return
    AppAnalytics.onSourceFailed(activeSourceUrl, activeProviderName)
    errorMessage = message
    controlsVisible = !playerControlsLocked
}

private val PlayerScreenRuntime.canRecoverSource: Boolean
    get() = !isLivePlayback && liveSourceKey != sourcePlaybackKey &&
        activeTorrentInfoHash == null && currentStreamInfoHash == null && activeStream?.p2pInfoHash == null &&
        playerSettingsUiState.streamAutoPlayFallbackOnFailure

internal val PlayerScreenRuntime.canRecoverStalledSource: Boolean
    get() = playedSourceKey == sourcePlaybackKey && canRecoverSource

internal val PlayerScreenRuntime.isRecoveringPlaybackSource: Boolean
    get() = canRecoverSource && (playedSourceKey == sourcePlaybackKey || recoverySourceKey == sourcePlaybackKey)

private fun PlayerScreenRuntime.sourceRecoveryPositionMs(): Long =
    if (initialSeekApplied) playbackSnapshot.positionMs.coerceAtLeast(0L) else activeInitialPositionMs.coerceAtLeast(0L)

internal fun PlayerScreenRuntime.reopenStalledSource() {
    val positionMs = sourceRecoveryPositionMs()
    flushWatchProgress()
    stallRetriedSourceKey = sourcePlaybackKey
    activeInitialPositionMs = positionMs
    activeInitialProgressFraction = null
    initialSeekApplied = positionMs == 0L
    sourceRetryGeneration++
}

/**
 * Starts the next eligible source after a startup failure or playback stall, up to the
 * configured limit. A source that had played is replaced at its current position.
 */
internal fun PlayerScreenRuntime.tryFallbackToNextSourceAfterError(message: String?): Boolean {
    if (sourceFallbackJob?.isActive == true) return true
    val settings = playerSettingsUiState
    val failedUrl = activeSourceUrl
    if (failedUrl.isBlank()) return false
    val recoveringPlayback = isRecoveringPlaybackSource
    val userSwitched = failedUrl == userSwitchedSourceUrl
    if (!recoveringPlayback) {
        if (initialLoadCompleted || playedSourceKey == sourcePlaybackKey || recoverySourceKey == sourcePlaybackKey) return false
        if (!userSwitched && (!settings.streamAutoPlayFallbackActive || failedUrl != autoSelectedSourceUrl)) return false
    }
    val maxSources = if (userSwitched && !recoveringPlayback) {
        maxOf(settings.streamAutoPlayFallbackMaxSources, USER_SWITCH_MIN_FALLBACK_SOURCES)
    } else {
        settings.streamAutoPlayFallbackMaxSources
    }
    if (sourceFallbackAttempts >= maxSources) return false
    val videoId = activeVideoId ?: return false
    val failedKey = sourcePlaybackKey
    val failedGeneration = sourceRetryGeneration
    val resumePositionMs = if (recoveringPlayback) sourceRecoveryPositionMs() else null

    val failedStreamKey = activeStream?.playerSourceIdentityKey()
    sourceFallbackTriedKeys += failedStreamKey ?: "url:$failedUrl"
    AppAnalytics.onSourceFailed(failedUrl, activeProviderName)
    val failedInfoHash = activeStream?.p2pInfoHash ?: currentStreamInfoHash
    val failedAddonId = activeProviderAddonId
    val season = activeSeasonNumber
    val episode = activeEpisodeNumber
    errorMessage = null
    sourceFallbackFailedProvider = activeProviderName.takeIf { it.isNotBlank() }
    val failedQualityHeight = activeStream?.let { AutoPlayRanking.declaredHeight(it) } ?: 0
    if (!recoveringPlayback) NuvioToastController.show("Source failed, trying next…")

    sourceFallbackJob = scope.launch {
        try {
            val searchStarted = TimeSource.Monotonic.markNow()
            PlayerStreamsRepository.loadSources(
                type = contentType ?: parentMetaType,
                videoId = videoId,
                season = season,
                episode = episode,
                forFallback = true,
            )
            val sourceState = PlayerStreamsRepository.sourceState
            while (sourceFallbackAttempts < maxSources) {
                if (sourcePlaybackKey != failedKey || sourceRetryGeneration != failedGeneration) return@launch
                val state = sourceState.value
                val candidates = state.groups.flatMap { it.streams }.filter { stream ->
                    stream.playableDirectUrl != failedUrl &&
                        (!recoveringPlayback || (stream.infoHash == null && stream.p2pInfoHash == null))
                }
                val remainingMs = SOURCE_FALLBACK_SEARCH_TIMEOUT_MS - searchStarted.elapsedNow().inWholeMilliseconds
                // Allow other providers to finish before settling for a different quality.
                val waitForQuality = recoveringPlayback && failedQualityHeight > 0 && state.isAnyLoading && remainingMs > 0
                val eligibleCandidates = if (waitForQuality) {
                    candidates.filter { AutoPlayRanking.declaredHeight(it) == failedQualityHeight }
                } else {
                    candidates
                }
                val next = nextSourceFallbackCandidate(
                    streams = eligibleCandidates,
                    settings = playerSettingsUiState,
                    triedKeys = sourceFallbackTriedKeys,
                    failedAddonId = failedAddonId,
                    failedInfoHash = failedInfoHash,
                    userSwitched = userSwitched,
                    failedQualityHeight = failedQualityHeight,
                    recoveringPlayback = recoveringPlayback,
                    preferredQualityHeight = failedQualityHeight,
                )
                if (next == null) {
                    if (!state.isAnyLoading || remainingMs <= 0L) break
                    withTimeoutOrNull(remainingMs) { sourceState.first { it != state } }
                    continue
                }
                next.playerSourceIdentityKey()?.let(sourceFallbackTriedKeys::add)
                sourceFallbackAttempts++

                val playable = when (
                    val resolved = DirectDebridPlaybackResolver.resolveToPlayableStream(next, season, episode)
                ) {
                    is DirectDebridPlayableResult.Success -> resolved.stream
                    else -> null
                }
                val url = playable?.playableDirectUrl
                // The user picked another source or left meanwhile; that choice wins.
                if (sourcePlaybackKey != failedKey || sourceRetryGeneration != failedGeneration) return@launch
                if (playable == null || url.isNullOrBlank() || url == failedUrl) {
                    log.d { "Fallback source from ${next.addonName} has no playable link, trying the next one" }
                    continue
                }
                log.i { "Falling back to ${playable.streamLabel} from ${playable.addonName}" }
                if (recoveringPlayback) NuvioToastController.show("Source stalled, switching…")
                playReplacementSource(playable, url, videoId, resumePositionMs)
                if (recoveringPlayback) recoverySourceKey = sourcePlaybackKey
                return@launch
            }
        } finally {
            PlayerStreamsRepository.stopSourcesLoading()
        }
        if (sourcePlaybackKey != failedKey || sourceRetryGeneration != failedGeneration) return@launch
        // The last source that failed may have been saved for reuse.
        removeFailedStreamFromCache()
        errorMessage = message
        controlsVisible = !playerControlsLocked
    }
    return true
}

/**
 * The best stream auto source selection would pick from [streams], leaving out the sources
 * already tried and other copies of the torrent that failed.
 */
internal fun nextSourceFallbackCandidate(
    streams: List<StreamItem>,
    settings: PlayerSettingsUiState,
    triedKeys: Set<String>,
    failedAddonId: String?,
    failedInfoHash: String?,
    userSwitched: Boolean = false,
    failedQualityHeight: Int = 0,
    installedAddonNames: Set<String> = AddonRepository.uiState.value.addons.enabledAddons().map { it.displayTitle }.toSet(),
    debridEnabled: Boolean = DebridSettingsRepository.snapshot().canResolvePlayableLinks,
    activeResolverProviderId: String? = DebridSettingsRepository.snapshot().activeResolverProviderId,
    recoveringPlayback: Boolean = false,
    preferredQualityHeight: Int = 0,
): StreamItem? {
    val untried = streams.filterNot { stream ->
        val key = stream.playerSourceIdentityKey()
        (key != null && key in triedKeys) ||
            (failedInfoHash != null && stream.addonId == failedAddonId &&
                stream.p2pInfoHash.equals(failedInfoHash, ignoreCase = true))
    }
    val evaluation = StreamAutoPlaySelector.evaluateAutoPlayStream(
        streams = untried,
        // After a user switch every untried link is a candidate, whatever the auto-play mode.
        mode = if (userSwitched || recoveringPlayback) StreamAutoPlayMode.FIRST_STREAM else settings.streamAutoPlayMode,
        regexPattern = settings.streamAutoPlayRegex,
        source = if (userSwitched || recoveringPlayback) StreamAutoPlaySource.ALL_SOURCES else settings.streamAutoPlaySource,
        installedAddonNames = installedAddonNames,
        selectedAddons = if (userSwitched || recoveringPlayback) emptySet() else settings.streamAutoPlaySelectedAddons,
        selectedPlugins = if (userSwitched || recoveringPlayback) emptySet() else settings.streamAutoPlaySelectedPlugins,
        debridEnabled = debridEnabled,
        activeResolverProviderId = activeResolverProviderId,
    )
    val ranked = evaluation.readyStreams
    if (recoveringPlayback && preferredQualityHeight > 0) {
        ranked.firstOrNull { AutoPlayRanking.declaredHeight(it) == preferredQualityHeight }?.let { return it }
    }
    if (!userSwitched || recoveringPlayback) return ranked.firstOrNull()
    // Same quality or same provider first (auto-play order kept within each group); PixelDrain
    // links last because they fail with hotlink 403s.
    return ranked.withIndex().sortedWith(
        compareBy<IndexedValue<StreamItem>>(
            { isPixelDrain(it.value) },
            {
                val sameProvider = failedAddonId != null && it.value.addonId == failedAddonId
                val sameQuality = failedQualityHeight > 0 &&
                    AutoPlayRanking.declaredHeight(it.value) == failedQualityHeight
                if (sameProvider || sameQuality) 0 else 1
            },
            { it.index },
        ),
    ).firstOrNull()?.value
}

private fun isPixelDrain(stream: StreamItem): Boolean =
    stream.playableDirectUrl?.contains("pixeldrain", ignoreCase = true) == true ||
        stream.addonName.contains("pixeldrain", ignoreCase = true)
