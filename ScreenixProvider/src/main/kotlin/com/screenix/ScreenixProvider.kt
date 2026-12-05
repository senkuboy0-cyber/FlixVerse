package com.screenix

import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import okhttp3.Interceptor

/**
 * Screenix provider for CloudStream (reverse engineered from the Screenix Android app).
 *
 * Home categories: Movies (movies?page=N), Series (tvseries?page=N) and seven genre
 * sections (content_by_genre_id?id=N&page=N). Every section is paginated: the API
 * returns 24 items per page and an empty array after the last page, so infinite
 * scroll keeps loading while scrolling down.
 *
 * The details page intentionally keeps only title, poster, description, year,
 * duration and the "You may also like" recommendations, matching the app detail
 * screen; trailer, cast, writer and director are not included.
 */
class ScreenixProvider : MainAPI() {
    override var mainUrl = ScreenixApi.SITE
    override var name = "Screenix"
    override var lang = "bn"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    /** Genre sections in the order requested, name to genre id. */
    private val genres = listOf(
        "Bangla Dubbed Movie" to "1",
        "Bengali Movies" to "3",
        "Hindi Dubbed Movie" to "2",
        "Hindi Movies" to "4",
        "Web Series" to "5",
        "Anime" to "6",
        "Drama" to "10",
    )

    override val mainPage = mainPageOf(
        "movies" to "Movies",
        "tvseries" to "Series",
        *genres.map { (genreName, genreId) -> "genre/$genreId" to genreName }.toTypedArray(),
    )

    // ---------------- Home ----------------
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val items = when {
            request.data == "movies" -> ScreenixApi.movies(page)
            request.data == "tvseries" -> ScreenixApi.tvseries(page)
            else -> ScreenixApi.byGenre(request.data.removePrefix("genre/"), page)
        }?.mapNotNull { it.toSearch() } ?: emptyList()

        // An out-of-range page answers with an empty list, so a non-empty page
        // means scrolling can continue with the next one.
        return newHomePageResponse(HomePageList(request.name, items), items.isNotEmpty())
    }

    // ---------------- Search ----------------
    override suspend fun search(query: String, page: Int): SearchResponseList {
        val data = ScreenixApi.search(query, page)
        val items = listOf("movie", "tvseries")
            .flatMap { key -> data?.get(key)?.toList() ?: emptyList() }
            .mapNotNull { it.toSearch() }
            .distinctBy { it.url }
        return newSearchResponseList(items, items.isNotEmpty())
    }

    /** Catalog item (movies, tvseries, genre, related, search lists share this shape). */
    private fun JsonNode.toSearch(): SearchResponse? {
        val id = this["videos_id"]?.asText() ?: return null
        val title = this["title"]?.asText()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val isSeries = this["is_tvseries"]?.asText() == "1"
        val type = if (isSeries) TvType.TvSeries else TvType.Movie
        val url = "${if (isSeries) "tvseries" else "movie"}/$id"
        val poster = this["poster_url"]?.asText()?.takeIf { it.isNotBlank() }
            ?: this["thumbnail_url"]?.asText()?.takeIf { it.isNotBlank() }
        val year = this["release"]?.asText()?.take(4)?.toIntOrNull()
        val quality = getQualityFromString(this["video_quality"]?.asText())
        return if (isSeries) {
            newTvSeriesSearchResponse(title, url, type) {
                this.posterUrl = poster
                this.year = year
                this.quality = quality
            }
        } else {
            newMovieSearchResponse(title, url, type) {
                this.posterUrl = poster
                this.year = year
                this.quality = quality
            }
        }
    }

    // ---------------- Details ----------------
    override suspend fun load(url: String): LoadResponse {
        val type = url.substringBefore('/')
        val id = url.substringAfter('/')
        val data = ScreenixApi.singleDetails(type, id)
            ?: throw ErrorLoadingException("No data from the API")

        val title = data["title"]?.asText()?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ErrorLoadingException("No title")
        val poster = data["poster_url"]?.asText()?.takeIf { it.isNotBlank() }
            ?: data["thumbnail_url"]?.asText()?.takeIf { it.isNotBlank() }
        val plot = data["description"]?.asText()?.takeIf { it.isNotBlank() }
        val year = data["release"]?.asText()?.take(4)?.toIntOrNull()
        val duration = data["runtime"]?.asText()?.filter { it.isDigit() }?.takeIf { it.isNotEmpty() }?.toIntOrNull()
        val isSeries = type == "tvseries" || data["is_tvseries"]?.asText() == "1"

        // "You may also like": the related titles of the same kind, like the app shows.
        val related = if (isSeries) data["related_tvseries"] else data["related_movie"]
        val recommendations = related?.mapNotNull { it.toSearch() } ?: emptyList()

        if (isSeries) {
            val episodes = mutableListOf<Episode>()
            data["season"]?.forEachIndexed { seasonIndex, season ->
                val seasonId = season["seasons_id"]?.asText() ?: return@forEachIndexed
                val seasonNumber = season["seasons_name"]?.asText()
                    ?.let { numberIn(it) } ?: (seasonIndex + 1)
                season["episodes"]?.forEachIndexed { episodeIndex, episode ->
                    val episodeId = episode["episodes_id"]?.asText() ?: return@forEachIndexed
                    val episodeName = episode["episodes_name"]?.asText()
                    val episodeNumber = episodeName?.let { numberIn(it) } ?: (episodeIndex + 1)
                    episodes.add(newEpisode("tvseries/$id/$seasonId/$episodeId") {
                        this.name = episodeName ?: "Episode $episodeNumber"
                        this.season = seasonNumber
                        this.episode = episodeNumber
                        this.posterUrl = episode["image_url"]?.asText()?.takeIf { it.isNotBlank() } ?: poster
                    })
                }
            }
            if (episodes.isEmpty()) {
                episodes.add(newEpisode("tvseries/$id/0/0") {
                    this.name = "Episode 1"
                    this.season = 1
                    this.episode = 1
                })
            }
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.duration = duration
                this.recommendations = recommendations
            }
        }

        return newMovieLoadResponse(title, url, TvType.Movie, "movie/$id") {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.duration = duration
            this.recommendations = recommendations
        }
    }

    /** First number in a label like "Season 05" or "Episode-8". */
    private fun numberIn(label: String): Int? =
        Regex("""(\d+)""").find(label)?.groupValues?.get(1)?.toIntOrNull()

    // ---------------- Links ----------------
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parts = data.split("/")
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
                    }
                )
            }
        }

        when (parts.firstOrNull()) {
            "movie" -> {
                val details = ScreenixApi.singleDetails("movie", parts.getOrNull(1) ?: return false)
                    ?: return false
                details["videos"]?.forEach { server ->
                    val label = server["label"]?.asText() ?: name
                    send(server["file_url"]?.asText(), label, server["file_type"]?.asText())
                    sendSubtitles(server["subtitle"])
                }
            }

            "tvseries" -> {
                val details = ScreenixApi.singleDetails("tvseries", parts.getOrNull(1) ?: return false)
                    ?: return false
                val seasonId = parts.getOrNull(2)
                val episodeId = parts.getOrNull(3)
                val seasons = details["season"]?.toList() ?: return false
                val season = seasons.firstOrNull { it["seasons_id"]?.asText() == seasonId } ?: seasons.firstOrNull()
                val episodes = season?.get("episodes")?.toList() ?: return false
                val episode = episodes.firstOrNull { it["episodes_id"]?.asText() == episodeId }
                    ?: episodes.firstOrNull() ?: return false
                val label = episode["episodes_name"]?.asText()?.takeIf { it.isNotBlank() } ?: name
                send(episode["file_url"]?.asText(), label, episode["file_type"]?.asText())
                sendSubtitles(episode["subtitle"])
            }
        }
        return found
    }

    private fun linkType(url: String, fileType: String?): ExtractorLinkType = when {
        url.contains(".m3u8", true) || fileType.equals("hls", true) -> ExtractorLinkType.M3U8
        url.contains(".mpd", true) || fileType.equals("dash", true) -> ExtractorLinkType.DASH
        else -> ExtractorLinkType.VIDEO
    }

    /** The server names carry the resolution, for example "...&q=720one". */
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
}
