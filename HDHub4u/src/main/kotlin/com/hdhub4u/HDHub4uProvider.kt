package com.hdhub4u

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import org.jsoup.nodes.Element
import java.net.URLEncoder

/** One playable entry on an HDHub4u page (a movie download button / one episode). */
data class HubFile(
    val label: String = "",
    val links: List<String> = emptyList()
)

class HDHub4uProvider : MainAPI() {
    override var mainUrl = "https://new18.hdhub4u.cl"
    override var name = "HDHub4u"
    override var lang = "hi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "" to "Latest",
        "category/bollywood-movies/" to "Bollywood",
        "category/hollywood-movies/" to "Hollywood",
        "category/hindi-dubbed/" to "Hindi Dubbed",
        "category/south-hindi-movies/" to "South Hindi Dubbed",
        "category/romantic-movies/" to "Romance",
        "category/web-series/" to "Web Series",
        "category/adult/" to "Adult"
    )

    companion object {
        private const val SEARCH_API =
            "https://search.pingora.fyi/collections/post/documents/search"

        /** Every host a card/button link can point at that this extension can play. */
        private val TARGET_HOST = Regex(
            """(?i)(hubcloud\.|hubdrive\.|hubcdn\.|greenmotors\.|hblinks\.lol|gofile\.io""" +
                """|vidaraa\.cc|ogbnequ\.store|hdplay4u\.tv|playdrive\.vip)"""
        )

        /** Watch-online platforms (Seal / PA player family). */
        private val WATCH_HOST = Regex("""(?i)(hdplay4u\.tv|playdrive\.vip)""")

        /** Second watch server ("2" button). */
        private val WATCH2_HOST = Regex("""(?i)(vidaraa\.cc|ogbnequ\.store)""")

        private val EPISODE_TEXT = Regex("""(?i)ep?i?sode\s*[–—-]?\s*(\d+)""")

        val headers = mapOf(
            "User-Agent" to "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        )

        private val mapper = jacksonObjectMapper().apply {
            configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        }

        /** Poster-corner badge for mainpage and search cards: 4K / WEB / CAMHD / ... */
        fun badge(title: String): SearchQuality? = when {
            Regex("""(?i)DS4K|\b4K\b|2160p|\bUHD\b""").containsMatchIn(title) -> SearchQuality.FourK
            Regex("""(?i)HDTC|HDCam|CAMRip|HDTS|HQ-HDTC""").containsMatchIn(title) -> SearchQuality.HdCam
            Regex("""(?i)BluRay|BRRip""").containsMatchIn(title) -> SearchQuality.BlueRay
            Regex("""(?i)WEB[- ]?DL|WEBRip|\bWEB\b""").containsMatchIn(title) -> SearchQuality.WebRip
            Regex("""(?i)\bHDR\b""").containsMatchIn(title) -> SearchQuality.HDR
            Regex("""(?i)\bHD\b|HDRip""").containsMatchIn(title) -> SearchQuality.HD
            else -> null
        }

        /** image.tmdb.org w500 posters look soft in the details view; use original. */
        fun upscalePoster(url: String?): String? =
            url?.takeIf { it.contains("image.tmdb.org") }?.replace("/w500/", "/original/")
                ?: url
    }

    // ---------------- Home ----------------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = when {
            request.data.isEmpty() -> if (page <= 1) "$mainUrl/" else "$mainUrl/page/$page/"
            page <= 1 -> "$mainUrl/${request.data}"
            else -> "$mainUrl/${request.data}page/$page/"
        }
        val doc = app.get(url, headers = headers).document
        val items = doc.select("li.thumb").mapNotNull { it.toSearch() }
        val hasMore = items.isNotEmpty() && doc.selectFirst("a.next.page-numbers") != null
        return newHomePageResponse(HomePageList(request.name, items), hasMore)
    }

    // ---------------- Search (Typesense API, page parameter) ----------------

    override suspend fun search(query: String, page: Int): SearchResponseList {
        if (query.isBlank()) return newSearchResponseList(emptyList(), false)
        val url = "$SEARCH_API?q=${URLEncoder.encode(query, "UTF-8")}" +
            "&query_by=post_title,category,stars,director,imdb_id&query_by_weights=4,2,2,2,4" +
            "&sort_by=sort_by_date:desc&limit=15&highlight_fields=none&use_cache=true&page=$page"
        val res = app.get(
            url,
            headers = headers + mapOf(
                "Accept" to "application/json, text/plain, */*",
                "Referer" to "$mainUrl/"
            )
        )
        val d = res.parsedSafe<TsResponse>() ?: return newSearchResponseList(emptyList(), false)
        val items = d.hits.orEmpty().mapNotNull { it.document?.toSearch() }.distinctBy { it.url }
        val found = d.found ?: 0
        return newSearchResponseList(items, items.isNotEmpty() && page * 15 < found)
    }

    private fun Element.toSearch(): SearchResponse? {
        val a = selectFirst("figure a[href], a[href]") ?: return null
        val href = fixUrlNull(a.attr("href")) ?: return null
        val img = a.selectFirst("img")
        val title = selectFirst("figcaption p")?.text()?.trim()?.ifBlank { null }
            ?: img?.attr("alt")?.trim()?.ifBlank { null }
            ?: return null
        val poster = upscalePoster(img?.attr("src")?.ifBlank { null } ?: img?.attr("data-src"))
        val year = Regex("""\((\d{4})\)""").find(title)?.groupValues?.get(1)?.toIntOrNull()
        val quality = badge(title)
        val isSeries = href.contains("all-episodes") ||
            Regex("""(?i)\bseason\s*\d+""").containsMatchIn(title)
        return if (isSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
                this.quality = quality
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                this.quality = quality
            }
        }
    }

    private fun TsDoc.toSearch(): SearchResponse? {
        val href = fixUrlNull(permalink ?: return null) ?: return null
        val title = postTitle?.trim()?.ifBlank { null } ?: return null
        val poster = upscalePoster(postThumbnail)
        val year = Regex("""\((\d{4})\)""").find(title)?.groupValues?.get(1)?.toIntOrNull()
        val quality = badge(title)
        return if (href.contains("all-episodes")) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
                this.quality = quality
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                this.quality = quality
            }
        }
    }

    // ---------------- Details ----------------

    override suspend fun load(url: String): LoadResponse {
        val doc = app.get(url, headers = headers).document
        val siteTitle = doc.selectFirst("h1")?.text()?.trim()?.ifBlank { null }
            ?: doc.selectFirst("title")?.text()?.trim().orEmpty()

        // year: (YYYY) in the title -> ld+json datePublished
        val ldYear = doc.select("script[type=application/ld+json]").firstNotNullOfOrNull {
            Regex("\"datePublished\"\\s*:\\s*\"(\\d{4})").find(it.data())?.groupValues?.get(1)?.toIntOrNull()
        }
        val titleYear = Regex("""\((\d{4})\)""").find(siteTitle)?.groupValues?.get(1)?.toIntOrNull()

        val rating = Regex("""iMDB\s*Rating\s*:\s*([0-9.]+)\s*/\s*10""", RegexOption.IGNORE_CASE)
            .find(doc.body().text())?.groupValues?.get(1)?.toDoubleOrNull()
        val score = Score.from10(rating)
        val imdbId = doc.selectFirst("a[href*=imdb.com/title]")?.attr("href")
            ?.let { Regex("""(tt\d+)""").find(it)?.groupValues?.get(1) }

        // story text from the site (fallback when watch online has no overview)
        val sitePlot = doc.select("h2").firstOrNull {
            it.text().contains("Storyline", ignoreCase = true)
        }?.nextElementSibling()?.text()?.trim()?.takeIf { it.length > 20 }

        // poster on the site (og:image / featured image)
        val sitePoster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.ifBlank { null }
            ?: doc.selectFirst("img[fifu-featured]")?.attr("src")?.ifBlank { null }

        // every download / watch button on the page (movies: quality buttons,
        // series: "EPiSODE N | WATCH-1 | 2" rows)
        val buttons = doc.select("h3 a[href], h4 a[href], h5 a[href]").mapNotNull { a ->
            val href = fixUrlNull(a.attr("href")) ?: return@mapNotNull null
            val label = a.text().trim()
            if (label.isBlank() || !TARGET_HOST.containsMatchIn(href)) return@mapNotNull null
            // bare domain nav links (e.g. "Play" -> https://hdplay4u.tv) carry no path
            val hostLen = Regex("""https?://[^/]+""").find(href)?.value?.length ?: 0
            if (href.length <= hostLen + 1) return@mapNotNull null
            label to href
        }.distinctBy { it.second }

        val isSeries = url.contains("all-episodes") ||
            buttons.any { EPISODE_TEXT.containsMatchIn(it.first) } ||
            Regex("""(?i)\bseason\s*\d+""").containsMatchIn(siteTitle)

        if (isSeries) {
            return loadSeries(url, doc, siteTitle, buttons, imdbId, score, sitePlot, sitePoster, titleYear ?: ldYear)
        }
        return loadMovie(url, siteTitle, buttons, imdbId, score, sitePlot, sitePoster, titleYear ?: ldYear)
    }

    /** Movie: every download card + the WATCH ONLINE button as a playable source. */
    private suspend fun loadMovie(
        url: String,
        siteTitle: String,
        buttons: List<Pair<String, String>>,
        imdbId: String?,
        score: Score?,
        sitePlot: String?,
        sitePoster: String?,
        year: Int?
    ): LoadResponse {
        // Watch-online metadata (poster + backdrop + tmdb id) when the page has it
        val watchUrl = buttons.firstOrNull { WATCH_HOST.containsMatchIn(it.second) }?.second
        val play = watchUrl?.let { fetchPlay(it) }
        val files = buttons.mapNotNull { (label, href) ->
            when {
                WATCH_HOST.containsMatchIn(href) -> HubFile("Watch Online", listOf(href))
                WATCH2_HOST.containsMatchIn(href) -> HubFile("Watch Online", listOf(href))
                else -> HubFile(label, listOf(href))
            }
        }

        val art = Tmdb.resolve(
            tmdbId = play?.tmdbId,
            imdbId = imdbId ?: play?.imdbId,
            siteTitle = siteTitle,
            year = year,
            isMovie = true
        )
        val title = play?.title?.takeIf { it.isNotBlank() } ?: siteTitle
        return newMovieLoadResponse(title, url, TvType.Movie, files.toJson()) {
            this.posterUrl = upscalePoster(play?.poster ?: play?.thumbnail) ?: sitePoster
            this.backgroundPosterUrl = upscalePoster(play?.landscape) ?: art.backdrop
            this.logoUrl = art.logo
            this.year = play?.releaseDate?.take(4)?.toIntOrNull() ?: year
            this.plot = play?.overview?.takeIf { it.isNotBlank() } ?: sitePlot
            this.score = score
        }
    }

    /** Series: episodes from the "EPiSODE N" rows, metadata from the watch page. */
    private suspend fun loadSeries(
        url: String,
        doc: org.jsoup.nodes.Document,
        siteTitle: String,
        buttons: List<Pair<String, String>>,
        imdbId: String?,
        score: Score?,
        sitePlot: String?,
        sitePoster: String?,
        year: Int?
    ): LoadResponse {
        // group the links of every "EPiSODE N" h3 row
        val rows = LinkedHashMap<Int, List<Pair<String, String>>>()
        doc.select("h3").forEach { h ->
            val links = h.select("a[href]").mapNotNull { a ->
                val href = fixUrlNull(a.attr("href")) ?: return@mapNotNull null
                val label = a.text().trim()
                if (label.isBlank() || !TARGET_HOST.containsMatchIn(href)) return@mapNotNull null
                label to href
            }
            if (links.isEmpty()) return@forEach
            val ep = EPISODE_TEXT.find(h.text())?.groupValues?.get(1)?.toIntOrNull() ?: return@forEach
            rows[ep] = links
        }
        // fallback: no h3 rows parsed but episode-numbered buttons exist
        if (rows.isEmpty()) {
            buttons.forEach { (label, href) ->
                val ep = EPISODE_TEXT.find(label)?.groupValues?.get(1)?.toIntOrNull() ?: return@forEach
                rows[ep] = listOf(label to href)
            }
        }

        // watch-online metadata: one fetch gives the whole season (PA_SERIES)
        val firstWatch = rows.values.flatten().firstOrNull { WATCH_HOST.containsMatchIn(it.second) }?.second
            ?: buttons.firstOrNull { WATCH_HOST.containsMatchIn(it.second) }?.second
        val series = firstWatch?.let { fetchSeries(it) }
        val play = firstWatch?.let { fetchPlay(it) }

        val season = Regex("""\(Season\s*(\d+)\)""", RegexOption.IGNORE_CASE).find(siteTitle)?.groupValues?.get(1)?.toIntOrNull()
            ?: firstWatch?.let { Regex("""/s-(\d+)/""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
            ?: series?.season
            ?: play?.season
            ?: 1
        val paSeason = series?.seasons?.get(season.toString())
        val paEpisodes = paSeason?.episodes

        val episodes = rows.entries
            .sortedWith(compareBy({ it.key }))
            .map { (ep, links) ->
                val meta = paEpisodes?.get(ep.toString())
                val download = links.filter { !WATCH_HOST.containsMatchIn(it.second) && !WATCH2_HOST.containsMatchIn(it.second) }
                    .map { it.second }
                val watch = links.filter { WATCH_HOST.containsMatchIn(it.second) }.map { it.second }
                val watch2 = links.filter { WATCH2_HOST.containsMatchIn(it.second) }.map { it.second }
                val files = buildList {
                    if (download.isNotEmpty()) add(HubFile("Episode $ep", download))
                    if (watch.isNotEmpty()) add(HubFile("Watch Online", watch))
                    if (watch2.isNotEmpty()) add(HubFile("Watch 2", watch2))
                }
                newEpisode(files.toJson()) {
                    this.season = season
                    this.episode = ep
                    this.name = meta?.title?.takeIf { it.isNotBlank() } ?: "Episode $ep"
                    this.description = meta?.overview?.takeIf { it.isNotBlank() }
                    this.posterUrl = meta?.still
                }
            }

        val art = Tmdb.resolve(
            tmdbId = play?.tmdbId,
            imdbId = imdbId ?: series?.imdbId ?: play?.imdbId,
            siteTitle = siteTitle,
            year = paSeason?.year?.take(4)?.toIntOrNull() ?: year,
            isMovie = false
        )
        val title = series?.title?.takeIf { it.isNotBlank() } ?: siteTitle
        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = upscalePoster(series?.poster ?: play?.poster) ?: sitePoster
            this.backgroundPosterUrl = upscalePoster(series?.backdrop ?: play?.landscape) ?: art.backdrop
            this.logoUrl = art.logo
            this.year = paSeason?.year?.take(4)?.toIntOrNull() ?: year
            this.plot = series?.overview?.takeIf { it.isNotBlank() } ?: play?.overview?.takeIf { it.isNotBlank() } ?: sitePlot
            this.score = score
        }
    }

    /** window.__PA_PLAY__ of a watch page (movie or single episode). */
    private suspend fun fetchPlay(watchUrl: String): PaPlay? = runCatching {
        val html = app.get(watchUrl, headers = headers).text
        Seal.extractJson(html, "window.__PA_PLAY__")?.let { mapper.treeToValue(it, PaPlay::class.java) }
    }.getOrNull()

    /** window.__PA_SERIES__ of a watch page: the full season/episode map. */
    private suspend fun fetchSeries(watchUrl: String): PaSeries? = runCatching {
        val html = app.get(watchUrl, headers = headers).text
        Seal.extractJson(html, "window.__PA_SERIES__")?.let { mapper.treeToValue(it, PaSeries::class.java) }
    }.getOrNull()

    // ---------------- Links ----------------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val files = runCatching { parseJson<List<HubFile>>(data) }.getOrNull().orEmpty()
        if (files.isEmpty()) return false
        HubResolver.resolveAll(files.flatMap { it.links }, mainUrl, subtitleCallback, callback)
        return true
    }
}

// ===================== Typesense (site search API) models =====================

@JsonIgnoreProperties(ignoreUnknown = true)
data class TsResponse(val found: Int? = null, val page: Int? = null, val hits: List<TsHit>? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TsHit(val document: TsDoc? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TsDoc(
    val id: String? = null,
    @JsonProperty("imdb_id") val imdbId: String? = null,
    val permalink: String? = null,
    @JsonProperty("post_title") val postTitle: String? = null,
    @JsonProperty("post_thumbnail") val postThumbnail: String? = null,
    @JsonProperty("post_type") val postType: String? = null,
)

// ===================== PA player (watch online) models =====================

@JsonIgnoreProperties(ignoreUnknown = true)
data class PaPlay(
    @JsonProperty("tmdb_id") val tmdbId: Int? = null,
    @JsonProperty("imdb_id") val imdbId: String? = null,
    val title: String? = null,
    val overview: String? = null,
    val poster: String? = null,
    val landscape: String? = null,
    val thumbnail: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    @JsonProperty("release_date") val releaseDate: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class PaSeries(
    @JsonProperty("imdb_id") val imdbId: String? = null,
    val title: String? = null,
    val overview: String? = null,
    val poster: String? = null,
    val backdrop: String? = null,
    val season: Int? = null,
    val seasons: Map<String, PaSeasonRef>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class PaSeasonRef(
    val number: Int? = null,
    val name: String? = null,
    val year: String? = null,
    val poster: String? = null,
    val completed: Boolean? = null,
    val episodes: Map<String, PaEpisodeRef>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class PaEpisodeRef(
    val number: Int? = null,
    val title: String? = null,
    val runtime: Int? = null,
    val overview: String? = null,
    val still: String? = null,
)
