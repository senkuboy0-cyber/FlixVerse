package com.flixhub

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson

/** One playable target: a movie, or one specific episode of a series. */
data class FlixPayload(
    val type: String,          // "movie" | "tv"
    val tmdbId: Int,
    val season: Int? = null,   // tv only
    val episode: Int? = null   // tv only
)

/**
 * flixhub.us provider.
 *
 * The site is a static SPA whose whole catalog comes from its own TMDB mirror
 * (tmdb-client.js / browse.js), so this provider talks to that mirror with
 * the site's public api key. Watch urls use TMDB ids:
 * /watch?id=656908&type=movie and /watch?id=200709&ep=1.
 *
 * Video comes from every server button on the site's watch page:
 * - Rift     embed.vidrift.net with parent=flixhub.us (VidriftResolver)
 * - NetOut   GitHub-backed multi-audio playlists (NetOutResolver)
 * - VersePlay wrapper page whose buttons point at third-party embeds:
 *   VidShared / FileSunny / TodayFiles / HDPlay4u / StreamHG / Vidara (see
 *   Extractor.kt, resolved through VersePlayResolver)
 * - Vidly    Next.js player with a sealed session token (VidlyResolver)
 */
class FlixHubProvider : MainAPI() {
    override var mainUrl = "https://flixhub.us"
    override var name = "FlixHub"
    override var lang = "hi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "indian" to "New Indian Movies",
        "movie" to "Movie",
        "tv" to "Tv Series",
        "netflix-movie" to "Netflix Movie",
        "netflix-tv" to "Netflix Series",
        "netflix-kdrama" to "Netflix K-Drama",
    )

    private companion object {
        // The site's own TMDB mirror (tmdb-client.js) + its public api key
        private const val TMDB = "https://api.flixhub.us/api/3"
        private const val TMDB_KEY = "3b0fa3c43dea59ff255ee83f04849655"
        private const val TMDB_IMG = "https://api.flixhub.us/t/p"

        private const val NETFLIX = "8" // TMDB watch provider id for Netflix

        private val mapper = jacksonObjectMapper().apply {
            configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        }

        /** New Indian Movies on the homepage: Indian movies released in the last 180 days. */
        private fun indianWindowStart(): String {
            val epoch = System.currentTimeMillis() - 180L * 24 * 60 * 60 * 1000
            return java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date(epoch))
        }
    }

    // ---------------- Home ----------------
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        // (media type, discover filters) - exactly the query browse.js builds for each section
        val (media, filters) = when (request.data) {
            "indian" -> "movie" to "&with_origin_country=IN&region=IN&primary_release_date.gte=${indianWindowStart()}"
            "tv" -> "tv" to ""
            "netflix-movie" -> "movie" to "&with_watch_providers=$NETFLIX&watch_region=US"
            "netflix-tv" -> "tv" to "&with_watch_providers=$NETFLIX&watch_region=US"
            "netflix-kdrama" -> "tv" to "&with_watch_providers=$NETFLIX&watch_region=US&with_original_language=ko"
            else -> "movie" to ""
        }
        val resp = mapper.readValue<TmdbPage>(
            app.get("$TMDB/discover/$media?api_key=$TMDB_KEY&include_adult=false&sort_by=popularity.desc&page=$page$filters").text
        )
        // discover results carry no media_type, so the section's own type is
        // passed down - otherwise every series would look like a movie
        val items = resp.results.orEmpty().mapNotNull { it.toSearch(media) }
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
            // browse.js keeps movie+tv with artwork and drops persons
            .filter { (it.mediaType == "movie" || it.mediaType == "tv") && !it.posterPath.isNullOrBlank() }
            .mapNotNull { it.toSearch() }
            .distinctBy { it.url }
        val hasMore = items.isNotEmpty() && page < (resp.totalPages ?: 1)
        return newSearchResponseList(items, hasMore)
    }

    /**
     * @param mediaHint "movie" | "tv" from the calling section; discover
     * responses have no media_type of their own, and search/multi entries
     * carry it, so the hint only fills the gap.
     */
    private fun TmdbItem.toSearch(mediaHint: String? = null): SearchResponse? {
        val id = id ?: return null
        val title = (title ?: name)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val isTv = when {
            mediaType != null -> mediaType == "tv"
            mediaHint != null -> mediaHint == "tv"
            // first_air_date only exists on tv entries
            else -> firstAirDate != null
        }
        val year = (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull()
        val poster = posterPath?.let { "$TMDB_IMG/w500$it" }
        val url = "$mainUrl/watch?id=$id" + if (isTv) "&ep=1" else "&type=movie"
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
        // /watch?id=656908&type=movie | /watch?id=200709&ep=1
        val id = Regex("[?&]id=(\\d+)").find(url)?.groupValues?.get(1)?.toIntOrNull()
            ?: error("Not a FlixHub watch url: $url")

        suspend fun movieDetails(): TmdbMovieDetails? = runCatching {
            mapper.readValue<TmdbMovieDetails>(
                app.get("$TMDB/movie/$id?api_key=$TMDB_KEY&append_to_response=recommendations,images&include_image_language=en,null,hi,bn").text
            )
        }.getOrNull()

        suspend fun tvDetails(): TmdbTvDetails? = runCatching {
            mapper.readValue<TmdbTvDetails>(
                app.get("$TMDB/tv/$id?api_key=$TMDB_KEY&append_to_response=recommendations,images&include_image_language=en,null,hi,bn").text
            )
        }.getOrNull()

        // A stale or mistyped movie/tv tag on a url must not break the page:
        // try the url's own type first, then the other one before giving up.
        var isMovie = Regex("[?&]type=movie").containsMatchIn(url)
        var movie: TmdbMovieDetails? = null
        var tv: TmdbTvDetails? = null
        if (isMovie) {
            movie = movieDetails()
            if (movie == null) {
                tv = tvDetails()
                isMovie = false
            }
        } else {
            tv = tvDetails()
            if (tv == null) {
                movie = movieDetails()
                isMovie = true
            }
        }
        if (movie == null && tv == null) error("Title $id not found")

        if (isMovie && movie != null) {
            val d = movie
            val title = d.title?.trim()?.takeIf { it.isNotEmpty() } ?: "Movie $id"
            val art = d.pickArt()
            val recs = d.recommendations?.results.orEmpty()
                .mapNotNull { it.toSearch() }
                .filter { it.url != url }
            return newMovieLoadResponse(title, url, TvType.Movie, FlixPayload("movie", id).toJson()) {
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

        val d = tv ?: error("Title $id not found")
        val title = d.name?.trim()?.takeIf { it.isNotEmpty() } ?: "Series $id"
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
                    mapper.readValue<TmdbSeason>(app.get("$TMDB/tv/$id/season/$s?api_key=$TMDB_KEY").text)
                }.getOrNull()
            }
        }.flatten().flatMap { (season, seasonData) ->
            seasonData?.episodes.orEmpty().mapNotNull { e ->
                val epNum = e.episodeNumber ?: return@mapNotNull null
                newEpisode(FlixPayload("tv", id, season, epNum).toJson()) {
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
        val payload = runCatching { parseJson<FlixPayload>(data) }.getOrNull() ?: return false
        val type = if (payload.type == "tv") "tv" else "movie"
        val tmdbId = payload.tmdbId
        val season = (payload.season ?: 1).coerceAtLeast(1)
        val episode = (payload.episode ?: 1).coerceAtLeast(1)

        val seenSubs = java.util.Collections.synchronizedSet(HashSet<String>())
        // suspend: the subtitle builder that carries headers is itself suspend
        suspend fun pushSub(label: String?, url: String?) {
            if (url.isNullOrBlank() || !url.startsWith("http")) return
            if (!seenSubs.add(url)) return
            // vidrift's /api/subtitles is behind the same WAF: 403 without a browser UA (verified live)
            subtitleCallback(
                newSubtitleFile(label?.trim()?.takeIf { it.isNotEmpty() } ?: "Subtitles", url) {
                    this.headers = if (url.startsWith(VidriftResolver.EMBED)) {
                        mapOf(
                            "User-Agent" to VidriftResolver.BROWSER_UA,
                            "Referer" to "${VidriftResolver.EMBED}/"
                        )
                    } else null
                }
            )
        }
        // extractor callbacks hand over finished subtitle files - forward with dedup
        val subSink: (SubtitleFile) -> Unit = { sub ->
            if (seenSubs.add(sub.url)) subtitleCallback(sub)
        }

        val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())
        suspend fun push(server: String, label: String, url: String?, qualityName: String? = null, isMp4: Boolean = false) {
            if (url.isNullOrBlank() || !url.startsWith("http")) return
            if (!seenUrls.add(url)) return
            // vidrift CDNs (and its own proxies) play with the embed as referer,
            // the other servers with the flixhub referer - all need the browser UA
            val referer = if (url.startsWith(VidriftResolver.EMBED)) "${VidriftResolver.EMBED}/" else "$mainUrl/"
            callback(
                newExtractorLink(
                    server, label, url,
                    if (isMp4) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
                ) {
                    this.quality = getQualityFromName(qualityName ?: label)
                    this.headers = mapOf("User-Agent" to VidriftResolver.BROWSER_UA)
                    this.referer = referer
                }
            )
        }

        // 1) Rift (embed.vidrift.net, parent=flixhub.us)
        val embed = VidriftResolver.fetchEmbed(type, tmdbId, season, episode)

        if (embed != null) {
            // Subtitles baked into the embed page (all languages + the BigBang sidecar)
            embed.subtitleTracks.forEach { pushSub(it.label ?: it.lang ?: it.code, VidriftResolver.absolutize(it.url)) }
            embed.bigbangSubtitles.forEach { pushSub(it.label ?: it.lang ?: it.code, VidriftResolver.absolutize(it.url)) }

            // BigBang is baked into the embed page itself, no /api/source call needed
            push("BigBang", "BigBang", embed.bigbangUrl)
            push("BigBang", "BigBang Backup", embed.bigbangFallback)

            // Every remaining provider through /api/source; each stream in the
            // response is one language variant of that server.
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
        }

        // 2) NetOut (GitHub-backed playlists, multi-audio)
        runCatching {
            val url = NetOutResolver.streamUrl(type, tmdbId, season, episode)
            if (url != null) {
                push("NetOut", "NetOut", url, NetOutResolver.qualityFromUrl(url))
            }
        }

        // 3) VersePlay: every platform button on the wrapper page
        runCatching {
            val linkSink = { link: ExtractorLink ->
                if (seenUrls.add(link.url)) callback(link)
            }
            for (btn in VersePlayResolver.platforms(type, tmdbId, season, episode)) {
                when (btn.platform) {
                    "vsembed" -> VSharedPlayer().getUrl(btn.url, "$mainUrl/", subSink, linkSink)
                    "filesunny" -> FileSunny().getUrl(btn.url, "$mainUrl/", subSink, linkSink)
                    "todayfiles" -> TodayFiles().getUrl(btn.url, "$mainUrl/", subSink, linkSink)
                    "vidara" -> Vidara().getUrl(btn.url, "$mainUrl/", subSink, linkSink)
                    "hdplay4u" -> {
                        // the button code is the watch key: tt123:movie:0:0 / tt123:tv:1:2
                        HDPlay4U().getUrl(
                            if (btn.code.isNotBlank()) btn.code else btn.url,
                            "$mainUrl/", subSink, linkSink
                        )
                    }
                    "streamhg" -> {
                        // the direct mirror 401s; the wrapper proxy names the live mirror
                        val mirror = VersePlayResolver.streamHgMirror(btn.code, type, tmdbId, season, episode)
                        if (mirror != null) {
                            StreamHG().getUrl(mirror, "$mainUrl/", subSink, linkSink)
                        }
                    }
                }
            }
        }

        // 4) Vidly (sealed session token, every server in one payload)
        runCatching {
            val imdbId = mapper.readValue<TmdbExternalIds>(
                app.get("$TMDB/$type/$tmdbId/external_ids?api_key=$TMDB_KEY").text
            ).imdbId
            VidlyResolver.links(type, tmdbId, season, episode, imdbId).forEach { link ->
                push(
                    "Vidly",
                    "Vidly ${link.label}".trim(),
                    link.url,
                    link.quality,
                    isMp4 = link.type == "mp4"
                )
            }
            // Wyzie caption index by IMDb id (same source the NetOut player uses)
            NetOutResolver.wyzieSubs(imdbId, type, season, episode).forEach { pushSub(it.label, it.url) }
        }

        // NetOut subtitle files from the api repo (every layout it ships)
        runCatching {
            NetOutResolver.subtitles(type, tmdbId, season, episode).forEach { pushSub(it.label, it.url) }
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

data class TmdbExternalIds(
    @JsonProperty("imdb_id") val imdbId: String? = null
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

/** backdrop + logo picked with the language priority used across this repo. */
data class TmdbArt(val backdrop: String?, val logo: String?)

fun TmdbMovieDetails.pickArt() = images.pickArt(backdropPath)
fun TmdbTvDetails.pickArt() = images.pickArt(backdropPath)

private const val TMDB_ORIGINAL = "https://api.flixhub.us/t/p/original"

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
