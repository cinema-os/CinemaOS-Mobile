package com.nuvio.app.features.streams.cinema

import com.nuvio.app.features.plugins.PluginRuntimeResult
import com.nuvio.app.features.streams.SourceLanguage
import com.nuvio.app.features.streams.StreamAudioKind
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * Vidrift (embed.vidrift.net), movies and series: TMDB id -> embed page (`/embed/movie/<tmdb>` or
 * `/embed/tv/<tmdb>/<s>/<e>`) -> `var embedMeta` (playbackToken, parent) -> `/api/source/...` for the providers
 * (`titan`, `atlas`, `lyra`, `orion`). Uses the first provider to return streams, then falls back to the embed's
 * `orionStreams`, `evionUrl` and `bigbangUrl`. Each candidate is checked to answer with an HLS playlist / MP4
 * before it is returned.
 */
class VidriftScraper(private val http: CinemaHttp) : CinemaScraper {
    override val id = "cinemaos-vidrift"
    override val name = "CinemaOS · Vidrift"
    override val description = "Vidrift HLS (Titan / Atlas multi-audio)"
    override val budgetMs = 26_000L

    private data class Candidate(
        val url: String,
        val server: String,
        val track: String,
        val quality: String?,
        val isHls: Boolean
    )

    private data class EmbedMeta(
        val playbackToken: String,
        val parent: String,
        val orionStreams: List<Candidate>,
        val evionUrl: String?,
        val bigbangUrl: String?
    )

    override suspend fun getStreams(req: CinemaScrapeRequest): List<PluginRuntimeResult> {
        if (!Regex("^\\d+$").matches(req.tmdbId)) return emptyList()
        if (!req.isMovie && (req.season <= 0 || req.episode <= 0)) return emptyList()
        return try {
            withTimeoutOrNull(24_000L) { run(req) } ?: emptyList()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
    }

    private suspend fun run(req: CinemaScrapeRequest): List<PluginRuntimeResult> {
        val sourcePath = if (req.isMovie) {
            "movie/${req.tmdbId}"
        } else {
            "tv/${req.tmdbId}/${req.season}/${req.episode}"
        }
        val page = http.fetch(
            "$BASE/embed/$sourcePath",
            PAGE_HEADERS,
            timeoutMs = 10_000,
            maxBytes = 2 * 1024 * 1024
        ) ?: return emptyList()
        if (!page.ok) return emptyList()
        val meta = parseMeta(page.text)

        var candidates: List<Candidate> = emptyList()
        val token = meta?.playbackToken.orEmpty()
        if (token.isNotBlank()) {
            val encodedToken = CinemaKit.enc(token)
            val encodedParent = CinemaKit.enc(meta?.parent.orEmpty())
            // Race the providers and stop at the first one that has streams: waiting for all four (some return
            // 502 or hang) made the whole scraper miss its budget, especially when asked again in the second round.
            val perProvider = parallelUntil(
                items = PROVIDERS,
                timeoutMs = 6_000L,
                enough = { it.firstOrNull()?.isNotEmpty() == true },
            ) { provider ->
                fetchProvider(sourcePath, encodedToken, encodedParent, provider).takeIf { it.isNotEmpty() }
            }
            candidates = perProvider.firstOrNull().orEmpty()
        }

        if (candidates.isEmpty() && meta != null) {
            candidates = meta.orionStreams.ifEmpty {
                meta.evionUrl?.let { url -> listOfNotNull(candidate(url, "Evion", "", null)) }.orEmpty()
            }
            if (candidates.isEmpty()) {
                candidates = meta.bigbangUrl?.let { url -> listOfNotNull(candidate(url, "BigBang", "", null)) }.orEmpty()
            }
        }
        if (candidates.isEmpty()) return emptyList()

        val alive = parallelUntil<Candidate, Candidate>(candidates.distinctBy { it.url }, 7_000L) { candidate ->
            probe(candidate)
        }
        return alive
            .sortedByDescending { CinemaKit.qualityNum(it.quality.orEmpty()) }
            .map(::toResult)
    }

    private suspend fun fetchProvider(
        sourcePath: String,
        token: String,
        parent: String,
        provider: String
    ): List<Candidate> {
        val url = "$BASE/api/source/$sourcePath?token=$token&provider=$provider&parent=$parent"
        val response = http.fetch(url, API_HEADERS, timeoutMs = 6_000, maxBytes = 1024 * 1024) ?: return emptyList()
        if (!response.ok) return emptyList()
        val data = runCatching { JSONObject(response.text) }.getOrNull() ?: return emptyList()
        val streams = data.optJSONArray("streams") ?: return emptyList()
        val maxRes = data.optInt("maxRes", 0)
        val serverName = data.str("provider") ?: provider.replaceFirstChar { it.uppercase() }
        val out = ArrayList<Candidate>()
        val seen = HashSet<String>()
        for (i in 0 until streams.length()) {
            val stream = streams.optJSONObject(i) ?: continue
            val rawUrl = stream.str("url") ?: stream.str("proxyUrl") ?: continue
            val streamUrl = rawUrl.trim()
            if (!streamUrl.startsWith("http", ignoreCase = true)) continue
            val declaredType = stream.str("type").orEmpty().lowercase()
            val isHls = declaredType == "hls" || streamUrl.contains(".m3u8", ignoreCase = true)
            val isMp4 = declaredType == "mp4" || streamUrl.contains(".mp4", ignoreCase = true)
            if (!isHls && !isMp4) continue
            if (!seen.add(streamUrl)) continue
            var height = maxRungHeight(stream)
            if (height <= 0) height = maxRes
            val quality = if (height > 0) CinemaKit.qualityLabel(height) else null
            out += Candidate(
                url = streamUrl,
                server = stream.str("provider") ?: serverName,
                track = stream.str("name").orEmpty(),
                quality = quality,
                isHls = isHls
            )
        }
        val external = out.filter { !it.url.contains(".vidrift.net", ignoreCase = true) }
        return if (external.isNotEmpty()) external else out
    }

    private fun parseMeta(html: String): EmbedMeta? {
        val marker = html.indexOf("var embedMeta")
        if (marker < 0) return null
        val brace = html.indexOf('{', marker)
        val json = extractJsonObject(html, brace) ?: return null
        val meta = runCatching { JSONObject(json) }.getOrNull() ?: return null
        return EmbedMeta(
            playbackToken = meta.str("playbackToken").orEmpty(),
            parent = meta.str("parent").orEmpty(),
            orionStreams = parseOrionStreams(meta),
            evionUrl = meta.str("evionUrl")?.trim()?.takeIf { it.contains(".m3u8", ignoreCase = true) },
            bigbangUrl = (meta.str("bigbangUrl") ?: meta.str("bigbangFallback"))?.trim()
                ?.takeIf { it.contains(".m3u8", ignoreCase = true) || it.contains(".mp4", ignoreCase = true) }
        )
    }

    private fun parseOrionStreams(meta: JSONObject): List<Candidate> {
        val streams = meta.optJSONArray("orionStreams") ?: return emptyList()
        val out = ArrayList<Candidate>()
        for (i in 0 until streams.length()) {
            val stream = streams.optJSONObject(i) ?: continue
            val url = stream.str("url")?.trim() ?: continue
            if (!url.startsWith("http", ignoreCase = true)) continue
            val isHls = url.contains(".m3u8", ignoreCase = true)
            val isMp4 = url.contains(".mp4", ignoreCase = true)
            if (!isHls && !isMp4) continue
            val height = maxRungHeight(stream)
            out += Candidate(
                url = url,
                server = "Orion",
                track = stream.str("name").orEmpty(),
                quality = if (height > 0) CinemaKit.qualityLabel(height) else null,
                isHls = isHls
            )
        }
        return out
    }

    private fun maxRungHeight(stream: JSONObject): Int {
        val rungs = stream.optJSONArray("rungs") ?: return 0
        var max = 0
        for (i in 0 until rungs.length()) {
            val rung = rungs.optJSONObject(i) ?: continue
            max = maxOf(max, rung.optInt("height", 0))
        }
        return max
    }

    private fun candidate(url: String, server: String, track: String, quality: String?): Candidate? {
        val trimmed = url.trim()
        if (!trimmed.startsWith("http", ignoreCase = true)) return null
        val isHls = trimmed.contains(".m3u8", ignoreCase = true)
        val isMp4 = trimmed.contains(".mp4", ignoreCase = true)
        if (!isHls && !isMp4) return null
        return Candidate(trimmed, server, track, quality, isHls)
    }

    private suspend fun probe(candidate: Candidate): Candidate? {
        val response = http.fetch(
            candidate.url,
            PLAYBACK_HEADERS,
            timeoutMs = 6_000,
            maxBytes = 64 * 1024
        ) ?: return null
        if (!response.ok) return null
        if (candidate.isHls) {
            return if (response.text.contains("#EXTM3U")) candidate else null
        }
        val contentType = response.header("content-type")
        if (Regex("text/html|application/json", RegexOption.IGNORE_CASE).containsMatchIn(contentType)) return null
        val body = response.body
        val mp4 = body.size >= 8 &&
            body[4] == 'f'.code.toByte() && body[5] == 't'.code.toByte() &&
            body[6] == 'y'.code.toByte() && body[7] == 'p'.code.toByte()
        return if (mp4 || contentType.startsWith("video/", ignoreCase = true)) candidate else null
    }

    private fun toResult(candidate: Candidate): PluginRuntimeResult {
        val language = languageOf(candidate.track)
        val qualityLabel = candidate.quality ?: if (candidate.isHls) "HLS" else "MP4"
        val name = listOfNotNull("Vidrift", candidate.server, qualityLabel, language).joinToString(" · ")
        val title = listOfNotNull(
            "Vidrift",
            candidate.server,
            candidate.track.takeIf { it.isNotBlank() },
            candidate.quality
        ).joinToString(" · ")
        return PluginRuntimeResult(
            name = name,
            title = title,
            url = candidate.url,
            quality = candidate.quality,
            language = language,
            provider = "Vidrift",
            type = if (candidate.isHls) "hls" else "mp4",
            headers = PLAYBACK_HEADERS
        )
    }

    private fun languageOf(track: String): String? {
        if (track.isBlank()) return null
        val info = SourceLanguage.parse(track)
        if (info.codes.isNotEmpty()) {
            return info.codes.joinToString(", ") { SourceLanguage.labelOf(it) }
        }
        return when (info.kind) {
            StreamAudioKind.DUAL -> "Multi-audio"
            StreamAudioKind.ORIGINAL -> "Original"
            else -> null
        }
    }

    private fun extractJsonObject(text: String, start: Int): String? {
        if (start !in text.indices || text[start] != '{') return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return text.substring(start, i + 1)
                }
            }
        }
        return null
    }

    private companion object {
        const val BASE = "https://embed.vidrift.net"
        val PROVIDERS = listOf("titan", "atlas", "lyra", "orion")
        val PAGE_HEADERS = mapOf(
            "User-Agent" to CinemaHttp.SAFARI_UA,
            "Accept" to "*/*"
        )
        val API_HEADERS = mapOf(
            "User-Agent" to CinemaHttp.SAFARI_UA,
            "Accept" to "application/json"
        )
        val PLAYBACK_HEADERS = mapOf(
            "User-Agent" to CinemaHttp.SAFARI_UA,
            "Referer" to "$BASE/"
        )
    }
}
