package com.nuvio.app.features.streams.cinema

import com.nuvio.app.features.plugins.PluginRuntimeResult

/**
 * MoviesBazar (moviesbazar.video), movies only: TMDB movie -> IMDb id -> watch page `/watch/movie/x/<numeric imdb>`.
 * The Next.js page embeds `watchLink` entries; every HTTPS HLS / MP4 candidate is Range-probed in parallel (BunnyCDN
 * needs the site Referer) and only links that byte-verify as media are returned.
 */
class MoviesBazarScraper(private val http: CinemaHttp) : CinemaScraper {
    override val id = "cinemaos-moviesbazar"
    override val name = "CinemaOS · MoviesBazar"
    override val description = "MoviesBazar HLS / MP4 (Hindi / English servers)"
    override val budgetMs = 26_000L

    private class Candidate(val url: String, val label: String, val tag: String)

    override suspend fun getStreams(req: CinemaScrapeRequest): List<PluginRuntimeResult> {
        if (!req.isMovie || !Regex("^\\d+$").matches(req.tmdbId)) return emptyList()
        val brief = http.tmdbBrief("movie", req.tmdbId)
        if (brief.title.isBlank()) return emptyList()
        val imdb = brief.imdbId.trim()
        if (!Regex("^tt\\d+$", RegexOption.IGNORE_CASE).matches(imdb)) return emptyList()
        val numericImdb = imdb.substring(2)

        val page = http.fetch(
            "$SITE/watch/movie/x/$numericImdb",
            FETCH_HEADERS,
            timeoutMs = 10_000,
            maxBytes = 3 * 1024 * 1024
        ) ?: return emptyList()
        if (!page.ok) return emptyList()
        val candidates = parseCandidates(page.text)
        if (candidates.isEmpty()) return emptyList()

        return parallelUntil<Candidate, PluginRuntimeResult>(candidates, 10_000L) { candidate ->
            probe(candidate, brief.title, brief.year)
        }
    }

    private fun parseCandidates(html: String): List<Candidate> {
        // The page embeds Next.js JSON as escaped strings: \"watchLink\":[...], and query separators
        // inside URLs are sometimes encoded as \u0026 (e.g. `?default_audio=Hindi\u0026skip=90`).
        val quoted = html.replace("\\\"", "\"").replace("\\\\", "\\")
        val unescaped = UNICODE_ESCAPE.replace(quoted) { match ->
            match.groupValues[1].toInt(16).toChar().toString()
        }
        val watchLink = WATCH_LINK.find(unescaped)?.groupValues?.get(1) ?: return emptyList()
        val seen = HashSet<String>()
        val out = ArrayList<Candidate>()
        for (m in CANDIDATE.findAll(watchLink)) {
            val url = m.groupValues[1]
            if (!url.startsWith("https://", ignoreCase = true)) continue
            if (!HLS_URL.containsMatchIn(url) && !MP4_URL.containsMatchIn(url)) continue
            if (!seen.add(url)) continue
            out += Candidate(url, m.groupValues[2], m.groupValues[3])
        }
        return out
    }

    private suspend fun probe(candidate: Candidate, title: String, year: String): PluginRuntimeResult? {
        val r = http.fetch(
            candidate.url,
            PROBE_HEADERS,
            timeoutMs = 10_000,
            maxBytes = 2048
        ) ?: return null
        if (!r.ok) return null
        val body = r.body
        val hls = hasAsciiPrefix(body, "#EXTM3U")
        val mp4 = body.size >= 8 && hasAsciiAt(body, 4, "ftyp")
        if (!hls && !mp4) return null

        val label = listOf(candidate.label, candidate.tag)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" ")
        val language = langOfLabel(label)
        val isMp4Url = MP4_URL.containsMatchIn(candidate.url)
        val ext = if (isMp4Url) "MP4" else "HLS"
        val displayTitle = buildString {
            append(title)
            if (year.isNotBlank()) append(" (").append(year).append(")")
        }
        val rowName = buildString {
            append("MoviesBazar · ").append(ext)
            if (label.isNotBlank()) append(" · ").append(label)
        }

        return PluginRuntimeResult(
            name = rowName,
            title = displayTitle,
            url = candidate.url,
            quality = null,
            language = language.takeIf { it.isNotBlank() },
            provider = "MoviesBazar",
            type = if (isMp4Url) "mp4" else "hls",
            headers = PLAYBACK_HEADERS
        )
    }

    private fun hasAsciiPrefix(bytes: ByteArray, text: String): Boolean = hasAsciiAt(bytes, 0, text)

    private fun hasAsciiAt(bytes: ByteArray, offset: Int, text: String): Boolean {
        if (offset < 0 || offset + text.length > bytes.size) return false
        for (i in text.indices) {
            if (bytes[offset + i] != text[i].code.toByte()) return false
        }
        return true
    }

    private fun langOfLabel(label: String): String {
        val raw = LANGUAGE.find(label)?.groupValues?.getOrNull(1) ?: return ""
        return raw.lowercase().replaceFirstChar { it.uppercaseChar() }
    }

    private companion object {
        const val SITE = "https://www.moviesbazar.video"
        const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"

        val FETCH_HEADERS = mapOf("User-Agent" to UA, "Referer" to "$SITE/")
        val PLAYBACK_HEADERS = mapOf("User-Agent" to UA, "Referer" to "$SITE/")
        val PROBE_HEADERS = mapOf(
            "User-Agent" to UA,
            "Referer" to "$SITE/",
            "Range" to "bytes=0-1023"
        )

        val UNICODE_ESCAPE = Regex("\\\\u([0-9a-fA-F]{4})")
        val WATCH_LINK = Regex("\"watchLink\":\\[(.*?)\\]", RegexOption.DOT_MATCHES_ALL)
        val CANDIDATE = Regex("""\{"source":"([^"]+)","label":"([^"]*)","labelTag":(?:"([^"]*)"|null)\}""")
        val HLS_URL = Regex("\\.m3u8(\\?|#|$)", RegexOption.IGNORE_CASE)
        val MP4_URL = Regex("\\.mp4(\\?|#|$)", RegexOption.IGNORE_CASE)
        val LANGUAGE = Regex(
            "\\b(Hindi|English|Tamil|Telugu|Malayalam|Kannada|Bengali|Punjabi|Marathi|Urdu|French|Spanish|Portuguese)\\b",
            RegexOption.IGNORE_CASE
        )
    }
}
