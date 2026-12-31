package com.nuvio.app.features.streams.cinema

import android.util.Base64
import com.nuvio.app.features.plugins.PluginRuntimeResult
import com.nuvio.app.features.plugins.PluginSubtitleResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

/**
 * VidNest (vidnest.fun / vidnest.org), movies and series: TMDB id -> `promox.vidnest.fun/<server>/movie/<tmdb>`
 * or `/<server>/tv/<tmdb>/<season>/<episode>?_n=<nonce>`. Responses may be encrypted (`v: 2`, `d`, `n`); the
 * payload lists HLS / MP4 entries from the servers (Beta/flixhq and Prime/primesrc are the ones currently alive).
 * Every server is queried in parallel; each candidate is probed for a real HLS playlist / media body, and the
 * stream list prefers verified, higher quality, original-audio links.
 */
class VidNestScraper(private val http: CinemaHttp) : CinemaScraper {
    override val id = "cinemaos-vidnest"
    override val name = "CinemaOS · VidNest"
    override val description = "VidNest HLS (Beta / Prime multi-server)"
    override val budgetMs = 20_000L

    private data class Server(val path: String, val displayName: String)

    private data class RawEntry(
        val url: String,
        val language: String,
        val qualityHint: String,
        val type: String?,
        val headers: Map<String, String>
    )

    private data class Candidate(
        val url: String,
        val server: Server,
        val languageRaw: String,
        val quality: String,
        val hlsHint: Boolean,
        val headers: Map<String, String>,
        val order: Int
    ) {
        val languageKey: String get() = languageRaw.trim().lowercase()
        val isOriginalAudio: Boolean get() = languageKey.isEmpty() || languageKey == "original"
    }

    private enum class Verdict { OK, UNKNOWN, DEAD }

    private data class Probed(
        val candidate: Candidate,
        val verdict: Verdict,
        val playlistText: String = "",
        val totalBytes: Long = 0L,
        val isHls: Boolean = false,
        val height: Int = 0
    )

    private data class Selected(
        val candidate: Candidate,
        val verdict: Verdict,
        val playlistText: String,
        val totalBytes: Long,
        val isHls: Boolean,
        val height: Int
    ) {
        val isUnverified: Boolean get() = verdict == Verdict.UNKNOWN
    }

    private data class ServerReply(val server: Server, val payload: JSONObject)

    private data class Variant(val bandwidth: Long, val videoCodec: String, val audioCodec: String)

    override suspend fun getStreams(req: CinemaScrapeRequest): List<PluginRuntimeResult> {
        if (!Regex("^\\d+$").matches(req.tmdbId)) return emptyList()
        if (!req.isMovie && (req.season <= 0 || req.episode <= 0)) return emptyList()
        return try {
            withTimeoutOrNull(18_000L) { run(req) } ?: emptyList()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
    }

    private suspend fun run(req: CinemaScrapeRequest): List<PluginRuntimeResult> = coroutineScope {
        val runtime = async { withTimeoutOrNull(3_000L) { runtimeMinutes(req) } ?: 0 }
        val replies = parallelUntil<Server, ServerReply>(SERVERS, 4_500L) { server ->
            fetchServer(server, req)
        }
        if (replies.isEmpty()) return@coroutineScope emptyList()

        val subtitles = collectSubtitles(replies)
        val raw = ArrayList<Candidate>()
        for (reply in replies) raw += parseCandidates(reply)
        if (raw.isEmpty()) return@coroutineScope emptyList()

        val ordered = raw.mapIndexed { index, candidate -> candidate.copy(order = index) }
        // The same worker URL can be listed under more than one language (Prime does this): keep the original
        // audio entry, which is also the one the JS provider keeps after its final URL de-duplication.
        val unique = ordered
            .groupBy { it.url }
            .map { (_, entries) -> entries.firstOrNull { it.isOriginalAudio } ?: entries.first() }
        if (unique.isEmpty()) return@coroutineScope emptyList()

        val probed = parallelUntil<Candidate, Probed>(unique, 5_500L) { candidate -> probe(candidate) }
        val comparator = compareBy<Selected> { it.isUnverified }
            .thenBy { it.height <= 0 }
            .thenBy { !it.candidate.isOriginalAudio }
            .thenByDescending { it.height }
            .thenBy { it.candidate.order }

        val verified = probed
            .filter { it.verdict == Verdict.OK }
            .map(::toSelected)
        val uncertain = probed
            .filter { it.verdict == Verdict.UNKNOWN }
            .map(::toSelected)
            .sortedWith(comparator)
            .take((3 - minOf(verified.size, 2)).coerceAtLeast(0))
        val selected = (verified + uncertain).sortedWith(comparator)
        if (selected.isEmpty()) return@coroutineScope emptyList()

        val runtimeMinutes = runtime.await()
        selected.map { item -> buildResult(item, subtitles, runtimeMinutes) }
    }

    private suspend fun fetchServer(server: Server, req: CinemaScrapeRequest): ServerReply? {
        val nonce = generateNonce()
        val path = if (req.isMovie) {
            "/${server.path}/movie/${req.tmdbId}"
        } else {
            "/${server.path}/tv/${req.tmdbId}/${req.season}/${req.episode}"
        }
        val response = http.fetch(
            "$API_BASE$path?_n=$nonce",
            API_HEADERS,
            timeoutMs = 4_000,
            maxBytes = 1024 * 1024
        ) ?: return null
        if (!response.ok) return null
        var payload = runCatching { JSONObject(response.text) }.getOrNull() ?: return null
        if (isEncryptedV2(payload)) {
            val decrypted = decryptPayload(payload, nonce) ?: return null
            payload = runCatching { JSONObject(decrypted) }.getOrNull() ?: return null
        }
        return ServerReply(server, payload)
    }

    private fun parseCandidates(reply: ServerReply): List<Candidate> {
        val payload = reply.payload
        val server = reply.server
        val payloadType = payload.str("type")
        val sharedHeaders = parseHeaders(payload.optJSONObject("headers"))
        val entries = ArrayList<RawEntry>()

        payload.str("url")?.let { url ->
            entries += RawEntry(
                url = url,
                language = "",
                qualityHint = payload.str("quality").orEmpty(),
                type = payloadType,
                headers = sharedHeaders
            )
        }
        fun addArray(name: String) {
            val array = payload.optJSONArray(name) ?: return
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val url = obj.str("url") ?: continue
                val headers = obj.optJSONObject("headers")?.let(::parseHeaders) ?: sharedHeaders
                entries += RawEntry(
                    url = url,
                    language = obj.str("language").orEmpty(),
                    qualityHint = obj.str("quality").orEmpty(),
                    type = obj.str("type") ?: payloadType,
                    headers = headers
                )
            }
        }
        addArray("streams")
        addArray("sources")
        payload.optJSONObject("data")?.optJSONObject("stream")?.str("playlist")?.let { url ->
            entries += RawEntry(
                url = url,
                language = "",
                qualityHint = "",
                type = payloadType,
                headers = sharedHeaders
            )
        }

        val out = ArrayList<Candidate>()
        for (entry in entries.take(6)) {
            val url = entry.url.trim()
            if (!url.startsWith("http", ignoreCase = true)) continue
            if (EMBED_URL.containsMatchIn(url)) continue
            val quality = qualityOf(entry.qualityHint + " " + url)
            val hlsHint = entry.type.equals("hls", ignoreCase = true) || HLS_URL.containsMatchIn(url)
            out += Candidate(
                url = url,
                server = server,
                languageRaw = entry.language.trim(),
                quality = quality,
                hlsHint = hlsHint,
                headers = entry.headers,
                order = 0
            )
        }
        return out
    }

    private fun parseHeaders(obj: JSONObject?): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        if (obj != null) {
            for (key in obj.keys()) {
                val name = key.trim()
                if (name.isEmpty() || DROPPED_HEADERS.containsMatchIn(name)) continue
                val raw = obj.opt(key) ?: continue
                if (raw == JSONObject.NULL || raw is JSONObject || raw is JSONArray) continue
                val value = raw.toString().trim()
                if (value.isEmpty()) continue
                out[name] = value
            }
        }
        val originKey = out.keys.firstOrNull { it.equals("Origin", ignoreCase = true) }
        if (originKey != null) out[originKey] = out[originKey].orEmpty().trimEnd('/')
        if (out.keys.none { it.equals("User-Agent", ignoreCase = true) }) out["User-Agent"] = UA
        return out
    }

    private fun qualityOf(value: String): String {
        if (UHD_QUALITY.containsMatchIn(value)) return "2160p"
        val match = QUALITY.find(value) ?: return "Auto"
        return match.groupValues[1] + "p"
    }

    private fun heightOf(quality: String): Int =
        if (quality == "Auto") 0 else CinemaKit.qualityNum(quality)

    private suspend fun probe(candidate: Candidate): Probed {
        val playlistRequest = candidate.hlsHint || HLS_URL.containsMatchIn(candidate.url)
        val headers = candidate.headers.toMutableMap()
        if (!playlistRequest) headers["Range"] = "bytes=0-2047"
        val response = http.fetch(
            candidate.url,
            headers,
            timeoutMs = 5_000,
            maxBytes = if (playlistRequest) 128 * 1024 else 2048
        ) ?: return Probed(candidate, Verdict.UNKNOWN, isHls = playlistRequest)

        val status = response.code
        if (status == 200 || status == 206) {
            val text = response.text
            val start = text.removePrefix("\uFEFF").trimStart().take(600)
            if (start.startsWith("#EXTM3U")) {
                val height = playlistHeight(text).takeIf { it > 0 } ?: heightOf(candidate.quality)
                return Probed(
                    candidate = candidate,
                    verdict = Verdict.OK,
                    playlistText = text,
                    isHls = true,
                    height = height
                )
            }
            if (MPD_START.containsMatchIn(start)) {
                return Probed(candidate, Verdict.OK, isHls = false, height = heightOf(candidate.quality))
            }
            if (HTML_START.containsMatchIn(start)) {
                return Probed(candidate, Verdict.DEAD, isHls = playlistRequest)
            }
            val totalBytes = if (status == 206) {
                CONTENT_RANGE.find(response.header("content-range"))?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            } else {
                response.header("content-length").trim().toLongOrNull() ?: 0L
            }
            return Probed(
                candidate = candidate,
                verdict = Verdict.OK,
                totalBytes = totalBytes,
                isHls = playlistRequest,
                height = heightOf(candidate.quality)
            )
        }
        val verdict = if (status in UNVERIFIED_STATUSES) Verdict.UNKNOWN else Verdict.DEAD
        return Probed(candidate, verdict, isHls = playlistRequest)
    }

    private fun toSelected(probed: Probed): Selected = Selected(
        candidate = probed.candidate,
        verdict = probed.verdict,
        playlistText = probed.playlistText,
        totalBytes = probed.totalBytes,
        isHls = probed.isHls,
        height = probed.height
    )

    private fun playlistHeight(text: String): Int {
        var max = 0
        for (match in RESOLUTION.findAll(text)) {
            val height = match.groupValues[2].toIntOrNull() ?: continue
            if (height in 144..4320) max = maxOf(max, height)
        }
        return max
    }

    private fun bestVariant(playlist: String): Variant {
        var best = Variant(0L, "", "")
        for (match in STREAM_INF.findAll(playlist)) {
            val attrs = match.groupValues[1]
            val bandwidth = BANDWIDTH.find(attrs)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            if (bandwidth <= best.bandwidth) continue
            val codecs = CODECS.find(attrs)?.groupValues?.get(1)
                ?.split(',')
                ?.map { it.trim().lowercase() }
                .orEmpty()
            best = Variant(
                bandwidth = bandwidth,
                videoCodec = codecLabel(codecs, VIDEO_CODECS),
                audioCodec = codecLabel(codecs, AUDIO_CODECS)
            )
        }
        return best
    }

    private fun codecLabel(codecs: List<String>, labels: List<Pair<String, String>>): String {
        for (codec in codecs) {
            for ((prefix, label) in labels) {
                if (codec.startsWith(prefix)) return label
            }
        }
        return ""
    }

    private fun describeSize(selected: Selected, variant: Variant, runtimeMinutes: Int): String? {
        val parts = ArrayList<String>()
        if (selected.totalBytes > 0) {
            parts += formatBytes(selected.totalBytes)
        } else if (variant.bandwidth > 0 && runtimeMinutes > 0) {
            val estimated = variant.bandwidth.toDouble() * runtimeMinutes * 60.0 / 8.0
            parts += "~" + formatBytes(estimated.toLong())
        }
        val codecs = listOf(variant.videoCodec, variant.audioCodec).filter { it.isNotEmpty() }
        if (codecs.isNotEmpty()) parts += codecs.joinToString(" ")
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" • ")
    }

    private fun formatBytes(bytes: Long): String {
        val gigabytes = bytes / 1_073_741_824.0
        return if (gigabytes >= 1.0) {
            String.format(Locale.US, "%.2f GB", gigabytes)
        } else {
            "${Math.round(bytes / 1_048_576.0)} MB"
        }
    }

    private fun buildResult(
        selected: Selected,
        subtitles: List<PluginSubtitleResult>,
        runtimeMinutes: Int
    ): PluginRuntimeResult {
        val candidate = selected.candidate
        val quality = if (selected.height > 0) CinemaKit.qualityLabel(selected.height) else null
        val formatTag = quality ?: if (selected.isHls) "HLS" else "MP4"
        val rawLanguage = candidate.languageRaw.trim()
        val displayLanguage = if (rawLanguage.isEmpty()) null else languageLabel(rawLanguage)
        val language = displayLanguage ?: "Original"
        val variant = if (selected.playlistText.isNotEmpty()) bestVariant(selected.playlistText) else Variant(0L, "", "")
        val server = candidate.server.displayName
        val name = listOfNotNull("VidNest", server, displayLanguage, formatTag).joinToString(" · ")
        val title = listOfNotNull("VidNest", server, displayLanguage, quality).joinToString(" · ")
        return PluginRuntimeResult(
            name = name,
            title = title,
            url = candidate.url,
            quality = quality,
            size = describeSize(selected, variant, runtimeMinutes),
            language = language,
            provider = "VidNest",
            type = if (selected.isHls) "hls" else "mp4",
            headers = candidate.headers,
            subtitles = subtitles.ifEmpty { null }
        )
    }

    private fun languageLabel(raw: String): String = when (raw.trim().lowercase()) {
        "original" -> "Original Audio"
        "latin american spanish" -> "Español [Latino]"
        "brazilian portuguese" -> "Português [Brasil]"
        else -> raw.trim()
    }

    private suspend fun runtimeMinutes(req: CinemaScrapeRequest): Int {
        val details = http.tmdbDetails(if (req.isMovie) "movie" else "tv", req.tmdbId) ?: return 0
        if (req.isMovie) return details.optInt("runtime", 0)
        val runtimes = details.optJSONArray("episode_run_time")
        return if (runtimes != null && runtimes.length() > 0) runtimes.optInt(0, 0) else 0
    }

    private fun collectSubtitles(replies: List<ServerReply>): List<PluginSubtitleResult> {
        val seen = HashSet<String>()
        val out = ArrayList<PluginSubtitleResult>()
        for (reply in replies) {
            val subtitles = reply.payload.optJSONArray("subtitles") ?: continue
            for (i in 0 until subtitles.length()) {
                val subtitle = subtitles.optJSONObject(i) ?: continue
                val url = subtitle.str("url")?.trim() ?: continue
                if (!HTTP_URL.containsMatchIn(url)) continue
                val rawLanguage = subtitle.str("lang") ?: subtitle.str("label") ?: "Subtitle"
                val language = rawLanguage.replace(TRAILING_NUMBER, "").trim().ifEmpty { "Subtitle" }
                if (!seen.add(language)) continue
                out += PluginSubtitleResult(
                    url = url,
                    language = language,
                    name = language
                )
            }
        }
        return out
            .sortedBy { item ->
                val index = SUBTITLE_ORDER.indexOf(item.language)
                if (index < 0) 99 else index
            }
            .take(15)
    }

    private fun generateNonce(): String = buildString(22) {
        repeat(22) { append(NONCE_CHARS[Random.nextInt(NONCE_CHARS.length)]) }
    }

    private fun isEncryptedV2(payload: JSONObject): Boolean =
        payload.optInt("v", -1) == 2 || payload.str("v") == "2"

    private fun decryptPayload(payload: JSONObject, fallbackNonce: String): String? {
        val encoded = payload.str("d") ?: return null
        val nonce = payload.str("n") ?: fallbackNonce
        val raw = decodeBase64(encoded) ?: return null
        if (raw.size < 28) return null
        val iv = raw.copyOfRange(0, 12)
        val ciphertext = raw.copyOfRange(12, raw.size - 16)
        val key = MessageDigest.getInstance("SHA-256")
            .digest((nonce + SALT).toByteArray(Charsets.UTF_8))
        return try {
            val aes = Cipher.getInstance("AES/ECB/NoPadding")
            aes.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
            val plain = ByteArray(ciphertext.size)
            var offset = 0
            while (offset < ciphertext.size) {
                val counter = offset / 16 + 2
                val block = ByteArray(16)
                System.arraycopy(iv, 0, block, 0, 12)
                block[12] = (counter ushr 24).toByte()
                block[13] = (counter ushr 16).toByte()
                block[14] = (counter ushr 8).toByte()
                block[15] = counter.toByte()
                val keystream = aes.doFinal(block)
                val length = minOf(16, ciphertext.size - offset)
                for (i in 0 until length) {
                    plain[offset + i] = (ciphertext[offset + i].toInt() xor keystream[i].toInt()).toByte()
                }
                offset += 16
            }
            String(plain, Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }

    private fun decodeBase64(input: String): ByteArray? = try {
        var normalized = input.trim().replace('-', '+').replace('_', '/')
        while (normalized.length % 4 != 0) normalized += "="
        Base64.decode(normalized, Base64.DEFAULT)
    } catch (e: Exception) {
        null
    }

    private companion object {
        const val API_BASE = "https://promox.vidnest.fun"
        const val SITE = "https://vidnest.fun"
        const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/157.0.0.0 Safari/537.36"
        const val SALT = "|K3p8vQ2mX9rL5wZ0fN7bG1sH4tJ6dC9_y8S3wM1nQ5pL2"
        const val NONCE_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

        val SERVERS = listOf(
            Server("flixhq", "Beta"),
            Server("yflix", "Catflix"),
            Server("rogflix", "Filxer"),
            Server("vidzee", "Gama"),
            Server("ophim", "Lamda"),
            Server("primesrc", "Prime"),
        )

        val API_HEADERS = mapOf(
            "User-Agent" to UA,
            "Referer" to "$SITE/",
            "Origin" to SITE,
        )

        val UNVERIFIED_STATUSES = setOf(401, 403, 426, 427, 429)
        val HLS_URL = Regex("\\.m3u8(\\?|$)", RegexOption.IGNORE_CASE)
        val EMBED_URL = Regex("/embed[/.]|embed\\.php", RegexOption.IGNORE_CASE)
        val DROPPED_HEADERS = Regex(
            "^(connection|accept|accept-encoding|host|content-length|range)$",
            RegexOption.IGNORE_CASE
        )
        val UHD_QUALITY = Regex("\\b(4k|2160p?)\\b", RegexOption.IGNORE_CASE)
        val QUALITY = Regex("\\b(1080|720|480|360)p?\\b", RegexOption.IGNORE_CASE)
        val HTML_START = Regex("^<(!doctype|html|head|body)", RegexOption.IGNORE_CASE)
        val MPD_START = Regex("<MPD[\\s>]", RegexOption.IGNORE_CASE)
        val STREAM_INF = Regex("#EXT-X-STREAM-INF:([^\\r\\n]*)")
        val RESOLUTION = Regex("RESOLUTION=(\\d{2,4})x(\\d{2,4})", RegexOption.IGNORE_CASE)
        val BANDWIDTH = Regex("BANDWIDTH=(\\d+)")
        val CODECS = Regex("CODECS=\"([^\"]*)\"")
        val CONTENT_RANGE = Regex("/(\\d+)\\s*$")
        val TRAILING_NUMBER = Regex("\\s+\\d+$")
        val HTTP_URL = Regex("^https?://", RegexOption.IGNORE_CASE)

        val VIDEO_CODECS = listOf(
            "hvc1" to "H.265",
            "hev1" to "H.265",
            "avc1" to "H.264",
            "avc3" to "H.264",
            "av01" to "AV1",
            "vp09" to "VP9",
        )
        val AUDIO_CODECS = listOf(
            "mp4a" to "AAC",
            "ac-3" to "AC3",
            "ec-3" to "EAC3",
            "opus" to "Opus",
        )
        val SUBTITLE_ORDER = listOf(
            "English", "Hindi", "Urdu", "Arabic", "Bengali", "Tamil", "Telugu", "Malayalam",
            "Indonesian", "Malay", "Spanish", "French", "Portuguese", "Brazilian", "Turkish",
        )
    }
}
