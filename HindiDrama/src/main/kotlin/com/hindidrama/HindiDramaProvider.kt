package com.hindidrama

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element

/**
 * Provider for https://hindidrama.net (Hindi dubbed dramas & movies).
 *
 * Site layout (verified 2026-12):
 *  - home: Top 10 (section.t10), Latest Episodes (div.strip > a.ep) and
 *    Latest Added (div.grid > a.card); ?page=N pages only "Latest Added"
 *  - ?sort=views / ?sort=best (+ &page=N): Most Viewed / Best Rated grids
 *  - /search?q=...&page=N: a.card grid
 *  - detail pages: /hindi-dubbed-online/watch-{slug} (hero: poster, bg, h1,
 *    rating chip, p.desc, facts; Episodes section: div.eps > a)
 *  - episodes: /hindi-dubbed/watch-{slug}-e{NN} embeds
 *    https://hindidrama.net/embed/tvshow_srv?search={episode-slug}
 *  - movies: the player section sits on the detail page itself and embeds
 *    https://hindidrama.net/embed/movie_srv?search={movie-slug}
 *
 * A card's pill says "Movie" or "Drama"; a slug may carry the season
 * (-s02 suffix or season-3-) which is also the TMDB season number.
 */

/** title pieces that never belong in a TMDB search (search title only!) */
private val DUBBED_TAG =
    Regex("""\s*\b(?:Hindi|English|Chinese|Japanese|Korean|Thai|Urdu|Bengali|Telugu|Tamil)\s+Dubbed\b""", RegexOption.IGNORE_CASE)
private val TRAILING_SEASON = Regex("""\s+Season\s+\d+$""", RegexOption.IGNORE_CASE)
private val PART_SUFFIX = Regex("""[\s:]+Part\s+(\d+)$""", RegexOption.IGNORE_CASE)
private val NUMBERED_SUBTITLE = Regex("""\s+\d+\s*:\s*[^:]+$""")

class HindiDramaProvider : MainAPI() {
    override var mainUrl = "https://hindidrama.net"
    override var name = "HindiDrama"
    override var lang = "hi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "latest-episodes" to "Latest Episodes",
        "" to "Latest Added",
        "views" to "Most Viewed",
        "best" to "Best Rated"
    )

    companion object {
        /** /hindi-dubbed/watch-x-s01-e01 -> /hindi-dubbed-online/watch-x-s01 */
        private val EPISODE_URL = Regex("""/hindi-dubbed/(watch-.+)-e\d+$""")
        private val EP_NUMBER = Regex("""-e(\d+)$""")
        private val SLUG_S_SEASON = Regex("""-s(\d+)$""")
        private val SLUG_SEASON_WORD = Regex("""season-(\d+)(?:-|$)""")
    }

    // ---------------- Home ----------------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        when (request.data) {
            "latest-episodes" -> {
                // the strip only exists on the first page of the home page
                if (page > 1) return newHomePageResponse(HomePageList(request.name, emptyList()), false)
                val doc = app.get(mainUrl).document
                val items = doc.select("div.strip a.ep").mapNotNull { it.toEpisodeStripSearch() }
                return newHomePageResponse(HomePageList(request.name, items), false)
            }
            else -> {
                val url = when (request.data) {
                    "views" -> if (page <= 1) "$mainUrl/?sort=views" else "$mainUrl/?sort=views&page=$page"
                    "best" -> if (page <= 1) "$mainUrl/?sort=best" else "$mainUrl/?sort=best&page=$page"
                    else -> if (page <= 1) mainUrl else "$mainUrl/?page=$page"
                }
                val doc = app.get(url).document
                val items = doc.select("a.card").mapNotNull { it.toSearch() }
                val hasMore = items.isNotEmpty() && hasMorePages(doc, page, request.data)
                return newHomePageResponse(HomePageList(request.name, items), hasMore)
            }
        }
    }

    /** pagination is a row of ?page=N links; more = any link beyond the current page */
    private fun hasMorePages(doc: Element, page: Int, sort: String?): Boolean {
        return doc.select("a[href*='page=']").any { a ->
            val href = a.attr("href")
            val p = Regex("""[?&]page=(\d+)""").find(href)?.groupValues?.get(1)?.toIntOrNull() ?: return@any false
            val rightSort = sort.isNullOrEmpty() || href.contains("sort=$sort")
            rightSort && p > page
        }
    }

    // ---------------- Search ----------------

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val q = java.net.URLEncoder.encode(query, "UTF-8")
        val url = if (page <= 1) "$mainUrl/search?q=$q" else "$mainUrl/search?q=$q&page=$page"
        val doc = app.get(url).document
        val items = doc.select("a.card").mapNotNull { it.toSearch() }.distinctBy { it.url }
        val hasMore = items.isNotEmpty() && doc.select("a[href*='page=']").any {
            Regex("""[?&]page=(\d+)""").find(it.attr("href"))?.groupValues?.get(1)?.toIntOrNull() ?: 0 > page
        }
        return newSearchResponseList(items, hasMore)
    }

    // ---------------- Card parsing ----------------

    /** grid card: pill (Movie/Drama), rate, img, info-b (country - year), h3 title, small genres */
    private fun Element.toSearch(): SearchResponse? {
        val href = fixUrlNull(attr("href")) ?: return null
        val isMovie = selectFirst(".pill")?.text()?.trim()?.equals("Movie", true) == true
        val title = selectFirst("h3")?.text()?.trim()?.ifBlank { null }
            ?: selectFirst("img")?.attr("alt")?.trim()?.ifBlank { null } ?: return null
        val poster = selectFirst("img")?.attr("src")
        val year = select(".info-b span").mapNotNull { Regex("""^\d{4}$""").find(it.text().trim())?.value?.toIntOrNull() }
            .firstOrNull()
        return if (isMovie) {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    /** home strip item: episode page url -> the series detail page */
    private fun Element.toEpisodeStripSearch(): SearchResponse? {
        val href = fixUrlNull(attr("href")) ?: return null
        val seriesUrl = EPISODE_URL.find(href)?.groupValues?.get(1)
            ?.let { slug -> "$mainUrl/hindi-dubbed-online/$slug" } ?: return null
        val title = selectFirst(".ep-t")?.text()?.trim()?.ifBlank { null } ?: return null
        val poster = selectFirst("img")?.attr("src")
        return newTvSeriesSearchResponse(title, seriesUrl, TvType.TvSeries) {
            this.posterUrl = poster
        }
    }

    // ---------------- Details ----------------

    /** "watch-love-like-the-galaxy-s02" -> 2; "...-season-3-hindi-dubbed" -> 3 */
    private fun seasonOfSlug(slug: String): Int =
        SLUG_S_SEASON.find(slug)?.groupValues?.get(1)?.toIntOrNull()
            ?: SLUG_SEASON_WORD.find(slug)?.groupValues?.get(1)?.toIntOrNull()
            ?: 1

    override suspend fun load(url: String): LoadResponse {
        // an episode page (e.g. from the home strip) -> its series page
        val detailUrl = EPISODE_URL.find(url)?.let {
            "$mainUrl/hindi-dubbed-online/${it.groupValues[1]}"
        } ?: url
        val doc = app.get(detailUrl).document

        val h1 = doc.selectFirst("h1")?.text()?.trim() ?: ""
        val year = Regex("""\((\d{4})\)""").find(h1)?.groupValues?.get(1)?.toIntOrNull()
            ?: doc.selectFirst("meta[property=og:description]")?.attr("content")?.let { null }
        val title = h1.replace(Regex("""\s*\(\d{4}\)\s*$"""), "").trim().ifBlank { h1 }

        val poster = doc.selectFirst("div.hero-poster img")?.attr("src")
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")
        val background = doc.selectFirst("div.hero-bg")?.attr("style")
            ?.let { Regex("""background-image:url\('([^']+)'\)""").find(it)?.groupValues?.get(1) }
        val rating = doc.selectFirst("span.chip.star")?.text()?.replace("★", "")?.trim()
        val score = rating?.let { Score.from10(it) }
        val plot = doc.selectFirst("p.desc")?.text()?.trim()
        val isMovie = doc.selectFirst("span.tag")?.text()?.trim()?.startsWith("Movie", true) == true

        val recommendations = doc.select("a.card").mapNotNull { it.toSearch() }
            .filter { it.url != detailUrl && it.url != url }

        if (isMovie) {
            val slug = detailUrl.substringAfterLast('/')
            val data = "$mainUrl/embed/movie_srv?search=$slug"
            val art = HindiDramaTmdb.artwork(title, year, isMovie = true)
            return newMovieLoadResponse(title, detailUrl, TvType.Movie, data) {
                this.posterUrl = poster
                this.backgroundPosterUrl = art.backdrop ?: background
                this.logoUrl = art.logo
                this.year = year
                this.plot = plot
                this.score = score
                this.recommendations = recommendations
            }
        }

        // series: episode links live in the eps strip, the slug carries the season
        val detailSlug = detailUrl.substringAfterLast('/')
        val fallbackSeason = seasonOfSlug(detailSlug)
        val episodes = doc.select("#episodes a[href], .eps a[href]").mapNotNull { a ->
            val href = fixUrlNull(a.attr("href")) ?: return@mapNotNull null
            val epSlug = href.substringAfterLast('/')
            val epNumber = EP_NUMBER.find(epSlug)?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null
            val season = SLUG_S_SEASON.find(epSlug)?.groupValues?.get(1)?.toIntOrNull() ?: fallbackSeason
            Triple(season, epNumber, "$mainUrl/embed/tvshow_srv?search=$epSlug")
        }.distinctBy { it.first to it.second }
            .sortedWith(compareBy({ it.first }, { it.second }))

        // TMDB: artwork + per episode title / description / year / thumbnail
        val art = HindiDramaTmdb.artwork(title, year, isMovie = false)
        val tmdbEps = art.id?.let { HindiDramaTmdb.episodes(it, episodes.map { it.first to it.second }) }.orEmpty()

        val episodeList = episodes.map { (season, epNumber, data) ->
            val meta = tmdbEps[season to epNumber]
            newEpisode(data) {
                this.season = season
                this.episode = epNumber
                this.name = meta?.name ?: "Episode $epNumber"
                this.description = meta?.description
                this.posterUrl = meta?.still
                this.date = meta?.airDate
            }
        }

        return newTvSeriesLoadResponse(title, detailUrl, TvType.TvSeries, episodeList) {
            this.posterUrl = poster
            this.backgroundPosterUrl = art.backdrop ?: background
            this.logoUrl = art.logo
            this.year = year
            this.plot = plot
            this.score = score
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
        val servers = HindiDramaEmbed.servers(data)
        if (servers.isEmpty()) return false
        val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())
        servers.amap { server ->
            runCatching {
                HindiDramaExtractors.route(server.url, mainUrl, subtitleCallback) { link ->
                    // dedup identical urls that several servers would emit
                    val key = link.url.substringBefore("?").ifBlank { link.url }
                    if (seenUrls.add(key)) callback(link)
                    else if (seenUrls.add(link.url)) callback(link)
                }
            }
        }
        return true
    }
}

// ===================== TMDB =====================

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
    @JsonProperty("season_number") val seasonNumber: Int? = null,
    @JsonProperty("episode_number") val episodeNumber: Int? = null,
)

/** What TMDB adds to one episode: title, description, air year, thumbnail. */
data class TmdbEpisodeMeta(val name: String?, val description: String?, val still: String?, val airDate: Long?)

data class TmdbArtwork(val id: Int?, val backdrop: String?, val logo: String?)

/**
 * TMDB rules (same as the other FlixVerse extensions):
 *  - Search title only: Dubbed language tags, trailing "Season N", "Part N"
 *    and "N: Subtitle" suffixes are removed - the app keeps the site title.
 *  - Search name + year first (primary_release_year / first_air_date_year),
 *    then name only.
 *  - Only results whose name is exactly the search title (case ignored) pass.
 *    Among those the year must match: exact, then one year either side;
 *    if no year fits but there is a single exact-name result, that one is used.
 *  - Backdrop language order: no language, en, hi, bn. Logo: en, no language, hi, bn.
 */
object HindiDramaTmdb {
    private const val API = "https://api.themoviedb.org/3"
    private const val KEY = "1865f43a0549ca50d341dd9ab8b29f49"
    private const val IMG = "https://image.tmdb.org/t/p/original"

    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    private fun norm(s: String?) = s?.trim()?.replace(Regex("\\s+"), " ")?.lowercase()

    private fun TmdbSearchItem.year(): Int? = (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull()

    private fun TmdbSearchItem.sameName(title: String): Boolean {
        val t = norm(title)
        return listOf(this.title, name, originalTitle, originalName).any { norm(it) == t }
    }

    /**
     * Title cleanup for the search call only, e.g.:
     *  "A Shop for Killers English Dubbed" -> "A Shop for Killers"
     *  "Squid Game Season 3"               -> "Squid Game"
     *  "Love Like the Galaxy: Part 2"       -> "Love Like the Galaxy"
     *  "The Devil's Plan 3: Dead Again"     -> "The Devil's Plan"
     */
    fun searchTitle(raw: String): String {
        var t = DUBBED_TAG.replace(raw, " ")
        t = t.replace(Regex("""\s*\bDubbed\b""", RegexOption.IGNORE_CASE), "")
        t = PART_SUFFIX.replace(t, "")
        t = TRAILING_SEASON.replace(t, "")
        t = NUMBERED_SUBTITLE.replace(t, "")
        return t.replace(Regex("""\s+"""), " ").trim().trim(':').trim().ifBlank { raw }
    }

    private suspend inline fun <reified T> getJson(url: String): T = mapper.readValue(app.get(url).text)

    suspend fun artwork(originalTitle: String, year: Int?, isMovie: Boolean): TmdbArtwork {
        val kind = if (isMovie) "movie" else "tv"
        val title = searchTitle(originalTitle)
        return try {
            val query = java.net.URLEncoder.encode(title, "UTF-8")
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

            val images = getJson<TmdbImagesResponse>("$API/$kind/${match.id}/images?api_key=$KEY")
            fun TmdbImageItem.isSvg() = filePath?.endsWith(".svg", ignoreCase = true) == true
            fun pick(list: List<TmdbImageItem>?, order: List<String?>): String? {
                val items = list?.filter { !it.filePath.isNullOrBlank() && !it.isSvg() }.orEmpty()
                return (order.firstNotNullOfOrNull { l -> items.firstOrNull { it.iso6391 == l } } ?: items.firstOrNull())
                    ?.filePath?.let { "$IMG$it" }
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

    private fun TmdbEpisode.meta() = TmdbEpisodeMeta(
        name?.trim()?.ifBlank { null },
        overview?.trim()?.ifBlank { null },
        stillPath?.takeIf { it.isNotBlank() }?.let { "$IMG$it" },
        airDate?.let { date ->
            // "2026-12-25" -> epoch millis (UTC)
            java.time.LocalDate.parse(date.trim()).atStartOfDay(java.time.ZoneOffset.UTC)
                .toInstant().toEpochMilli()
        }
    )

    /** Episode title / description / year / thumbnail keyed by (season, episode). */
    suspend fun episodes(tvId: Int, siteEpisodes: List<Pair<Int, Int>>): Map<Pair<Int, Int>, TmdbEpisodeMeta> {
        if (siteEpisodes.isEmpty()) return emptyMap()
        return try {
            val seasons = siteEpisodes.map { it.first }.distinct()
            val map = HashMap<Pair<Int, Int>, TmdbEpisodeMeta>()
            seasons.amap { s ->
                s to runCatching { getJson<TmdbSeason>("$API/tv/$tvId/season/$s?api_key=$KEY").episodes.orEmpty() }
                    .getOrDefault(emptyList())
            }.forEach { (s, eps) ->
                eps.forEach { ep -> ep.episodeNumber?.let { n -> map[s to n] = ep.meta() } }
            }
            map
        } catch (_: Exception) {
            emptyMap()
        }
    }
}
