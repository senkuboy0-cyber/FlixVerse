package com.cinevood

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import org.jsoup.nodes.Element

/**
 * One playable file entry: a download variant (one quality of a movie, or one
 * episode of one quality on a series pack) or a watch-online stream.
 */
data class CvFile(
    val name: String = "",
    val size: String? = null,
    val links: List<String> = emptyList()
)

/**
 * CineVood provider.
 *
 * Site facts (verified against the live pages):
 * - WordPress + Rank Math; every page is static HTML behind an intermittent
 *   Cloudflare wall (cookie + referer retry, CloudflareKiller fallback).
 * - Home / category / search lists: article.latestPost cards (the Trending
 *   slider uses a.cinevood-featured-card and must NOT leak into the list).
 * - Pagination: /page/N/ on every section.
 * - Movie pages have a .cv-movie-box info card (clean title h3, Runtime row,
 *   IMDb badge with id + rating) plus ld+json blocks with the real plot.
 * - Download sections: one <h6> per quality carrying the file name + size,
 *   followed by maxbutton anchors (HubCloud v2, gdflix, FilePress, drivehub,
 *   OxxFile single /s/ or pack /p/).
 * - Series pages: same h6 pattern but the buttons are OxxFile /p/ packs; the
 *   pack API hands out every episode of that quality with all its hosts.
 *   A "Watch Online" h6 carries per-episode buttons (Ep 01, ...).
 * - Watch iframes: vidara / vinovo / strmup embeds.
 * - Dead hosts seen in the wild: hubcloud.foo -> hubcloud.mov,
 *   new2.filepress.cloud -> new6.filepress.lat (fixed before dispatch).
 */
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
// of one family all route to their own extractor while a token appearing
// only in a path or query can never trigger a match.
// ───────────────────────────────────────────────────────────
internal object OwnExtractors {

    // one instance per extractor (family) this extension ships
    private val hubCloud   = HubCloud()
    private val gdflix     = Gdflix()
    private val filepress = Filepress()
    private val filebee   = Filebee()
    private val oxxFile    = OxxFile()
    private val driveHub   = DriveHub()
    private val vikingFile = VikingFile()
    private val vidara    = Vidara()
    private val strmUp    = StrmUp()
    private val vinovo    = Vinovo()
    private val dood      = Dood()
    private val d000d     = D000d()
    private val dooood    = Dooood()
    private val ds2Play   = Ds2Play()
    private val streamWish = StreamWish()
    private val embedWish = EmbedWish()
    private val wishOnly  = WishOnly()
    private val awish     = Awish()
    private val vidWish   = VidWish()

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
                h.contains("hubcloud")   -> { hubCloud.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("gdflix")     -> { gdflix.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("filepress") -> { filepress.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("filebee")   -> { filebee.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("oxxfile")    -> { oxxFile.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("drivehub")   -> { driveHub.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("vikingfile") -> { vikingFile.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("vidara")    -> { vidara.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("strmup")    -> { strmUp.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("vinovo")    -> { vinovo.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("dooood")    -> { dooood.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("d000d")     -> { d000d.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("ds2play")   -> { ds2Play.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("dood")      -> { dood.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("streamwish") -> { streamWish.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("embedwish") -> { embedWish.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("wishonly")  -> { wishOnly.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("awish")     -> { awish.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("vidwish")   -> { vidWish.getUrl(url, referer, subtitleCallback, callback); true }
                else -> loadExtractor(url, referer, subtitleCallback, callback)
            }
        } catch (_: Exception) {
            false
        }
    }
}

class CineVoodProvider : MainAPI() {
    override var mainUrl = "https://new4.cinevood.plus"
    override var name = "CineVood"
    override var lang = "hi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "" to "Latest Release",
        "bollywood/" to "Bollywood",
        "hindi-dubbed/hollywood-dubbed/" to "Hollywood",
        "web-series/" to "Web Series"
    )

    // ───────────────────────── fetch with the Cloudflare retry ─────────────────────────

    /**
     * The Cloudflare wall is intermittent: the first plain GET usually passes
     * with the shared cookies; a challenge answer goes through CloudflareKiller
     * (its clearance cookie lands in the shared cookie jar, so later requests
     * pass without solving again).
     *
     * No custom User-Agent header here on purpose: Cloudflare ties the
     * clearance cookie to the user agent it was issued for, and the solver
     * WebView uses the app default UA - overriding it would re-trigger the
     * slow WebView solve on every single page load.
     */
    private suspend fun get(url: String, referer: String? = null): org.jsoup.nodes.Document {
        val headers = referer?.let { mapOf("Referer" to it) } ?: emptyMap()
        val first = runCatching { app.get(url, headers = headers) }.getOrNull()
        if (first != null && first.isSuccessful && !first.text.contains("Just a moment")) {
            return first.document
        }
        return app.get(url, headers = headers, interceptor = CloudflareKiller(), referer = referer).document
    }

    /** the same retry for JSON endpoints (the search proxy) */
    private suspend fun getText(url: String, referer: String? = null): String {
        val headers = referer?.let { mapOf("Referer" to it) } ?: emptyMap()
        val first = runCatching { app.get(url, headers = headers) }.getOrNull()
        if (first != null && first.isSuccessful && !first.text.contains("Just a moment")) {
            return first.text
        }
        return app.get(url, headers = headers, interceptor = CloudflareKiller(), referer = referer).text
    }

    // ───────────────────────── Home / Search ─────────────────────────

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = if (request.data.isBlank()) mainUrl else "$mainUrl/${request.data.trimStart('/')}"
        val url = if (page <= 1) "$base/" else "$base/page/$page/"
        val doc = get(url, referer = "$mainUrl/")

        // article.latestPost only: the Trending slider (a.cinevood-featured-card)
        // is a separate block and must not mix into the Latest Release list.
        val items = doc.select("article.latestPost").mapNotNull { it.toSearch() }.distinctBy { it.url }
        val hasMore = items.isNotEmpty() && doc.select("nav.pagination a.next.page-numbers").any()
        return newHomePageResponse(HomePageList(request.name, items), hasMore)
    }

    /**
     * The site's search runs on a separate JSON proxy (search.php, the api
     * behind its own search page) - WordPress' ?s= query is dead here (the
     * CDN answers the blog index for it), so it must never be used.
     * Answer shape: {found: N, hits: [{document: {post_title, permalink,
     * post_thumbnail}}]} with 18 hits per page.
     */
    override suspend fun search(query: String, page: Int): SearchResponseList {
        val q = java.net.URLEncoder.encode(query, "UTF-8")
        val pageNum = page.coerceAtLeast(1)
        val text = getText("$mainUrl/search.php?q=$q&page=$pageNum", referer = "$mainUrl/search.html")

        val items = mutableListOf<SearchResponse>()
        val root = runCatching { org.json.JSONObject(text) }.getOrNull()
        val hits = root?.optJSONArray("hits")
        if (hits != null) {
            for (i in 0 until hits.length()) {
                val doc = hits.optJSONObject(i)?.optJSONObject("document") ?: continue
                val path = doc.optString("permalink").trim().takeIf { it.isNotBlank() } ?: continue
                val href = if (path.startsWith("http")) path
                else "$mainUrl${if (path.startsWith("/")) path else "/$path"}"
                val title = doc.optString("post_title").trim().ifBlank { path }
                val poster = doc.optString("post_thumbnail").trim().takeIf { it.startsWith("http") }
                items.add(
                    if (isSeriesUrl(href)) {
                        newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                            this.posterUrl = poster
                        }
                    } else {
                        newMovieSearchResponse(title, href, TvType.Movie) {
                            this.posterUrl = poster
                        }
                    }
                )
            }
        }
        val found = root?.optLong("found", 0L) ?: 0L
        val hasMore = found > pageNum.toLong() * 18
        return newSearchResponseList(items, hasMore)
    }

    /**
     * One list card. The h2.front-view-title anchor carries the url + the full
     * page title; the thumbnail img carries the poster.
     */
    private fun org.jsoup.nodes.Element.toSearch(): SearchResponse? {
        val titleA = selectFirst("h2.front-view-title a[href]") ?: selectFirst("a[href]")
        val href = titleA?.attr("abs:href")?.takeIf { it.startsWith("http") } ?: return null
        val fullTitle = titleA.attr("title").ifBlank { titleA.text() }.trim()
        val poster = selectFirst("img")?.attr("abs:src")?.ifBlank { null }
        return if (isSeriesUrl(href)) {
            newTvSeriesSearchResponse(fullTitle, href, TvType.TvSeries) {
                this.posterUrl = poster
            }
        } else {
            newMovieSearchResponse(fullTitle, href, TvType.Movie) {
                this.posterUrl = poster
            }
        }
    }

    /** the slugs mark series posts with -s01- style segments */
    private fun isSeriesUrl(url: String): Boolean =
        Regex("""/-s0*\d+-""").containsMatchIn(url.substringAfterLast("/"))

    // ───────────────────────── Details ─────────────────────────

    override suspend fun load(url: String): LoadResponse {
        val doc = get(url, referer = "$mainUrl/")
        val html = doc.toString()

        // ---- info card / metadata (movie pages; series pages can skip it) ----
        val box = doc.selectFirst("div.cv-movie-box")

        // Title (clean): the info card h3 first; fallback <h1>/<title>/og:title
        val boxTitle = box?.selectFirst(".cv-movie-title")?.text()?.trim()?.ifBlank { null }
        val pageTitle = doc.selectFirst("h1")?.text()?.trim()?.ifBlank { null }
            ?: doc.selectFirst("title")?.text()?.trim()?.ifBlank { null }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()?.ifBlank { null }
        val displayTitle = boxTitle ?: pageTitle ?: url

        // year: (...) in the page title first, then the Release Date row / ld+json
        val year = Regex("""\((\d{4})\)""").find(pageTitle ?: "")?.groupValues?.get(1)?.toIntOrNull()
            ?: infoRow(doc, "Release Date")?.let { Regex("""(19\d{2}|20\d{2})""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
            ?: ldJsonBlocks(html).firstNotNullOfOrNull { ld ->
                (ld["datePublished"] as? String)?.take(4)?.toIntOrNull()
            }

        // rating: IMDb badge "★ 6.8 / 10" (its href also carries the IMDb id)
        val imdbBadge = doc.selectFirst(".cv-movie-badge-imdb")
        val score = Regex("""([\d.]+)\s*/\s*10""").find(imdbBadge?.text() ?: "")?.groupValues?.get(1)?.toFloatOrNull()
        val imdbId = imdbBadge?.attr("abs:href")?.let { Regex("""/(tt\d+)""").find(it)?.groupValues?.get(1) }
            ?: doc.select("a[href]").firstOrNull {
                it.attr("abs:href").contains("imdb.com/title/", true)
            }?.attr("abs:href")?.let { Regex("""/(tt\d+)""").find(it)?.groupValues?.get(1) }

        // plot: the ld+json Movie block carries the real story text; the
        // meta description is a generic SEO line and only a fallback
        val ldPlot = ldJsonBlocks(html).firstNotNullOfOrNull { ld ->
            (ld["description"] as? String)?.trim()?.takeIf { it.length > 20 }
        }
        val rowPlot = infoRow(doc, "Plot Summary")?.trim()?.takeIf { it.length > 20 }
        val plot = ldPlot ?: rowPlot ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim()

        val poster = box?.selectFirst("img")?.attr("abs:src")?.ifBlank { null }
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")?.ifBlank { null }

        // runtime row "3h 17m" -> minutes
        val runtime = infoRow(doc, "Runtime")?.let { parseRuntime(it) }

        // ---- download + watch sections ----
        val sections = parseSections(doc)

        // oxxfile packs in parallel: pack url -> item list
        val packCodes = sections.flatMap { it.oxxPacks }.distinct()
        val packMap: Map<String, List<OxxPack.Item>> = if (packCodes.isEmpty()) emptyMap()
        else packCodes.amap { code ->
            code to (runCatching { OxxPack.fetch(code) }.getOrNull() ?: emptyList())
        }.toMap()
        val packItems = packMap.values.flatten()

        val watchEps = sections.flatMap { it.watchLinks }

        // series detection: slug, a season/episode marker in any pack file
        // name, or per-episode watch buttons
        val isSeries = isSeriesUrl(url) ||
            packItems.any { sxxEyy(it.file_name) != null } ||
            watchEps.any { (label, _) -> Regex("""(?i)\bep(?:isode)?\s*\d+""").containsMatchIn(label) }

        // ---- TMDB ----
        val kind = if (isSeries) "tv" else "movie"
        val tmdb = CineTmdb.match(displayTitle, year, imdbId, kind)
        val contentRating = tmdb?.id?.let { CineTmdb.ageRating(it, isSeries) }

        val episodes = if (isSeries) buildEpisodes(
            url, sections, packMap, watchEps, tmdb
        ) else null

        return if (isSeries && !episodes.isNullOrEmpty()) {
            newTvSeriesLoadResponse(displayTitle, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster ?: tmdb?.poster
                this.backgroundPosterUrl = tmdb?.backdrop
                this.logoUrl = tmdb?.logo
                this.year = year
                this.plot = plot
                this.score = score?.let { Score.from10(it.toDouble()) }
                this.duration = runtime
                this.contentRating = contentRating
            }
        } else {
            // movie layout (or a series page without any episode info, so the
            // links stay reachable as plain files)
            val files = buildMovieFiles(doc, sections, packMap)
            newMovieLoadResponse(displayTitle, url, TvType.Movie, files.toJson()) {
                this.posterUrl = poster ?: tmdb?.poster
                this.backgroundPosterUrl = tmdb?.backdrop
                this.logoUrl = tmdb?.logo
                this.year = year
                this.plot = plot
                this.score = score?.let { Score.from10(it.toDouble()) }
                this.duration = runtime
                this.contentRating = contentRating
            }
        }
    }

    /** one row of the .cv-movie-info card by its bold label */
    private fun infoRow(doc: org.jsoup.nodes.Document, label: String): String? =
        doc.select("div.cv-movie-row").firstOrNull {
            it.selectFirst("strong")?.text()?.contains(label, true) == true
        }?.text()?.substringAfter(':')?.trim()?.ifBlank { null }

    /** "3h 17m" / "1h" / "97 min" -> minutes */
    private fun parseRuntime(text: String): Int? {
        var minutes = 0
        Regex("""(\d+)\s*h""", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)?.toIntOrNull()?.let { minutes += it * 60 }
        Regex("""(\d+)\s*m""", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)?.toIntOrNull()?.let { minutes += it }
        if (minutes == 0) Regex("""(\d+)\s*min""", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)?.toIntOrNull()?.let { minutes = it }
        return minutes.takeIf { it > 0 }
    }

    /** SxxEyy of a release file name, e.g. "Show.S01E07.Title.1080p..." */
    private fun sxxEyy(name: String): Pair<Int, Int>? {
        val m = Regex("""[.\s_(-][sS](\d{1,2})[eE](\d{1,3})\b""").find(name) ?: return null
        val season = m.groupValues[1].toIntOrNull() ?: return null
        val ep = m.groupValues[2].toIntOrNull() ?: return null
        return season to ep
    }

    // ───────────────────────── h6 download sections ─────────────────────────

    /**
     * One <h6> block of the download area: the heading carries the file name
     * (+ size), the following sibling anchors (until the next heading/hr)
     * carry the host buttons. Buttons come in three shapes:
     * - host links (hubcloud/gdflix/filepress/drivehub/oxxfile single),
     * - oxxfile pack links (all episodes of this quality),
     * - watch links (Ep NN of the Watch Online section, or iframes).
     */
    data class H6Section(
        val fileName: String,
        val size: String?,
        val hosts: MutableList<String>,
        val oxxPacks: MutableList<String>,
        val watchLinks: MutableList<Pair<String, String>> // label, url
    )

    private fun parseSections(doc: org.jsoup.nodes.Document): List<H6Section> {
        val out = mutableListOf<H6Section>()
        for (h6 in doc.select("h6")) {
            val headText = h6.text().trim()
            val section = H6Section(
                fileName = headText.substringBefore("[").trim().ifBlank { headText },
                size = Regex("""\[(.+?)\]""").find(headText)?.groupValues?.get(1)?.trim()
                    ?: Regex("""[-–]\s*([\d.]+\s*(?:GB|MB))\s*$""", RegexOption.IGNORE_CASE).find(headText)?.groupValues?.get(1)?.trim(),
                hosts = mutableListOf(), oxxPacks = mutableListOf(), watchLinks = mutableListOf()
            )
            var el: Element? = h6.nextElementSibling()
            val isWatchHeading = headText.contains("Watch Online", true) ||
                (headText.contains("Watch", true) && !headText.contains("Download", true))
            while (el != null) {
                val tag = el.tagName()
                if (tag == "h1" || tag == "h2" || tag == "h3" || tag == "h4" || tag == "h5" || tag == "h6" || tag == "hr") break
                for (a in el.select("a[href]")) {
                    val href = a.attr("abs:href").takeIf { it.startsWith("http") } ?: continue
                    val text = a.text().trim()
                    when {
                        // sample clips are not the movie
                        text.startsWith("sample", true) -> {}

                        // oxxfile pack: every episode of this quality
                        href.contains("oxxfile", true) && href.contains("/p/", true) ->
                            section.oxxPacks.add(href)

                        // watch-online buttons (Vidara / Vinovo / StrmUp / others
                        // under a Watch Online heading)
                        isWatchHeading || href.contains("strmup", true) ||
                            href.contains("vidara", true) || href.contains("vinovo", true) ->
                            section.watchLinks.add(text to href)

                        // everything else is a download host link
                        else -> section.hosts.add(href)
                    }
                }
                el = el.nextElementSibling()
            }
            if (section.hosts.isNotEmpty() || section.oxxPacks.isNotEmpty() || section.watchLinks.isNotEmpty()) {
                out.add(section)
            }
        }
        return out
    }

    // ───────────────────────── movie file list ─────────────────────────

    private fun buildMovieFiles(
        doc: org.jsoup.nodes.Document,
        sections: List<H6Section>,
        packMap: Map<String, List<OxxPack.Item>>
    ): List<CvFile> {
        val files = mutableListOf<CvFile>()

        // watch iframes embedded at the top of the page
        doc.select("iframe[src]").map { it.attr("abs:src") }
            .filter { it.startsWith("http") }
            .filter { Regex("""(?i)vidara|vinovo|strmup""").containsMatchIn(it) }
            .distinct()
            .forEach { files.add(CvFile("Watch Online", links = listOf(fixHosts(it)))) }

        for (s in sections) {
            // watch links (Watch Online section buttons)
            s.watchLinks.forEach { (_, link) ->
                if (files.none { it.links.contains(link) }) {
                    files.add(CvFile("Watch Online", links = listOf(fixHosts(link))))
                }
            }
            // download hosts of this quality
            if (s.hosts.isNotEmpty()) {
                files.add(CvFile(s.fileName.trim(), s.size, s.hosts.map { fixHosts(it) }.distinct()))
            }
            // oxxfile packs of this quality (each item = one file)
            s.oxxPacks.forEach { pack ->
                packMap[pack].orEmpty().forEach { item ->
                    files.add(
                        CvFile(
                            item.file_name.ifBlank { s.fileName },
                            humanSize(item.file_size),
                            item.allLinks().map { fixHosts(it) }.distinct()
                        )
                    )
                }
            }
        }
        return files
    }

    // ───────────────────────── series episodes ─────────────────────────

    private suspend fun buildEpisodes(
        url: String,
        sections: List<H6Section>,
        packMap: Map<String, List<OxxPack.Item>>,
        watchEps: List<Pair<String, String>>,
        tmdb: TmdbArt?
    ): List<Episode>? {
        // season from the slug / title (fallback when items carry none)
        val pageSeason = Regex("""/-s0*(\d+)-""").find(url)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("""[.\s_(-][sS](\d{1,2})\b""").find(sections.firstOrNull()?.fileName ?: "")?.groupValues?.get(1)?.toIntOrNull()
            ?: 1

        // (season, episode) -> every quality file of that episode
        val epFiles = LinkedHashMap<Pair<Int, Int>, MutableList<CvFile>>()
        val epTitles = HashMap<Pair<Int, Int>, String>()

        // 1) oxxfile packs: every item is one episode of one quality, all hosts
        for (item in packMap.values.flatten()) {
            val key = sxxEyy(item.file_name) ?: continue
            epFiles.getOrPut(key) { mutableListOf() }.add(
                CvFile(item.file_name.trim(), humanSize(item.file_size), item.allLinks().map { fixHosts(it) }.distinct())
            )
            episodeName(item.file_name)?.let { epTitles.putIfAbsent(key, it) }
        }

        // 2) watch-online buttons "Ep 01" -> one watch stream per episode
        for ((label, link) in watchEps) {
            val ep = Regex("""(?i)ep(?:isode)?\s*0*(\d+)""").find(label)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            epFiles.getOrPut(pageSeason to ep) { mutableListOf() }
                .add(CvFile("Watch Online", links = listOf(fixHosts(link))))
        }

        // 3) single-file host buttons on a series page that carries none of the
        //    patterns above stay reachable on episode 1 (rare layout)
        for (s in sections) {
            if (s.hosts.isEmpty() || s.oxxPacks.isNotEmpty()) continue
            epFiles.getOrPut(pageSeason to 1) { mutableListOf() }
                .add(CvFile(s.fileName.trim(), s.size, s.hosts.map { fixHosts(it) }.distinct()))
        }

        if (epFiles.isEmpty()) return null

        // TMDB episode metadata per season, matched by episode_number
        val tmdbEps: Map<Int, Map<Int, TmdbEpisodeMeta>> = tmdb?.id?.let { id ->
            epFiles.keys.map { it.first }.distinct()
                .amap { s -> s to CineTmdb.episodes(id, s) }
                .toMap()
        } ?: emptyMap()

        return epFiles.entries
            .sortedWith(compareBy({ it.key.first }, { it.key.second }))
            .map { (key, list) ->
                val meta = tmdbEps[key.first]?.get(key.second)
                newEpisode(list.toJson()) {
                    this.season = key.first
                    this.episode = key.second
                    this.name = meta?.name ?: epTitles[key]
                    this.description = meta?.description
                    this.posterUrl = meta?.still
                }
            }
    }

    /** "Show.S01E07.The.Title.1080p..." -> "The Title" */
    private fun episodeName(fileName: String): String? {
        val m = Regex("""[sS]\d{1,2}[eE]\d{1,3}[.\s_-]+(.+?)[.\s_]+(?:2160p|1440p|1080p|720p|576p|480p|4K)""", RegexOption.IGNORE_CASE)
            .find(fileName) ?: return null
        return m.groupValues[1].replace('.', ' ').replace('_', ' ').trim().ifBlank { null }
    }

    private fun humanSize(bytes: Long?): String? = when {
        bytes == null || bytes <= 0 -> null
        bytes >= 1L shl 30 -> "%.2f GB".format(bytes / 1073741824.0)
        else -> "%.1f MB".format(bytes / 1048576.0)
    }

    // ───────────────────────── dead-host fixes ─────────────────────────

    /**
     * hubcloud.foo and new2.filepress.cloud no longer resolve in DNS: the same
     * platform lives on hubcloud.mov / new6.filepress.lat, so only the host is
     * swapped and the path kept.
     */
    private fun fixHosts(url: String): String = when {
        Regex("""(?i)https?://hubcloud\.foo/""").containsMatchIn(url) ->
            url.replaceFirst(Regex("""(?i)https?://hubcloud\.foo/"""), "https://hubcloud.mov/")
        Regex("""(?i)https?://new2\.filepress\.cloud/""").containsMatchIn(url) ->
            url.replaceFirst(Regex("""(?i)https?://new2\.filepress\.cloud/"""), "https://new6.filepress.lat/")
        else -> url
    }

    // ───────────────────────── links ─────────────────────────

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val files = parseJson<List<CvFile>>(data)
        val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())
        files.amap { file ->
            for (link in file.links.distinct()) {
                if (!seenUrls.add(link)) continue
                // each dispatch resolves one host page -> direct stream
                // through the own-extractor dispatch: hosts this plugin
                // has an extractor for resolve there, every other host
                // goes to the app's built-in extractors
                runCatching {
                    OwnExtractors.invoke(link, mainUrl, subtitleCallback, callback)
                }
            }
        }
        return true
    }

    // ───────────────────────── ld+json helper ─────────────────────────

    private val jsonMapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    private fun ldJsonBlocks(html: String): List<Map<String, Any?>> =
        Regex("""<script type="application/ld\+json"[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(html)
            .mapNotNull { m ->
                runCatching { jsonMapper.readValue<Map<String, Any?>>(m.groupValues[1]) }.getOrNull()
            }
            .toList()
}

// ═══════════════════════════ OxxFile pack API ═══════════════════════════

/**
 * OxxFile packs: https://<host>/p/<code> pages hold every episode of one
 * quality. GET /api/packs/<code>/ answers the item list straight away, every
 * item carrying all its host links - no generation needed.
 */
object OxxPack {
    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    data class Item(
        val file_name: String = "",
        val file_size: Long? = null,
        val drive_links: String? = null,   // json array string
        val gdtot_link: String? = null,
        val hubcloud_link: String? = null,
        val filepress_link: String? = null,
        val viking_link: String? = null,
        val multiup_link: String? = null
    )

    /** pack url -> items (empty list on any failure) */
    suspend fun fetch(packUrl: String): List<Item>? {
        return runCatching {
            val host = Regex("""(https?://[^/]+)""").find(packUrl)?.groupValues?.get(1) ?: return null
            val code = Regex("""/p/([A-Za-z0-9]+)""").find(packUrl)?.groupValues?.get(1) ?: return null
            val res = app.get("$host/api/packs/$code/", headers = mapOf("Accept" to "application/json"))
            val root = mapper.readTree(res.text)
            val items = root.get("pack")?.get("items") ?: return null
            mapper.readValue<List<Item>>(items.toString())
        }.getOrNull()
    }
}

/** every playable host link of an oxxfile pack item */
fun OxxPack.Item.allLinks(): List<String> {
    val out = mutableListOf<String>()
    hubcloud_link?.takeIf { it.startsWith("http") }?.let { out.add(it) }
    filepress_link?.takeIf { it.startsWith("http") }?.let { out.add(it) }
    viking_link?.takeIf { it.startsWith("http") }?.let { out.add(it) }
    gdtot_link?.takeIf { it.startsWith("http") }?.let { out.add(it) }
    multiup_link?.takeIf { it.startsWith("http") }?.let { out.add(it) }
    drive_links?.let { raw ->
        runCatching {
            val arr = org.json.JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                o.optString("webViewLink").takeIf { it.startsWith("http") }?.let { out.add(it) }
            }
        }
    }
    return out.distinct()
}

// ═══════════════════════════ TMDB ═══════════════════════════

data class TmdbArt(
    val id: Int?,
    val poster: String?,
    val backdrop: String?,
    val logo: String?
)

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
    val posters: List<TmdbImageItem>? = null,
    val backdrops: List<TmdbImageItem>? = null,
    val logos: List<TmdbImageItem>? = null
)

data class TmdbImageItem(
    @JsonProperty("file_path") val filePath: String? = null,
    @JsonProperty("iso_639_1") val iso6391: String? = null
)

data class TmdbFindResponse(
    @JsonProperty("movie_results") val movieResults: List<TmdbSearchItem>? = null,
    @JsonProperty("tv_results") val tvResults: List<TmdbSearchItem>? = null
)

data class TmdbEpisodeMeta(
    val name: String?,
    val description: String?,
    val still: String?
)

/**
 * TMDB for CineVood, following the strict match rules:
 * - the app title never changes; the title is cleaned for search only
 * - IMDb id (when the page has one) goes through /find directly
 * - search with year first, then without; only exact-name results survive
 *   (title or original title, case ignored)
 * - final pick: exact year, else +-1, else the single exact-name result,
 *   else nothing
 * - backdrops: no language -> en -> hi -> bn -> any; logos: en -> no language
 *   -> hi -> bn -> any; svg never
 * - age rating for the details page: release_dates (movies) / content_ratings
 *   (series), US first, then IN, then any country
 * - episode metadata comes from /tv/{id}/season/{n} matched by episode_number
 */
object CineTmdb {
    private const val API = "https://api.themoviedb.org/3"
    private const val KEY = "1865f43a0549ca50d341dd9ab8b29f49"
    private const val IMG = "https://image.tmdb.org/t/p/original"

    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    /** release tag words cut from the TMDB search title (whole words only) */
    private val TAGS = setOf(
        // resolution / bit depth / range
        "4k", "2k", "2160p", "1440p", "1080p", "720p", "576p", "480p", "360p", "240p",
        "10bit", "8bit", "hdr", "hdr10", "dv", "dvhdr10", "sdr", "hd",
        // codec / audio
        "x264", "x265", "h264", "h.264", "h265", "h.265", "hevc", "avc", "av1",
        "aac", "aac2.0", "aac5.1", "he-aac", "ddp", "ddp2.0", "ddp5.1", "dd", "dd5.1",
        "dd2.0", "eac3", "eac", "ac3", "dts", "2.0", "5.1", "7.1", "2ch", "6ch",
        // source / site
        "web-dl", "webdl", "webrip", "blu-ray", "bluray", "brrip", "bdrip", "hdrip",
        "hdcam", "camrip", "cam", "hdts", "hdtc", "hdtv-dl", "hdtv", "dvdscr", "predvd",
        "hq", "s-print", "amzn", "nf", "zee5", "jiohotstar", "hotstar", "sonyliv",
        "ullu", "aha", "hbo", "hmax", "mxplayer", "snxt", "atvp", "appletv+", "repack",
        // language / tracks / subtitle
        "hindi", "hin", "english", "eng", "multi", "dual", "audio", "tamil", "telugu",
        "malayalam", "kannada", "marathi", "punjabi", "bengali", "gujarati", "urdu",
        "spanish", "korean", "chinese", "japanese", "thai", "es", "en", "ta", "te",
        "ml", "kn", "hi", "mr", "pa", "bn", "gu", "ur", "vo", "org", "orginal",
        "sub", "subs", "esub", "msub", "hc", "hc-esub", "cinevood", "uncut", "proper"
    )

    private fun norm(s: String?) = s?.trim()?.replace(Regex("\\s+"), " ")?.lowercase()

    private fun TmdbSearchItem.year(): Int? = (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull()

    private fun TmdbSearchItem.sameName(title: String): Boolean {
        val t = norm(title) ?: return false
        return listOf(title ?: name, originalTitle, originalName).any { norm(it) == t }
    }

    /**
     * Title clean for the TMDB search only:
     * - (...) and [...] removed, the part after | cut
     * - a season marker (Season 2 / S02) and everything after it cut
     * - everything from the first quality/source/codec/audio/language tag
     *   word cut (whole words only, never a name part)
     */
    fun searchTitle(raw: String): String {
        var t = raw
            .replace(Regex("""\([^)]*\)"""), " ")
            .replace(Regex("""\[[^\]]*\]"""), " ")
        t = t.substringBefore("|")
        Regex("""(?i)\bseason\s*\d+""").find(t)?.let { t = t.substring(0, it.range.first) }
        Regex("""(?i)\b[sS]\d{1,2}\b""").find(t)?.let { m ->
            if (m.range.first == 0 || !t[m.range.first - 1].isLetterOrDigit()) t = t.substring(0, m.range.first)
        }
        // first release-tag word and everything after it. Compound tokens like
        // "NF.WEB-DL" count when every dot-separated part is a tag.
        val words = t.split(Regex("""[\s+,·]+"""))
        val cut = words.indexOfFirst { word ->
            val w = word.trim('.', '-').lowercase()
            if (w.isEmpty()) false
            else if (w in TAGS) true
            else w.split('.').let { parts -> parts.isNotEmpty() && parts.all { it in TAGS } }
        }
        if (cut > 0) t = words.subList(0, cut).joinToString(" ")
        return t.replace(Regex("""\s+"""), " ").trim(' ', '-', '_', '.', '|').ifBlank { raw }
    }

    private suspend inline fun <reified T> getJson(url: String): T =
        mapper.readValue(app.get(url).text)

    /** full TMDB match: id, poster, backdrop, logo */
    suspend fun match(rawTitle: String, year: Int?, imdbId: String?, kind: String): TmdbArt? {
        return try {
            var match: TmdbSearchItem? = null

            // 1) IMDb id -> /find (no name rules needed)
            if (!imdbId.isNullOrBlank()) {
                val found = runCatching {
                    getJson<TmdbFindResponse>("$API/find/$imdbId?api_key=$KEY&external_source=imdb_id")
                }.getOrNull()
                match = if (kind == "tv") found?.tvResults?.firstOrNull { it.id != null }
                else found?.movieResults?.firstOrNull { it.id != null }
            }

            // 2) search by cleaned title
            if (match == null) {
                val clean = searchTitle(rawTitle)
                val query = java.net.URLEncoder.encode(clean, "UTF-8")
                val yearParam = if (kind == "movie") "primary_release_year" else "first_air_date_year"

                suspend fun exact(extra: String): List<TmdbSearchItem> =
                    getJson<TmdbSearchResponse>("$API/search/$kind?api_key=$KEY&query=$query$extra")
                        .results.orEmpty().filter { it.id != null && it.sameName(clean) }

                val withYear = year?.let { y -> exact("&$yearParam=$y") }.orEmpty()
                val exact = if (withYear.isNotEmpty()) withYear else exact("")
                if (exact.isNotEmpty()) {
                    match = year?.let { y ->
                        exact.firstOrNull { it.year() == y }
                            ?: exact.firstOrNull { r -> r.year()?.let { kotlin.math.abs(it - y) <= 1 } == true }
                    } ?: exact.singleOrNull()
                }
            }

            val id = match?.id ?: return null
            val images = runCatching {
                getJson<TmdbImagesResponse>("$API/$kind/$id/images?api_key=$KEY")
            }.getOrNull()

            fun TmdbImageItem.isSvg() = filePath?.endsWith(".svg", true) == true
            fun pick(list: List<TmdbImageItem>?, order: List<String?>): String? {
                val items = list?.filter { !it.filePath.isNullOrBlank() && !it.isSvg() }.orEmpty()
                return (order.firstNotNullOfOrNull { l -> items.firstOrNull { it.iso6391 == l } } ?: items.firstOrNull())
                    ?.filePath?.let { "$IMG$it" }
            }

            TmdbArt(
                id,
                pick(images?.posters, listOf(null, "en", "hi")),
                pick(images?.backdrops, listOf(null, "en", "hi", "bn")),
                pick(images?.logos, listOf("en", null, "hi", "bn"))
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Details-page age rating. Movies read /release_dates, series
     * /content_ratings; US first, then IN, then any country.
     */
    suspend fun ageRating(tmdbId: Int, isSeries: Boolean): String? {
        return runCatching {
            val kindPath = if (isSeries) "tv" else "movie"
            val endpoint = if (isSeries) "content_ratings" else "release_dates"
            val root = mapper.readTree(app.get("$API/$kindPath/$tmdbId/$endpoint?api_key=$KEY").text)
            val results = root.get("results") ?: return null

            fun certOf(country: String): String? {
                for (i in 0 until results.size()) {
                    val node = results.get(i) ?: continue
                    if (node.get("iso_3166_1")?.asText() != country) continue
                    if (isSeries) return node.get("rating")?.asText()?.takeIf { it.isNotBlank() }
                    val dates = node.get("release_dates") ?: continue
                    for (j in 0 until dates.size()) {
                        val c = dates.get(j)?.get("certification")?.asText()
                        if (!c.isNullOrBlank()) return c
                    }
                }
                return null
            }
            certOf("US") ?: certOf("IN") ?: run {
                for (i in 0 until results.size()) {
                    val node = results.get(i) ?: continue
                    if (isSeries) {
                        node.get("rating")?.asText()?.takeIf { it.isNotBlank() }?.let { return it }
                    } else {
                        val dates = node.get("release_dates") ?: continue
                        for (j in 0 until dates.size()) {
                            val c = dates.get(j)?.get("certification")?.asText()
                            if (!c.isNullOrBlank()) return c
                        }
                    }
                }
                null
            }
        }.getOrNull()
    }

    /** episode metadata of one season keyed by episode_number */
    suspend fun episodes(tvId: Int, season: Int): Map<Int, TmdbEpisodeMeta> {
        return runCatching {
            val root = mapper.readTree(app.get("$API/tv/$tvId/season/$season?api_key=$KEY").text)
            val eps = root.get("episodes") ?: return emptyMap()
            val out = HashMap<Int, TmdbEpisodeMeta>()
            for (i in 0 until eps.size()) {
                val ep = eps.get(i) ?: continue
                val num = ep.get("episode_number")?.asInt() ?: continue
                out[num] = TmdbEpisodeMeta(
                    ep.get("name")?.asText()?.trim()?.takeIf { it.isNotEmpty() && it != "Episode $num" },
                    ep.get("overview")?.asText()?.trim()?.takeIf { it.isNotEmpty() },
                    ep.get("still_path")?.asText()?.takeIf { it.isNotBlank() }?.let { "$IMG$it" }
                )
            }
            out
        }.getOrNull() ?: emptyMap()
    }
}
