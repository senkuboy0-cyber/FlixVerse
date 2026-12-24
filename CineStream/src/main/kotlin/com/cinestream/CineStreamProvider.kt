package com.cinestream

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson

/** One playable target: a movie, or one specific episode of a series. */
data class CinePayload(
    val type: String,          // "movie" | "tv"
    val tmdbId: Int,
    val season: Int? = null,   // tv only
    val episode: Int? = null   // tv only
)

/**
 * cinestreams.net provider.
 *
 * The site is a React SPA with no API of its own:
 * - Catalog / search / details all come straight from the public TMDB key the
 *   site ships inside its JS bundle (tmdb-bufmtHVP.js), so this provider talks
 *   to TMDB directly. URLs use TMDB ids: /movie/656908, /tv/1399.
 * - Video comes from the third-party embed player embed.vidrift.net; see
 *   VidriftResolver for the stream/server chain.
 */
class CineStreamProvider : MainAPI() {
    override var mainUrl = "https://cinestreams.net"
    override var name = "CineStream"
    override var lang = "hi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    // Section key -> the same TMDB discover filters cinestreams.net/explore applies
    override val mainPage = mainPageOf(
        "movie" to "Movies",
        "hindi-movie" to "Hindi Dubbed Movies",
        "tv" to "TV Series",
        "hindi-tv" to "TV Series Hindi",
        "netflix-movie" to "Netflix Movies",
        "netflix-tv" to "Netflix Series",
        "netflix-drama" to "Netflix Drama",
    )

    private companion object {
        // Public TMDB key the site itself ships in its JS bundle
        private const val TMDB = "https://api.themoviedb.org/3"
        private const val TMDB_KEY = "64b1eeffc3a44a2c809efd22c9f02e13"
        private const val TMDB_IMG = "https://image.tmdb.org/t/p"

        private const val NETFLIX = "8"       // TMDB watch provider id for Netflix
        private const val GENRE_DRAMA = "18"  // TMDB genre id for Drama

        private val mapper = jacksonObjectMapper().apply {
            configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        }
    }

    // ---------------- Home ----------------
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val (media, filters) = when (request.data) {
            "hindi-movie" -> "movie" to "&with_original_language=hi"
            "tv" -> "tv" to ""
            "hindi-tv" -> "tv" to "&with_original_language=hi"
            "netflix-movie" -> "movie" to "&with_watch_providers=$NETFLIX&watch_region=US&with_original_language=hi"
            "netflix-tv" -> "tv" to "&with_watch_providers=$NETFLIX&watch_region=US&with_original_language=hi"
            "netflix-drama" -> "tv" to "&with_watch_providers=$NETFLIX&watch_region=US&with_original_language=hi&with_genres=$GENRE_DRAMA"
            else -> "movie" to ""
        }
        val resp = mapper.readValue<TmdbPage>(
            app.get("$TMDB/discover/$media?api_key=$TMDB_KEY&include_adult=false&sort_by=popularity.desc&page=$page$filters").text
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
            app.get("$TMDB/search/multi?api_key=$TMDB_KEY&query=$q&include_adult=false&page=$page").text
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
        // search/multi labels results; discover/movie + discover/tv do not (title vs name decides)
        val isTv = mediaType == "tv" || (mediaType.isNullOrBlank() && name != null)
        val year = (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull()
        val poster = posterPath?.let { "$TMDB_IMG/w500$it" }
        val url = "$mainUrl/${if (isTv) "tv" else "movie"}/$id"
        // TMDB list endpoints only offer a rating (vote_average); they carry no
        // HD/4K/CAM style quality flag, so no quality badge can be set here.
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
            val d = mapper.readValue<TmdbMovieDetails>(
                app.get("$TMDB/movie/$movieId?api_key=$TMDB_KEY&append_to_response=recommendations,images&include_image_language=en,null,hi,bn").text
            )
            val title = d.title?.trim()?.takeIf { it.isNotEmpty() } ?: "Movie $movieId"
            val art = d.pickArt()
            val recs = d.recommendations?.results.orEmpty()
                .mapNotNull { it.toSearch() }
                .filter { it.url != url }
            return newMovieLoadResponse(title, url, TvType.Movie, CinePayload("movie", movieId).toJson()) {
                this.posterUrl = d.posterPath?.let { "$TMDB_IMG/w500$it" }
                this.backgroundPosterUrl = art.backdrop
                this.logoUrl = art.logo
                this.year = d.releaseDate?.take(4)?.toIntOrNull()
                this.plot = d.overview
                this.score = d.voteAverage?.let { Score.from10(String.format(java.util.Locale.US, "%.1f", it)) }
                this.duration = d.runtime
                this.recommendations = recs
            }
        }

        if (tvId == null) error("Not a CineStream detail url: $url")

        val d = mapper.readValue<TmdbTvDetails>(
            app.get("$TMDB/tv/$tvId?api_key=$TMDB_KEY&append_to_response=recommendations,images&include_image_language=en,null,hi,bn").text
        )
        val title = d.name?.trim()?.takeIf { it.isNotEmpty() } ?: "Series $tvId"
        val art = d.pickArt()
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
                    mapper.readValue<TmdbSeason>(app.get("$TMDB/tv/$tvId/season/$s?api_key=$TMDB_KEY").text)
                }.getOrNull()
            }
        }.flatten().flatMap { (season, seasonData) ->
            seasonData?.episodes.orEmpty().mapNotNull { e ->
                val epNum = e.episodeNumber ?: return@mapNotNull null
                newEpisode(CinePayload("tv", tvId, season, epNum).toJson()) {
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
        val payload = runCatching { parseJson<CinePayload>(data) }.getOrNull() ?: return false
        val type = if (payload.type == "tv") "tv" else "movie"
        val tmdbId = payload.tmdbId
        val season = (payload.season ?: 1).coerceAtLeast(1)
        val episode = (payload.episode ?: 1).coerceAtLeast(1)

        val embed = VidriftResolver.fetchEmbed(type, tmdbId, season, episode) ?: return false

        val seenSubs = java.util.Collections.synchronizedSet(HashSet<String>())
        suspend fun pushSub(label: String?, url: String?) {
            if (url.isNullOrBlank() || !url.startsWith("http")) return
            if (!seenSubs.add(url)) return
            subtitleCallback(
                newSubtitleFile(label?.trim()?.takeIf { it.isNotEmpty() } ?: "Subtitles", url) {
                    // /api/subtitles is behind the same WAF: 403 without a browser UA (verified live)
                    this.headers = mapOf(
                        "User-Agent" to VidriftResolver.BROWSER_UA,
                        "Referer" to "${VidriftResolver.EMBED}/"
                    )
                }
            )
        }

        val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())
        suspend fun push(server: String, label: String, url: String?, qualityName: String? = null, isMp4: Boolean = false) {
            if (url.isNullOrBlank() || !url.startsWith("http")) return
            if (!seenUrls.add(url)) return
            callback(
                newExtractorLink(
                    server, label, url,
                    if (isMp4) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
                ) {
                    this.quality = getQualityFromName(qualityName ?: label)
                    // Verified live on every server: the CDNs serve the m3u8
                    // only to browser requests with the embed as referer -
                    // Lyra 404s without the referer, Titan/Atlas hosts 403
                    // without the browser UA, and the embed's own proxies
                    // (e.g. /api/orion/..., /api/proxy/hls) need both.
                    this.headers = mapOf("User-Agent" to VidriftResolver.BROWSER_UA)
                    this.referer = "${VidriftResolver.EMBED}/"
                }
            )
        }

        // 1) Subtitles baked into the embed page (all languages + the BigBang sidecar)
        embed.subtitleTracks.forEach { pushSub(it.label ?: it.lang ?: it.code, VidriftResolver.absolutize(it.url)) }
        embed.bigbangSubtitles.forEach { pushSub(it.label ?: it.lang ?: it.code, VidriftResolver.absolutize(it.url)) }

        // 2) BigBang is baked into the embed page itself, no /api/source call needed
        push("BigBang", "BigBang", embed.bigbangUrl)
        push("BigBang", "BigBang Backup", embed.bigbangFallback)

        // 3) Every remaining provider through /api/source; each stream in the
        //    response is one language variant of that server.
        VidriftResolver.providerList(embed).amap { provider ->
            runCatching {
                val res = VidriftResolver.fetchSource(embed, type, tmdbId, season, episode, provider)
                if (res != null) {
                    res.subtitles.forEach { pushSub(it.label ?: it.lang ?: it.code, VidriftResolver.absolutize(it.url)) }
                    val qualityName = res.maxRes?.let { "${it}p" }
                    res.streams.forEachIndexed { i, s ->
                        val url = VidriftResolver.streamUrl(s) ?: return@forEachIndexed
                        val server = VidriftResolver.serverName(res.source ?: provider, s.provider)
                        // "Orion · Hindi" style stream names keep only the language part
                        val language = s.name?.trim()?.takeIf { it.isNotEmpty() }
                            ?.replace(Regex("^[^·]+·\\s*"), "")
                        val label = when {
                            !language.isNullOrBlank() -> "$server $language"
                            // several unnamed variants of one server stay distinguishable
                            res.streams.size > 1 -> "$server ${i + 1}"
                            else -> server
                        }
                        push(server, label, url, qualityName, isMp4 = s.type == "mp4")
                    }
                }
            }
        }
        return true
    }
}

// ===================== TMDB models =====================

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
    val logos: List<TmdbImage>? = null
)

data class TmdbImage(
    @JsonProperty("file_path") val filePath: String? = null,
    @JsonProperty("iso_639_1") val iso6391: String? = null
)

data class TmdbMovieDetails(
    val id: Int? = null,
    val title: String? = null,
    val overview: String? = null,
    @JsonProperty("poster_path") val posterPath: String? = null,
    @JsonProperty("backdrop_path") val backdropPath: String? = null,
    @JsonProperty("release_date") val releaseDate: String? = null,
    @JsonProperty("vote_average") val voteAverage: Double? = null,
    val runtime: Int? = null,
    val images: TmdbImages? = null,
    val recommendations: TmdbPage? = null
)

data class TmdbTvDetails(
    val id: Int? = null,
    val name: String? = null,
    val overview: String? = null,
    @JsonProperty("poster_path") val posterPath: String? = null,
    @JsonProperty("backdrop_path") val backdropPath: String? = null,
    @JsonProperty("first_air_date") val firstAirDate: String? = null,
    @JsonProperty("vote_average") val voteAverage: Double? = null,
    @JsonProperty("number_of_seasons") val numberOfSeasons: Int? = null,
    val seasons: List<TmdbSeasonRef>? = null,
    val images: TmdbImages? = null,
    val recommendations: TmdbPage? = null
)

data class TmdbSeasonRef(
    @JsonProperty("season_number") val seasonNumber: Int? = null,
    @JsonProperty("episode_count") val episodeCount: Int? = null
)

data class TmdbSeason(val episodes: List<TmdbEpisode>? = null)

data class TmdbEpisode(
    val name: String? = null,
    val overview: String? = null,
    @JsonProperty("still_path") val stillPath: String? = null,
    @JsonProperty("season_number") val seasonNumber: Int? = null,
    @JsonProperty("episode_number") val episodeNumber: Int? = null
)

/** backdrop + logo picked with the language priority used across FlixVerse providers. */
data class TmdbArt(val backdrop: String?, val logo: String?)

fun TmdbMovieDetails.pickArt() = images.pickArt(backdropPath)
fun TmdbTvDetails.pickArt() = images.pickArt(backdropPath)

private const val TMDB_ORIGINAL = "https://image.tmdb.org/t/p/original"

private fun TmdbImages?.pickArt(fallbackBackdropPath: String?): TmdbArt {
    // Backdrop: no language -> en -> hi -> bn -> anything; Logo: en -> no language -> hi -> bn -> anything
    fun pick(list: List<TmdbImage>?, order: List<String?>): String? {
        val items = list.orEmpty().filter { !it.filePath.isNullOrBlank() }
        if (items.isEmpty()) return null
        val byLang = items.groupBy { it.iso6391?.takeIf { l -> l.isNotBlank() } }
        return (order.firstNotNullOfOrNull { l -> byLang[l]?.firstOrNull() } ?: items.first())
            ?.filePath?.let { "$TMDB_ORIGINAL$it" }
    }

    val backdrop = pick(this?.backdrops, listOf(null, "en", "hi", "bn"))
        ?: fallbackBackdropPath?.let { "$TMDB_ORIGINAL$it" }
    val logo = pick(this?.logos, listOf("en", null, "hi", "bn"))
    return TmdbArt(backdrop, logo)
}
