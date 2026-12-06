package com.ottbangla

import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.*
import okhttp3.Interceptor
import java.net.URLEncoder

/**
 * OttBangla provider for CloudStream.
 *
 * Home sections: Movies, Series and seven genre categories. Every section is
 * paginated with 24 items per page; an empty page means the end, so infinite
 * scroll keeps loading while scrolling.
 *
 * Details pages show title, poster, background, description, year, duration
 * and the "You may also like" recommendations. Backdrop, title logo and
 * description come from TMDB (searched by cleaned name + year) because the
 * site has none; the site's own poster stays as the fallback background.
 * Trailer, cast, writer and director are not included.
 */
class OttBanglaProvider : MainAPI() {
    override var mainUrl = "https://ottbangla.top"
    override var name = "OttBangla"
    override var lang = "bn"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val api = "$mainUrl/rest-api/v130/"
    private val apiKey = "ott5\$%\$ff-*)( piry ."

    private val headers = mapOf(
        "API-KEY" to apiKey,
        "User-Agent" to "okhttp/4.9.0",
        "Accept" to "application/json",
    )

    /** Genre sections in the requested order: display name to genre id. */
    private val genres = listOf(
        "Bangla Dubbed Movie" to "1",
        "Bengali Movies" to "3",
        "Hindi Dubbed Movie" to "2",
        "Hindi Movies" to "4",
        "Web Series" to "5",
        "Anime" to "6",
        "Drama" to "10",
    )

    /** Genres that contain series; used as fallback when an item omits is_tvseries. */
    private val seriesGenres = setOf("5", "6", "10")

    override val mainPage = mainPageOf(
        "movies" to "Movies",
        "tvseries" to "Series",
        *genres.map { (genreName, genreId) -> "genre/$genreId" to genreName }.toTypedArray(),
    )

    // ---------------- API ----------------

    private suspend fun get(path: String): JsonNode? = runCatching {
        val res = app.get(api + path, headers = headers)
        if (res.code != 200) return@runCatching null
        mapper.readTree(res.text)
    }.getOrNull()

    private suspend fun catalog(section: String, page: Int): List<JsonNode> {
        val path = when {
            section == "movies" -> "movies?page=$page"
            section == "tvseries" -> "tvseries?page=$page"
            else -> "content_by_genre_id?id=${section.removePrefix("genre/")}&page=$page"
        }
        return get(path)?.toList() ?: emptyList()
    }

    /** type is "movie" or "tvseries"; returns the full details object. */
    private suspend fun singleDetails(type: String, id: String): JsonNode? =
        get("single_details?type=$type&id=$id")

    // ---------------- URL helpers ----------------

    /**
     * Card and episode URLs are absolute "$mainUrl/movie/123"-style links so the
     * app never rewrites them, and [load]/[loadLinks] parse the id from the end.
     */
    private fun itemUrl(isSeries: Boolean, id: String): String =
        "$mainUrl/${if (isSeries) "tvseries" else "movie"}/$id"

    private fun episodeUrl(seriesId: String, seasonId: String, episodeId: String): String =
        "$mainUrl/episode/$seriesId/$seasonId/$episodeId"

    /** "https://site/movie/123" -> ("movie", "123"); also tolerates bare "movie/123". */
    private fun parseItemUrl(url: String): Pair<String, String> {
        val parts = url.substringAfter("://", url).split("/")
        val index = parts.indexOfFirst { it == "movie" || it == "tvseries" }
        if (index == -1) return "" to ""
        return parts[index] to parts.getOrNull(index + 1).orEmpty()
    }

    private fun numberIn(label: String): Int? =
        Regex("""(\d+)""").find(label)?.groupValues?.get(1)?.toIntOrNull()

    // ---------------- Home ----------------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        // The tvseries listing does not include is_tvseries on its items, and a
        // genre section mixes both kinds, so: the section decides the default,
        // and the item field wins only when it is actually present.
        val sectionIsSeries = request.data == "tvseries" ||
            (request.data.startsWith("genre/") && request.data.removePrefix("genre/") in seriesGenres)
        val items = catalog(request.data, page).mapNotNull { it.toSearch(defaultSeries = sectionIsSeries) }
        return newHomePageResponse(HomePageList(request.name, items), items.isNotEmpty())
    }

    // ---------------- Search ----------------

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val data = get("search?q=${URLEncoder.encode(query, "UTF-8")}&page=$page&type=movieserieslive")
        val items = listOf("movie", "tvseries")
            .flatMap { key -> data?.get(key)?.toList() ?: emptyList() }
            .mapNotNull { it.toSearch() }
            .distinctBy { it.url }
        return newSearchResponseList(items, items.isNotEmpty())
    }

    /** Catalog card: the API "thumbnail_url" is the portrait poster, "poster_url" the wide backdrop. */
    private fun JsonNode.toSearch(defaultSeries: Boolean = false): SearchResponse? {
        val id = this["videos_id"]?.asText() ?: return null
        val title = this["title"]?.asText()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        // Listings other than movies/genre/search (tvseries, related_*) omit
        // is_tvseries, so fall back to the caller's section type.
        val isSeries = when (this["is_tvseries"]?.asText()) {
            "1" -> true
            "0" -> false
            else -> defaultSeries
        }
        val poster = this["thumbnail_url"]?.asText()?.takeIf { it.isNotBlank() }
        val year = this["release"]?.asText()?.take(4)?.toIntOrNull()
        val quality = getQualityFromString(this["video_quality"]?.asText())
        return if (isSeries) {
            newTvSeriesSearchResponse(title, itemUrl(true, id), TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
                this.quality = quality
            }
        } else {
            newMovieSearchResponse(title, itemUrl(false, id), TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                this.quality = quality
            }
        }
    }

    // ---------------- Details ----------------

    override suspend fun load(url: String): LoadResponse {
        val (type, id) = parseItemUrl(url)
        if (id.isBlank()) throw ErrorLoadingException("No id in url")
        val data = singleDetails(type, id) ?: throw ErrorLoadingException("No data from the API")

        val title = data["title"]?.asText()?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ErrorLoadingException("No title")
        val poster = data["thumbnail_url"]?.asText()?.takeIf { it.isNotBlank() }
            ?: data["poster_url"]?.asText()?.takeIf { it.isNotBlank() }
        val background = data["poster_url"]?.asText()?.takeIf { it.isNotBlank() } ?: poster
        // Every OttBangla description is empty ("No Plot Found" in the app), so
        // the plot comes from TMDB; the API text would win if one ever appears.
        val plot = data["description"]?.asText()?.takeIf { it.isNotBlank() }
        val year = data["release"]?.asText()?.take(4)?.toIntOrNull()?.takeIf { it > 1900 }
        val duration = data["runtime"]?.asText()?.filter { it.isDigit() }?.takeIf { it.isNotEmpty() }?.toIntOrNull()
        val isSeries = type == "tvseries" || data["is_tvseries"]?.asText() == "1"

        // Backdrop, title logo and description from TMDB (nothing else); the
        // site's own wide poster stays as the fallback background.
        val tmdb = TmdbHelper.artwork(title, year, !isSeries)
        val finalPlot = plot ?: tmdb.description
        val finalBackground = tmdb.backdrop ?: background

        // "You may also like": the related titles of the same kind, like the app shows.
        // related_* items omit is_tvseries, so pass the page's own kind as default.
        val related = if (isSeries) data["related_tvseries"] else data["related_movie"]
        val recommendations = related?.mapNotNull { it.toSearch(defaultSeries = isSeries) } ?: emptyList()

        if (isSeries) {
            val episodes = mutableListOf<Episode>()
            data["season"]?.forEachIndexed { seasonIndex, season ->
                val seasonId = season["seasons_id"]?.asText() ?: return@forEachIndexed
                val seasonNumber = season["seasons_name"]?.asText()?.let { numberIn(it) } ?: (seasonIndex + 1)
                season["episodes"]?.forEachIndexed { episodeIndex, episode ->
                    val episodeId = episode["episodes_id"]?.asText() ?: return@forEachIndexed
                    val episodeName = episode["episodes_name"]?.asText()
                    val episodeNumber = episodeName?.let { numberIn(it) } ?: (episodeIndex + 1)
                    episodes.add(newEpisode(episodeUrl(id, seasonId, episodeId)) {
                        this.name = episodeName ?: "Episode $episodeNumber"
                        this.season = seasonNumber
                        this.episode = episodeNumber
                        this.posterUrl = episode["image_url"]?.asText()?.takeIf { it.isNotBlank() } ?: poster
                    })
                }
            }
            if (episodes.isEmpty()) {
                episodes.add(newEpisode(episodeUrl(id, "0", "0")) {
                    this.name = "Episode 1"
                    this.season = 1
                    this.episode = 1
                })
            }
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = finalBackground
                this.plot = finalPlot
                this.year = year
                this.duration = duration
                this.logoUrl = tmdb.logo
                this.recommendations = recommendations
            }
        }

        return newMovieLoadResponse(title, url, TvType.Movie, itemUrl(false, id)) {
            this.posterUrl = poster
            this.backgroundPosterUrl = finalBackground
            this.plot = finalPlot
            this.year = year
            this.duration = duration
            this.logoUrl = tmdb.logo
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
        var found = false

        suspend fun sendSubtitles(list: JsonNode?) {
            list?.forEach { sub ->
                val url = sub["url"]?.asText()?.takeIf { it.startsWith("http") } ?: return@forEach
                val language = sub["language"]?.asText()
                    ?: sub["srclang"]?.asText()
                    ?: sub["kind"]?.asText()
                    ?: "Subtitle"
                subtitleCallback.invoke(newSubtitleFile(language, url))
            }
        }

        suspend fun send(url: String?, label: String, fileType: String?) {
            if (!url.isNullOrEmpty() && url.startsWith("http")) {
                found = true
                callback.invoke(
                    newExtractorLink(name, label.ifBlank { name }, url, linkType(url, fileType)) {
                        this.quality = qualityIn(url)
                        // The official app's ExoPlayer factory sends exactly this
                        // User-Agent (DefaultHttpDataSourceFactory("exoplayer") in
                        // the OXOO player) and the uploadbari/ejuda CDNs block
                        // every other UA with a redirect to Telegram, so it stays
                        // the default for every video link.
                        //
                        // Exception: moviekhor's multidownload gateway accepts any
                        // UA, but its file host (*.multidownload.cyou) rejects
                        // player UAs such as "exoplayer" with 404 ("File not found"
                        // / "File not optimized yet"), which the app shows as
                        // "Remote error". A plain browser UA is what the site's own
                        // web player sends and it plays fine, so those hosts get
                        // the browser UA instead.
                        this.headers = mapOf("User-Agent" to playbackUserAgent(url))
                    }
                )
            }
        }

        when {
            data.contains("/episode/") -> {
                // after "episode/": <seriesId>/<seasonId>/<episodeId>
                val parts = data.substringAfter("episode/").split("/")
                val details = singleDetails("tvseries", parts.getOrNull(0) ?: return false) ?: return false
                val season = details["season"]?.toList()
                    ?.firstOrNull { it["seasons_id"]?.asText() == parts.getOrNull(1) }
                val episode = season?.get("episodes")?.toList()
                    ?.firstOrNull { it["episodes_id"]?.asText() == parts.getOrNull(2) }
                if (episode != null) {
                    val label = episode["episodes_name"]?.asText()?.takeIf { it.isNotBlank() } ?: name
                    send(episode["file_url"]?.asText(), label, episode["file_type"]?.asText())
                    sendSubtitles(episode["subtitle"])
                }
            }

            else -> {
                val (type, id) = parseItemUrl(data)
                if (id.isBlank()) return false
                val details = singleDetails(type, id) ?: return false
                details["videos"]?.forEach { server ->
                    val label = server["label"]?.asText() ?: name
                    send(server["file_url"]?.asText(), label, server["file_type"]?.asText())
                    sendSubtitles(server["subtitle"])
                }
            }
        }
        return found
    }

    private fun linkType(url: String, fileType: String?): ExtractorLinkType = when {
        url.contains(".m3u8", true) || fileType.equals("hls", true) -> ExtractorLinkType.M3U8
        url.contains(".mpd", true) || fileType.equals("dash", true) -> ExtractorLinkType.DASH
        else -> ExtractorLinkType.VIDEO
    }

    /** Server names carry the resolution, for example "...&q=720one". */
    private fun qualityIn(url: String): Int =
        Regex("""(2160|1440|1080|720|480|360)""").find(url)?.groupValues?.get(1)?.toIntOrNull()
            ?: Qualities.Unknown.value

    /**
     * The CDN answers direct files with an unquoted Content-Disposition filename
     * (spaces, brackets, sometimes commas). Some titles make Cronet abort with
     * ERR_RESPONSE_HEADERS_MULTIPLE_CONTENT_DISPOSITION, so the header is dropped
     * for progressive video links, same workaround as the other providers in this repo.
     */
    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor? {
        if (extractorLink.type != ExtractorLinkType.VIDEO) return null
        return Interceptor { chain ->
            chain.proceed(chain.request()).newBuilder().removeHeader("Content-Disposition").build()
        }
    }

    companion object {
        private val mapper by lazy { com.fasterxml.jackson.module.kotlin.jacksonObjectMapper() }

        /**
         * UA the uploadbari/ejuda CDNs require. Do not remove: these CDNs
         * redirect every other User-Agent to Telegram, which kills playback
         * for most direct video links of this provider.
         */
        private const val EXOPLAYER_USER_AGENT = "exoplayer"

        /**
         * Plain browser UA for hosts that filter player UAs. moviekhor.top
         * links are served through a multidownload gateway whose file host
         * (*.multidownload.cyou) answers "exoplayer" with 404, which the
         * player surfaces as "Remote error"; a browser UA plays the same
         * file. Same UA string as HubResolver uses for its hosts.
         */
        private const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

        /** moviekhor's multidownload chain needs the browser UA. */
        private fun needsBrowserUa(url: String): Boolean =
            url.contains("moviekhor", ignoreCase = true) ||
                url.contains("multidownload", ignoreCase = true)

        /** Per-link playback User-Agent: browser UA for multidownload hosts, ExoPlayer UA otherwise. */
        fun playbackUserAgent(url: String): String =
            if (needsBrowserUa(url)) BROWSER_USER_AGENT else EXOPLAYER_USER_AGENT
    }
}
