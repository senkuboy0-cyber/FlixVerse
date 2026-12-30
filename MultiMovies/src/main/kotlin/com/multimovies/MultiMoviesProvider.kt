package com.multimovies

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import org.json.JSONObject
import org.jsoup.nodes.Element
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.readValue

/** One play button of a watch page ("Cineverse", "GD mirror", ...) with its iframe url. */
data class WatchServer(
    val name: String = "",
    val url: String = ""
)

/** Data stored per episode: the watch page url whose watchConfig holds the servers. */
data class EpisodeLink(
    val url: String = ""
)

// ───────────────────────────────────────────────────────────
// Own-extractor dispatch
//
// The extractors this extension ships itself. Their urls are dispatched
// to these instances directly, so they are always resolved by the code
// written for them and never reach the app's shared built-in extractor
// pool. Only hosts this extension has no extractor for (mixdrop, voe,
// ...) fall through to loadExtractor (the app's own extractors).
//
// The match runs on the url's authority part (scheme stripped, cut at
// the first path slash, lowercased), so domain rotations and subdomains
// of one family all route to their own extractor while a token appearing
// only in a path or query can never trigger a match.
// ───────────────────────────────────────────────────────────
internal object OwnExtractors {

    // one instance per extractor (family) this extension ships
    private val vidrift        = Vidrift()
    private val vidbolt        = Vidbolt()
    private val vidOut         = VidOut()
    private val cineVerse      = CineVerse()
    private val cineVerseAlt   = CineVerseAlt()
    private val neozen         = Neozen()
    private val hubPlay        = HubPlay()
    private val hubPlayTv      = HubPlayTv()
    private val vidShared      = VidSharedBase()
    private val vsEmbedRu      = VsEmbedRu()
    private val fileSunny      = FileSunny()
    private val todayFiles     = TodayFiles()
    private val vidara         = Vidara()
    private val byseBase       = ByseBase()
    private val byseMirror     = ByseMirror()
    private val packedPlayer   = PackedPlayer()
    private val streamHG       = StreamHG()
    private val hanerix        = Hanerix()
    private val streamHgCom    = StreamHgCom()
    private val vibuxer        = Vibuxer()
    private val streamTapeSite = StreamTapeSite()
    private val abyss          = Abyss()
    private val vidRock        = VidRock()
    private val vidNest        = VidNest()
    private val insertUnit     = InsertUnit()
    private val vidfast        = Vidfast()
    private val vidup          = Vidup()
    private val cineSrc        = CineSrc()
    private val vidlink        = Vidlink()
    private val ythd          = Ythd()
    private val vidly          = Vidly()
    private val filmu          = Filmu()

    /** authority (host[:port]) of a url, lowercased */
    private fun authority(url: String): String =
        url.substringAfter("://", url).substringBefore('/').lowercase()

    /**
     * Url dispatch: every host this extension has its own extractor for
     * is resolved by that extractor; any other host falls through to the
     * shared built-in extractor pool of the app.
     */
    suspend fun invoke(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val h = authority(url)
        return try {
            when {
                h.contains("vidrift")        -> { vidrift.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("vidbolt")        -> { vidbolt.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("vidout")         -> { vidOut.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("rozgarlelo")     -> { cineVerse.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("cineverse")      -> { cineVerseAlt.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("neozen")         -> { neozen.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("hdplay4u.tv")   -> { hubPlayTv.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("hdplay4u")      -> { hubPlay.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("vsembed.ru")    -> { vsEmbedRu.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("vsembed")       -> { vidShared.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("filesunny")      -> { fileSunny.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("todayfiles")    -> { todayFiles.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("vidara")        -> { vidara.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("bysetayico")    -> { byseBase.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("bysebuho")      -> { byseMirror.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("morencius")     -> { packedPlayer.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("multimoviesshg") -> { streamHG.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("hanerix")       -> { hanerix.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("streamhg")      -> { streamHgCom.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("vibuxer")       -> { vibuxer.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("streamtape.site") -> { streamTapeSite.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("abyssplayer")   -> { abyss.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("vidrock")       -> { vidRock.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("vidnest")       -> { vidNest.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("insertunit")   -> { insertUnit.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("vidfast")       -> { vidfast.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("vidup")         -> { vidup.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("cinesrc")       -> { cineSrc.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("vidlink")       -> { vidlink.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("ythd")          -> { ythd.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("vidly")         -> { vidly.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("filmu")         -> { filmu.getUrl(url, referer, subtitleCallback, callback); true }
                else -> loadExtractor(url, referer, subtitleCallback, callback)
            }
        } catch (_: Exception) {
            false
        }
    }
}

class MultiMoviesProvider : MainAPI() {
    override var mainUrl = "https://m1.multimovies.living"
    override var name = "MultiMovies"
    override var lang = "hi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "movies" to "Latest Movies",
        "series" to "Latest Series",
        "genre:bollywood-movies" to "Bollywood",
        "genre:hollywood" to "Hollywood",
        "genre:comedy" to "Comedy",
        "provider:netflix" to "Netflix"
    )

    private val ua = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    )

    /** Page 1 uses the section url the site itself links, later pages use the paginated catalog. */
    private fun pageUrl(data: String, page: Int): String = when {
        data == "movies" ->
            if (page <= 1) "$mainUrl/movies" else "$mainUrl/catalog?type=movie&sort=latest&page=$page"
        data == "series" ->
            if (page <= 1) "$mainUrl/series" else "$mainUrl/catalog?type=tv&sort=latest&page=$page"
        data.startsWith("genre:") -> {
            val genre = data.removePrefix("genre:")
            "$mainUrl/catalog?q=&type=movie&genre=$genre&provider=&year=&sort=latest" +
                (if (page > 1) "&page=$page" else "")
        }
        data.startsWith("provider:") -> {
            val provider = data.removePrefix("provider:")
            if (page <= 1) "$mainUrl/provider/$provider"
            else "$mainUrl/catalog?provider=$provider&sort=latest&page=$page"
        }
        else -> "$mainUrl/"
    }

    // ---------------- Home ----------------
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = app.get(pageUrl(request.data, page), headers = ua).document
        val items = doc.select("article.poster-card").mapNotNull { it.toSearchResult() }
        val hasMore = items.isNotEmpty() && doc.selectFirst("nav.pagination a[rel=next]") != null
        return newHomePageResponse(HomePageList(request.name, items), hasMore)
    }

    // ---------------- Search ----------------
    override suspend fun search(query: String, page: Int): SearchResponseList {
        val q = java.net.URLEncoder.encode(query, "UTF-8")
        val url = "$mainUrl/catalog?q=$q&sort=latest" + (if (page > 1) "&page=$page" else "")
        val doc = app.get(url, headers = ua).document
        val items = doc.select("article.poster-card").mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }
        val hasMore = items.isNotEmpty() && doc.selectFirst("nav.pagination a[rel=next]") != null
        return newSearchResponseList(items, hasMore)
    }

    /**
     * One catalog card:
     *   <article class="poster-card">
     *     <a class="poster-art" href="/movie/slug"><img src=...><span class="poster-rating">★ 7.0</span></a>
     *     <div class="poster-caption"><a href=...>Title</a>
     *       <button class="card-save" data-save-title="{...&quot;year&quot;:2026...}"></button></div>
     *   </article>
     */
    private fun Element.toSearchResult(): SearchResponse? {
        val href = selectFirst("a.poster-art")?.attr("href")?.takeIf { it.isNotBlank() }
            ?: selectFirst("a[href]")?.attr("href")?.takeIf { it.isNotBlank() }
            ?: return null
        val url = fixUrlNull(href) ?: return null
        val title = selectFirst(".poster-caption a")?.text()?.trim()
            ?: selectFirst("a.poster-art")?.attr("aria-label")?.trim()
            ?: return null
        val poster = selectFirst("img")?.let { img ->
            img.attr("src").ifBlank { img.attr("data-src") }.ifBlank { img.attr("data-lazy-src") }
        }?.takeIf { it.isNotBlank() }
        val ratingText = selectFirst(".poster-rating")?.text()
            ?.replace("★", "")?.trim()
            ?.let { Regex("""\d+(?:\.\d+)?""").find(it)?.value }
        val year = selectFirst("button.card-save")?.attr("data-save-title")
            ?.let { Regex(""""year"\s*:\s*(\d{4})""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
        val isSeries = url.contains("/series/")
        return if (isSeries) {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                this.posterUrl = poster
                this.score = Score.from10(ratingText)
                this.year = year
            }
        } else {
            newMovieSearchResponse(title, url, TvType.Movie) {
                this.posterUrl = poster
                this.score = Score.from10(ratingText)
                this.year = year
            }
        }
    }

    // ---------------- Details ----------------
    override suspend fun load(url: String): LoadResponse {
        val res = app.get(url, headers = ua)
        val doc = res.document
        val html = res.text

        val h1 = doc.selectFirst("h1.cinejoy-detail-title")?.text()?.trim()
            ?: doc.selectFirst("h1")?.text()?.trim()
            ?: doc.title().substringBefore("|").trim()
        val title = h1.replace(Regex("""\s*\(\d{4}\)\s*$"""), "").trim().ifBlank { h1 }

        // The page embeds a small json blob with the best poster + backdrop urls.
        val watchItem = MultiMoviesJson.balancedObject(html, "const watchItem =")
        val poster = watchItem?.optString("poster").takeIf { !it.isNullOrBlank() }
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")
        val backdrop = watchItem?.optString("backdrop").takeIf { !it.isNullOrBlank() }

        val year = doc.selectFirst(".cinejoy-detail-meta .cinejoy-meta-pill")?.text()
            ?.let { Regex("""(\d{4})""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
            ?: doc.select("script[type=application/ld+json]").firstNotNullOfOrNull {
                Regex(""""(?:startDate|datePublished|dateModified)"\s*:\s*"(\\?)(\d{4})"""")
                    .find(it.data())?.groupValues?.get(2)?.toIntOrNull()
            }

        val plot = doc.selectFirst("p.cinejoy-detail-overview")?.text()?.trim()?.takeIf { it.length > 20 }
            ?: doc.select("script[type=application/ld+json]").firstNotNullOfOrNull {
                Regex(""""description"\s*:\s*"((?:[^"\\]|\\.)*)"""").find(it.data())
                    ?.groupValues?.get(1)?.replace("\\u2026", "…")
                    ?.replace("\\\"", "\"")
            }

        // Movies show a TMDb pill, series an IMDb pill - read either.
        val ratingText = doc.selectFirst(".cinejoy-score-pill")?.text()
            ?: doc.selectFirst(".cinejoy-badge-imdb")?.text()
        val rating = ratingText?.let { Regex("""\d+(?:\.\d+)?""").find(it)?.value }

        val contentRating = doc.selectFirst(".cinejoy-badge-cert")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }

        // Spec box rows: Runtime / Release Date / Quality / First Aired ...
        val runtimeMinutes = doc.select(".cinejoy-spec-row").firstOrNull {
            it.selectFirst(".cinejoy-spec-label")?.text()?.trim().equals("Runtime", ignoreCase = true)
        }?.selectFirst(".cinejoy-spec-val")?.text()?.let { parseRuntime(it) }

        val recs = doc.select("div.cinejoy-rec-section a.cinejoy-rec-card").mapNotNull { card ->
            val href = card.attr("href").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val recTitle = card.selectFirst(".cinejoy-rec-name")?.text()?.trim()
                ?: card.attr("aria-label").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val recUrl = fixUrlNull(href) ?: return@mapNotNull null
            val recPoster = card.selectFirst("img")?.attr("src")?.takeIf { it.isNotBlank() }
            if (recUrl.contains("/series/")) {
                newTvSeriesSearchResponse(recTitle, recUrl, TvType.TvSeries) {
                    this.posterUrl = recPoster
                }
            } else {
                newMovieSearchResponse(recTitle, recUrl, TvType.Movie) {
                    this.posterUrl = recPoster
                }
            }
        }.filter { it.url != url }

        val seasonButtons = doc.select("#seasonSheet .season-list button[data-season]")
        val isSeries = url.contains("/series/") || seasonButtons.isNotEmpty()

        // The page's own player urls address the title by its TMDB / IMDb id -
        // when one is present the artwork is fetched directly by id and the
        // search (with its name/year matching rules) is skipped entirely.
        val servers = MultiMoviesJson.servers(html, "const watchConfig =")
        val tmdbId = findTmdbId(servers, html, isMovie = !isSeries)
        val imdbId = findImdbId(servers, html)
        val art = MultiMoviesTmdb.artwork(tmdbId, imdbId, title, year, isMovie = !isSeries)

        if (isSeries) {
            val seasons = seasonButtons.mapNotNull { it.attr("data-season").toIntOrNull() }.ifEmpty {
                listOf(1)
            }
            val episodes = seasons.sorted().amap { season ->
                runCatching {
                    val seasonDoc = app.get("$url?season=$season", headers = ua).document
                    seasonDoc.select(".cinejoy-ep-card").mapNotNull { card ->
                        val epHref = card.selectFirst("a.cinejoy-ep-thumb-link")?.attr("href")
                            ?: card.selectFirst("a[href]")?.attr("href")
                        val watchUrl = epHref?.let { fixUrlNull(it) } ?: return@mapNotNull null
                        val epNumber = card.attr("id").let {
                            Regex("""ep-item-\d+-(\d+)$""").find(it)?.groupValues?.get(1)?.toIntOrNull()
                        } ?: card.selectFirst(".cinejoy-ep-badge-num")?.text()
                            ?.let { Regex("""(\d+)""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
                            ?: return@mapNotNull null
                        val epTitle = card.selectFirst(".cinejoy-ep-name")?.text()?.trim()
                        val epDesc = card.selectFirst(".cinejoy-ep-desc")?.text()?.trim()
                        val epThumb = card.selectFirst("img.cinejoy-ep-img")?.attr("src")
                            ?: card.selectFirst("a.cinejoy-ep-thumb-link")?.attr("data-episode-backdrop")
                        newEpisode(EpisodeLink(watchUrl).toJson()) {
                            this.name = epTitle
                            this.season = season
                            this.episode = epNumber
                            this.description = epDesc
                            this.posterUrl = epThumb?.takeIf { it.isNotBlank() }
                        }
                    }
                }.getOrDefault(emptyList())
            }.flatten().sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))

            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = art.backdrop ?: backdrop
                this.logoUrl = art.logo
                this.year = year
                this.plot = plot
                this.score = Score.from10(rating)
                this.contentRating = contentRating
                this.recommendations = recs
            }
        }

        // Movie: the watch page already carries every server in its inline config.
        return newMovieLoadResponse(title, url, TvType.Movie, servers.toJson()) {
            this.posterUrl = poster
            this.backgroundPosterUrl = art.backdrop ?: backdrop
            this.logoUrl = art.logo
            this.year = year
            this.plot = plot
            this.score = Score.from10(rating)
            this.contentRating = contentRating
            this.duration = runtimeMinutes
            this.recommendations = recs
        }
    }

    /** "3h 15m" -> 195, "62m" -> 62 */
    private fun parseRuntime(text: String): Int? {
        var minutes = 0
        Regex("""(\d+)\s*h""", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)
            ?.toIntOrNull()?.let { minutes += it * 60 }
        Regex("""(\d+)\s*m""", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)
            ?.toIntOrNull()?.let { minutes += it }
        return minutes.takeIf { it > 0 }
    }

    /**
     * The TMDB id the page's own embed urls address the title by. The explicit
     * tmdb forms win over the generic embed paths; site internal ids never
     * match these patterns (they only appear in slug and query positions).
     */
    private fun findTmdbId(servers: List<WatchServer>, html: String, isMovie: Boolean): Int? {
        val joined = servers.joinToString(" ") { it.url } + " " + html.replace("&amp;", "&")
        Regex("""embed/tmdb/(?:movie|tv)\?id=(\d+)""").find(joined)?.groupValues?.get(1)
            ?.toIntOrNull()?.let { return it }
        Regex("""tmdb[-/]tv[-/](\d+)""").find(joined)?.groupValues?.get(1)
            ?.toIntOrNull()?.let { return it }
        return if (isMovie) {
            Regex("""/movie/(\d+)""").find(joined)?.groupValues?.get(1)?.toIntOrNull()
        } else {
            Regex("""/tv/(\d+)""").find(joined)?.groupValues?.get(1)?.toIntOrNull()
        }
    }

    /** The IMDb id of the embed urls (tt followed by 7-9 digits), when present. */
    private fun findImdbId(servers: List<WatchServer>, html: String): String? {
        val joined = servers.joinToString(" ") { it.url } + " " + html
        return Regex("""\b(tt\d{7,9})\b""").find(joined)?.groupValues?.get(1)
    }

    // ---------------- Links ----------------
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // Movies store the server list directly; episodes store their watch page url.
        val servers: List<WatchServer> = try {
            parseJson(data)
        } catch (_: Exception) {
            val episode = runCatching { parseJson<EpisodeLink>(data) }.getOrNull() ?: return false
            val html = runCatching { app.get(episode.url, headers = ua).text }.getOrNull() ?: return false
            MultiMoviesJson.servers(html, "const watchConfig =")
        }
        // Every server resolves at once - each one walks its own chain
        // through the own-extractor dispatch: hosts this plugin has an
        // extractor for resolve there, every other host (mixdrop, voe, ...)
        // goes to the app's built-in extractors.
        servers.filter { it.url.startsWith("http") }.amap { server ->
            runCatching { OwnExtractors.invoke(server.url, mainUrl, subtitleCallback, callback) }
        }
        return true
    }
}

/**
 * Small helpers over the inline json blobs the watch pages carry.
 */
object MultiMoviesJson {
    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    /**
     * Extract the balanced json object that follows `marker` in a page
     * (handles braces inside strings), or null when absent/broken.
     */
    fun balancedObject(html: String, marker: String): org.json.JSONObject? {
        var i = html.indexOf(marker)
        if (i < 0) return null
        i += marker.length
        while (i < html.length && html[i] != '{') i++
        if (i >= html.length) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (j in i until html.length) {
            val c = html[j]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            return runCatching {
                                org.json.JSONObject(html.substring(i, j + 1))
                            }.getOrNull()
                        }
                    }
                }
            }
        }
        return null
    }

    /**
     * The server list of a watch page:
     *   const watchConfig = {"titleId":..,"initialServers":[{"id":..,"name":"Cineverse","url":"https://.."},..]}
     */
    fun servers(html: String, marker: String): List<WatchServer> {
        val obj = balancedObject(html, marker) ?: return emptyList()
        val arr = obj.optJSONArray("initialServers") ?: return emptyList()
        val out = ArrayList<WatchServer>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            val url = s.optString("url").takeIf { it.startsWith("http") } ?: continue
            val name = s.optString("name").takeIf { it.isNotBlank() } ?: "Server ${i + 1}"
            out.add(WatchServer(name, url))
        }
        return out
    }
}

// ===================== TMDB artwork =====================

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

/** What TMDB adds to one watch page: the backdrop and logo urls. */
data class TmdbArtwork(val id: Int?, val backdrop: String?, val logo: String?)

/**
 * TMDB artwork for the site's watch pages.
 *
 * Direct id path: when the page hands out a TMDB id (its embed urls address
 * the title by it) or an IMDb id, the artwork is fetched by that id without
 * any search - no name/year matching happens on this path. A dead or wrong
 * id falls through to the search.
 *
 * Search fallback (only when no id was usable):
 * - Title for search only: (...) and [...] parts removed; the site title
 *   itself is always kept for display.
 * - Search name + year first (primary_release_year / first_air_date_year),
 *   then name only.
 * - Only results whose name is exactly the title are accepted (title, name,
 *   original_title or original_name, case ignored). A name mismatch is never
 *   rescued by a matching year.
 * - Among the exact-name results: exact year, then +/-1 year, then the
 *   single remaining result, otherwise nothing from TMDB.
 *
 * Backdrop language order: no language, en, hi, bn. Logo: en, no language,
 * hi, bn. Never svg.
 */
object MultiMoviesTmdb {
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

    private fun searchTitle(title: String): String =
        title.replace(Regex("\\([^)]*\\)|\\[[^\\]]*\\]"), " ").replace(Regex("\\s+"), " ").trim()
            .ifEmpty { title }

    private fun TmdbImageItem.isSvg() = filePath?.endsWith(".svg", ignoreCase = true) == true

    private fun pick(list: List<TmdbImageItem>?, order: List<String?>): String? {
        val items = list?.filter { !it.filePath.isNullOrBlank() && !it.isSvg() }.orEmpty()
        return (order.firstNotNullOfOrNull { l -> items.firstOrNull { it.iso6391 == l } }
            ?: items.firstOrNull())
            ?.filePath?.let { "$IMG$it" }
    }

    /** Backdrop + logo of a known id; null when the id turns out dead. */
    private suspend fun images(kind: String, id: Int): TmdbArtwork? {
        val details = runCatching { app.get("$API/$kind/$id?api_key=$KEY") }.getOrNull()
        if (details == null || !details.isSuccessful) return null
        return runCatching {
            val imgs = mapper.readValue<TmdbImagesResponse>(app.get("$API/$kind/$id/images?api_key=$KEY").text)
            TmdbArtwork(
                id,
                pick(imgs.backdrops, listOf(null, "en", "hi", "bn")),
                pick(imgs.logos, listOf("en", null, "hi", "bn"))
            )
        }.getOrNull()
    }

    /** IMDb id -> TMDB id through the find api, then the artwork by id. */
    private suspend fun findByImdb(kind: String, imdbId: String): TmdbArtwork? {
        val found = runCatching {
            val obj = JSONObject(app.get("$API/find/$imdbId?api_key=$KEY&external_source=imdb_id").text)
            val arr = obj.optJSONArray(if (kind == "tv") "tv_results" else "movie_results")
            arr?.optJSONObject(0)?.optInt("id", 0)?.takeIf { it > 0 }
        }.getOrNull() ?: return null
        return images(kind, found)
    }

    /** Search flow - only reached when no usable id was on the page. */
    private suspend fun artworkBySearch(originalTitle: String, year: Int?, isMovie: Boolean): TmdbArtwork {
        val kind = if (isMovie) "movie" else "tv"
        val title = searchTitle(originalTitle)
        return try {
            val query = java.net.URLEncoder.encode(title, "UTF-8")
            suspend fun exactResults(extra: String): List<TmdbSearchItem> =
                mapper.readValue<TmdbSearchResponse>(app.get("$API/search/$kind?api_key=$KEY&query=$query$extra").text)
                    .results.orEmpty().filter { it.id != null && it.sameName(title) }

            val yearParam = if (isMovie) "primary_release_year" else "first_air_date_year"
            val exact = (year?.let { exactResults("&$yearParam=$it") }.orEmpty())
                .ifEmpty { exactResults("") }
            if (exact.isEmpty()) return TmdbArtwork(null, null, null)

            val match = year?.let { y ->
                exact.firstOrNull { it.year() == y }
                    ?: exact.firstOrNull { it.year()?.let { r -> kotlin.math.abs(r - y) <= 1 } == true }
            } ?: exact.singleOrNull() ?: return TmdbArtwork(null, null, null)

            images(kind, match.id ?: return TmdbArtwork(null, null, null))
                ?: TmdbArtwork(null, null, null)
        } catch (_: Exception) {
            TmdbArtwork(null, null, null)
        }
    }

    /**
     * Artwork for one title: direct id first (TMDB, then IMDb), search only as
     * the fallback. Never throws - a failed TMDB round leaves the response
     * without artwork instead of breaking the page.
     */
    suspend fun artwork(
        tmdbId: Int?,
        imdbId: String?,
        title: String,
        year: Int?,
        isMovie: Boolean
    ): TmdbArtwork {
        val kind = if (isMovie) "movie" else "tv"
        if (tmdbId != null && tmdbId > 0) {
            images(kind, tmdbId)?.let { return it }
        }
        if (!imdbId.isNullOrBlank() && imdbId.startsWith("tt")) {
            findByImdb(kind, imdbId)?.let { return it }
        }
        return artworkBySearch(title, year, isMovie)
    }
}
