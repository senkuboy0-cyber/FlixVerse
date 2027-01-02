package com.dramanest

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.loadExtractor

/** One TMDB item as the list endpoints (discover/search/recommendations) return it. */
data class TmdbItem(
    val id: Int? = null,
    val name: String? = null,
    val title: String? = null,
    @JsonProperty("poster_path") val posterPath: String? = null,
    @JsonProperty("backdrop_path") val backdropPath: String? = null,
    @JsonProperty("first_air_date") val firstAirDate: String? = null,
    @JsonProperty("release_date") val releaseDate: String? = null,
    @JsonProperty("origin_country") val originCountry: List<String>? = null,
    @JsonProperty("original_language") val originalLanguage: String? = null,
    @JsonProperty("genre_ids") val genreIds: List<Int>? = null,
    @JsonProperty("vote_average") val voteAverage: Double? = null
)

data class TmdbList(
    val page: Int? = null,
    @JsonProperty("total_pages") val totalPages: Int? = null,
    val results: List<TmdbItem>? = null
)

data class TmdbSeasonRef(
    @JsonProperty("season_number") val seasonNumber: Int? = null,
    @JsonProperty("episode_count") val episodeCount: Int? = null
)

data class TmdbEpisode(
    @JsonProperty("episode_number") val episodeNumber: Int? = null,
    val name: String? = null,
    val overview: String? = null,
    @JsonProperty("still_path") val stillPath: String? = null,
    @JsonProperty("air_date") val airDate: String? = null,
    val runtime: Int? = null
)

data class TmdbSeasonDetail(val episodes: List<TmdbEpisode>? = null)

data class TmdbTvDetails(
    val id: Int? = null,
    val name: String? = null,
    val overview: String? = null,
    @JsonProperty("poster_path") val posterPath: String? = null,
    @JsonProperty("backdrop_path") val backdropPath: String? = null,
    @JsonProperty("first_air_date") val firstAirDate: String? = null,
    @JsonProperty("episode_run_time") val episodeRunTime: List<Int>? = null,
    @JsonProperty("vote_average") val voteAverage: Double? = null,
    val seasons: List<TmdbSeasonRef>? = null
)

data class TmdbMovieDetails(
    val id: Int? = null,
    val title: String? = null,
    val overview: String? = null,
    @JsonProperty("poster_path") val posterPath: String? = null,
    @JsonProperty("backdrop_path") val backdropPath: String? = null,
    @JsonProperty("release_date") val releaseDate: String? = null,
    val runtime: Int? = null,
    @JsonProperty("vote_average") val voteAverage: Double? = null
)

data class TmdbCertList(val results: List<TmdbCert>? = null)

data class TmdbCert(
    @JsonProperty("iso_3166_1") val country: String? = null,
    val rating: String? = null,
    @JsonProperty("release_dates") val releaseDates: List<TmdbReleaseDate>? = null
) {
    /** first non-blank certification of a movie release-date entry */
    val cert: String? get() = rating?.takeIf { it.isNotBlank() }
        ?: releaseDates?.firstNotNullOfOrNull { it.certification?.takeIf { c -> c.isNotBlank() } }
}

data class TmdbReleaseDate(val certification: String? = null)

/** The per-title playback coordinates handed from load() to loadLinks(). */
data class MediaData(
    val tmdb: Int,
    val type: String,
    val season: Int? = null,
    val episode: Int? = null
)

/**
 * Korean and Chinese drama hub built on the TMDB api: browse lists, search
 * and details all come straight from TMDB (posters, overviews, ratings,
 * episode rosters), and every playback source is a TMDB-keyed embed
 * player assembled by EmbedBuilder.
 *
 * Catalog rules (the same for browse, search and recommendations):
 *  - series: origin country KR or CN + the Drama genre (18)
 *  - movies: original language ko / zh / cn + the Drama genre (18)
 */
class DramaNestProvider : MainAPI() {
    override var mainUrl = "https://api.themoviedb.org/3"
    override var name = "DramaNest"
    override var lang = "ko"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "kr|tv|new" to "K-Drama",
        "cn|tv|new" to "C-Drama",
        "kr|tv|popular" to "K-Drama Popular",
        "cn|tv|popular" to "C-Drama Popular",
        "kr|movie|popular" to "K-Movie",
        "cn|movie|popular" to "C-Movie"
    )

    companion object {
        private const val API_KEY = "1865f43a0549ca50d341dd9ab8b29f49"
        private const val TMDB_SITE = "https://www.themoviedb.org"
        private const val POSTER = "https://image.tmdb.org/t/p/w500"
        private const val BACKDROP = "https://image.tmdb.org/t/p/original"

        /** TMDB genre id: Drama */
        private const val GENRE_DRAMA = 18

        /** the origin countries this extension catalogs */
        private val COUNTRIES = listOf("KR", "CN")

        /** movie original languages accepted for the catalog (Korean, Mandarin, Cantonese) */
        private val MOVIE_LANGUAGES = listOf("ko", "zh", "cn")

        /** upper bound of the recommendation row */
        private const val MAX_RECOMMENDATIONS = 20

        private val mapper = jacksonObjectMapper().apply {
            configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        }
    }

    // ───────────────── catalog filters ─────────────────

    /** series rule: KR/CN origin + Drama genre */
    private fun isCatalogSeries(item: TmdbItem): Boolean {
        val drama = item.genreIds?.contains(GENRE_DRAMA) == true
        val country = item.originCountry?.any { it in COUNTRIES } == true
        return drama && country
    }

    /** movie rule: ko/zh/cn original language + Drama genre */
    private fun isCatalogMovie(item: TmdbItem): Boolean {
        val drama = item.genreIds?.contains(GENRE_DRAMA) == true
        val language = item.originalLanguage in MOVIE_LANGUAGES
        return drama && language
    }

    private fun itemTitle(item: TmdbItem): String =
        (item.name ?: item.title)?.takeIf { it.isNotBlank() } ?: "Untitled"

    private fun itemYear(item: TmdbItem): Int? =
        (item.firstAirDate ?: item.releaseDate)?.take(4)?.toIntOrNull()

    /** the themoviedb.org page url of one item; load() parses it back */
    private fun detailUrl(item: TmdbItem): String? {
        val id = item.id ?: return null
        return if (item.name != null && item.title == null) "$TMDB_SITE/tv/$id"
        else if (item.title != null) "$TMDB_SITE/movie/$id"
        else null
    }

    // ───────────────── Home ─────────────────

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        // data: "country|type|order"
        val parts = request.data.split("|")
        val country = parts.getOrNull(0) ?: "KR"
        val type = parts.getOrNull(1) ?: "tv"
        val order = parts.getOrNull(2) ?: "new"

        val today = java.text.SimpleDateFormat("yyyy-MM-dd").format(java.util.Date())
        val url = buildString {
            append("$mainUrl/discover/$type?api_key=$API_KEY")
            append("&with_origin_country=$country")
            append("&with_genres=$GENRE_DRAMA")
            if (order == "new") {
                append("&sort_by=first_air_date.desc")
                append("&first_air_date.lte=$today")
                if (type == "movie") append("&primary_release_date.lte=$today")
            } else {
                append("&sort_by=popularity.desc")
            }
            append("&page=$page")
        }

        val list = runCatching { mapper.readValue<TmdbList>(app.get(url).text) }.getOrNull()
        val items = list?.results.orEmpty().mapNotNull { it.toResult() }
        val hasMore = items.isNotEmpty() && (list?.totalPages ?: 0) > page
        return newHomePageResponse(HomePageList(request.name, items), hasMore)
    }

    /** list entry -> search card; the detail url decides series vs movie */
    private fun TmdbItem.toResult(): SearchResponse? {
        val url = detailUrl(this) ?: return null
        val title = itemTitle(this)
        val poster = posterPath?.let { POSTER + it }
        val year = itemYear(this)
        val score = voteAverage?.toString()
        return if (url.contains("/tv/")) {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
                this.score = Score.from10(score)
            }
        } else {
            newMovieSearchResponse(title, url, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                this.score = Score.from10(score)
            }
        }
    }

    // ───────────────── Search ─────────────────

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val q = java.net.URLEncoder.encode(query, "UTF-8")

        // both endpoints in parallel, then the catalog filters decide
        val lists = listOf("/search/tv", "/search/movie").amap { endpoint ->
            runCatching {
                mapper.readValue<TmdbList>(
                    app.get("$mainUrl$endpoint?api_key=$API_KEY&query=$q&page=$page").text
                )
            }.getOrNull()
        }
        val series = lists[0]?.results.orEmpty()
            .filter { isCatalogSeries(it) }
            .mapNotNull { it.toResult() }
        val movies = lists[1]?.results.orEmpty()
            .filter { isCatalogMovie(it) }
            .mapNotNull { it.toResult() }

        val items = (series + movies)
            .filter { it.url != null }
            .distinctBy { it.url }
        val hasMore = lists.any { (it?.totalPages ?: 0) > page }
        return newSearchResponseList(items, hasMore)
    }

    // ───────────────── Details ─────────────────

    override suspend fun load(url: String): LoadResponse {
        val tvMatch = Regex("""/tv/(\d+)""").find(url)
        val movieMatch = Regex("""/movie/(\d+)""").find(url)

        return if (tvMatch != null) {
            loadSeries(tvMatch.groupValues[1].toInt())
        } else if (movieMatch != null) {
            loadMovie(movieMatch.groupValues[1].toInt())
        } else {
            throw ErrorLoadingException("Unsupported url: $url")
        }
    }

    /** the age rating of one title: home country first, then KR/CN/US, then any */
    private suspend fun contentRating(kind: String, id: Int): String? {
        val endpoint = if (kind == "tv") "content_ratings" else "release_dates"
        val list = runCatching {
            mapper.readValue<TmdbCertList>(
                app.get("$mainUrl/$kind/$id/$endpoint?api_key=$API_KEY").text
            )
        }.getOrNull() ?: return null
        val entries = list.results.orEmpty()
        for (country in listOf("KR", "CN", "US")) {
            entries.firstOrNull { it.country == country }?.cert?.let { return it }
        }
        return entries.firstOrNull { !it.cert.isNullOrBlank() }?.cert
    }

    /** same-catalog recommendations, self excluded */
    private suspend fun recommendations(kind: String, id: Int, selfUrl: String): List<SearchResponse> {
        val list = runCatching {
            mapper.readValue<TmdbList>(
                app.get("$mainUrl/$kind/$id/recommendations?api_key=$API_KEY").text
            )
        }.getOrNull() ?: return emptyList()
        val keep = if (kind == "tv") { item: TmdbItem -> isCatalogSeries(item) }
        else { item: TmdbItem -> isCatalogMovie(item) }
        return list.results.orEmpty()
            .filter { keep(it) }
            .mapNotNull { it.toResult() }
            .filter { it.url != selfUrl }
            .take(MAX_RECOMMENDATIONS)
    }

    private suspend fun loadMovie(id: Int): LoadResponse {
        val details = runCatching {
            mapper.readValue<TmdbMovieDetails>(app.get("$mainUrl/movie/$id?api_key=$API_KEY").text)
        }.getOrNull() ?: throw ErrorLoadingException("TMDB movie not found")
        val title = details.title?.takeIf { it.isNotBlank() } ?: "Untitled"
        val url = "$TMDB_SITE/movie/$id"
        val rating = contentRating("movie", id)
        val recs = recommendations("movie", id, url)

        val data = MediaData(tmdb = id, type = "movie").toJson()
        return newMovieLoadResponse(title, url, TvType.Movie, data) {
            this.posterUrl = details.posterPath?.let { POSTER + it }
            this.backgroundPosterUrl = details.backdropPath?.let { BACKDROP + it }
            this.year = details.releaseDate?.take(4)?.toIntOrNull()
            this.plot = details.overview?.takeIf { it.isNotBlank() }
            this.score = Score.from10(details.voteAverage?.toString())
            this.contentRating = rating
            this.duration = details.runtime?.takeIf { it > 0 }
            this.recommendations = recs
        }
    }

    private suspend fun loadSeries(id: Int): LoadResponse {
        val details = runCatching {
            mapper.readValue<TmdbTvDetails>(app.get("$mainUrl/tv/$id?api_key=$API_KEY").text)
        }.getOrNull() ?: throw ErrorLoadingException("TMDB series not found")
        val title = details.name?.takeIf { it.isNotBlank() } ?: "Untitled"
        val url = "$TMDB_SITE/tv/$id"
        val rating = contentRating("tv", id)
        val recs = recommendations("tv", id, url)

        // every real season (specials and empty seasons skipped)
        val seasons = details.seasons.orEmpty()
            .filter { (it.seasonNumber ?: 0) >= 1 && (it.episodeCount ?: 0) > 0 }
            .mapNotNull { it.seasonNumber }
            .sorted()

        val episodes = seasons.amap { season ->
            runCatching {
                val seasonDetail = mapper.readValue<TmdbSeasonDetail>(
                    app.get("$mainUrl/tv/$id/season/$season?api_key=$API_KEY").text
                )
                seasonDetail.episodes.orEmpty().mapNotNull { ep ->
                    val number = ep.episodeNumber ?: return@mapNotNull null
                    newEpisode(MediaData(tmdb = id, type = "tv", season = season, episode = number).toJson()) {
                        this.name = ep.name?.takeIf { it.isNotBlank() }
                        this.season = season
                        this.episode = number
                        this.description = ep.overview?.takeIf { it.isNotBlank() }
                        this.posterUrl = ep.stillPath?.let { POSTER + it }
                    }
                }
            }.getOrDefault(emptyList())
        }.flatten().sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = details.posterPath?.let { POSTER + it }
            this.backgroundPosterUrl = details.backdropPath?.let { BACKDROP + it }
            this.year = details.firstAirDate?.take(4)?.toIntOrNull()
            this.plot = details.overview?.takeIf { it.isNotBlank() }
            this.score = Score.from10(details.voteAverage?.toString())
            this.contentRating = rating
            this.duration = details.episodeRunTime?.firstOrNull()?.takeIf { it > 0 }
            this.recommendations = recs
        }
    }

    // ───────────────── Links ─────────────────

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val media = runCatching { parseJson<MediaData>(data) }.getOrNull() ?: return false
        val embeds = EmbedBuilder.build(
            tmdbId = media.tmdb,
            isMovie = media.type == "movie",
            season = media.season,
            episode = media.episode
        )
        // every player resolves at once; each one has its own extractor
        embeds.amap { embed ->
            runCatching {
                loadExtractor(embed.url, mainUrl, subtitleCallback, callback)
            }
        }
        return true
    }
}
