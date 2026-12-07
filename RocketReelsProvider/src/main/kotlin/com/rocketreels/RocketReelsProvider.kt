package com.rocketreels

import android.content.Context
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import java.security.SecureRandom
import java.util.UUID

class RocketReelsProvider : MainAPI() {
    companion object {
        var context: Context? = null
        private const val PREFS_NAME = "RocketReels"
        private const val PREF_TOKEN = "token"

        private const val API_BASE = "https://k9456pbd.rocketreel.co.in/api/v1"
        private const val CDN_BASE = "https://d7wf0cr6n54c8.cloudfront.net/"

        private const val PAGE_SIZE = 10
        private const val MAX_PAGES = 30
    }

    override var mainUrl = "https://rocketreels.co.in"
    override var name = "Rocket Reels"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    private val baseHeaders = mapOf(
        "User-Agent" to "okhttp/4.9.0",
        "platform" to "rocket_reels",
        "Accept" to "application/json"
    )

    /** Account token (the API signs up unknown emails automatically). */
    @Volatile private var cachedToken: String? = null

    private suspend fun token(): String? {
        cachedToken?.let { return it }
        val prefs = context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs?.getString(PREF_TOKEN, null)?.let { cachedToken = it; return it }
        return runCatching {
            val email = "rr-${UUID.randomUUID().toString().take(12)}@cloudstream.app"
            val body = mapper.writeValueAsString(mapOf("email" to email, "password" to passwordFor(email)))
            val json = app.post("$API_BASE/user/login", json = body, headers = baseHeaders).text
            val parsed = mapper.readValue<LoginResponse>(json)
            val fresh = parsed.data?.token?.takeIf { it.isNotBlank() }
            if (fresh != null) {
                cachedToken = fresh
                prefs?.edit()?.putString(PREF_TOKEN, fresh)?.apply()
            }
            fresh
        }.getOrNull()
    }

    private fun passwordFor(email: String): String {
        val bytes = ByteArray(8)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private suspend fun headers(): Map<String, String> {
        val t = token() ?: return baseHeaders
        return baseHeaders + ("accesstoken" to t)
    }

    private inline fun <reified T : Any> parse(json: String): T? =
        runCatching { mapper.readValue<T>(json) }.getOrNull()

    private fun cdnUrl(path: String?): String? {
        val p = path?.trim()?.takeIf { it.isNotBlank() } ?: return null
        return if (p.startsWith("http")) p else CDN_BASE + p.removePrefix("/")
    }

    // ===================== Home page =====================

    override val mainPage = mainPageOf(
        "newReleases" to "New Releases",
        "topTen" to "Top 10",
        "topTrending" to "Trending Now",
        "topLikes" to "Most Liked",
        "list" to "All Dramas",
        "genre:Comedy" to "Comedy",
        "genre:Horror" to "Horror",
        "genre:Thriller" to "Thriller",
        "genre:Drama" to "Drama",
        "genre:Crime" to "Crime"
    )

    private suspend fun genreIds(): Map<String, String> =
        runCatching {
            val json = app.get("$API_BASE/content/genre/list", headers = headers()).text
            val genres = parse<GenreListEnvelope>(json)?.data ?: emptyList()
            genres.associate { (it.name ?: "") to (it._id ?: "") }.filterKeys { it.isNotBlank() }
        }.getOrNull() ?: emptyMap()

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        return runCatching {
            if (page > MAX_PAGES) return newHomePageResponse(request.name, emptyList(), false)

            val items: List<ContentItem> = when {
                request.data == "list" -> {
                    val json = app.get("$API_BASE/content/list?adult=false&page=$page", headers = headers()).text
                    parse<ContentListResponse>(json)?.data?.result.orEmpty()
                }
                request.data.startsWith("genre:") -> {
                    val genreName = request.data.removePrefix("genre:")
                    val gid = genreIds()[genreName] ?: return newHomePageResponse(request.name, emptyList(), false)
                    val json = app.get("$API_BASE/content/list?adult=false&genres=$gid&page=$page", headers = headers()).text
                    parse<ContentListResponse>(json)?.data?.result.orEmpty()
                }
                else -> {
                    val source = request.data
                    val json = app.get("$API_BASE/content/$source?adult=false", headers = headers()).text
                    val data = parse<ContentListResponse>(json)?.data
                    data?.contentList ?: data?.result ?: data?.trailers ?: emptyList()
                }
            }

            val cards = items.mapNotNull { it.toSearchResponse() }
            val hasNext = when {
                request.data == "list" || request.data.startsWith("genre:") -> cards.isNotEmpty()
                else -> false
            }
            newHomePageResponse(HomePageList(request.name, cards), hasNext)
        }.getOrNull() ?: newHomePageResponse(request.name, emptyList(), false)
    }

    // ===================== Search =====================

    override suspend fun search(query: String): List<SearchResponse> =
        runCatching {
            val encoded = java.net.URLEncoder.encode(query.trim(), "UTF-8")
            val json = app.get("$API_BASE/content/list?adult=false&title=$encoded", headers = headers()).text
            parse<ContentListResponse>(json)?.data?.result.orEmpty().mapNotNull { it.toSearchResponse() }
        }.getOrNull() ?: emptyList()

    // ===================== Details =====================

    override suspend fun load(url: String): LoadResponse? {
        return runCatching {
            val id = url.removePrefix("$mainUrl/").trim()
            if (id.isBlank()) return null

            val json = app.get("$API_BASE/content/details/$id?adult=false", headers = headers()).text
            val item = parse<DetailsResponse>(json)?.data ?: return null
            val title = item.title?.trim()?.takeIf { it.isNotEmpty() } ?: return null

            val plot = buildString {
                item.description?.trim()?.takeIf { it.isNotEmpty() }?.let { appendLine(it); appendLine() }
                item.genres?.mapNotNull { it.name }?.takeIf { it.isNotEmpty() }
                    ?.let { appendLine("Genres: ${it.joinToString(", ")}") }
                item.releasingDate?.takeIf { it.isNotBlank() }?.let { appendLine("Released: $it") }
                item.languages?.mapNotNull { it.label }?.takeIf { it.isNotEmpty() }
                    ?.let { appendLine("Language: ${it.joinToString(", ")}") }
                item.casts?.mapNotNull { c -> c.realName?.name ?: c.reelName }?.takeIf { it.isNotEmpty() }
                    ?.let { appendLine("Cast: ${it.take(8).joinToString(", ")}") }
                (item.totalRatings to item.avgRating).let { (count, avg) ->
                    val a = (avg as? Number)?.toDouble()
                    if (count != null && count > 0 && a != null) appendLine("Rating: %.1f/5 (%d ratings)".format(a, count))
                }
            }.trim().ifEmpty { null }

            val episodes = item.episodes.orEmpty()
            if (episodes.isNotEmpty()) {
                val epList = episodes.mapNotNull { ep ->
                    val num = ep.episodeNo
                        ?: ep.title?.trimStart('E', 'e', 'p')?.toIntOrNull()
                        ?: (episodes.indexOf(ep) + 1)
                    newEpisode(data = "${item._id}|${ep._id}|$num|${ep.videoUrl ?: ""}") {
                        this.name = ep.title?.takeIf { it.isNotBlank() } ?: "Episode $num"
                        this.episode = num
                        this.posterUrl = cdnUrl(ep.thumbnail ?: item.backdropImage ?: item.posterImage)
                    }
                }
                return newTvSeriesLoadResponse(title, url, TvType.TvSeries, epList) {
                    this.posterUrl = cdnUrl(item.posterImage)
                    this.backgroundPosterUrl = cdnUrl(item.backdropImage)
                    this.plot = plot
                    this.year = item.releasingDate?.take(4)?.toIntOrNull()
                    this.score = Score.from10((item.avgRating as? Number)?.toDouble()?.times(2))
                }
            }

            val master = item.trailerUrl?.media?.video_urls?.get("master")
                ?: item.trailerUrl?.video
                ?: return null

            newMovieLoadResponse(title, url, TvType.Movie, "${item._id}||0|$master") {
                this.posterUrl = cdnUrl(item.posterImage)
                this.backgroundPosterUrl = cdnUrl(item.backdropImage)
                this.plot = plot
                this.year = item.releasingDate?.take(4)?.toIntOrNull()
                this.score = Score.from10((item.avgRating as? Number)?.toDouble()?.times(2))
                this.recommendations = recommendations(item._id)
            }
        }.getOrNull()
    }

    private suspend fun recommendations(id: String?): List<SearchResponse> =
        runCatching {
            if (id.isNullOrBlank()) return emptyList()
            val json = app.get("$API_BASE/content/list?adult=false", headers = headers()).text
            parse<ContentListResponse>(json)?.data?.result.orEmpty()
                .filter { it._id != id }
                .take(10)
                .mapNotNull { it.toSearchResponse() }
        }.getOrNull() ?: emptyList()

    // ===================== Links =====================

    /**
     * data = "contentId|episodeId|episodeNo|relativePath" from load(). The path
     * points at the m3u8 on the CDN; the other quality variants from details
     * are added as extra links.
     */
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        return runCatching {
            val parts = data.split("|")
            val contentId = parts.getOrNull(0).orEmpty()
            val episodeId = parts.getOrNull(1).orEmpty()
            val relative = parts.getOrNull(3)?.takeIf { it.isNotBlank() } ?: return false

            // quality label -> url, master first
            val links = linkedMapOf<String, String>()
            cdnUrl(relative)?.let { links["Auto"] = it }

            if (episodeId.isBlank() && contentId.isNotBlank()) {
                runCatching {
                    val json = app.get("$API_BASE/content/details/$contentId?adult=false", headers = headers()).text
                    val media = parse<DetailsResponse>(json)?.data?.trailerUrl?.media?.video_urls
                    media?.forEach { (q, p) -> cdnUrl(p)?.takeIf { it !in links.values }?.let { links[q] = it } }
                }
            }
            if (links.isEmpty()) return false

            links.forEach { (label, url) ->
                callback.invoke(
                    newExtractorLink(source = name, name = if (label == "Auto") name else "$name $label", url = url, type = ExtractorLinkType.M3U8) {
                        this.headers = mapOf("User-Agent" to "okhttp/4.9.0")
                        this.quality = label.toIntOrNull() ?: Qualities.Unknown.value
                    }
                )
            }
            true
        }.getOrNull() ?: false
    }

    private fun ContentItem.toSearchResponse(): SearchResponse? {
        val id = _id?.takeIf { it.isNotBlank() } ?: return null
        val t = title?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return newMovieSearchResponse(name = t, url = "$mainUrl/$id", type = TvType.Movie) {
            this.posterUrl = cdnUrl(posterImage ?: backdropImage)
        }
    }
}
