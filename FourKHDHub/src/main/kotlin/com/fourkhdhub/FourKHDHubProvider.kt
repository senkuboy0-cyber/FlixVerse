package com.fourkhdhub

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import org.jsoup.nodes.Element

/** One downloadable file on a 4K-HDHub page (a movie variant or one episode in one quality). */
data class HubFile(
    val name: String = "",
    val size: String? = null,
    val links: List<String> = emptyList()
)

class FourKHDHubProvider : MainAPI() {
    override var mainUrl = "https://4khdhub.one"
    override var name = "4K-HDHub"
    override var lang = "hi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "" to "Latest Releases",
        "category/movies/" to "Latest Movies",
        "category/hindi-movies/" to "Hindi Movies",
        "category/series/" to "Latest Series",
        "category/hindi-series/" to "Hindi Series",
        "category/korean-series/" to "Korean Series",
        "category/drama-series/" to "Drama Series",
        "category/anime/" to "Anime"
    )

    // ---------------- Home ----------------
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) "$mainUrl/${request.data}" else "$mainUrl/${request.data}page/$page/"
        val doc = app.get(url, headers = HubResolver.ua).document
        val items = doc.select("div.card-grid a.movie-card").mapNotNull { it.toSearch() }
            .ifEmpty { doc.select("a.movie-card").mapNotNull { it.toSearch() } }
        val hasMore = items.isNotEmpty() && doc.selectFirst("a.pagination-next") != null
        return newHomePageResponse(HomePageList(request.name, items), hasMore)
    }

    // ---------------- Search ----------------
    override suspend fun search(query: String, page: Int): SearchResponseList {
        val q = java.net.URLEncoder.encode(query, "UTF-8")
        val url = if (page <= 1) "$mainUrl/?s=$q" else "$mainUrl/page/$page/?s=$q"
        val doc = app.get(url, headers = HubResolver.ua).document
        val items = doc.select("a.movie-card").mapNotNull { it.toSearch() }.distinctBy { it.url }
        val hasMore = items.isNotEmpty() && doc.selectFirst("a.pagination-next") != null
        return newSearchResponseList(items, hasMore)
    }

    private fun Element.toSearch(): SearchResponse? {
        val href = fixUrlNull(attr("href")) ?: return null
        val img = selectFirst("img")
        val title = selectFirst(".movie-card-title")?.text()?.trim()
            ?.ifBlank { null } ?: img?.attr("alt")?.trim() ?: return null
        val poster = img?.attr("src")
        val year = selectFirst(".movie-card-meta")?.text()?.let { Regex("(\\d{4})").find(it)?.value?.toIntOrNull() }
        return if (href.contains("-series-")) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    // ---------------- Details ----------------
    override suspend fun load(url: String): LoadResponse {
        val doc = app.get(url, headers = HubResolver.ua).document
        val h1 = doc.selectFirst("h1.page-title")?.text()?.trim()
            ?: doc.selectFirst("h1")?.text()?.trim() ?: ""
        // Movies have "Hope (2026)" in h1; series h1 has no year -> ld+json startDate / datePublished, then Release row
        val ldYear = doc.select("script[type=application/ld+json]").firstNotNullOfOrNull {
            Regex("\"(?:startDate|datePublished)\"\\s*:\\s*\"(\\d{4})").find(it.data())?.groupValues?.get(1)?.toIntOrNull()
        }
        val releaseYear = doc.select(".metadata-item").firstOrNull {
            it.selectFirst(".metadata-label")?.text()?.contains("Release", true) == true
        }?.selectFirst(".metadata-value")?.text()?.let { Regex("(\\d{4})").find(it)?.value?.toIntOrNull() }
        val year = Regex("\\((\\d{4})\\)").find(h1)?.groupValues?.get(1)?.toIntOrNull() ?: ldYear ?: releaseYear
        // Real plot = first p.mt-4 with text (og:description is a generic SEO line)
        val plot = doc.select("p.mt-4").map { it.text().trim() }.firstOrNull { it.length > 20 }
        val title = h1.replace(Regex("\\s*\\(\\d{4}\\)\\s*$"), "").trim().ifBlank { h1 }
        val poster = doc.selectFirst("div.poster-image img")?.attr("src")
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")
        val score = Score.from10(doc.selectFirst(".imdb-score")?.text()?.trim())
        val recs = doc.select("div.card-grid-small a.movie-card").mapNotNull { it.toSearch() }
            .filter { it.url != url }

        // Series: only "Single EP's" (#episodes). Zip/Pack (#complete-pack) is ignored on purpose.
        val episodeGroups = doc.select("#episodes .season-item.episode-item")
        if (url.contains("-series-") || episodeGroups.isNotEmpty()) {
            // key = season to episode
            val files = LinkedHashMap<Pair<Int, Int>, MutableList<HubFile>>()
            val titles = HashMap<Pair<Int, Int>, String>()
            episodeGroups.forEach { group ->
                val groupTitle = group.selectFirst(".episode-title")?.text().orEmpty()
                val season = Regex("S(\\d+)", RegexOption.IGNORE_CASE).find(groupTitle)?.groupValues?.get(1)?.toIntOrNull()
                    ?: group.selectFirst(".episode-number")?.text()?.let { Regex("(\\d+)").find(it)?.value?.toIntOrNull() }
                    ?: 1
                group.select(".episode-download-item").forEach { item ->
                    val fileName = item.selectFirst(".episode-file-title")?.text()?.trim().orEmpty()
                    // Filename season is unreliable (e.g. S03 files named S01E..), so episode comes from the badge first
                    val ep = item.selectFirst(".badge-psa")?.text()?.let { Regex("(\\d+)").find(it)?.value?.toIntOrNull() }
                        ?: Regex("E(\\d+)", RegexOption.IGNORE_CASE).find(fileName)?.groupValues?.get(1)?.toIntOrNull()
                        ?: return@forEach
                    val links = item.select(".episode-links a[href]").map { it.attr("href") }.filter { it.startsWith("http") }.distinct()
                    if (links.isEmpty()) return@forEach
                    val key = season to ep
                    files.getOrPut(key) { mutableListOf() }
                        .add(HubFile(fileName, item.selectFirst(".badge-size")?.text()?.trim(), links))
                    if (titles[key] == null) episodeTitle(fileName)?.let { titles[key] = it }
                }
            }
            // TMDB (Castle rules): backdrop, logo; episode title, description, thumbnail
            val art = FourKHDHubTmdb.artwork(title, year, isMovie = false)
            val tmdbEps = art.id?.let { FourKHDHubTmdb.episodes(it, files.keys.toList()) }.orEmpty()
            val episodes = files.entries
                .sortedWith(compareBy({ it.key.first }, { it.key.second }))
                .map { (key, list) ->
                    val meta = tmdbEps[key]
                    newEpisode(list.distinctBy { it.name + it.links.first() }.toJson()) {
                        this.season = key.first
                        this.episode = key.second
                        this.name = meta?.name ?: titles[key]
                        this.description = meta?.description
                        this.posterUrl = meta?.still
                    }
                }
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = art.backdrop
                this.logoUrl = art.logo
                this.year = year
                this.plot = plot
                this.score = score
                this.recommendations = recs
            }
        }

        // Movie: every download card (all qualities / formats)
        val movieFiles = doc.select(".download-item").mapNotNull { item ->
            val fileName = item.selectFirst(".file-title")?.text()?.trim()
                ?: item.selectFirst(".download-header")?.ownText()?.trim().orEmpty()
            val size = item.select(".download-header .badge").firstOrNull { it.text().contains(Regex("(?i)\\d\\s*(GB|MB)")) }?.text()
            val links = item.select("a[href]").map { it.attr("href") }
                .filter { it.startsWith("http") && !it.contains("t.me") }.distinct()
            if (links.isEmpty()) null else HubFile(fileName, size, links)
        }
        val art = FourKHDHubTmdb.artwork(title, year, isMovie = true)
        return newMovieLoadResponse(title, url, TvType.Movie, movieFiles.toJson()) {
            this.posterUrl = poster
            this.backgroundPosterUrl = art.backdrop
            this.logoUrl = art.logo
            this.year = year
            this.plot = plot
            this.score = score
            this.recommendations = recs
        }
    }

    /** "Grand.Blue.Dreaming.S01E09.Truth.or.Dare.720p.AMZN..." -> "Truth or Dare" */
    private fun episodeTitle(fileName: String): String? {
        val m = Regex("S\\d+E\\d+[._ ](.+?)[._ ](?:2160p|1080p|720p|480p|4K)", RegexOption.IGNORE_CASE).find(fileName) ?: return null
        val t = m.groupValues[1].replace('.', ' ').replace('_', ' ').trim()
        return t.ifBlank { null }
    }

    // ---------------- Links ----------------
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val files = parseJson<List<HubFile>>(data)
        // Short label per file: "1080p H265"; add the size only when two files would share a label
        val labels = files.map { HubResolver.label(it.name) }
        val dup = labels.groupingBy { it }.eachCount()
        val seenDrives = java.util.Collections.synchronizedSet(HashSet<String>())
        val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())
        files.withIndex().toList().amap { (i, f) ->
            val label = if ((dup[labels[i]] ?: 0) > 1 && !f.size.isNullOrBlank()) "${labels[i]} · ${f.size}" else labels[i]
            // Sequential per file: HubCloud and HubDrive buttons usually point to the same drive (deduped)
            f.links.forEach { link ->
                runCatching { HubResolver.resolve(link, label, mainUrl, seenDrives, seenUrls, callback) }
            }
        }
        return true
    }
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

data class TmdbShow(val seasons: List<TmdbSeasonRef>? = null)
data class TmdbSeasonRef(@JsonProperty("season_number") val seasonNumber: Int? = null)
data class TmdbSeason(val episodes: List<TmdbEpisode>? = null)

data class TmdbEpisode(
    val name: String? = null,
    val overview: String? = null,
    @JsonProperty("still_path") val stillPath: String? = null,
    @JsonProperty("season_number") val seasonNumber: Int? = null,
    @JsonProperty("episode_number") val episodeNumber: Int? = null,
)

/** What TMDB adds to one episode: title, description, thumbnail. */
data class TmdbEpisodeMeta(val name: String?, val description: String?, val still: String?)

data class TmdbArtwork(val id: Int?, val backdrop: String?, val logo: String?)

/**
 * TMDB for 4K-HDHub, same rules as the Castle extension:
 * - Title for search only: (...) and [...] parts removed; the app keeps the site title.
 * - Search name + year first, then name only (series in TMDB tv, movies in TMDB movie).
 * - Only results whose name is exactly the title (case ignored) are accepted.
 *   Among those the year must match (exact, then one year either side);
 *   if no year fits but there is just one exact-name result, that one is used. Otherwise nothing from TMDB.
 * - Backdrop language order: no language, en, hi, bn. Logo: en, no language, hi, bn. Never svg.
 * Episodes (series): title, description and thumbnail (still) per season/episode.
 */
object FourKHDHubTmdb {
    private const val API = "https://api.themoviedb.org/3"
    private const val KEY = "1865f43a0549ca50d341dd9ab8b29f49"
    private const val IMG = "https://image.tmdb.org/t/p/original"

    private val OFFSET_REFS = setOf(0x10196)

    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    private fun norm(s: String?) = s?.trim()?.replace(Regex("\\s+"), " ")?.lowercase()

    private fun TmdbSearchItem.year(): Int? = (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull()

    private fun TmdbSearchItem.sameName(title: String): Boolean {
        val t = norm(title)
        return listOf(this.title, name, originalTitle, originalName).any { norm(it) == t }
    }

    private fun searchTitle(title: String): String =
        title.replace(Regex("\\([^)]*\\)|\\[[^\\]]*\\]"), " ").replace(Regex("\\s+"), " ").trim()
            .ifEmpty { title }

    private suspend inline fun <reified T> getJson(url: String): T = mapper.readValue(app.get(url).text)

    suspend fun artwork(originalTitle: String, year: Int?, isMovie: Boolean): TmdbArtwork {
        val kind = if (isMovie) "movie" else "tv"
        val title = searchTitle(originalTitle)
        return try {
            val query = java.net.URLEncoder.encode(title, "UTF-8")
            suspend fun exactResults(extra: String) = getJson<TmdbSearchResponse>(
                "$API/search/$kind?api_key=$KEY&query=$query$extra"
            ).results.orEmpty().filter { it.id != null && it.sameName(title) }
            // Name + year first, then name only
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
        } catch (e: Exception) {
            TmdbArtwork(null, null, null)
        }
    }

    private fun TmdbEpisode.meta() = TmdbEpisodeMeta(
        name?.trim()?.ifBlank { null },
        overview?.trim()?.ifBlank { null },
        stillPath?.takeIf { it.isNotBlank() }?.let { "$IMG$it" }
    )

    /** Episode title / description / thumbnail keyed by site (season, episode). */
    suspend fun episodes(tvId: Int, siteEpisodes: List<Pair<Int, Int>>): Map<Pair<Int, Int>, TmdbEpisodeMeta> {
        if (siteEpisodes.isEmpty()) return emptyMap()
        return try {
            if (tvId in OFFSET_REFS) {
                val seasons = getJson<TmdbShow>("$API/tv/$tvId?api_key=$KEY").seasons
                    ?.mapNotNull { it.seasonNumber }?.filter { it > 0 }.orEmpty()
                val all = seasons.amap { s ->
                    runCatching { getJson<TmdbSeason>("$API/tv/$tvId/season/$s?api_key=$KEY").episodes.orEmpty() }
                        .getOrDefault(emptyList())
                }.flatten().sortedWith(compareBy({ it.seasonNumber }, { it.episodeNumber })).drop(25)
                val s2Plus = siteEpisodes.filter { it.first >= 2 }.sortedWith(compareBy({ it.first }, { it.second }))
                s2Plus.mapIndexedNotNull { i, key -> all.getOrNull(i)?.let { key to it.meta() } }.toMap()
            } else {
                val seasons = siteEpisodes.map { it.first }.distinct()
                val map = HashMap<Pair<Int, Int>, TmdbEpisodeMeta>()
                seasons.amap { s ->
                    s to runCatching { getJson<TmdbSeason>("$API/tv/$tvId/season/$s?api_key=$KEY").episodes.orEmpty() }
                        .getOrDefault(emptyList())
                }.forEach { (s, eps) ->
                    eps.forEach { ep -> ep.episodeNumber?.let { n -> map[s to n] = ep.meta() } }
                }
                map
            }
        } catch (e: Exception) {
            emptyMap()
        }
    }
}
