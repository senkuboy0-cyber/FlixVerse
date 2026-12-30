package com.moviedokan

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URLEncoder

// ─────────────────────────────────────────────────────────────
// MovieDokan (moviedokan.vip) - WordPress + Dooplay theme with
// the custom DLDokan player/file host.
//
// Data sources (all archive pages are HTML, the REST content field
// does not carry the synopsis / download cards / player markup):
//   Latest Release : /movies/page/N/            (archive HTML)
//   Genre pages    : /genre/<slug>/page/N/      (archive HTML)
//   Search         : /wp-json/wp/v2/movies|tvshows?search=  (REST API, merged)
//   Details        : details HTML page
//
// Series handling:
//   The tvshow page embeds the DLDokan player with one button per episode
//   (button.dldokan-ep: data-ep = stream id, data-label = episode number).
//   The download cards point to /links/<slug> batch pages which resolve to a
//   dldokan /series/<token> page holding one card per episode with explicit
//   "Season N" / "Episode N" tags and a per-episode /file/<token> url.
//   Season number and episode name come from those tags; the episode stream
//   comes from the episode's own iframe and the downloads from the episode's
//   own file token - so the played episode is exactly the selected one.
// ─────────────────────────────────────────────────────────────

data class WpTitle(@JsonProperty("rendered") val rendered: String? = null)

data class WpItem(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("link") val link: String? = null,
    @JsonProperty("title") val title: WpTitle? = null,
    @JsonProperty("fifu_image_url") val poster: String? = null
)

data class MdLinkEntry(
    @JsonProperty("q") val q: String? = null,
    @JsonProperty("lang") val lang: String? = null,
    @JsonProperty("size") val size: String? = null,
    @JsonProperty("slug") val slug: String? = null
)

/** payload carried through newEpisode / newMovieLoadResponse into loadLinks */
data class MdData(
    @JsonProperty("t") val type: String = "movie",           // "movie" | "ep"
    @JsonProperty("post") val post: Int? = null,             // dldokan_play post id
    @JsonProperty("ep") val epId: String? = null,            // stream episode id (dldokan ep param)
    @JsonProperty("s") val season: Int? = null,
    @JsonProperty("n") val num: Int? = null,                 // episode number
    @JsonProperty("player") val player: String? = null,      // iframe url or base
    @JsonProperty("tk") val tokens: Map<String, String> = emptyMap(),  // quality label -> dldokan file token
    @JsonProperty("lnk") val links: List<MdLinkEntry> = emptyList(),
    @JsonProperty("fn") val fileName: String? = null         // file name hint from the series card
)

// ───────────────────────────────────────────────────────────
// Own-extractor dispatch
//
// The extractors this extension ships itself. Their urls are dispatched
// to these instances directly, so they are always resolved by the code
// written for them and never reach the app's shared built-in extractor
// pool. Only hosts this extension has no extractor for fall through to
// loadExtractor (the app's own extractors).
//
// The match runs on the url's authority part (scheme stripped, cut at
// the first path slash, lowercased), so domain rotations and subdomains
// of one family (new6.filepress.lat / xcloud1.space / ...) all route to
// their own extractor while a token appearing only in a path or query
// can never trigger a match.
// ───────────────────────────────────────────────────────────
internal object OwnExtractors {

    // one instance per extractor (family) this extension ships
    private val filepress    = Filepress()
    private val filebee      = Filebee()
    private val buzzHeavier  = BuzzHeavierBase()
    private val vikingFile   = VikingFileBase()
    private val goFile       = GoFileBase()
    private val gdflix       = Gdflix()
    private val xCloud       = XCloudBase()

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
                h.contains("filepress")   -> { filepress.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("filebee")     -> { filebee.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("buzzheavier") -> { buzzHeavier.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("vikingfile") -> { vikingFile.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("gofile")     -> { goFile.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("gdflix")     -> { gdflix.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("xcloud")    -> { xCloud.getUrl(url, referer, subtitleCallback, callback); true }
                else -> loadExtractor(url, referer, subtitleCallback, callback)
            }
        } catch (_: Exception) {
            false
        }
    }
}

class MovieDokanProvider : MainAPI() {
    override var mainUrl = "https://moviedokan.vip"
    override var name = "MovieDokan"
    override var lang = "bn"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val ua = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    )

    // ─────────────────────────────────────────
    // Main page categories
    // ─────────────────────────────────────────
    override val mainPage = mainPageOf(
        "movies" to "Latest Release",
        "genre/bangla" to "Bangle",
        "genre/bangla-dubbed" to "Bangle Dubbed",
        "genre/bangla-movie" to "Bangla Movie",
        "genre/bangla-drama-natok" to "Bangla Drama/Natok",
        "genre/hindi-dubbed" to "Hindi Dubbed",
        "genre/web-series" to "Web Series"
    )

    // ─────────────────────────────────────────
    // Helpers
    // ─────────────────────────────────────────

    private fun typeOfUrl(url: String): TvType {
        return if (url.contains("/tvshows/")) TvType.TvSeries else TvType.Movie
    }

    private fun wpItemToSearch(item: WpItem): SearchResponse? {
        val link = item.link ?: return null
        val title = Jsoup.parse(item.title?.rendered ?: "").text().trim()
        if (title.isBlank()) return null
        val poster = item.poster?.takeIf { it.startsWith("http") }
        return if (typeOfUrl(link) == TvType.TvSeries) {
            newTvSeriesSearchResponse(title, link, TvType.TvSeries) { this.posterUrl = poster }
        } else {
            newMovieSearchResponse(title, link, TvType.Movie) { this.posterUrl = poster }
        }
    }

    private suspend fun fetchWpItems(api: String): List<WpItem> {
        return runCatching {
            app.get(api, headers = ua, timeout = 60).text.let { parseJson<List<WpItem>>(it) }
        }.getOrNull() ?: emptyList()
    }

    private suspend fun wpTotalPages(api: String): Int {
        return runCatching {
            app.get(api, headers = ua, timeout = 60)
                .headers["x-wp-totalpages"]?.toIntOrNull() ?: 1
        }.getOrDefault(1)
    }

    private fun qualityToInt(q: String?): Int {
        if (q == null) return Qualities.Unknown.value
        if (q.contains("4K", true)) return 2160
        return Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE).find(q)
            ?.groupValues?.get(1)?.toIntOrNull() ?: Qualities.Unknown.value
    }

    private fun yearFromTitle(title: String): Int? {
        return Regex("""\((\d{4})\)""").find(title)?.groupValues?.get(1)?.toIntOrNull()
    }

    /** article.item cards: used by the genre archives and the related block */
    private fun parseItemCards(doc: Document, limit: Int = 30): List<SearchResponse> {
        return doc.select("article.item").take(limit).mapNotNull { card ->
            val a = card.selectFirst("h3 a") ?: card.selectFirst("div.poster a") ?: return@mapNotNull null
            val link = a.attr("abs:href").takeIf { it.startsWith("http") } ?: return@mapNotNull null
            val title = a.text().trim().ifBlank {
                card.selectFirst("div.poster img")?.attr("alt")?.trim() ?: return@mapNotNull null
            }
            val poster = card.selectFirst("div.poster img")?.attr("abs:src")
                ?.takeIf { it.startsWith("http") }
            if (typeOfUrl(link) == TvType.TvSeries) {
                newTvSeriesSearchResponse(title, link, TvType.TvSeries) { this.posterUrl = poster }
            } else {
                newMovieSearchResponse(title, link, TvType.Movie) { this.posterUrl = poster }
            }
        }
    }

    /** archive page (latest release + genre): items + whether the next page exists */
    private suspend fun loadArchivePage(path: String, page: Int, name: String): HomePageResponse {
        val base = "$mainUrl/$path"
        val url = if (page <= 1) "$base/" else "$base/page/$page/"
        val doc = app.get(url, headers = ua, timeout = 60).document
        val items = parseItemCards(doc)
        val hasNext = doc.selectFirst(".pagination a[href*=page]") != null &&
            doc.select(".pagination a").any {
                it.attr("abs:href").contains("/page/${page + 1}/")
            }
        return newHomePageResponse(HomePageList(name, items, isHorizontalImages = false), hasNext)
    }

    // ─────────────────────────────────────────
    // MainAPI overrides
    // ─────────────────────────────────────────

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        return loadArchivePage(request.data, page, request.name)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = java.net.URLEncoder.encode(query, "UTF-8")
        val fields = "_fields=id,link,title,fifu_image_url"
        val movies = fetchWpItems("$mainUrl/wp-json/wp/v2/movies?search=$q&per_page=15&$fields")
        val shows = fetchWpItems("$mainUrl/wp-json/wp/v2/tvshows?search=$q&per_page=15&$fields")
        return (movies + shows).mapNotNull { wpItemToSearch(it) }
    }

    // ─────────────────────────────────────────
    // Details page
    // ─────────────────────────────────────────

    /** Synopsis block: real storyline paragraphs only (drop the header and the SEO lines) */
    private fun extractSynopsis(doc: Document): String? {
        val box = doc.selectFirst("div#info div[itemprop=description]") ?: return null
        val paragraphs = box.select("p").map { it.text().trim() }.filter { it.isNotBlank() }
        val body = paragraphs.filter { p ->
            !p.startsWith("Storyline of", true) && !p.startsWith("Download", true)
        }
        return body.joinToString("\n").takeIf { it.isNotBlank() }
    }

    private fun parseDownloadCards(doc: Document): List<MdLinkEntry> {
        return doc.select("tr.download-card").mapNotNull { row ->
            val href = row.selectFirst("a[href*=/links/]")?.attr("abs:href") ?: return@mapNotNull null
            val slug = href.trimEnd('/').substringAfterLast('/')
            MdLinkEntry(
                q = row.selectFirst("strong.qua")?.text()?.trim(),
                lang = row.selectFirst("strong.lan")?.text()?.trim(),
                size = row.selectFirst("strong.siz")?.text()?.trim(),
                slug = slug.takeIf { it.isNotBlank() }
            )
        }.distinctBy { it.slug }
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = app.get(url, headers = ua, timeout = 60).document
        val isSeries = typeOfUrl(url) == TvType.TvSeries

        val title = doc.selectFirst("h1.movie-title")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: throw Exception("MovieDokan: title not found for $url")

        val poster = doc.selectFirst("div.thumbb img")?.attr("abs:src")
            ?.takeIf { it.startsWith("http") }
        val background = doc.selectFirst("div.cover img")?.attr("abs:src")
            ?.takeIf { it.startsWith("http") }
        val plot = extractSynopsis(doc)
        val year = yearFromTitle(title)
        val recommendations = parseItemCards(doc, limit = 12)

        // player iframe: ?dldokan_play={post}&ep={ep}&v={hash}
        val iframeUrl = doc.selectFirst("iframe[src*=dldokan_play]")?.attr("abs:src")
            ?.let { unescapeHtml(it) }
        val postId = iframeUrl?.let {
            Regex("""dldokan_play=(\d+)""").find(it)?.groupValues?.get(1)?.toIntOrNull()
        }

        val cards = parseDownloadCards(doc)

        if (!isSeries) {
            val data = MdData(
                type = "movie",
                post = postId,
                epId = null,
                player = iframeUrl,
                tokens = emptyMap(),
                links = cards
            )
            // Backdrop + logo from TMDB (title cleaned for the query only)
            val tmdb = TmdbHelper.artwork(title, year, isMovie = true)
            return newMovieLoadResponse(title, url, TvType.Movie, mapper.writeValueAsString(data)) {
                this.posterUrl = poster
                this.backgroundPosterUrl = tmdb.backdrop ?: background ?: poster
                this.logoUrl = tmdb.logo
                this.plot = plot
                this.year = year
                this.recommendations = recommendations
            }
        }

        // ── series ──
        // episode buttons of the embedded player
        data class ButtonEp(val epId: String, val label: Int?, val fileName: String?)
        val buttons = doc.select("button.dldokan-ep").map { b ->
            ButtonEp(
                epId = b.attr("data-ep").trim(),
                label = b.attr("data-label").trim().toIntOrNull(),
                fileName = b.attr("title").trim().takeIf { it.isNotBlank() }
            )
        }.filter { it.epId.isNotBlank() }

        // season fallback: the post slug (gopal-bhar-2025-s02)
        val slugSeason = Regex("""-s(\d{1,2})(?:[-/?]|$)""").find(url)
            ?.groupValues?.get(1)?.toIntOrNull()
        val buttonSeason = buttons.firstNotNullOfOrNull { b ->
            b.fileName?.let { Regex("""(?i)\bS(\d{1,2})-?E""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
        }

        // batch download pages -> dldokan /series/<token> cards carry the
        // explicit "Season N" / "Episode N" tags and the per-episode file tokens
        val seriesFiles = mutableListOf<DldokanEpisodeFile>()
        for (slug in cards.mapNotNull { it.slug }.distinct().take(2)) {
            val chain = resolveLinksChain("$mainUrl/links/$slug/") ?: continue
            if (!chain.contains("dldokan")) continue
            runCatching {
                val html = app.get(chain, headers = ua, timeout = 60).text
                seriesFiles.addAll(parseSeriesPage(html))
            }
        }

        // union of stream ids (buttons) and download tokens (series cards) per episode number
        val seasonDefault = buttonSeason ?: slugSeason ?: 1
        val byNum = LinkedHashMap<Int, Triple<String?, MutableMap<String, String>, String?>>()

        for (b in buttons) {
            val num = b.label ?: continue
            val entry = byNum.getOrPut(num) { Triple(null, mutableMapOf(), null) }
            if (entry.first == null) byNum[num] = Triple(b.epId, entry.second, b.fileName)
        }
        for (f in seriesFiles) {
            val num = f.episode ?: continue
            val entry = byNum.getOrPut(num) { Triple(null, mutableMapOf(), null) }
            // token keyed by the quality found in the file name (S02-E05-...-720p.mkv)
            val qLabel = Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE).find(f.fileName)?.value
                ?.lowercase() ?: "file"
            entry.second[qLabel] = f.fileToken
            if (entry.third.isNullOrBlank()) byNum[num] = Triple(entry.first, entry.second, f.fileName)
        }

        val episodes = byNum.map { (num, entry) ->
            val (epId, tokens, fileName) = entry
            val cardSeason = seriesFiles.firstOrNull { it.episode == num }?.season
            val data = MdData(
                type = "ep",
                post = postId,
                epId = epId,
                season = cardSeason ?: seasonDefault,
                num = num,
                // the stream iframe is rebuilt per episode in loadLinks from post+epId,
                // so the page's own iframe (pointing at the active episode) is never reused
                player = null,
                tokens = tokens,
                links = cards,
                fileName = fileName
            )
            newEpisode(mapper.writeValueAsString(data)) {
                this.name = "Episode $num"
                this.episode = num
                this.season = data.season
                this.posterUrl = poster
            }
        }.sortedBy { it.episode }

        // Backdrop + logo from TMDB (title cleaned for the query only)
        val tmdb = TmdbHelper.artwork(title, year, isMovie = false)
        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = tmdb.backdrop ?: background ?: poster
            this.logoUrl = tmdb.logo
            this.plot = plot
            this.year = year
            this.recommendations = recommendations
        }
    }

    // ─────────────────────────────────────────
    // Link loading
    // ─────────────────────────────────────────

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (data.isBlank()) return false
        val payload = runCatching { parseJson<MdData>(data) }.getOrNull() ?: return false

        // 1) player iframe: per-episode HLS sources + subtitles
        val hlsTokens = LinkedHashMap<String, String>()   // quality label -> dldokan token
        // series episodes always get their own iframe built from post + episode id,
        // movies reuse the page iframe (ep=0 = the whole movie)
        val playerUrl = if (payload.type == "ep" && payload.post != null && payload.epId != null) {
            "$mainUrl/?dldokan_play=${payload.post}&ep=${payload.epId}"
        } else {
            payload.player
        }
        if (playerUrl != null) {
            runCatching {
                val html = app.get(playerUrl, headers = ua, referer = mainUrl, timeout = 60).text
                val (sources, subs) = parsePlayerSources(html)

                for (sub in subs) {
                    val src = sub.src?.takeIf { it.startsWith("http") } ?: continue
                    subtitleCallback.invoke(newSubtitleFile(sub.lang ?: sub.label ?: "Subtitle", src))
                }

                for (src in sources) {
                    val qLabel = src.q?.trim().orEmpty().ifBlank { "stream" }
                    val rawUrl = src.url ?: continue
                    val streamUrl = waitForReady(rawUrl) ?: continue
                    callback.invoke(
                        newExtractorLink("MovieDokan", "MovieDokan [$qLabel]", streamUrl, ExtractorLinkType.M3U8) {
                            this.quality = qualityToInt(qLabel)
                        }
                    )
                    // hls.php token == dldokan file token of the same quality
                    Regex("""token=([^&\s"']+)""").find(rawUrl)?.groupValues?.get(1)?.let { tok ->
                        hlsTokens[qLabel] = tok
                    }
                }
            }
        }

        // 2) download sections for every quality token (page tags + stream tokens)
        val jobs = LinkedHashMap<String, Pair<String?, Int>>()  // token -> (hint, quality)
        for ((qLabel, token) in payload.tokens) {
            jobs.putIfAbsent(token, payload.fileName to qualityToInt(qLabel))
        }
        for ((qLabel, token) in hlsTokens) {
            jobs.putIfAbsent(token, payload.fileName to qualityToInt(qLabel))
        }

        // 3) fallback when the iframe gave nothing: walk the /links/ chain —
        //    every chain resolves concurrently, merged back sequentially so
        //    the shared jobs map is never mutated from parallel coroutines
        if (jobs.isEmpty() && payload.links.isNotEmpty()) {
            payload.links.amap { entry ->
                val slug = entry.slug ?: return@amap null
                val q = qualityToInt(entry.q)
                val linksUrl = "$mainUrl/links/$slug/"
                val doc = runCatching { app.get(linksUrl, referer = mainUrl).document }.getOrNull()
                val ticket = doc?.selectFirst("a#link")?.attr("abs:href")
                    ?: doc?.selectFirst("a[href*=linkshield]")?.attr("abs:href")

                // old structure: the ticket goes to fastdokan.top and its views
                // page carries the direct host buttons - no dldokan token exists
                // there. movies only: a series batch ticket has no per-episode
                // mapping, so the buttons would emit the wrong episode
                if (payload.type == "movie" && ticket?.contains("fastdokan", true) == true) {
                    val buttons = fastdokanViews(ticket, linksUrl).orEmpty()
                    buttons.amap { btn ->
                        runCatching { emitFastdokanHost(btn, subtitleCallback, callback) }
                    }
                    return@amap null
                }

                val chain = dldokanChainFrom(ticket, linksUrl) ?: return@amap null
                when {
                    chain.contains("/series/") -> {
                        val files = runCatching { parseSeriesPage(app.get(chain, headers = ua).text) }
                            .getOrDefault(emptyList())
                        val target = files.firstOrNull { it.episode == payload.num }
                            ?: files.firstOrNull()
                        target?.let { Triple(it.fileToken, it.fileName, q) }
                    }
                    chain.contains("/file/") -> {
                        val token = chain.trimEnd('/').substringAfterLast('/')
                        Triple(token, payload.fileName, q)
                    }
                    else -> null
                }
            }.filterNotNull().forEach { (token, name, q) ->
                jobs.putIfAbsent(token, name to q)
            }
        }

        jobs.amap { (token, meta) ->
            emitDldokanFile(token, meta.first, meta.second, subtitleCallback, callback)
        }

        return true
    }
}

/**
 * Backdrop and title logo from TMDB - nothing else comes from TMDB, posters
 * stay from the site and the app title is never altered.
 *
 * Site titles carry upload junk (quality, dub and language markers,
 * season/episode tails), so [searchTitle] strips that for the TMDB query only.
 *
 * Matching rules:
 *   1. name + year first (primary_release_year / first_air_date_year); when
 *      that yields no name match, the search runs again with the name only.
 *   2. name filter (mandatory): a result whose TMDB name is not the cleaned
 *      title is dropped, even when its year matches.
 *   3. among the name matches one result is taken in this order:
 *      exact year -> within +/-1 year -> a single name match regardless of
 *      its year. Otherwise nothing is taken from TMDB.
 *
 * Image language order:
 *   backdrop: no language -> en -> hi -> bn -> any
 *   logo:     en -> no language -> hi -> bn -> any
 */
object TmdbHelper {
    private const val API = "https://api.themoviedb.org/3"
    private const val KEY = "1865f43a0549ca50d341dd9ab8b29f49"
    private const val IMG = "https://image.tmdb.org/t/p/original"

    private val mapper = jacksonObjectMapper().configure(
        DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false
    )

    /** Upload junk that follows the real title. Bare language words are NOT cut
     * (they can be part of a real name); only their marked forms are:
     * "Hindi ORG", "Bengali Dubbed", "Hindi Not Available", "Dual Audio", ... */
    private val junkTail = Regex(
        """\s*[-–]?\s*\b(Full\s*HD|HDTS|HDRip|BluRay|WEB-?DL|WEBRip|HDTC(\s*V\d+)?|HDCam|DVDScr|""" +
            """Bengali\s+Dubbed(\s+Movie)?|Bangla\s+Dubbed(\s+Movie)?|Hindi\s+Dubbed(\s+Movie)?|Dual\s*Audio|""" +
            """(Bengali|Bangla|Hindi|Tamil|Telugu|English|Korean|Chinese|Japanese)\s+(ORG|Dubbed|Not\s+Available)|""" +
            """ORG(\s+(Hindi|Bangla|Bengali|English))?|E-?Subs?|UnCut|Download|\d{3,4}p|4K|x26[45]|H\.?26[45]|HEVC|AAC|MP3|""" +
            """\d{3,4}\s*MB|\d+(\.\d+)?\s*GB|Hindi\s+Not\s+Available|Season\s*\d+|S\d{1,2}(?!\d)|Ep?\s*\d+|Vol\s*\d+)\b.*$""",
        RegexOption.IGNORE_CASE
    )

    private val bracketPart = Regex("""\([^)]*\)|\[[^\]]*\]""")
    private val zeroWidth = Regex("""[\u200b-\u200f\u2060\ufeff]""")
    private val whitespace = Regex("""\s+""")

    private fun collapse(s: String): String =
        s.replace(zeroWidth, "").replace(whitespace, " ").trim()

    /** Title for the TMDB query only; the app keeps showing the original title. */
    fun searchTitle(title: String): String {
        var s = collapse(title)
        // unbalanced open-paren tail, e.g. "WWE Monday Night Raw (14th December"
        val open = s.indexOf('(')
        if (open >= 0 && s.indexOf(')', open) < 0) s = s.substring(0, open)
        // (...) and [...] parts carry the year, quality and episode-range markers
        s = s.replace(bracketPart, " ")
        var prev: String? = null
        while (prev != s) {
            prev = s
            s = junkTail.replace(collapse(s), " ")
        }
        s = collapse(s).trim(' ', '-', '–', '|', ':')
        return s.ifBlank { collapse(title) }
    }

    /** Name comparison: case, whitespace, dash glyphs and quotes are display variants. */
    private fun norm(s: String?): String {
        var t = collapse((s ?: "").lowercase())
        t = t.replace(Regex("[\u2010\u2012\u2013\u2014\u2015\u2212]"), "-")
        t = t.replace(Regex("[\u2018\u2019\u02BC\u201C\u201D\u2032\u2033]"), "'")
        return t
    }

    private fun JsonNode.nonNullText(key: String): String? =
        this[key]?.takeIf { !it.isNull }?.asText()?.takeIf { it.isNotBlank() }

    /** Year of release_date / first_air_date ("2024-05-09" -> 2024). */
    private fun JsonNode.tmdbYear(): Int? =
        (nonNullText("release_date") ?: nonNullText("first_air_date"))
            ?.takeIf { it.length >= 4 }?.substring(0, 4)?.toIntOrNull()

    private fun JsonNode.matchesName(title: String): Boolean {
        val target = norm(title)
        return listOf("title", "name", "original_title", "original_name")
            .any { norm(nonNullText(it)) == target }
    }

    /**
     * Backdrop and logo for one title, or nulls when TMDB has no exact-name
     * match. Nothing else is taken from TMDB.
     */
    suspend fun artwork(originalTitle: String, year: Int?, isMovie: Boolean): TmdbArtwork {
        val kind = if (isMovie) "movie" else "tv"
        val title = searchTitle(originalTitle)
        return try {
            val query = URLEncoder.encode(title, "UTF-8")

            suspend fun namedResults(extra: String): List<JsonNode> =
                runCatching {
                    mapper.readTree(app.get("$API/search/$kind?api_key=$KEY&query=$query$extra").text)
                }.getOrNull()?.get("results")?.toList().orEmpty()
                    .filter { !it["id"].isNull && it.matchesName(title) }

            // 1. name + year first, then name only
            val yearParam = if (isMovie) "primary_release_year" else "first_air_date_year"
            val named = (year?.let { namedResults("&$yearParam=$it") }.orEmpty())
                .ifEmpty { namedResults("") }
            if (named.isEmpty()) return TmdbArtwork(null, null)

            // 3. exact year -> +/-1 year -> a single name match -> nothing
            val match = year?.let { y ->
                named.firstOrNull { it.tmdbYear() == y }
                    ?: named.firstOrNull { it.tmdbYear()?.let { r -> kotlin.math.abs(r - y) <= 1 } == true }
            } ?: named.singleOrNull() ?: return TmdbArtwork(null, null)

            val images = runCatching {
                mapper.readTree(app.get("$API/$kind/${match["id"].asText()}/images?api_key=$KEY").text)
            }.getOrNull()

            fun image(list: String, order: List<String?>): String? {
                val items = images?.get(list)?.toList().orEmpty().filter { item ->
                    val path = item.nonNullText("file_path")
                    path != null && !path.endsWith(".svg", true)
                }
                // "xx" and blank mark the same thing as null: no language
                fun lang(item: JsonNode): String? =
                    item.nonNullText("iso_639_1")?.takeIf { it != "xx" }
                val picked = order.firstNotNullOfOrNull { wanted ->
                    items.firstOrNull { lang(it) == wanted }
                } ?: items.firstOrNull()
                return picked?.nonNullText("file_path")?.let { "$IMG$it" }
            }

            TmdbArtwork(
                backdrop = image("backdrops", listOf(null, "en", "hi", "bn")),
                logo = image("logos", listOf("en", null, "hi", "bn"))
            )
        } catch (_: Exception) {
            TmdbArtwork(null, null)
        }
    }
}

/** Only backdrop and title logo - nothing else comes from TMDB. */
data class TmdbArtwork(
    val backdrop: String?,
    val logo: String?,
)
