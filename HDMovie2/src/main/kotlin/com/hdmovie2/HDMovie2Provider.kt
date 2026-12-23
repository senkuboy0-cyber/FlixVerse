package com.hdmovie2

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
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

        private val mapper = jacksonObjectMapper().apply {
            configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        }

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
        val rawTitle = h1.ifBlank {
            doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim() ?: ""
        }
        val year = yearOf(rawTitle)
        val title = displayTitle(rawTitle)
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
            Regex("""(?i)\bSea[so]+n\s*\d+""").containsMatchIn(rawTitle) ||
            url.contains("season", true)

        if (isSeries) {
            val season = Regex("""Sea[so]+n\s*(\d+)""", RegexOption.IGNORE_CASE).find(rawTitle)
                ?.groupValues?.get(1)?.toIntOrNull() ?: 1
            val epMap = LinkedHashMap<Int, MutableList<HdmSource>>()
            servers.forEach { s ->
                val ep = s.episode ?: return@forEach
                epMap.getOrPut(ep) { mutableListOf() }.add(s)
            }
            val art = HdmTmdb.artwork(HdmTmdb.searchTitle(rawTitle), year, isMovie = false)
            val tmdbEps = art.id?.let { HdmTmdb.episodes(it, season, epMap.keys.toList()) }.orEmpty()
            val episodes = epMap.entries.sortedBy { it.key }.map { (ep, list) ->
                val meta = tmdbEps[ep]
                newEpisode(list.distinctBy { it.url }.toJson()) {
                    this.name = meta?.name ?: "EP%02d".format(ep)
                    this.season = season
                    this.episode = ep
                    this.description = meta?.description
                    this.posterUrl = meta?.still ?: poster
                    meta?.airDate?.takeIf { it.isNotBlank() }?.let { d -> this.addDate(d, "yyyy-MM-dd") }
                }
            }
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = upscalePoster(poster)
                this.backgroundPosterUrl = art.backdrop ?: upscalePoster(backdrop)
                this.year = year ?: metaYear(tmdbEps)
                this.plot = plot
                this.recommendations = recommendations
            }
        }

        val art = HdmTmdb.artwork(HdmTmdb.searchTitle(rawTitle), year, isMovie = true)
        return newMovieLoadResponse(title, url, TvType.Movie, servers.distinctBy { it.url }.toJson()) {
            this.posterUrl = upscalePoster(poster)
            this.backgroundPosterUrl = art.backdrop ?: upscalePoster(backdrop)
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
        // every server resolves concurrently; one blocked host can never
        // hold back the links of the others
        sources.amap { s ->
            runCatching { loadExtractor(s.url, mainUrl, subtitleCallback, callback) }
        }
        return true
    }
}

// ===================== TMDB (folded into this provider) =====================

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbSearchResponse(val results: List<TmdbSearchItem>? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbSearchItem(
    val id: Int? = null,
    val title: String? = null,
    val name: String? = null,
    @JsonProperty("original_title") val originalTitle: String? = null,
    @JsonProperty("original_name") val originalName: String? = null,
    @JsonProperty("release_date") val releaseDate: String? = null,
    @JsonProperty("first_air_date") val firstAirDate: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbImagesResponse(
    val logos: List<TmdbImageItem>? = null,
    val backdrops: List<TmdbImageItem>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbImageItem(
    @JsonProperty("file_path") val filePath: String? = null,
    @JsonProperty("iso_639_1") val iso6391: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbSeason(val episodes: List<TmdbEpisode>? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbEpisode(
    val name: String? = null,
    val overview: String? = null,
    @JsonProperty("still_path") val stillPath: String? = null,
    @JsonProperty("air_date") val airDate: String? = null,
    @JsonProperty("episode_number") val episodeNumber: Int? = null,
)

/** What TMDB adds to one episode: title, description, thumbnail, air date. */
data class HdmEpisodeMeta(
    val name: String?,
    val description: String?,
    val still: String?,
    val airDate: String?
)

/**
 * TMDB for HDMovie2 (same matching rules as the Castle / 4K-HDHub extensions):
 *
 * 1. Search with the year first (primary_release_year / first_air_date_year),
 *    then again with the name only when the year search comes back empty.
 * 2. Name filter (mandatory): only results whose title / original title is an
 *    exact match (case-insensitive) survive. A year match never overrides a
 *    name mismatch.
 * 3. Final pick among the exact-name results, in this order:
 *      a. exact year match
 *      b. otherwise ±1 year
 *      c. otherwise the single exact-name result (year ignored)
 *      d. otherwise nothing is taken from TMDB.
 *
 * Artwork language order:
 *      backdrop: no language (null) -> en -> hi -> bn -> any
 *      logo:     en -> no language (null) -> hi -> bn -> any (never svg)
 * Episodes: TMDB title, description, still (thumbnail) and air date per
 * season/episode of the site page.
 */
object HdmTmdb {
    private const val API = "https://api.themoviedb.org/3"
    private const val KEY = "1865f43a0549ca50d341dd9ab8b29f49"
    private const val IMG = "https://image.tmdb.org/t/p/original"

    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    data class TmdbArtwork(val id: Int?, val backdrop: String?, val logo: String?)

    /** normalized name for comparison */
    private fun norm(s: String?) = s?.trim()?.replace(Regex("\\s+"), " ")?.lowercase()

    private fun TmdbSearchItem.year(): Int? =
        (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull()

    private fun TmdbSearchItem.sameName(query: String): Boolean {
        val q = norm(query)
        return listOf(title, name, originalTitle, originalName).any { norm(it) == q }
    }

    private suspend inline fun <reified T> getJson(url: String): T =
        mapper.readValue(app.get(url).text)

    /**
     * Site-title cleaning for the TMDB query ONLY (the app always shows the
     * cleaned site title, see [displayTitle]): "Name (2026) Hindi Dubbed
     * Netflix" -> "Name".
     */
    fun searchTitle(siteTitle: String): String {
        var t = siteTitle
        // "Name (2026) ..." / "Name (Season 1) ..." -> "Name"
        Regex("^(.*?)\\s*\\((?:\\d{4}|Season\\s*[^)]*)\\)", RegexOption.IGNORE_CASE)
            .find(t)?.let { t = it.groupValues[1] }
        // drop (...) and [...] groups left in the head
        t = t.replace(Regex("\\([^)]*\\)|\\[[^]]*\\]"), " ")
        return t.replace(Regex("\\s+"), " ").trim(' ', '.', ':', '-', '–', '—').trim()
            .ifBlank { siteTitle }
    }

    suspend fun artwork(title: String, year: Int?, isMovie: Boolean): TmdbArtwork {
        val kind = if (isMovie) "movie" else "tv"
        return try {
            if (title.isBlank()) return TmdbArtwork(null, null, null)
            val query = URLEncoder.encode(title, "UTF-8")

            suspend fun exactResults(extra: String) = getJson<TmdbSearchResponse>(
                "$API/search/$kind?api_key=$KEY&query=$query$extra"
            ).results.orEmpty().filter { it.id != null && it.sameName(title) }

            // step 1: name + year, then name only
            val yearParam = if (isMovie) "primary_release_year" else "first_air_date_year"
            val exact = (year?.let { exactResults("&$yearParam=$it") }.orEmpty())
                .ifEmpty { exactResults("") }
            if (exact.isEmpty()) return TmdbArtwork(null, null, null)

            // step 3: exact year -> +-1 year -> single exact-name result
            val match = year?.let { y ->
                exact.firstOrNull { it.year() == y }
                    ?: exact.firstOrNull { it.year()?.let { r -> kotlin.math.abs(r - y) <= 1 } == true }
            } ?: exact.singleOrNull() ?: return TmdbArtwork(null, null, null)

            val images = getJson<TmdbImagesResponse>("$API/$kind/${match.id}/images?api_key=$KEY")
            fun TmdbImageItem.isSvg() = filePath?.endsWith(".svg", ignoreCase = true) == true
            fun pick(list: List<TmdbImageItem>?, order: List<String?>): String? {
                val items = list?.filter { !it.filePath.isNullOrBlank() && !it.isSvg() }.orEmpty()
                return (order.firstNotNullOfOrNull { l -> items.firstOrNull { it.iso6391 == l } }
                    ?: items.firstOrNull())?.filePath?.let { "$IMG$it" }
            }
            TmdbArtwork(
                match.id,
                pick(images.backdrops, listOf(null, "en", "hi", "bn")),
                pick(images.logos, listOf("en", null, "hi", "bn"))
            )
        } catch (_: Exception) {
            TmdbArtwork(null, null, null)
        }
    }

    private fun TmdbEpisode.meta() = HdmEpisodeMeta(
        name?.trim()?.ifBlank { null },
        overview?.trim()?.ifBlank { null },
        stillPath?.takeIf { it.isNotBlank() }?.let { "$IMG$it" },
        airDate?.takeIf { it.isNotBlank() }
    )

    /** Episode title / description / thumbnail / air date keyed by site episode number. */
    suspend fun episodes(
        tvId: Int,
        season: Int,
        siteEpisodes: List<Int>
    ): Map<Int, HdmEpisodeMeta> {
        if (siteEpisodes.isEmpty()) return emptyMap()
        return try {
            val json = getJson<TmdbSeason>("$API/tv/$tvId/season/$season?api_key=$KEY")
            json.episodes.orEmpty()
                .mapNotNull { ep -> ep.episodeNumber?.let { it to ep.meta() } }
                .toMap()
        } catch (_: Exception) {
            emptyMap()
        }
    }
}
