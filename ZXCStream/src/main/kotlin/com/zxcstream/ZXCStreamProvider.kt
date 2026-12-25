package com.zxcstream

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson

/** One playable target: a movie, or one specific episode of a series.
 *  title/year/date are REQUIRED by the vidstuck backend (2026-12-25+: empty
 *  values make /backend/servers answer "missing params"), so they ride along
 *  in the payload from the detail page. */
data class ZxcPayload(
    val type: String,          // "movie" | "tv"
    val tmdbId: Int,
    val season: Int? = null,   // tv only
    val episode: Int? = null,  // tv only
    val title: String = "",
    val year: String = "",
    val date: String = "",
)

/**
 * zxcstream.com provider.
 *
 * Catalog: the site is a Next.js SPA whose /database endpoints are plain TMDB
 * proxies (no auth) - details, season, search, discover (verified live):
 *   /database/details/{movie|tv}/{tmdbId}?image=1&recommendation=1&cast=1&language=en-US
 *   /database/season/{tmdbId}/{season}?language=en-US
 *   /database/search/multi?query={q}&page={p}&language=en-US
 *   /database/discover/{movie|tv}?page={p}&language=en-US&sort_by=popularity.desc
 *       [&with_original_language=hi] [&with_genres=27]
 * Video: 6 watch servers resolved in ZxcResolvers.kt.
 */
class ZXCStreamProvider : MainAPI() {
    override var mainUrl = "https://zxcstream.com"
    override var name = "ZXCStream"
    override var lang = "hi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    // Section key -> category, mirroring the site's own pages:
    //   /movie, /movie?language=hi, /movie?language=hi&genre=27, /tv, /tv?language=hi
    override val mainPage = mainPageOf(
        "movie" to "Movie",
        "hindi-movie" to "Hindi Dubbed Movie",
        "horror" to "Horror",
        "tv" to "Tv Series",
        "hindi-tv" to "Hindi Series",
    )

    private companion object {
        private const val API = "https://zxcstream.com/database"
        private const val TMDB_IMG = "https://image.tmdb.org/t/p"

        // TMDB image CDN - same host the site's own API responses point to.
        // Only used as a fallback source for backdrop/logo when the site API
        // does not return them (see pickArt).
        private const val TMDB_API = "https://api.themoviedb.org/3"
        private const val TMDB_KEY = "64b1eeffc3a44a2c809efd22c9f02e13"
        private const val DEBUG = false

        private val mapper = jacksonObjectMapper().apply {
            configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        }
    }

    // ---------------- Home ----------------
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        // Exact API calls the site's category pages make (captured live)
        val (media, filters) = when (request.data) {
            "hindi-movie" -> "movie" to "&with_original_language=hi"
            "horror" -> "movie" to "&with_original_language=hi&with_genres=27"
            "tv" -> "tv" to ""
            "hindi-tv" -> "tv" to "&with_original_language=hi"
            else -> "movie" to ""
        }
        val resp = mapper.readValue<TmdbPage>(
            app.get("$API/discover/$media?page=$page&language=en-US&sort_by=popularity.desc$filters").text
        )
        val items = resp.results.orEmpty().mapNotNull { it.toSearch() }
        val hasMore = items.isNotEmpty() && page < (resp.totalPages ?: 1)
        return newHomePageResponse(HomePageList(request.name, items), hasMore)
    }

    // ---------------- Search ----------------
    override suspend fun search(query: String, page: Int): SearchResponseList {
        if (query.isBlank()) return newSearchResponseList(emptyList(), false)
        val q = java.net.URLEncoder.encode(query, "UTF-8")
        val resp = mapper.readValue<TmdbPage>(
            app.get("$API/search/multi?query=$q&page=$page&language=en-US").text
        )
        val items = resp.results.orEmpty()
            .filter { it.mediaType != "person" }
            .mapNotNull { it.toSearch() }
            .distinctBy { it.url }
        val hasMore = items.isNotEmpty() && page < (resp.totalPages ?: 1)
        return newSearchResponseList(items, hasMore)
    }

    private fun TmdbItem.toSearch(): SearchResponse? {
        val id = id ?: return null
        val title = (title ?: name)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val isTv = mediaType == "tv" || (mediaType.isNullOrBlank() && name != null)
        val year = (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull()
        val poster = posterPath?.let { "$TMDB_IMG/w500$it" }
        val url = "$mainUrl/${if (isTv) "tv" else "movie"}/$id"
        val score = voteAverage?.let { Score.from10(String.format(java.util.Locale.US, "%.1f", it)) }
        return if (isTv) {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
                this.score = score
            }
        } else {
            newMovieSearchResponse(title, url, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                this.score = score
            }
        }
    }

    // ---------------- Details ----------------
    override suspend fun load(url: String): LoadResponse {
        val movieId = Regex("/movie/(\\d+)").find(url)?.groupValues?.get(1)?.toIntOrNull()
        val tvId = Regex("/tv/(\\d+)").find(url)?.groupValues?.get(1)?.toIntOrNull()

        if (movieId != null) {
            // image=1 brings images.backdrops/logos/posters; recommendation=1 brings
            // the "More Like This" section; cast=1 is requested but NOT displayed
            // (no actors are sent to the UI).
            val d = mapper.readValue<ZxcDetails>(
                app.get("$API/details/movie/$movieId?image=1&recommendation=1&cast=1&language=en-US").text
            )
            val movieTitle = d.title?.trim()?.takeIf { it.isNotEmpty() } ?: "Movie $movieId"
            val movieDate = d.releaseDate?.take(10)?.takeIf { it.isNotEmpty() } ?: ""
            val art = d.pickArt()
            val recs = d.recommendations?.results.orEmpty()
                .mapNotNull { it.toSearch() }
                .filter { it.url != url }
            return newMovieLoadResponse(movieTitle, url, TvType.Movie, ZxcPayload(
                "movie", movieId,
                title = movieTitle,
                year = movieDate.take(4),
                date = movieDate,
            ).toJson()) {
                this.posterUrl = d.posterPath?.let { "$TMDB_IMG/w500$it" }
                this.backgroundPosterUrl = art.backdrop
                this.logoUrl = art.logo
                this.year = d.releaseDate?.take(4)?.toIntOrNull()
                this.plot = d.overview
                this.score = d.voteAverage?.let { Score.from10(String.format(java.util.Locale.US, "%.1f", it)) }
                this.duration = d.runtime
                this.recommendations = recs
                // No trailer, no tags, no actors - per spec
            }
        }

        if (tvId == null) error("Not a ZXCStream detail url: $url")

        val d = mapper.readValue<ZxcDetails>(
            app.get("$API/details/tv/$tvId?image=1&recommendation=1&cast=1&language=en-US").text
        )
        val title = d.name?.trim()?.takeIf { it.isNotEmpty() } ?: "Series $tvId"
        val art = d.pickArt(tvId)
        val recs = d.recommendations?.results.orEmpty()
            .mapNotNull { it.toSearch() }
            .filter { it.url != url }

        // Season 0 is TMDB "Specials" - the site's episode picker skips it too
        var seasonNumbers = d.seasons.orEmpty().mapNotNull { it.seasonNumber }.filter { it > 0 }.distinct()
        if (seasonNumbers.isEmpty()) seasonNumbers = (1..(d.numberOfSeasons ?: 1)).toList()

        // Every episode carries its own season/episode payload so loadLinks()
        // resolves exactly the episode that is being played.
        val episodes = seasonNumbers.chunked(6).amap { chunk ->
            chunk.amap { s ->
                s to runCatching {
                    mapper.readValue<ZxcSeason>(app.get("$API/season/$tvId/$s?language=en-US").text)
                }.getOrNull()
            }
        }.flatten().flatMap { (season, seasonData) ->
            seasonData?.episodes.orEmpty().mapNotNull { e ->
                val epNum = e.episodeNumber ?: return@mapNotNull null
                val epDate = (e.airDate ?: d.firstAirDate)?.take(10)?.takeIf { it.isNotEmpty() } ?: ""
                newEpisode(ZxcPayload(
                    "tv", tvId, season, epNum,
                    title = (e.name?.trim()?.takeIf { it.isNotEmpty() } ?: d.name ?: "Episode $epNum"),
                    year = epDate.take(4),
                    date = epDate,
                ).toJson()) {
                    this.season = e.seasonNumber ?: season
                    this.episode = epNum
                    this.name = e.name?.trim()?.takeIf { it.isNotEmpty() }
                    this.description = e.overview?.trim()?.takeIf { it.isNotEmpty() }
                    this.posterUrl = e.stillPath?.let { "$TMDB_IMG/w300$it" }
                }
            }
        }.sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = d.posterPath?.let { "$TMDB_IMG/w500$it" }
            this.backgroundPosterUrl = art.backdrop
            this.logoUrl = art.logo
            this.year = d.firstAirDate?.take(4)?.toIntOrNull()
            this.plot = d.overview
            this.score = d.voteAverage?.let { Score.from10(String.format(java.util.Locale.US, "%.1f", it)) }
            this.recommendations = recs
        }
    }

    // ---------------- Links ----------------
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val payload = runCatching { parseJson<ZxcPayload>(data) }.getOrNull() ?: return false
        val type = if (payload.type == "tv") "tv" else "movie"
        val tmdbId = payload.tmdbId
        val season = (payload.season ?: 1).coerceAtLeast(1)
        val episode = (payload.episode ?: 1).coerceAtLeast(1)

        val seenSubs = java.util.Collections.synchronizedSet(HashSet<String>())
        suspend fun pushSub(label: String?, url: String?, headers: Map<String, String>? = null) {
            if (url.isNullOrBlank() || !url.startsWith("http")) return
            if (!seenSubs.add(url)) return
            subtitleCallback(
                newSubtitleFile(label?.trim()?.takeIf { it.isNotEmpty() } ?: "Subtitles", url) {
                    if (headers != null) this.headers = headers
                }
            )
        }

        val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())
        suspend fun push(server: String, label: String, url: String?, qualityName: String? = null, isMp4: Boolean = false, headers: Map<String, String>? = null, referer: String? = null) {
            if (url.isNullOrBlank() || !url.startsWith("http")) return
            if (!seenUrls.add(url)) return
            callback(
                newExtractorLink(
                    server, label, url,
                    if (isMp4) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
                ) {
                    this.quality = getQualityFromName(qualityName ?: label)
                    if (headers != null) this.headers = headers
                    if (referer != null) this.referer = referer
                }
            )
        }

        // All 6 watch-page servers run in parallel; each resolver reports its own
        // links + subtitles. Vidstuck + zxcstream.cc dynamically discover their
        // internal server lists, so brand-new internal servers keep working.
        val jobs: List<suspend () -> Unit> = listOf(
            {
                ZxcResolvers.resolveVidstuck(
                    "Main Server", "https://vidstuck.cc", ZxcResolvers.VidstuckFlavor.MAIN,
                    type, tmdbId, season, episode,
                    title = payload.title, year = payload.year, date = payload.date,
                    subtitleCb = { label, url, headers -> pushSub(label, url, headers) },
                    linkCb = { server, label, url, q, mp4, headers -> push(server, label, url, q, mp4, headers) }
                )
            },
            {
                ZxcResolvers.resolveVidstuck(
                    "Backup I", "https://zxcstream.cc", ZxcResolvers.VidstuckFlavor.BACKUP1,
                    type, tmdbId, season, episode,
                    title = payload.title, year = payload.year, date = payload.date,
                    subtitleCb = { label, url, headers -> pushSub(label, url, headers) },
                    linkCb = { server, label, url, q, mp4, headers -> push(server, label, url, q, mp4, headers) }
                )
            },
            {
                ZxcResolvers.resolveVidbolt(
                    type, tmdbId, season, episode,
                    { label, url, headers -> pushSub(label, url, headers) },
                    { server, label, url, q, mp4, headers -> push(server, label, url, q, mp4, headers) }
                )
            },
            {
                ZxcResolvers.resolveCinezo(
                    type, tmdbId, season, episode,
                    { label, url, headers -> pushSub(label, url, headers) },
                    { server, label, url, q, mp4, headers -> push(server, label, url, q, mp4, headers) }
                )
            },
            {
                ZxcResolvers.resolveVidfast(
                    type, tmdbId, season, episode,
                    { label, url, headers -> pushSub(label, url, headers) },
                    { server, label, url, q, mp4, headers -> push(server, label, url, q, mp4, headers) }
                )
            },
            {
                ZxcResolvers.resolveVaplayer(
                    type, tmdbId, season, episode,
                    { label, url, headers -> pushSub(label, url, headers) },
                    { server, label, url, q, mp4, headers -> push(server, label, url, q, mp4, headers) }
                )
            },
        )
        jobs.amap { runCatching { it() } }

        return true
    }

    // ===================== site API models =====================

    data class TmdbPage(
        val page: Int? = null,
        @JsonProperty("total_pages") val totalPages: Int? = null,
        val results: List<TmdbItem>? = null
    )

    data class TmdbItem(
        val id: Int? = null,
        val title: String? = null,
        val name: String? = null,
        @JsonProperty("media_type") val mediaType: String? = null,
        @JsonProperty("poster_path") val posterPath: String? = null,
        @JsonProperty("release_date") val releaseDate: String? = null,
        @JsonProperty("first_air_date") val firstAirDate: String? = null,
        @JsonProperty("vote_average") val voteAverage: Double? = null
    )

    data class TmdbImages(
        val backdrops: List<TmdbImage>? = null,
        val logos: List<TmdbImage>? = null,
        val posters: List<TmdbImage>? = null
    )

    data class TmdbImage(
        @JsonProperty("file_path") val filePath: String? = null,
        @JsonProperty("iso_639_1") val iso6391: String? = null
    )

    data class ZxcDetails(
        val id: Int? = null,
        val title: String? = null,
        val name: String? = null,
        val overview: String? = null,
        @JsonProperty("poster_path") val posterPath: String? = null,
        @JsonProperty("backdrop_path") val backdropPath: String? = null,
        @JsonProperty("release_date") val releaseDate: String? = null,
        @JsonProperty("first_air_date") val firstAirDate: String? = null,
        @JsonProperty("vote_average") val voteAverage: Double? = null,
        val runtime: Int? = null,
        @JsonProperty("number_of_seasons") val numberOfSeasons: Int? = null,
        val seasons: List<TmdbSeasonRef>? = null,
        val images: TmdbImages? = null,
        val recommendations: TmdbPage? = null
    )

    data class TmdbSeasonRef(
        @JsonProperty("season_number") val seasonNumber: Int? = null,
        @JsonProperty("episode_count") val episodeCount: Int? = null
    )

    data class ZxcSeason(val episodes: List<ZxcEpisode>? = null)

    data class ZxcEpisode(
        val name: String? = null,
        val overview: String? = null,
        @JsonProperty("still_path") val stillPath: String? = null,
        @JsonProperty("air_date") val airDate: String? = null,
        @JsonProperty("season_number") val seasonNumber: Int? = null,
        @JsonProperty("episode_number") val episodeNumber: Int? = null
    )

    /**
     * backdrop + logo picked with the language priority:
     *   Backdrop: no language -> en -> hi -> bn -> anything
     *   Logo:     en -> no language -> hi -> bn -> anything
     * Falls back to the site API's own backdrop_path, then to TMDB images API
     * (using the site's TMDB id) when the site returned no images at all.
     */
    data class TmdbArt(val backdrop: String?, val logo: String?)

    private suspend fun ZxcDetails.pickArt(tvId: Int? = null): TmdbArt {
        var images = this.images
        // Site API gave no image lists -> ask TMDB directly with the site's TMDB id
        if (images?.backdrops.isNullOrEmpty() && images?.logos.isNullOrEmpty()) {
            val kind = if (tvId != null) "tv" else "movie"
            val id = tvId ?: this.id
            images = runCatching {
                mapper.readValue<TmdbImages>(
                    app.get("$TMDB_API/$kind/$id/images?api_key=$TMDB_KEY&include_image_language=en,null,hi,bn").text
                )
            }.getOrNull()
        }
        val fallbackBackdrop = backdropPath?.let { "$TMDB_IMG/original$it" }
        return images.pickArt(fallbackBackdrop)
    }

    private fun TmdbImages?.pickArt(fallbackBackdrop: String?): TmdbArt {
        fun pick(list: List<TmdbImage>?, order: List<String?>): String? {
            val items = list.orEmpty().filter { !it.filePath.isNullOrBlank() }
            if (items.isEmpty()) return null
            val byLang = items.groupBy { it.iso6391?.takeIf { l -> l.isNotBlank() } }
            return (order.firstNotNullOfOrNull { l -> byLang[l]?.firstOrNull() } ?: items.first())
                ?.filePath?.let { "$TMDB_IMG/original$it" }
        }

        val backdrop = pick(this?.backdrops, listOf(null, "en", "hi", "bn"))
            ?: fallbackBackdrop
        val logo = pick(this?.logos, listOf("en", null, "hi", "bn"))
        return TmdbArt(backdrop, logo)
    }
}
