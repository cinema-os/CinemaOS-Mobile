package com.nuvio.app.features.streams.cinema

import com.nuvio.app.features.plugins.PluginRuntimeResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/**
 * VidBolt (vidbolt.xyz), movies and series: TMDB id -> embed page (`/movie/<tmdb>` or `/tv/<tmdb>/<s>/<e>`)
 * for the short-lived `__vbTok` session key -> token-gated `/api/resolve` for the default server plus the
 * `dracula`, `orion`, `quantum` and `stray` slots. Every source is an HLS master / MP4 from the API's `stream.sources`.
 *
 * The API's own `master` playlist text is parsed for resolution, audio-track names and the original script's
 * multi-audio ranking; candidates are then verified down to the first media segment so placeholder answers
 * (a 1x1 PNG, a tiny blank RIFF or a refused upstream) are not offered as playable links.
 */
class VidBoltScraper(private val http: CinemaHttp) : CinemaScraper {
    override val id = "cinemaos-vidbolt"
    override val name = "CinemaOS · VidBolt"
    override val description = "VidBolt HLS (Orion / Dracula / Stray / Quantum multi-audio)"
    override val budgetMs = 24_000L

    private data class ServerReply(val index: Int, val fallbackServer: String, val stream: JSONObject)

    private data class Candidate(
        val url: String,
        val server: String,
        val languageGroup: String,
        val languageDisplay: String,
        val audioNames: List<String>,
        val height: Int,
        val isAutoQuality: Boolean,
        val isMp4: Boolean,
        val headers: Map<String, String>,
        val order: Int,
        val master: String
    ) {
        val quality: String? get() = when {
            height >= 2000 -> "2160p"
            height >= 1000 -> "1080p"
            isAutoQuality && height == 0 -> "Auto"
            else -> null
        }
        val carriesEnglish: Boolean
            get() = ENGLISH_LABEL.containsMatchIn(languageGroup) ||
                (languageGroup.equals("Multi", ignoreCase = true) && audioNames.any { ENGLISH_LABEL.containsMatchIn(it) })
    }

    private enum class Verdict { OK, UNKNOWN, DEAD }

    private data class Probed(val candidate: Candidate, val verdict: Verdict)

    override suspend fun getStreams(req: CinemaScrapeRequest): List<PluginRuntimeResult> {
        if (!Regex("^\\d+$").matches(req.tmdbId)) return emptyList()
        if (!req.isMovie && (req.season <= 0 || req.episode <= 0)) return emptyList()
        return try {
            withTimeoutOrNull(22_000L) { run(req) } ?: emptyList()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
    }

    private suspend fun run(req: CinemaScrapeRequest): List<PluginRuntimeResult> {
        val path = if (req.isMovie) {
            "/movie/${req.tmdbId}"
        } else {
            "/tv/${req.tmdbId}/${req.season}/${req.episode}"
        }
        val token = readSessionKey(path)
        val mediaType = if (req.isMovie) "movie" else "tv"
        val query = buildString {
            append("type=").append(mediaType).append("&id=").append(req.tmdbId)
            if (!req.isMovie) append("&season=").append(req.season).append("&episode=").append(req.episode)
            append("&hevc=0")
        }

        val queries = SERVER_SLOTS.mapIndexed { index, prefer -> index to prefer }
        val replies = parallelUntil<Pair<Int, String>, ServerReply>(queries, 7_000L) { (index, prefer) ->
            fetchServer(index, prefer, query, token)
        }.sortedBy { it.index }
        if (replies.isEmpty()) return emptyList()

        val raw = ArrayList<Candidate>()
        for (reply in replies) raw += parseCandidates(reply)
        if (raw.isEmpty()) return emptyList()

        val ordered = raw.mapIndexed { index, candidate -> candidate.copy(order = index) }
        val unique = ordered.groupBy { it.url }.map { (_, entries) -> entries.first() }
        val ranked = unique.sortedWith(
            compareByDescending<Candidate> { it.carriesEnglish }
                .thenByDescending { rankScore(it.quality) }
                .thenBy { it.order }
        )
        val trimmed = trimPerLanguage(ranked).take(10)
        if (trimmed.isEmpty()) return emptyList()

        val probed = parallelUntil<Candidate, Probed>(trimmed, 8_000L) { candidate -> probe(candidate) }
        val byUrl = probed.associateBy { it.candidate.url }
        val selected = trimmed.filter { byUrl[it.url]?.verdict != Verdict.DEAD }
        return selected.map(::toResult)
    }

    private suspend fun readSessionKey(path: String): String {
        val direct = readPageToken("$BASE$path")
        return direct.ifBlank { readPageToken("$BASE/embed$path") }
    }

    private suspend fun readPageToken(url: String): String {
        val response = http.fetch(url, PAGE_HEADERS, timeoutMs = 7_000, maxBytes = 1024 * 1024) ?: return ""
        if (!response.ok) return ""
        return TOKEN.find(response.text)?.groupValues?.get(1).orEmpty()
    }

    private suspend fun fetchServer(index: Int, prefer: String, query: String, token: String): ServerReply? {
        val url = "$BASE/api/resolve?$query" + if (prefer.isBlank()) "" else "&prefer=$prefer"
        val headers = if (token.isNotBlank()) API_HEADERS + ("x-vb-token" to token) else API_HEADERS
        val response = http.fetch(url, headers, timeoutMs = 6_500, maxBytes = 2 * 1024 * 1024) ?: return null
        if (!response.ok) return null
        val payload = runCatching { JSONObject(response.text) }.getOrNull() ?: return null
        val stream = payload.optJSONObject("stream") ?: return null
        return ServerReply(index, prefer.ifBlank { "direct" }, stream)
    }

    private fun parseCandidates(reply: ServerReply): List<Candidate> {
        val stream = reply.stream
        val serverName = (stream.str("server") ?: reply.fallbackServer)
            .trim()
            .replaceFirstChar { it.uppercase() }
            .ifBlank { "Direct" }
        val sources = stream.optJSONArray("sources") ?: return emptyList()
        val out = ArrayList<Candidate>()
        for (i in 0 until sources.length()) {
            val source = sources.optJSONObject(i) ?: continue
            val url = source.str("url")?.trim() ?: continue
            if (!url.startsWith("http", ignoreCase = true)) continue
            val kind = source.str("kind").orEmpty().lowercase()
            val isMp4 = kind == "mp4" || (kind.isBlank() && url.contains(".mp4", ignoreCase = true))
            val master = source.str("master").orEmpty()
            val rawQuality = (source.str("quality") ?: source.str("name")).orEmpty().trim().ifBlank { "Auto" }
            val isAutoQuality = rawQuality.equals("auto", ignoreCase = true)
            val ceiling = maxHeight(master, source.optJSONArray("qualities"))
            val height = if (isAutoQuality) ceiling else heightFromText(rawQuality).let { if (it > 0) it else ceiling }
            val candidate = Candidate(
                url = url,
                server = serverName,
                languageGroup = "",
                languageDisplay = "",
                audioNames = emptyList(),
                height = height,
                isAutoQuality = isAutoQuality,
                isMp4 = isMp4,
                headers = emptyMap(),
                order = 0,
                master = master
            )
            if (candidate.quality == null) continue
            val audioNames = audioTracksOf(master)
            var language = source.str("language").orEmpty().trim()
            if (language.isBlank()) {
                language = when {
                    audioNames.size == 1 -> audioNames[0]
                    audioNames.size > 1 -> "Multi"
                    else -> ""
                }
            }
            val safeLanguage = language.trim()
            val playbackHeaders = if (HAKUNA.containsMatchIn(url)) {
                mapOf("User-Agent" to UA)
            } else {
                PLAYBACK_HEADERS
            }
            out += candidate.copy(
                languageGroup = safeLanguage,
                languageDisplay = displayLanguage(safeLanguage),
                audioNames = audioNames,
                headers = playbackHeaders
            )
        }
        return out
    }

    private fun trimPerLanguage(candidates: List<Candidate>): List<Candidate> {
        val counts = HashMap<String, Int>()
        return candidates.filter { candidate ->
            val key = candidate.languageGroup.lowercase()
            val count = (counts[key] ?: 0) + 1
            counts[key] = count
            count <= 2
        }
    }

    private fun rankScore(quality: String?): Int = when (quality) {
        "2160p" -> 10
        "1080p" -> 6
        else -> 5
    }

    private fun heightFromText(value: String): Int {
        val text = value.lowercase()
        return when {
            HEIGHT_2160.containsMatchIn(text) -> 2160
            HEIGHT_1440.containsMatchIn(text) -> 1440
            HEIGHT_1080.containsMatchIn(text) -> 1080
            HEIGHT_720.containsMatchIn(text) -> 720
            HEIGHT_480.containsMatchIn(text) -> 480
            HEIGHT_360.containsMatchIn(text) -> 360
            else -> 0
        }
    }

    private fun maxHeight(master: String, qualities: JSONArray?): Int {
        var best = 0
        for (match in RESOLUTION.findAll(master)) {
            val height = match.groupValues[1].toIntOrNull() ?: continue
            if (height in 144..4320) best = maxOf(best, height)
        }
        if (qualities != null) {
            for (i in 0 until qualities.length()) {
                best = maxOf(best, heightFromText(qualities.optString(i)))
            }
        }
        return best
    }

    private fun audioTracksOf(master: String): List<String> {
        if (master.isBlank()) return emptyList()
        val names = LinkedHashSet<String>()
        for (match in AUDIO_MEDIA.findAll(master)) {
            val name = AUDIO_NAME.find(match.groupValues[1])?.groupValues?.get(1)?.trim()
            if (!name.isNullOrEmpty()) names += name
        }
        return names.toList()
    }

    private fun displayLanguage(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val names = trimmed.split(LANGUAGE_SPLIT).map { it.trim() }.filter { it.isNotEmpty() }
        if (names.size > 3 || trimmed.equals("multi", ignoreCase = true)) return "Multi-Dub"
        return when (trimmed.lowercase()) {
            "arabic sub" -> "Arabic [Sub]"
            "latin american spanish" -> "Español [Latino]"
            "brazilian portuguese" -> "Português [Brasil]"
            else -> trimmed
        }
    }

    private suspend fun probe(candidate: Candidate): Probed {
        return try {
            if (candidate.isMp4) probeMp4(candidate) else probeHls(candidate)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Probed(candidate, Verdict.UNKNOWN)
        }
    }

    private suspend fun probeMp4(candidate: Candidate): Probed {
        val headers = candidate.headers + ("Range" to "bytes=0-2047")
        val response = http.fetch(candidate.url, headers, timeoutMs = 5_000, maxBytes = 2048)
            ?: return Probed(candidate, Verdict.UNKNOWN)
        if (!response.ok) return Probed(candidate, statusVerdict(response))
        val contentType = response.header("content-type")
        if (BAD_CONTENT_TYPE.containsMatchIn(contentType)) return Probed(candidate, Verdict.DEAD)
        val body = response.body
        if (looksLikeMp4(body) ||
            contentType.startsWith("video/", ignoreCase = true) ||
            contentType.startsWith("audio/", ignoreCase = true)
        ) {
            return Probed(candidate, Verdict.OK)
        }
        val start = String(body, 0, minOf(body.size, 128), Charsets.UTF_8).trimStart()
        if (start.startsWith("<") || start.startsWith("{")) return Probed(candidate, Verdict.DEAD)
        return Probed(candidate, Verdict.UNKNOWN)
    }

    private suspend fun probeHls(candidate: Candidate): Probed {
        val headers = candidate.headers
        val master = http.fetch(candidate.url, headers, timeoutMs = 5_000, maxBytes = 256 * 1024)
            ?: return Probed(candidate, Verdict.UNKNOWN)
        if (!master.ok) return Probed(candidate, statusVerdict(master))
        val masterText = master.text.removePrefix("\uFEFF").trimStart()
        if (!masterText.startsWith("#EXTM3U")) return Probed(candidate, Verdict.DEAD)

        var playlistUrl = candidate.url
        var playlistText = masterText
        repeat(2) {
            if (!playlistText.contains("#EXT-X-STREAM-INF")) return@repeat
            val variantUri = firstUri(playlistText) ?: return Probed(candidate, Verdict.UNKNOWN)
            val variantUrl = resolve(playlistUrl, variantUri) ?: return Probed(candidate, Verdict.DEAD)
            val variant = http.fetch(variantUrl, headers, timeoutMs = 5_000, maxBytes = 256 * 1024)
                ?: return Probed(candidate, Verdict.UNKNOWN)
            if (!variant.ok) return Probed(candidate, statusVerdict(variant))
            val variantText = variant.text.removePrefix("\uFEFF").trimStart()
            if (!variantText.startsWith("#EXTM3U")) return Probed(candidate, Verdict.DEAD)
            playlistUrl = variantUrl
            playlistText = variantText
        }

        val segmentUri = firstUri(playlistText) ?: return Probed(candidate, Verdict.UNKNOWN)
        val segmentUrl = resolve(playlistUrl, segmentUri) ?: return Probed(candidate, Verdict.DEAD)
        val segment = http.fetch(
            segmentUrl,
            headers + ("Range" to "bytes=0-1023"),
            timeoutMs = 5_000,
            maxBytes = 1024
        ) ?: return Probed(candidate, Verdict.UNKNOWN)
        if (!segment.ok) return Probed(candidate, statusVerdict(segment))
        if (isBadSegment(segment)) return Probed(candidate, Verdict.DEAD)
        return Probed(candidate, Verdict.OK)
    }

    private fun statusVerdict(response: CinemaResponse): Verdict {
        val contentType = response.header("content-type").lowercase()
        if (contentType.contains("json") || contentType.contains("html")) return Verdict.DEAD
        return if (response.code in UNVERIFIED_STATUSES) Verdict.UNKNOWN else Verdict.DEAD
    }

    private fun isBadSegment(response: CinemaResponse): Boolean {
        val body = response.body
        if (body.isEmpty()) return true
        if (hasPrefix(body, PNG_MAGIC) || hasPrefix(body, JPEG_MAGIC) || hasPrefix(body, GIF_MAGIC)) return true
        if (hasAsciiPrefix(body, "<") || hasAsciiPrefix(body, "{")) return true
        if (hasAsciiPrefix(body, "RIFF") && body.size < 200) return true
        if (body[0] == 0x47.toByte()) return false
        if (hasAsciiAt(body, 4, "ftyp") || hasAsciiAt(body, 4, "moof") ||
            hasAsciiAt(body, 4, "styp") || hasAsciiAt(body, 4, "sidx")
        ) {
            return false
        }
        if (hasPrefix(body, WEBM_MAGIC)) return false
        return false
    }

    private fun looksLikeMp4(bytes: ByteArray): Boolean =
        hasAsciiAt(bytes, 4, "ftyp") || hasAsciiAt(bytes, 4, "moof") || hasAsciiAt(bytes, 4, "styp")

    private fun firstUri(playlist: String): String? {
        for (line in playlist.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            return trimmed
        }
        return null
    }

    private fun resolve(base: String, ref: String): String? {
        val target = ref.trim()
        if (target.isEmpty()) return null
        if (target.startsWith("http://", ignoreCase = true) || target.startsWith("https://", ignoreCase = true)) {
            return target
        }
        return runCatching { URI(base).resolve(target).toString() }.getOrNull()
    }

    private fun hasPrefix(bytes: ByteArray, prefix: ByteArray): Boolean {
        if (bytes.size < prefix.size) return false
        for (i in prefix.indices) if (bytes[i] != prefix[i]) return false
        return true
    }

    private fun hasAsciiPrefix(bytes: ByteArray, text: String): Boolean = hasAsciiAt(bytes, 0, text)

    private fun hasAsciiAt(bytes: ByteArray, offset: Int, text: String): Boolean {
        if (offset < 0 || offset + text.length > bytes.size) return false
        for (i in text.indices) {
            if (bytes[offset + i] != text[i].code.toByte()) return false
        }
        return true
    }

    private fun toResult(candidate: Candidate): PluginRuntimeResult {
        val qualityLabel = candidate.quality ?: if (candidate.isMp4) "MP4" else "HLS"
        val language = candidate.languageDisplay.takeIf { it.isNotBlank() }
        val name = listOfNotNull("VidBolt", candidate.server, language, qualityLabel).joinToString(" · ")
        val title = listOfNotNull("VidBolt", candidate.server, language, candidate.quality).joinToString(" · ")
        return PluginRuntimeResult(
            name = name,
            title = title,
            url = candidate.url,
            quality = candidate.quality,
            language = language,
            provider = "VidBolt",
            type = if (candidate.isMp4) "mp4" else "hls",
            headers = candidate.headers
        )
    }

    private companion object {
        const val BASE = "https://vidbolt.xyz"
        const val UA =
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Mobile Safari/537.36"

        val SERVER_SLOTS = listOf("", "dracula", "orion", "quantum", "stray")

        val PAGE_HEADERS = mapOf(
            "User-Agent" to UA,
            "Referer" to "$BASE/",
            "Accept" to "text/html,*/*",
            "Sec-Fetch-Dest" to "iframe",
            "Sec-Fetch-Mode" to "navigate",
            "Sec-Fetch-Site" to "same-origin"
        )

        val API_HEADERS = mapOf(
            "User-Agent" to UA,
            "Accept" to "application/json",
            "Referer" to "$BASE/",
            "sec-fetch-site" to "same-origin",
            "sec-fetch-mode" to "cors",
            "sec-fetch-dest" to "empty"
        )

        val PLAYBACK_HEADERS = mapOf(
            "User-Agent" to UA,
            "Referer" to "$BASE/"
        )

        val TOKEN = Regex("__vbTok\\s*=\\s*[\"']([^\"']+)[\"']")
        val ENGLISH_LABEL = Regex("english|original", RegexOption.IGNORE_CASE)
        val LANGUAGE_SPLIT = Regex("[,/|+&]")
        val HAKUNA = Regex("^https?://([^/?#]+\\.)?hakunaymatata\\.com[/:]", RegexOption.IGNORE_CASE)
        val RESOLUTION = Regex("RESOLUTION=\\d+x(\\d+)", RegexOption.IGNORE_CASE)
        val AUDIO_MEDIA = Regex("#EXT-X-MEDIA:TYPE=AUDIO([^\\n]*)")
        val AUDIO_NAME = Regex("NAME=\"([^\"]+)\"")
        val BAD_CONTENT_TYPE = Regex("^(image/|text/|application/(json|xml))", RegexOption.IGNORE_CASE)

        val HEIGHT_2160 = Regex("2160|4k|uhd")
        val HEIGHT_1440 = Regex("1440|2k")
        val HEIGHT_1080 = Regex("1080|fhd")
        val HEIGHT_720 = Regex("720")
        val HEIGHT_480 = Regex("480")
        val HEIGHT_360 = Regex("360")

        val UNVERIFIED_STATUSES = setOf(401, 403, 426, 427, 429, 503)
        val PNG_MAGIC = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        val JPEG_MAGIC = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
        val GIF_MAGIC = "GIF8".toByteArray(Charsets.US_ASCII)
        val WEBM_MAGIC = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())
    }
}
