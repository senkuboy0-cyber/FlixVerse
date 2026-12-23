package com.hdmovie2

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * One playable server button of a detail page. data-source-embed holds an
 * HTML-escaped iframe; the server label can carry an EP number on series
 * pages ("Ultra Stream V3 EP01").
 */
data class HdmSource(
    val server: String = "",
    val url: String = "",
    val episode: Int? = null
)

class HDMovie2Provider : MainAPI() {
    override var mainUrl = "https://newhdmovie2.cz"
    override var name = "HDMovie2"
    override var lang = "hi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "movie/" to "Latest Release",
        "genre/hindi-webseries/" to "WebSeries",
        "genre/bollywood/" to "Bollywood",
        "genre/hindi-dubbed/" to "Hindi Dubbed",
        "genre/drama/" to "Drama",
        "genre/romance/" to "Romance"
    )

    companion object {
        /** site-wide browser UA, also used by the extractors */
        val ua = mapOf(
            "User-Agent" to "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        )

        /**
         * Poster-corner badge for mainpage and search cards, taken from the
         * raw title text the site itself writes ("...(2026) Hindi Dubbed
         * HDTC V4" -> HdCam). The span.quality element on the site only holds
         * a category label ("Hindi Dubbed"), never the real quality.
         */
        fun badge(title: String): SearchQuality? = when {
            Regex("""(?i)HDTC|HDCAM|CAMRIP|HDTS|CAMHD|HQ-HDTC|\bCAM\b""").containsMatchIn(title) -> SearchQuality.HdCam
            Regex("""(?i)\b4K\b|2160p|\bUHD\b""").containsMatchIn(title) -> SearchQuality.FourK
            Regex("""(?i)BLU-?RAY|BRRIP""").containsMatchIn(title) -> SearchQuality.BlueRay
            Regex("""(?i)WEB[- ]?DL|WEBRIP""").containsMatchIn(title) -> SearchQuality.WebRip
            Regex("""(?i)\bHDR\b""").containsMatchIn(title) -> SearchQuality.HDR
            Regex("""(?i)\bHD\b|HDRIP""").containsMatchIn(title) -> SearchQuality.HD
            else -> null
        }

        /**
         * Clean display title: "O M Operation Mole (2026) Hindi Dubbed
         * Netflix" -> "O M Operation Mole (2026)". Everything after the
         * first (...) group is cut; titles with no bracket keep their head
         * up to the first quality/source marker.
         */
        fun displayTitle(rawTitle: String): String {
            val t = rawTitle.trim()
            // "(Year)" or "(Season N)" bracket: keep the name + the bracket
            val m = Regex("""^(.*?\((?:\d{4}|Season\s*[^)]+)\))""", RegexOption.IGNORE_CASE).find(t)
            if (m != null) return m.groupValues[1].trim()
            // no bracket: cut at the first quality / source marker instead
            var cut = t
            for (marker in listOf(
                "HDTC", "HDCam", "CAMRip", "HDTS", "CAMHD", "WEB-DL", "WEBRip", "HDRip",
                "BluRay", "BRRip", "2160p", "1080p", "720p", "480p", "Hindi Dubbed",
                "Hindi Season", "Hindi Seaosn", "English HD", "Hindi HD", "Complete",
                "Netflix", "AMZN", "JioCinema", "JioHotstar", "JioHostar", "SonyLIV",
                "Prime Video", "Leaked", "Uncut", "Raw"
            )) {
                val i = Regex(Regex.escape(marker), RegexOption.IGNORE_CASE).find(cut)
                if (i != null && i.range.first >= 2) cut = cut.substring(0, i.range.first)
            }
            return cut.trim(' ', '.', ':', '-', '–', '—')
                .ifBlank { t }
        }

        /**
         * (Year) from the raw title, used for the search card year field.
         */
        fun yearOf(rawTitle: String): Int? =
            Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()

        /** image.tmdb.org posters look soft in the details view; use original. */
        fun upscalePoster(url: String?): String? =
            url?.takeIf { it.contains("image.tmdb.org") }
                ?.replace("/w342/", "/original/")?.replace("/w500/", "/original/")
                ?: url
    }

    // ---------------- Home ----------------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = "$mainUrl/${request.data.trimEnd('/')}"
        val url = if (page <= 1) "$base/" else "$base/page/$page/"
        val doc = app.get(url, headers = ua).document
        val items = doc.select("article.item").mapNotNull { it.toSearch() }
        // a next page link only exists while there is one more page
        val hasMore = items.isNotEmpty() &&
            doc.selectFirst("a.next.page-numbers") != null
        return newHomePageResponse(HomePageList(request.name, items), hasMore)
    }

    // ---------------- Search ----------------

    override suspend fun search(query: String, page: Int): SearchResponseList {
        if (query.isBlank()) return newSearchResponseList(emptyList(), false)
        val q = URLEncoder.encode(query, "UTF-8")
        val url = if (page <= 1) "$mainUrl/?s=$q&post_type=movie"
        else "$mainUrl/page/$page/?s=$q&post_type=movie"
        val doc = app.get(url, headers = ua).document
        val items = doc.select("article.result-item").mapNotNull { it.toSearchResult() }
            .ifEmpty { doc.select("article.item").mapNotNull { it.toSearch() } }
            .distinctBy { it.url }
        val hasMore = items.isNotEmpty() && doc.selectFirst("a.next.page-numbers") != null
        return newSearchResponseList(items, hasMore)
    }

    /** grid card: .poster a > img, raw title in .data h3 (same text as img alt). */
    private fun Element.toSearch(): SearchResponse? {
        val href = selectFirst(".poster a")?.attr("href")
            ?: selectFirst("a")?.attr("href") ?: return null
        if (!href.startsWith("http")) return null
        val img = selectFirst(".poster img") ?: selectFirst("img")
        val rawTitle = selectFirst(".data h3")?.text()?.trim()
            ?: img?.attr("alt")?.trim() ?: return null
        return buildSearch(rawTitle, href, img?.attr("src")?.ifBlank { null })
    }

    /** search result card: .details h3.title a, img in .image. */
    private fun Element.toSearchResult(): SearchResponse? {
        val href = selectFirst(".details h3.title a")?.attr("href")
            ?: selectFirst("a")?.attr("href") ?: return null
        if (!href.startsWith("http")) return null
        val img = selectFirst(".image img")
        val rawTitle = selectFirst("h3.title a")?.text()?.trim()
            ?: img?.attr("alt")?.trim() ?: return null
        return buildSearch(rawTitle, href, img?.attr("src")?.ifBlank { null })
    }

    /** shared card builder: cleaned title, year, quality badge, series/movie. */
    private fun buildSearch(rawTitle: String, href: String, poster: String?): SearchResponse? {
        val title = displayTitle(rawTitle)
        val year = yearOf(rawTitle)
            ?: Regex("""\b(19|20)\d{2}\b""").find(rawTitle)?.groupValues?.get(0)?.toIntOrNull()
        val quality = badge(rawTitle)
        // "Seaosn" is the site's own recurring typo of "Season"
        val isSeries = Regex("""(?i)\bSea[so]+n\s*\d+""").containsMatchIn(rawTitle) ||
            href.contains("webseries", true)
        return if (isSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = upscalePoster(poster)
                this.year = year
                this.quality = orderBadge(quality, rawTitle)
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = upscalePoster(poster)
                this.year = year
                this.quality = orderBadge(quality, rawTitle)
            }
        }
    }

    /**
     * The quality badge wins; a title with no quality word falls back to the
     * "New Episode" / "Hindi WebSeries" category badge, which never maps to
     * a real quality and stays null otherwise.
     */
    private fun orderBadge(quality: SearchQuality?, rawTitle: String): SearchQuality? =
        quality ?: run {
            val span = Regex("""(?i)\b(?:HD|CAM|CAMHD)\b""").containsMatchIn(rawTitle)
            if (span) SearchQuality.HD else null
        }

    // ---------------- Details ----------------

    override suspend fun load(url: String): LoadResponse {
        val doc = app.get(url, headers = ua).document
        val h1 = doc.selectFirst("h1")?.text()?.trim() ?: ""
        // old pages carry no h1; og:title there is
        // "Watch X (No Ads) Online - Hdmovie2" -> strip the wrappers
        val rawTitle = h1.ifBlank {
            doc.selectFirst("meta[property=og:title]")?.attr("content")
                ?.replace(Regex("""^Watch\s+""", RegexOption.IGNORE_CASE), "")
                ?.replace(Regex("""\s*\(No Ads\)\s*Online\s*-\s*Hdmovie2\s*$""", RegexOption.IGNORE_CASE), "")
                ?.trim() ?: ""
        }
        val year = yearOf(rawTitle)
        val title = displayTitle(rawTitle)
        val plot = doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()
        val poster = doc.selectFirst("div.poster img")?.attr("src")
            ?: doc.selectFirst("meta[itemprop=image]")?.attr("content")
        val backdrop = doc.selectFirst("img.player-backdrop-img")?.attr("src")

        // every server button of this page; old pages keep a duplicate of the
        // first button in data-first-embed, so distinctBy below absorbs it
        val servers = doc.select("li[data-source-embed]").mapNotNull { li ->
            val embedRaw = li.attr("data-source-embed")
            // malformed embeds glue several urls with %20; the regex stops at
            // the first quote/space and picks the leading url only
            val embedUrl = Regex("""src=["']([^"'\s]+)""").find(embedRaw)?.groupValues?.get(1)
                ?: return@mapNotNull null
            val label = li.selectFirst("span.title")?.text()?.trim() ?: ""
            val ep = Regex("""EP\s*0*(\d+)""", RegexOption.IGNORE_CASE).find(label)
                ?.groupValues?.get(1)?.toIntOrNull()
            val server = label.replace(Regex("""\s*EP\s*0*\d+\s*$""", RegexOption.IGNORE_CASE), "")
                .trim().ifBlank { "Stream" }
            if (!embedUrl.startsWith("http")) null
            else HdmSource(server, embedUrl, ep)
        }.distinctBy { it.url }

        // very old pages hold plain <iframe> tags outside the button list;
        // use them only when no buttons exist
        val allServers = if (servers.isEmpty()) {
            doc.select("iframe[src]").mapNotNull { fr ->
                val src = fr.attr("src").trim()
                if (!src.startsWith("http")) null else HdmSource("Stream", src, null)
            }.distinctBy { it.url }
        } else servers

        val recommendations = doc.select("div.card-grid a.movie-card, article.item").mapNotNull {
            runCatching { it.toSearch() }.getOrNull()
        }.distinctBy { it.url }.filter { it.url != url }

        val isSeries = allServers.any { it.episode != null } ||
            Regex("""(?i)\bSea[so]+n\s*\d+""").containsMatchIn(rawTitle) ||
            url.contains("season", true)

        if (isSeries) {
            val season = Regex("""Sea[so]+n\s*(\d+)""", RegexOption.IGNORE_CASE).find(rawTitle)
                ?.groupValues?.get(1)?.toIntOrNull() ?: 1
            val epMap = LinkedHashMap<Int, MutableList<HdmSource>>()
            allServers.forEach { s ->
                val ep = s.episode ?: return@forEach
                epMap.getOrPut(ep) { mutableListOf() }.add(s)
            }
            // episode metadata comes from the site itself, never from TMDB
            val episodes = epMap.entries.sortedBy { it.key }.map { (ep, list) ->
                newEpisode(list.distinctBy { it.url }.toJson()) {
                    this.name = "EP%02d".format(ep)
                    this.season = season
                    this.episode = ep
                    this.posterUrl = poster
                }
            }
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = upscalePoster(poster)
                this.backgroundPosterUrl = upscalePoster(backdrop)
                this.year = year
                this.plot = plot
                this.recommendations = recommendations
            }
        }

        return newMovieLoadResponse(title, url, TvType.Movie, allServers.distinctBy { it.url }.toJson()) {
            this.posterUrl = upscalePoster(poster)
            this.backgroundPosterUrl = upscalePoster(backdrop)
            this.year = year
            this.plot = plot
            this.recommendations = recommendations
        }
    }

    // ---------------- Links ----------------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val sources = parseJson<List<HdmSource>>(data) ?: return false
        // every server resolves concurrently so one slow host can never
        // hold back the links of the others
        sources.amap { s ->
            runCatching { loadExtractor(s.url, mainUrl, subtitleCallback, callback) }
        }
        return true
    }
}
