package com.einthusan

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Document

private const val USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

/**
 * Einthusan (einthusan.tv) - Indian movies in eight languages, served from einthusan CDN.
 *
 * Site notes:
 * - /movie/browse/ is only a shell; every listing lives on /movie/results/ and the
 *   "find" parameter is mandatory (a bare /movie/results/ request 307-redirects to /e500/).
 * - Recently Added  = /movie/results/?lang=X&find=Recent&page=N
 * - Most Watched    = /movie/results/?lang=X&find=Popularity&ptype=View&tp=l30d&page=N
 * - Search          = /movie/results/?lang=X&find=Title&query=Q&page=N
 * - Every listing page renders 6 cards and reports "Page N of M ( T results )".
 * - The watch page #UIVideoPlayer carries data-mp4-link / data-hls-link with a fake
 *   IP host that must be replaced by a pinged CDN host (cdn1..cdn4.einthusan.io/ping.m4v).
 *   The link tokens (e= + md5=) expire in a few minutes, so links are resolved at play time.
 * - &uhd=true on the watch page serves the UltraHD/True4K encode (B<ID>.mp4 instead of
 *   D<ID>.mp4) whenever the movie has one; otherwise the player attributes come back empty.
 */
class EinthusanProvider : MainAPI() {
    override var mainUrl = "https://einthusan.tv"
    override var name = "Einthusan"
    override var lang = "bn"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie)

    override val mainPage = mainPageOf(
        "recent|bengali" to "Bengali - Recently Added",
        "popular|bengali" to "Bengali - Most Watched",
        "recent|hindi" to "Hindi - Recently Added",
        "popular|hindi" to "Hindi - Most Watched",
        "recent|tamil" to "Tamil - Recently Added",
        "recent|telugu" to "Telugu - Recently Added"
    )

    private val headers = mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to "$mainUrl/"
    )

    /** Languages scanned by search (the four languages exposed as categories). */
    private val searchLangs = listOf("bengali", "hindi", "tamil", "telugu")

    private fun resultsUrl(kind: String, lang: String, page: Int): String =
        if (kind == "popular")
            "$mainUrl/movie/results/?lang=$lang&find=Popularity&ptype=View&tp=l30d&page=$page"
        else
            "$mainUrl/movie/results/?lang=$lang&find=Recent&page=$page"

    // ---------------- Home ----------------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val (kind, lang) = request.data.split("|")
        val safePage = page.coerceAtLeast(1)
        val doc = app.get(resultsUrl(kind, lang, safePage), headers = headers).document
        val (items, lastPage) = doc.parseResults()
        val hasMore = lastPage?.let { safePage < it } ?: items.isNotEmpty()
        return newHomePageResponse(HomePageList(request.name, items), hasMore)
    }

    // ---------------- Search ----------------

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val q = java.net.URLEncoder.encode(query, "UTF-8")
        val safePage = page.coerceAtLeast(1)
        val results = searchLangs.amap { lang ->
            runCatching {
                val doc = app.get(
                    "$mainUrl/movie/results/?lang=$lang&find=Title&query=$q&page=$safePage",
                    headers = headers
                ).document
                doc.parseResults()
            }.getOrElse { emptyList<SearchResponse>() to null }
        }
        val items = results.flatMap { it.first }.distinctBy { it.url }
        val hasMore = results.any { (it.second ?: 0) > safePage }
        return newSearchResponseList(items, hasMore)
    }

    /**
     * Card markup on every listing page (section #UIMovieSummary):
     * block1 = cover link + img, block2 = a.title h3 + .info p ("2026 Bengali" + quality icons).
     */
    private fun Document.parseResults(): Pair<List<SearchResponse>, Int?> {
        val items = select("#UIMovieSummary li").mapNotNull { li ->
            val href = (li.selectFirst(".block1 a[href]") ?: li.selectFirst("a.title[href]"))
                ?.attr("href") ?: return@mapNotNull null
            val title = li.selectFirst("a.title")?.text()?.trim()?.ifBlank { null }
                ?: return@mapNotNull null
            val poster = li.selectFirst("img[src]")?.attr("src")?.let {
                if (it.startsWith("//")) "https:$it" else it
            }
            val year = li.selectFirst(".info p")?.text()
                ?.let { Regex("(\\d{4})").find(it)?.value?.toIntOrNull() }
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }.distinctBy { it.url }
        // "Page 1 of 146 ( 874 results )" -> 146
        val lastPage = selectFirst(".results-info p")?.text()
            ?.let { Regex("of (\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull() }
        return items to lastPage
    }

    // ---------------- Details ----------------

    override suspend fun load(url: String): LoadResponse {
        val doc = app.get(url, headers = headers).document
        val player = doc.selectFirst("#UIVideoPlayer")
        // Site title kept untouched (e.g. "Adhikar (1939)"); only the TMDB search cleans it.
        val title = player?.attr("data-content-title")?.trim()?.ifBlank { null }
            ?: doc.selectFirst("h1")?.text()?.trim()?.ifBlank { null }
            ?: "Unknown"
        val year = Regex("\\((\\d{4})\\)").find(title)?.groupValues?.get(1)?.toIntOrNull()
            ?: doc.select(".info").firstNotNullOfOrNull {
                Regex("(\\d{4})").find(it.text())?.value?.toIntOrNull()
            }
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.let {
            if (it.startsWith("//")) "https:$it" else it
        }
        val plot = doc.selectFirst("p.synopsis")?.text()?.trim()?.ifBlank { null }
        // Five rating criteria out of 5 -> average doubled onto a 10 scale.
        val ratings = doc.select("ul.average-rating li p[data-value]")
            .mapNotNull { it.attr("data-value").toDoubleOrNull() }
        val score = if (ratings.isEmpty()) null
        else Score.from10(String.format(java.util.Locale.US, "%.1f", ratings.average() * 2))
        // Tag and cast are intentionally not sent on details load.
        val art = EinthusanTmdb.artwork(title, year)
        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            this.posterUrl = poster
            this.backgroundPosterUrl = art.backdrop
            this.logoUrl = art.logo
            this.year = year
            this.plot = plot
            this.score = score
        }
    }

    // ---------------- Links ----------------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val base = if (data.contains("?")) data else "$data?lang=bengali"
        // Every existing video URL: base tier (mp4 + hls) and the UltraHD/True4K tier when present.
        emitTier(base, callback)
        emitTier("$base&uhd=true", callback)
        return true
    }

    private suspend fun emitTier(url: String, callback: (ExtractorLink) -> Unit) {
        runCatching {
            val doc = app.get(url, headers = headers).document
            val player = doc.selectFirst("#UIVideoPlayer") ?: return
            val mp4 = player.attr("data-mp4-link").trim()
            val hls = player.attr("data-hls-link").trim()
            // A movie without an UltraHD variant returns an empty player on &uhd=true.
            if (mp4.isBlank() && hls.isBlank()) return
            val label = qualityLabel(doc.title())
            val quality = getQualityFromName(label.second)
            val cdn = workingCdn()
            if (mp4.isNotBlank()) callback(
                newExtractorLink("Einthusan", "Einthusan · ${label.first}", rewriteHost(cdn, mp4), ExtractorLinkType.VIDEO) {
                    this.quality = quality
                }
            )
            if (hls.isNotBlank()) callback(
                newExtractorLink("Einthusan", "Einthusan · ${label.first} (HLS)", rewriteHost(cdn, hls), ExtractorLinkType.M3U8) {
                    this.quality = quality
                }
            )
        }
    }

    /** "Kidnap (2019) Bengali in HD - Einthusan" -> ("HD", "720p"); also SD / Ultra HD / True 4K. */
    private fun qualityLabel(pageTitle: String): Pair<String, String> = when {
        pageTitle.contains("True 4K", ignoreCase = true) -> "True 4K" to "2160p"
        pageTitle.contains("UltraHD", ignoreCase = true) || pageTitle.contains("Ultra HD", ignoreCase = true) -> "UltraHD" to "1080p"
        pageTitle.contains(" in SD", ignoreCase = true) -> "SD" to "480p"
        else -> "HD" to "720p"
    }

    /** The page carries a fake IP host; the real host is a pinged cdn1..cdn4.einthusan.io. */
    private fun rewriteHost(cdn: String?, link: String): String =
        if (cdn != null) Regex("^https?://[^/]+").replace(link, cdn) else link

    private suspend fun workingCdn(): String? {
        for (n in 1..4) {
            val cdn = "https://cdn$n.einthusan.io"
            runCatching {
                if (app.head("$cdn/ping.m4v", headers = headers, timeout = 5000L).isSuccessful) return cdn
            }
        }
        return null
    }
}
