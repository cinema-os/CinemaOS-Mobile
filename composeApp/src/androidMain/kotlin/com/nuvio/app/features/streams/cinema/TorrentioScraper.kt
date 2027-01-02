package com.nuvio.app.features.streams.cinema

import com.nuvio.app.features.plugins.PluginRuntimeResult
import com.nuvio.app.features.streams.SourceLanguage
import org.json.JSONObject

/**
 * Torrentio (torrentio.strem.fun): the public Stremio addon API, queried by IMDb id. It only returns torrents, so every
 * result is a P2P stream: `infoHash` plus a `torrent://<hash>/<fileIdx>` url, which the app's stream model turns into
 * the info hash + file index for the torrent engine (and, when a debrid service is set up, for the debrid resolver).
 * No direct url exists without a debrid key. Releases nobody shares (zero seeders) are dropped.
 */
class TorrentioScraper(private val http: CinemaHttp) : CinemaScraper {
    override val id = "cinemaos-torrentio"
    override val name = "CinemaOS · Torrentio"
    override val description = "Torrentio torrents (P2P / debrid)"
    override val budgetMs = 16_000L

    private val breaker = CinemaBreaker()

    override suspend fun getStreams(req: CinemaScrapeRequest): List<PluginRuntimeResult> {
        if (!Regex("^\\d+$").matches(req.tmdbId) || breaker.open()) return emptyList()
        val brief = http.tmdbBrief(if (req.isMovie) "movie" else "tv", req.tmdbId)
        if (!Regex("^tt\\d+$").matches(brief.imdbId)) return emptyList()

        val path = if (req.isMovie) "movie/${brief.imdbId}.json" else "series/${brief.imdbId}:${req.season}:${req.episode}.json"
        val json = http.json(
            "$BASE/stream/$path",
            mapOf("User-Agent" to CinemaHttp.SAFARI_UA, "Accept" to "application/json"),
            timeoutMs = 10_000
        )
        breaker.report(json != null)
        val streams = json?.optJSONArray("streams") ?: return emptyList()

        val rows = ArrayList<Row>()
        for (i in 0 until streams.length()) {
            val s = streams.optJSONObject(i) ?: continue
            runCatching { toRow(s) }.getOrNull()?.let { rows += it }
        }
        return rows
            .distinctBy { it.hash + ":" + (it.fileIdx ?: -1) }
            .sortedWith(compareByDescending<Row> { it.q }.thenByDescending { it.seeders })
            .map { toResult(it) }
    }

    private class Row(
        val hash: String,
        val fileIdx: Int?,
        val release: String,
        val q: Int,
        val seeders: Int,
        val size: String?,
        val site: String?
    )

    private fun toRow(s: JSONObject): Row? {
        val hash = s.str("infoHash")?.trim()?.lowercase() ?: return null
        if (!Regex("^[0-9a-f]{40}$").matches(hash)) return null
        val label = s.str("name").orEmpty().replace('\n', ' ')
        val title = s.str("title").orEmpty()
        val lines = title.lines()
        val seeders = Regex("👤\\s*(\\d+)").find(title)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        if (seeders <= 0) return null
        val size = Regex("💾\\s*([\\d.,]+\\s*(?:GB|MB|TB))", RegexOption.IGNORE_CASE).find(title)?.groupValues?.get(1)
            ?.replace(Regex("\\s+"), " ")
        val site = Regex("⚙️?\\s*([^\\n]+)").find(title)?.groupValues?.get(1)?.trim()
        val release = (lines.firstOrNull { it.isNotBlank() && !it.startsWith("👤") } ?: s.optJSONObject("behaviorHints")?.str("filename") ?: "").trim()
        val q = CinemaKit.qualityNum("$label $release")
        val idx = if (s.has("fileIdx") && !s.isNull("fileIdx")) s.optInt("fileIdx", -1).takeIf { it >= 0 } else null
        return Row(hash, idx, release, q, seeders, size, site)
    }

    private fun toResult(r: Row): PluginRuntimeResult {
        val quality = CinemaKit.qualityLabel(r.q)
        val language = SourceLanguage.parse(r.release).codes
            .map { SourceLanguage.labelOf(it) }.joinToString(", ").ifEmpty { null }
        return PluginRuntimeResult(
            name = "Torrentio · ${r.site ?: "P2P"} · $quality",
            title = r.release.ifBlank { "Torrentio" },
            language = language,
            // torrent://<hash>/<fileIdx> is the form the app parses (StreamItem.p2pFileIdx); infoHash is set as well.
            url = "torrent://${r.hash}" + (r.fileIdx?.let { "/$it" }.orEmpty()),
            quality = quality,
            size = r.size,
            provider = "Torrentio",
            type = "torrent",
            seeders = r.seeders,
            infoHash = r.hash,
            headers = null
        )
    }

    private companion object {
        const val BASE = "https://torrentio.strem.fun"
    }
}
