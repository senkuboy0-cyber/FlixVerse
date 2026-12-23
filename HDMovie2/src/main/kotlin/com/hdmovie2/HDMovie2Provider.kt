package com.hdmovie2

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import org.jsoup.nodes.Element

/**
 * One playable server button on a detail page.
 * data-source-embed holds an HTML-escaped iframe; the server label can carry
 * an EP number for series pages ("Ultra Stream V3 EP01").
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

        /** (year) / Season N / quality words are stripped only for the TMDB query */
        private val TITLE_JUNK = Regex(
            """\(.*?\)|\[.*?]|\b(?:19|20)\d{2}\b|Season\s*\d+|Complete|Hindi|Dubbed|Dual\s*Audio|CAM|HDTC|WEB[- ]?(?:DL|Rip|HD)?|AMZN|NF|Netflix|JioHostar|JioCinema|Hotstar|Prime(?:\s*Video)?|ZEE5|SonyLIV|MXPlayer|Voot|Leaked|Uncut|HDRip|BluRay|Tamil|Telugu|Malayalam|Kannada|Bengali|English|Korean|Chinese|Japanese|4K|1080p|720p|480p|HD""",
            RegexOption.IGNORE_CASE
        )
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
        val q = java.net.URLEncoder.encode(query, "UTF-8")
        val url = if (page <= 1) "$mainUrl/?s=$q&post_type=movie"
        else "$mainUrl/page/$page/?s=$q&post_type=movie"
        val doc = app.get(url, headers = ua).document
        val items = doc.select("article.result-item").mapNotNull { it.toSearchResult() }
            .ifEmpty { doc.select("article.item").mapNotNull { it.toSearch() } }
            .distinctBy { it.url }
        val hasMore = items.isNotEmpty() && doc.selectFirst("a.next.page-numbers") != null
        return newSearchResponseList(items, hasMore)
    }

    /** grid card: .poster a > img + span.quality badge, title in .data h3 a */
    private fun Element.toSearch(): SearchResponse? {
        val href = selectFirst(".poster a")?.attr("href")
            ?: selectFirst("a")?.attr("href") ?: return null
        if (!href.startsWith("http")) return null
        val img = selectFirst(".poster img") ?: selectFirst("img")
        val title = selectFirst(".data h3")?.text()?.trim()
            ?: img?.attr("alt")?.trim() ?: return null
        val year = Regex("\\((\\d{4})\\)").find(title)?.groupValues?.get(1)?.toIntOrNull()
            ?: selectFirst(".data .year")?.text()?.trim()?.toIntOrNull()
        val badge = selectFirst("span.quality")?.text()?.trim()
        return if (title.contains("Season", true) || title.contains("WebSeries", true) ||
            badge.equals("Hindi WebSeries", true)) {
            newTvSeriesSearchResponse(cleanTitle(title), href, TvType.TvSeries) {
                this.posterUrl = img?.attr("src")
                this.year = year
                this.quality = badge?.let { searchQuality(it) }
            }
        } else {
            newMovieSearchResponse(cleanTitle(title), href, TvType.Movie) {
                this.posterUrl = img?.attr("src")
                this.year = year
                this.quality = badge?.let { searchQuality(it) }
            }
        }
    }

    /** span.quality badge -> SearchQuality (genre markers map to null) */
    private fun searchQuality(badge: String?): SearchQuality? = when (badge?.trim()?.lowercase()) {
        "4k", "uhd" -> SearchQuality.Q_2160
        "1080p", "fhd", "hd" -> SearchQuality.Hd
        "720p" -> SearchQuality.Hd
        "480p", "sd", "camhd", "hdtc", "cam" -> SearchQuality.Sd
        else -> null
    }

    /** search result card: .image img, h3.title a, span.year meta */
    private fun Element.toSearchResult(): SearchResponse? {
        val href = selectFirst(".details h3.title a")?.attr("href")
            ?: selectFirst("a")?.attr("href") ?: return null
        if (!href.startsWith("http")) return null
        val img = selectFirst(".image img")
        val title = selectFirst("h3.title a")?.text()?.trim()
            ?: img?.attr("alt")?.trim() ?: return null
        val year = selectFirst("span.year")?.text()?.trim()?.toIntOrNull()
            ?: Regex("\\((\\d{4})\\)").find(title)?.groupValues?.get(1)?.toIntOrNull()
        return if (title.contains("Season", true)) {
            newTvSeriesSearchResponse(cleanTitle(title), href, TvType.TvSeries) {
                this.posterUrl = img?.attr("src")
                this.year = year
            }
        } else {
            newMovieSearchResponse(cleanTitle(title), href, TvType.Movie) {
                this.posterUrl = img?.attr("src")
                this.year = year
            }
        }
    }

    // ---------------- Details ----------------

    override suspend fun load(url: String): LoadResponse {
        val doc = app.get(url, headers = ua).document
        val h1 = doc.selectFirst("h1")?.text()?.trim() ?: ""
        val year = Regex("\\((\\d{4})\\)").find(h1)?.groupValues?.get(1)?.toIntOrNull()
        val title = h1.replace(Regex("\\s*\\(\\d{4}\\)\\s*$"), "").trim().ifBlank { h1 }
        val plot = doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()
        val poster = doc.selectFirst("div.poster img")?.attr("src")
            ?: doc.selectFirst("meta[itemprop=image]")?.attr("content")
        val backdrop = doc.selectFirst("img.player-backdrop-img")?.attr("src")

        // every server button of this page
        val servers = doc.select("li[data-source-embed]").mapNotNull { li ->
            val embedRaw = li.attr("data-source-embed")
            val embedUrl = Regex("""src=["']([^"']+)["']""").find(embedRaw)?.groupValues?.get(1)
                ?: return@mapNotNull null
            val label = li.selectFirst("span.title")?.text()?.trim() ?: ""
            val ep = Regex("""EP\s*0*(\d+)""", RegexOption.IGNORE_CASE).find(label)
                ?.groupValues?.get(1)?.toIntOrNull()
            val server = label.replace(Regex("""\s*EP\s*0*\d+\s*$""", RegexOption.IGNORE_CASE), "").trim()
            if (server.isEmpty() || !embedUrl.startsWith("http")) null
            else HdmSource(server, embedUrl, ep)
        }.distinctBy { it.url }

        val recommendations = doc.select("div.card-grid a.movie-card, article.item").mapNotNull {
            runCatching { it.toSearch() }.getOrNull()
        }.distinctBy { it.url }.filter { it.url != url }

        val isSeries = servers.any { it.episode != null } ||
            h1.contains("Season", true) ||
            url.contains("season", true)

        if (isSeries) {
            val season = Regex("""Season\s*(\d+)""", RegexOption.IGNORE_CASE).find(h1)
                ?.groupValues?.get(1)?.toIntOrNull() ?: 1
            val epMap = LinkedHashMap<Int, MutableList<HdmSource>>()
            servers.forEach { s ->
                val ep = s.episode ?: return@forEach
                epMap.getOrPut(ep) { mutableListOf() }.add(s)
            }
            val art = HdmTmdb.artwork(cleanTitle(title), year, isMovie = false)
            val tmdbEps = art.id?.let { HdmTmdb.episodes(it, season, epMap.keys.toList()) }.orEmpty()
            val episodes = epMap.entries.sortedBy { it.key }.map { (ep, list) ->
                val meta = tmdbEps[ep]
                newEpisode(list.distinctBy { it.url }.toJson()) {
                    this.name = meta?.name ?: "EP%02d".format(ep)
                    this.season = season
                    this.episode = ep
                    this.description = meta?.description
                    this.posterUrl = meta?.still ?: poster
                }
            }
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = art.backdrop ?: backdrop
                this.year = year ?: metaYear(tmdbEps)
                this.plot = plot
                this.recommendations = recommendations
            }        }

        val art = HdmTmdb.artwork(cleanTitle(title), year, isMovie = true)
        return newMovieLoadResponse(title, url, TvType.Movie, servers.distinctBy { it.url }.toJson()) {
            this.posterUrl = poster
            this.backgroundPosterUrl = art.backdrop ?: backdrop
            this.logoUrl = art.logo
            this.year = year
            this.plot = plot
            this.recommendations = recommendations
        }
    }

    /** first TMDB episode air date as a fallback series year */
    private fun metaYear(tmdbEps: Map<Int, HdmEpisodeMeta>): Int? =
        tmdbEps.values.firstOrNull { it.airDate != null }?.airDate?.take(4)?.toIntOrNull()

    // ---------------- Links ----------------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val sources = parseJson<List<HdmSource>>(data) ?: return false
        // every server of the file resolves concurrently; one blocked host
        // can never hold back the links of the others
        sources.amap { s ->
            runCatching { loadExtractor(s.url, mainUrl, subtitleCallback, callback) }
        }
        return true
    }

    /** strip the noise only for matching; the visible title keeps the site text */
    private fun cleanTitle(title: String): String =
        TITLE_JUNK.replace(title, " ").replace(Regex("[–—:]+"), " ")
            .replace(Regex("\\s+"), " ").trim().ifBlank { title }
}

// ===================== TMDB models =====================

data class TmdbSearchResponse(val results: List<TmdbSearchItem>? = null)

data class TmdbSearchItem(
    val id: Int? = null,
    val title: String? = null,
    val name: String? = null,
    @JsonProperty("original_title") val originalTitle: String? = null,
    @JsonProperty("original_name") val originalName: String? = null,
    @JsonProperty("release_date") val releaseDate: String? = null,
    @JsonProperty("first_air_date") val firstAirDate: String? = null,
)

data class TmdbImagesResponse(
    val logos: List<TmdbImageItem>? = null,
    val backdrops: List<TmdbImageItem>? = null,
)

data class TmdbImageItem(
    @JsonProperty("file_path") val filePath: String? = null,
    @JsonProperty("iso_639_1") val iso6391: String? = null,
)

data class TmdbSeason(val episodes: List<TmdbEpisode>? = null)

data class TmdbEpisode(
    val name: String? = null,
    val overview: String? = null,
    @JsonProperty("still_path") val stillPath: String? = null,
    @JsonProperty("air_date") val airDate: String? = null,
    @JsonProperty("episode_number") val episodeNumber: Int? = null,
)

/** What TMDB adds to one episode: title, description, thumbnail, release year. */
data class HdmEpisodeMeta(
    val name: String?,
    val description: String?,
    val still: String?,
    val airDate: String?
)
