package com.hdplay4u

import android.content.Context
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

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

/** What TMDB adds to the details page: backdrop and logo. */
data class TmdbArtwork(val id: Int?, val backdrop: String?, val logo: String?)

/**
 * TMDB for HDPlay4u.
 *
 * - The site already carries a TMDB id on every details page (movie.tmdb_id / item.tmdb_id).
 *   When it is known, the id is used directly and no search happens.
 * - Only when the id is missing does the fallback search run, with these rules:
 *   1. Search with the year first (primary_release_year / first_air_date_year),
 *      then without the year if nothing came back.
 *   2. Keep only results whose name matches the title exactly (case ignored);
 *      a year match alone is never accepted.
 *   3. Pick from the exact-name results in this order:
 *      exact year -> within +/- 1 year -> a single exact-name result -> nothing.
 * - Title cleaning is only for the TMDB search query; the app always shows the
 *   full site title. Stripped: "*V3Cam" / "*HDCam" style markers, "(...)" and "[...]" parts.
 * - Backdrop language order: no language -> en -> hi -> bn -> any. Logo: en -> no language -> hi -> bn -> any.
 *   SVG logos are never used.
 */
object HDPlay4uTmdb {
    private const val API = "https://api.themoviedb.org/3"
    private const val KEY = "1865f43a0549ca50d341dd9ab8b29f49"
    private const val IMG = "https://image.tmdb.org/t/p/original"

    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    private fun norm(s: String?): String? = s?.trim()?.replace(Regex("\\s+"), " ")?.lowercase()

    private fun TmdbSearchItem.year(): Int? = (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull()

    private fun TmdbSearchItem.sameName(title: String): Boolean {
        val t = norm(title)
        return listOf(this.title, name, originalTitle, originalName).any { norm(it) == t }
    }

    /** Clean a site title for the TMDB query only. The app title stays untouched. */
    fun searchTitle(title: String): String =
        title
            .replace(Regex("\\s*\\*\\S+"), " ")                       // *V3Cam / *HDCam markers
            .replace(Regex("\\([^)]*\\)|\\[[^\\]]*\\]"), " ")         // (2026), [Hindi], ...
            .replace(Regex("\\s+"), " ")
            .trim()
            .ifEmpty { title }

    private suspend inline fun <reified T> getJson(url: String): T = mapper.readValue(app.get(url).text)

    private suspend fun images(kind: String, tmdbId: Int): TmdbArtwork? = try {
        val images = getJson<TmdbImagesResponse>("$API/$kind/$tmdbId/images?api_key=$KEY")
        fun TmdbImageItem.isSvg() = filePath?.endsWith(".svg", ignoreCase = true) == true
        fun pick(list: List<TmdbImageItem>?, order: List<String?>): String? {
            val items = list?.filter { !it.filePath.isNullOrBlank() && !it.isSvg() }.orEmpty()
            return (order.firstNotNullOfOrNull { l -> items.firstOrNull { it.iso6391 == l } } ?: items.firstOrNull())
                ?.filePath?.let { "$IMG$it" }
        }
        TmdbArtwork(
            tmdbId,
            pick(images.backdrops, listOf(null, "en", "hi", "bn")),
            pick(images.logos, listOf("en", null, "hi", "bn"))
        )
    } catch (_: Exception) {
        null
    }

    suspend fun artwork(tmdbId: Int?, originalTitle: String, year: Int?, isMovie: Boolean): TmdbArtwork {
        // Known TMDB id: use it directly, never search.
        if (tmdbId != null && tmdbId > 0) {
            return images(if (isMovie) "movie" else "tv", tmdbId) ?: TmdbArtwork(tmdbId, null, null)
        }

        // Fallback search.
        val kind = if (isMovie) "movie" else "tv"
        val title = searchTitle(originalTitle)
        return try {
            val query = URLEncoder.encode(title, "UTF-8")
            suspend fun exactResults(extra: String) = getJson<TmdbSearchResponse>(
                "$API/search/$kind?api_key=$KEY&query=$query$extra"
            ).results.orEmpty().filter { it.id != null && it.sameName(title) }
            val yearParam = if (isMovie) "primary_release_year" else "first_air_date_year"
            val exact = (year?.let { exactResults("&$yearParam=$it") }.orEmpty())
                .ifEmpty { exactResults("") }
            if (exact.isEmpty()) return TmdbArtwork(null, null, null)

            val match = year?.let { y ->
                exact.firstOrNull { it.year() == y }
                    ?: exact.firstOrNull { it.year()?.let { r -> kotlin.math.abs(r - y) <= 1 } == true }
            } ?: exact.singleOrNull() ?: return TmdbArtwork(null, null, null)

            images(kind, match.id!!) ?: TmdbArtwork(match.id, null, null)
        } catch (_: Exception) {
            TmdbArtwork(null, null, null)
        }
    }

    /**
     * Read one node of the site JSON-LD graph (for example "TVSeries" or "Movie").
     * Used as a fallback for the series year / poster when __PA_PLAY__ has no data.
     */
    fun jsonLdNode(html: String, type: String): JsonNode? = try {
        val regex = Regex("<script type=\"application/ld\\+json\">(.*?)</script>", RegexOption.DOT_MATCHES_ALL)
        for (match in regex.findAll(html)) {
            val root = mapper.readTree(match.groupValues[1])
            val graph = root.get("@graph") ?: root
            val nodes = if (graph.isArray) graph else mapper.createArrayNode().add(graph)
            for (node in nodes) {
                if (node.get("@type")?.asText() == type) return node
            }
        }
        null
    } catch (_: Exception) {
        null
    }
}

// ===================== Site search API models =====================

@JsonIgnoreProperties(ignoreUnknown = true)
data class SearchApiResponse(
    val ok: Boolean = false,
    val items: List<SearchApiItem>? = null,
    val pages: Int? = null,
    val found: Int? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class SearchApiItem(
    val title: String? = null,
    @JsonProperty("imdb_id") val imdbId: String? = null,
    val key: String? = null,
    val year: String? = null,
    val poster: String? = null,
    @JsonProperty("poster_sm") val posterSm: String? = null,
    @JsonProperty("media_type") val mediaType: String? = null,
    val watch: String? = null,
)

/**
 * HDPlay4u provider.
 *
 * Pages:
 *  - Catalog cards:  a.poster-link  (href /watch/... or /series/..., img + .poster-name)
 *  - Movie details:  /watch/ttXXXXXXX, all data in window.__PA_PLAY__
 *  - Series details: /series/ttXXXXXXX/s-SS/ep-EE (always an episode page),
 *    seasons from a.chip, episodes of one season from a.ep cards.
 *  - Search: GET /api/search.php?q=...&per_page=30&page=N -> JSON {ok, items, pages, found}.
 *    (The /?q= HTML page fills its results client-side from this endpoint, so the
 *    server-rendered cards there are NOT search results.)
 *
 * Playback: the stream URL is sealed in window.__PA_PLAY__.k and unlocked by
 * Seal (proof of work + XOR). The CDN (neopulse.vip) requires the site referer.
 */
class HDPlay4uProvider : MainAPI() {
    override var mainUrl = "https://hdplay4u.tv"
    override var name = "HDPlay4u"
    override var lang = "hi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "?cat=latest" to "Latest Release",
        "?type=movie" to "Movie",
        "?type=series" to "Series",
        "?lang=hi" to "Hindi",
        "?tag=netflix" to "Netflix",
    )

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    )
    private val jsonHeaders = headers + mapOf("Accept" to "application/json")

    private fun pageUrl(data: String, page: Int): String {
        val clean = data.trimStart('/')
        return if (page <= 1) {
            "$mainUrl/$clean"
        } else {
            val sep = if (clean.contains("?")) "&" else "?"
            "$mainUrl/$clean${sep}page=$page"
        }
    }

    // ---------------- Home ----------------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = app.get(pageUrl(request.data, page), headers = headers).document
        val items = doc.select("a.poster-link").mapNotNull { it.toSearchResult() }
        val hasMore = items.isNotEmpty() && doc.selectFirst("a[rel=next]") != null
        return newHomePageResponse(HomePageList(request.name, items), hasMore)
    }

    // ---------------- Search (site JSON API) ----------------

    override suspend fun search(query: String, page: Int): SearchResponseList {
        if (query.isBlank()) return newSearchResponseList(emptyList(), false)
        val response = try {
            mapper.readValue<SearchApiResponse>(
                app.get(
                    "$mainUrl/api/search.php?q=${URLEncoder.encode(query, "UTF-8")}&per_page=30&page=$page",
                    headers = jsonHeaders
                ).text
            )
        } catch (_: Exception) {
            null
        }
        val items = response?.items.orEmpty().mapNotNull { it.toSearchResult() }
        val hasMore = items.isNotEmpty() && (response?.pages ?: page) > page
        return newSearchResponseList(items, hasMore)
    }

    private fun SearchApiItem.toSearchResult(): SearchResponse? {
        val title = title?.trim()?.ifBlank { null } ?: return null
        val href = fixUrlNull(watch?.trim()?.ifBlank { null }) ?: return null
        val poster = poster ?: posterSm
        val itemYear = year?.take(4)?.toIntOrNull()
        return if (mediaType == "series" || href.contains("/series/")) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = itemYear
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = itemYear
            }
        }
    }

    /** Catalog card (used by getMainPage). */
    private fun Element.toSearchResult(): SearchResponse? {
        val href = fixUrlNull(attr("href")) ?: return null
        val title = selectFirst(".poster-name")?.text()?.trim()?.ifBlank { null }
            ?: selectFirst("img")?.attr("alt")?.trim()?.ifBlank { null }
            ?: return null
        val poster = selectFirst("img")?.attr("src")?.takeIf { it.isNotBlank() }
        return if (href.contains("/series/")) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
            }
        }
    }

    // ---------------- Details ----------------

    override suspend fun load(url: String): LoadResponse {
        val res = app.get(url, headers = headers)
        val html = res.text
        val doc = res.document
        val play = Seal.extractJson(html, "window.__PA_PLAY__")
        val item = play?.get("item")
        val tmdbId = item?.get("tmdb_id")?.takeIf { it.isInt }?.asInt()
        val isSeries = item?.get("is_series")?.takeIf { it.isBoolean }?.asBoolean(false)
            ?: url.contains("/series/")

        return if (isSeries) loadSeries(url, doc, html, item, tmdbId)
        else loadMovie(url, doc, html, item, tmdbId)
    }

    /** First "datePublished":"YYYY" from the JSON-LD blocks (TVSeries / Movie nodes come first). */
    private fun jsonLdYear(html: String): Int? =
        Regex("\"datePublished\"\\s*:\\s*\"(\\d{4})").find(html)?.groupValues?.get(1)?.toIntOrNull()

    private fun vote(item: JsonNode?): Score? =
        item?.get("vote_average")?.takeIf { !it.isNull && it.isNumber }
            ?.asDouble()?.let { Score.from10(String.format(java.util.Locale.US, "%.1f", it)) }

    private suspend fun loadMovie(
        url: String,
        doc: Document,
        html: String,
        item: JsonNode?,
        tmdbId: Int?
    ): LoadResponse {
        val title = item?.get("title")?.takeIf { it.isTextual }?.asText()?.trim()?.ifBlank { null }
            ?: doc.selectFirst("h1")?.ownText()?.trim()?.replace(Regex("\\s*\\(\\d{4}\\)\\s*$"), "")
            ?: "Movie"
        val year = item?.get("release_date")?.takeIf { it.isTextual }?.asText("")
            ?.take(4)?.toIntOrNull() ?: jsonLdYear(html)
        val art = HDPlay4uTmdb.artwork(tmdbId, title, year, isMovie = true)
        val recommendations = doc.select("section.related a.related-link")
            .mapNotNull { it.toRelatedResult() }.filter { it.url != url }

        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            this.posterUrl = item?.get("poster_url")?.takeIf { it.isTextual }?.asText()
                ?: doc.selectFirst("meta[property=og:image]")?.attr("content")
            this.backgroundPosterUrl = art.backdrop
                ?: item?.get("cover_url")?.takeIf { it.isTextual }?.asText()
            this.logoUrl = art.logo
            this.plot = item?.get("overview")?.takeIf { it.isTextual }?.asText()
            this.year = year
            this.score = vote(item)
            this.duration = item?.get("runtime_minutes")?.takeIf { it.isInt }?.asInt()
            this.recommendations = recommendations
            // Site tags and cast are intentionally not sent.
        }
    }

    private suspend fun loadSeries(
        url: String,
        doc: Document,
        html: String,
        item: JsonNode?,
        tmdbId: Int?
    ): LoadResponse {
        val showTitle = item?.get("show_title")?.takeIf { it.isTextual }?.asText()?.trim()?.ifBlank { null }
            ?: HDPlay4uTmdb.jsonLdNode(html, "TVSeries")?.get("name")?.asText()
            ?: doc.selectFirst("h1")?.ownText()?.trim()
            ?: "Series"

        val ld = HDPlay4uTmdb.jsonLdNode(html, "TVSeries")
        val year = item?.get("release_date")?.takeIf { it.isTextual }?.asText("")?.take(4)?.toIntOrNull()
            ?: ld?.get("datePublished")?.asText("")?.take(4)?.toIntOrNull()
            ?: jsonLdYear(html)
        val seriesPoster = ld?.get("image")?.takeIf { it.isArray && it.size() > 0 }?.get(0)?.asText()
        val seriesPlot = ld?.get("description")?.takeIf { it.isTextual }?.asText()

        // Seasons from the chips; episodes of each season from its first episode page.
        val chips = doc.select("a.chip[data-season]").mapNotNull { chip ->
            val season = chip.attr("data-season").toIntOrNull() ?: return@mapNotNull null
            season to fixUrlNull(chip.attr("href"))
        }.distinctBy { it.first }

        val currentSeason = item?.get("season")?.takeIf { it.isInt }?.asInt()
            ?: chips.firstOrNull()?.first ?: 1

        val seasonUrls = chips.ifEmpty { listOf(currentSeason to url) }

        val episodes = seasonUrls.amap { (season, seasonUrl) ->
            if (season == currentSeason || seasonUrl == null) {
                seasonEpisodes(doc, season)
            } else {
                runCatching {
                    seasonEpisodes(app.get(seasonUrl, headers = headers).document, season)
                }.getOrDefault(emptyList())
            }
        }.flatten()
            .sortedWith(compareBy({ it.season }, { it.episode }))
            .distinctBy { listOf(it.season, it.episode, it.data) }

        val art = HDPlay4uTmdb.artwork(tmdbId, showTitle, year, isMovie = false)

        return newTvSeriesLoadResponse(showTitle, url, TvType.TvSeries, episodes) {
            this.posterUrl = seriesPoster
                ?: item?.get("poster_url")?.takeIf { it.isTextual }?.asText()
            this.backgroundPosterUrl = art.backdrop
            this.logoUrl = art.logo
            this.plot = seriesPlot ?: item?.get("overview")?.takeIf { it.isTextual }?.asText()
            this.year = year
            this.score = vote(item)
            this.recommendations = emptyList()
            // Site tags and cast are intentionally not sent.
        }
    }

    /** Parse the episode cards (a.ep) of one season page. */
    private fun seasonEpisodes(doc: Document, season: Int): List<Episode> {
        return doc.select("a.ep").mapNotNull { card ->
            val href = fixUrlNull(card.attr("href")) ?: return@mapNotNull null
            val ep = card.attr("data-ep").toIntOrNull()
                ?: card.selectFirst(".ep-num")?.text()?.trim()?.toIntOrNull()
                ?: return@mapNotNull null
            val cardSeason = card.attr("data-s").toIntOrNull() ?: season
            val numText = card.selectFirst(".ep-num")?.text()?.trim() ?: ""
            val name = card.selectFirst("h3")?.ownText()?.trim()?.ifBlank { null }
                ?: card.selectFirst("h3")?.text()?.trim()?.removePrefix(numText)?.trim()
                ?: "Episode $ep"
            val description = card.selectFirst("p")?.text()?.trim()?.ifBlank { null }
            val still = card.selectFirst(".ep-still")?.attr("style")
                ?.let { Regex("url\\('([^']+)'\\)").find(it)?.groupValues?.get(1) }
            newEpisode(href) {
                this.season = cardSeason
                this.episode = ep
                this.name = name
                this.description = description
                this.posterUrl = still
            }
        }
    }

    /** "More like this" cards on movie pages. */
    private fun Element.toRelatedResult(): SearchResponse? {
        val href = fixUrlNull(attr("href")) ?: return null
        val title = attr("aria-label")?.trim()?.ifBlank { null }
            ?: selectFirst(".related-name")?.text()?.trim()?.ifBlank { null }
            ?: selectFirst("img")?.attr("alt")?.trim()?.ifBlank { null }
            ?: return null
        val poster = selectFirst(".related-poster img")?.attr("src")?.takeIf { it.isNotBlank() }
        return if (href.contains("/series/")) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = poster }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = poster }
        }
    }

    // ---------------- Links ----------------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // data is the HDPlay4u page URL (movie page or one series episode page).
        if (!data.startsWith("http")) return false

        val res = try {
            app.get(data, headers = headers)
        } catch (_: Exception) {
            return false
        }
        val sealed = Seal.parseK(
            Seal.extractJson(res.text, "window.__PA_PLAY__")?.get("k")
        ) ?: return false

        return try {
            val nonce = Seal.findNonce(sealed.salt, sealed.check, sealed.maxNonce)
            val entries = Seal.decrypt(sealed, nonce)
            val streamUrl = Seal.pickStreamUrl(entries) ?: return false
            callback(
                newExtractorLink(
                    source = name,
                    name = name,
                    url = streamUrl,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = "$mainUrl/"
                    this.quality = Qualities.Unknown.value
                }
            )
            true
        } catch (_: Exception) {
            false
        }
    }
}

@CloudstreamPlugin
class HDPlay4uPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(HDPlay4uProvider())
    }
}
