package com.hdhub4u

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.jsoup.nodes.Element
import java.net.URLEncoder

/** One playable entry on an HDHub4u page (a movie download button / one episode). */
data class HubFile(
    val label: String = "",
    val links: List<String> = emptyList(),
    /** series only: the episode this entry belongs to (routes 4KHdHub per-episode) */
    val episode: Int? = null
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
// of one family all route to their own extractor while a token appearing
// only in a path or query can never trigger a match. The hdplay4u forms
// are matched most-specific first (.net, then any hdplay4u, then play4u)
// so every player domain reaches its own class.
// ───────────────────────────────────────────────────────────
internal object OwnExtractors {

    // one instance per extractor (family) this extension ships
    private val hubCloud        = HubCloud()
    private val hubDrive        = HubDrive()
    private val hubCdn         = HubCdn()
    private val goFile         = GoFile()
    private val vidaraa        = Vidaraa()
    private val streamTape     = StreamTape()
    private val hdStream4u     = HdStream4u()
    private val turboVid       = TurboVid()
    private val watchHd        = WatchHd()
    private val turboEmbed     = TurboEmbed()
    private val multicloudlinks = Multicloudlinks()
    private val gdbazar        = Gdbazar()
    private val gdflix         = Gdflix()
    private val filepress     = Filepress()
    private val filebee       = Filebee()
    private val advTape       = AdvTape()
    private val streamWire    = StreamWire()
    private val shaveTape     = ShaveTape()
    private val linkrit       = Linkrit()
    private val linkscare     = Linkscare()
    private val hdPlayNet     = HdPlayNet()
    private val hdPlay        = HdPlay()
    private val play4u        = Play4u()
    private val playDrive     = PlayDrive()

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
                h.contains("hubcloud")         -> { hubCloud.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("hubdrive")         -> { hubDrive.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("hubcdn")          -> { hubCdn.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("gofile")          -> { goFile.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("vidaraa")         -> { vidaraa.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("ogbnequ")         -> { vidaraa.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("streamtape")      -> { streamTape.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("hdstream4u")      -> { hdStream4u.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("hubstream")       -> { turboVid.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("watchhd")         -> { watchHd.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("turboembed")      -> { turboEmbed.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("multicloudlinks") -> { multicloudlinks.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("gdbazar")         -> { gdbazar.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("gdflix")          -> { gdflix.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("filepress")      -> { filepress.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("filebee")        -> { filebee.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("advtpe")          -> { advTape.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("streamwire")     -> { streamWire.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("shavetape")      -> { shaveTape.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("linkrit")         -> { linkrit.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("linkscare")       -> { linkscare.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("hdplay4u.net")   -> { hdPlayNet.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("hdplay4u")       -> { hdPlay.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("play4u")          -> { play4u.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("playdrive")      -> { playDrive.getUrl(url, referer, subtitleCallback, callback); true }
                else -> loadExtractor(url, referer, subtitleCallback, callback)
            }
        } catch (_: Exception) {
            false
        }
    }
}

class HDHub4uProvider : MainAPI() {
    override var mainUrl = "https://new19.hdhub4u.cl"
    override var name = "HDHub4u"
    override var lang = "hi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "" to "Latest",
        "category/bollywood-movies/" to "Bollywood",
        "category/hollywood-movies/" to "Hollywood",
        "category/hindi-dubbed/" to "Hindi Dubbed",
        "category/south-hindi-movies/" to "South Hindi Dubbed",
        "category/romantic-movies/" to "Romance",
        "category/web-series/" to "Web Series",
        "category/adult/" to "Adult"
    )

    companion object {
        private const val SEARCH_API =
            "https://search.pingora.fyi/collections/post/documents/search"

        /** Every host a card/button link can point at that this extension can play. */
        private val TARGET_HOST = Regex(
            """(?i)(hubcloud\.|hubdrive\.|hubcdn\.|greenmotors\.|hblinks\.lol|gofile\.io""" +
                """|vidaraa\.cc|ogbnequ\.store|hdplay4u\.|playdrive\.vip|play4u\.org""" +
                """|hdstream4u\.com|hubstream\.art|upns\.live|streamtape|multicloudlinks\.""" +
                """|4khdhub\.|advtpe\.com|streamwire\.net|linkrit\.com|linkscare\.net""" +
                """|shavetape\.|dood\.)"""
        )

        /** watch-online platforms that serve __PA_PLAY__ / __PA_SERIES__ metadata. */
        private val PA_HOST = Regex("""(?i)(hdplay4u\.|playdrive\.vip|play4u\.org)""")

        /** Every iframe player (metadata only on the PA subset above). */
        private val WATCH_HOST = Regex(
            """(?i)(hdplay4u\.|playdrive\.vip|play4u\.org|hdstream4u\.com|hubstream\.art|upns\.live|streamwire\.net)"""
        )

        /** Second watch server ("2" button). */
        private val WATCH2_HOST = Regex("""(?i)(vidaraa\.cc|ogbnequ\.store|advtpe\.com)""")

        /** "S01E03" / "S01.E03" episode marker inside a file name. */
        private val SXXEYY = Regex("""(?i)S\d{1,2}[. _-]?E(\d{1,3})""")

        /** "[EPISODE 1-4]" / "[EPISODE 5-07]" joined-range group markers. */
        private val RANGE_MARKER = Regex("""(?i)\[\s*EP?I?SODES?\s*(\d{1,3})\s*(?:[–—-]+\s*(\d{1,3}))?\s*]""")

        /** button labels that open a per-episode link list. */
        private val SINGLE_EP_LABEL = Regex("""(?i)single\s*episode|episode\s*wise""")

        /** a row that starts with a pixel quality ("480p ...", "1080p ..."). */
        private val QUALITY_ROW = Regex("""(?i)^[^a-z]{0,12}(?:480|720|1080|2160|1440|360)[pP]?\b""")

        private val EPISODE_TEXT = Regex("""(?i)ep?i?sode\s*[–—-]?\s*(\d+)""")

        /** "E01 – Drive | Instant | Watch" / "EP-08 [FINAL EP]" style rows. */
        private val E_ROW_TEXT = Regex(
            """(?i)(?:^|[\s|\-–—])(?:EP?[-_ ]\s*(\d{1,3})|E(\d{1,3}))(?=$|[\s|\-–—\[])"""
        )

        /**
         * the episode number an E-row text carries (either capture group).
         *
         * Kotlin's groupValues hands "" (NOT null) for a group that did not
         * participate, so a plain `getOrNull(1) ?: getOrNull(2)` elvis never
         * reaches group 2: "E01 - Drive | Instant | Watch" rows match the
         * second alternative only, group 1 is "" and the elvis kept it -
         * every E-numbered row parsed as null and such series fell into the
         * season-pack movie fallback. Both groups are blank-checked here.
         */
        private fun eRowNumber(text: String): Int? {
            val g = E_ROW_TEXT.find(text)?.groupValues ?: return null
            val n = g.getOrNull(1)?.takeIf { it.isNotBlank() }
                ?: g.getOrNull(2)?.takeIf { it.isNotBlank() }
            return n?.toIntOrNull()
        }

        val headers = mapOf(
            "User-Agent" to "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        )

        private val mapper = jacksonObjectMapper().apply {
            configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        }

        /** material icon glyphs (private use area) leak into the h1 title text */
        fun stripIcons(text: String): String =
            text.replace(Regex("[\\uE000-\\uF8FF]"), " ")

        /**
         * "Friends Sex and Games (Season 1) WEB-DL [Hindi ...] | Full Series"
         *   -> "Friends Sex and Games (Season 1)"
         * Everything after the first (...) bracket (year or season) is cut;
         * titles without a bracket are cut at the first quality marker / pipe.
         */
        fun displayTitle(rawTitle: String): String {
            val t = stripIcons(rawTitle).trim()
            val m = Regex("""^(.*?\((?:\d{4}|Season\s*[^)]+)\))""", RegexOption.IGNORE_CASE).find(t)
            if (m != null) return m.groupValues[1].trim()
            var cut = t
            for (marker in listOf(
                "WEB-DL", "WEBRip", "HDTC", "HDCam", "CAMRip", "HDRip", "BluRay",
                "DS4K", "2160p", "1080p", "720p", "480p", "Full Movie", "Full Series", "ALL Episodes"
            )) {
                val i = Regex(Regex.escape(marker), RegexOption.IGNORE_CASE).find(cut)
                if (i != null && i.range.first >= 2) cut = cut.substring(0, i.range.first)
            }
            cut = cut.substringBefore("|")
            return cut.trim(' ', '.', ':', '-', '–', '—')
                .ifBlank { t.substringBefore("|").trim() }
        }

        /** Poster-corner badge for mainpage and search cards: 4K / WEB / CAMHD / ... */
        fun badge(title: String): SearchQuality? = when {
            Regex("""(?i)DS4K|\b4K\b|2160p|\bUHD\b""").containsMatchIn(title) -> SearchQuality.FourK
            Regex("""(?i)HDTC|HDCam|CAMRip|HDTS|HQ-HDTC""").containsMatchIn(title) -> SearchQuality.HdCam
            Regex("""(?i)BluRay|BRRip""").containsMatchIn(title) -> SearchQuality.BlueRay
            Regex("""(?i)WEB[- ]?DL|WEBRip|\bWEB\b""").containsMatchIn(title) -> SearchQuality.WebRip
            Regex("""(?i)\bHDR\b""").containsMatchIn(title) -> SearchQuality.HDR
            Regex("""(?i)\bHD\b|HDRip""").containsMatchIn(title) -> SearchQuality.HD
            else -> null
        }

        /** image.tmdb.org w500 posters look soft in the details view; use original. */
        fun upscalePoster(url: String?): String? =
            url?.takeIf { it.contains("image.tmdb.org") }?.replace("/w500/", "/original/")
                ?: url
    }

    // ---------------- Home ----------------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = when {
            request.data.isEmpty() -> if (page <= 1) "$mainUrl/" else "$mainUrl/page/$page/"
            page <= 1 -> "$mainUrl/${request.data}"
            else -> "$mainUrl/${request.data}page/$page/"
        }
        val doc = app.get(url, headers = headers).document
        val items = doc.select("li.thumb").mapNotNull { it.toSearch() }
        val hasMore = items.isNotEmpty() && doc.selectFirst("a.next.page-numbers") != null
        return newHomePageResponse(HomePageList(request.name, items), hasMore)
    }

    // ---------------- Search (Typesense API, page parameter) ----------------

    override suspend fun search(query: String, page: Int): SearchResponseList {
        if (query.isBlank()) return newSearchResponseList(emptyList(), false)
        val url = "$SEARCH_API?q=${URLEncoder.encode(query, "UTF-8")}" +
            "&query_by=post_title,category,stars,director,imdb_id&query_by_weights=4,2,2,2,4" +
            "&sort_by=sort_by_date:desc&limit=15&highlight_fields=none&use_cache=true&page=$page"
        val res = app.get(
            url,
            headers = headers + mapOf(
                "Accept" to "application/json, text/plain, */*",
                "Referer" to "$mainUrl/"
            )
        )
        val d = res.parsedSafe<TsResponse>() ?: return newSearchResponseList(emptyList(), false)
        val items = d.hits.orEmpty().mapNotNull { it.document?.toSearch() }.distinctBy { it.url }
        val found = d.found ?: 0
        return newSearchResponseList(items, items.isNotEmpty() && page * 15 < found)
    }

    private fun Element.toSearch(): SearchResponse? {
        val a = selectFirst("figure a[href], a[href]") ?: return null
        val href = fixUrlNull(a.attr("href")) ?: return null
        val img = a.selectFirst("img")
        val rawTitle = selectFirst("figcaption p")?.text()?.trim()?.ifBlank { null }
            ?: img?.attr("alt")?.trim()?.ifBlank { null }
            ?: return null
        val title = displayTitle(rawTitle)
        val poster = upscalePoster(img?.attr("src")?.ifBlank { null } ?: img?.attr("data-src"))
        val year = Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
        val quality = badge(rawTitle)
        val isSeries = href.contains("all-episodes") || href.contains("full-series") ||
            Regex("""(?i)\bseason\s*\d+""").containsMatchIn(rawTitle)
        return if (isSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
                this.quality = quality
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                this.quality = quality
            }
        }
    }

    private fun TsDoc.toSearch(): SearchResponse? {
        val href = fixUrlNull(permalink ?: return null) ?: return null
        val rawTitle = postTitle?.trim()?.ifBlank { null } ?: return null
        val title = displayTitle(rawTitle)
        val poster = upscalePoster(postThumbnail)
        val year = Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
        val quality = badge(rawTitle)
        val isSeries = href.contains("all-episodes") || href.contains("full-series")
        return if (isSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
                this.quality = quality
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                this.quality = quality
            }
        }
    }

    // ---------------- Details ----------------

    override suspend fun load(url: String): LoadResponse {
        val doc = app.get(url, headers = headers).document
        // the h1 carries a leading material icon glyph (private use area char)
        val siteTitle = stripIcons(
            doc.selectFirst("h1")?.text()?.trim()?.ifBlank { null }
                ?: doc.selectFirst("title")?.text()?.trim().orEmpty()
        ).trim()

        // year: (YYYY) in the title -> ld+json datePublished
        val ldYear = doc.select("script[type=application/ld+json]").firstNotNullOfOrNull {
            Regex("\"datePublished\"\\s*:\\s*\"(\\d{4})").find(it.data())?.groupValues?.get(1)?.toIntOrNull()
        }
        val titleYear = Regex("""\((\d{4})\)""").find(siteTitle)?.groupValues?.get(1)?.toIntOrNull()

        val rating = Regex("""iMDB\s*Rating\s*:\s*([0-9.]+)\s*/\s*10""", RegexOption.IGNORE_CASE)
            .find(doc.body().text())?.groupValues?.get(1)?.toDoubleOrNull()
        val score = Score.from10(rating)
        val imdbId = doc.selectFirst("a[href*=imdb.com/title]")?.attr("href")
            ?.let { Regex("""(tt\d+)""").find(it)?.groupValues?.get(1) }

        // story text from the site (fallback when watch online has no overview)
        val sitePlot = doc.select("h2").firstOrNull {
            it.text().contains("Storyline", ignoreCase = true)
        }?.nextElementSibling()?.text()?.trim()?.takeIf { it.length > 20 }

        // poster on the site (og:image / featured image)
        val sitePoster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.ifBlank { null }
            ?: doc.selectFirst("img[fifu-featured]")?.attr("src")?.ifBlank { null }

        // every download / watch button on the page (movies: quality buttons,
        // series: "EPiSODE N | WATCH-1 | 2" rows)
        val buttons = doc.select("h3 a[href], h4 a[href], h5 a[href]").mapNotNull { a ->
            val href = fixUrlNull(a.attr("href")) ?: return@mapNotNull null
            val label = a.text().trim()
            if (label.isBlank() || !TARGET_HOST.containsMatchIn(href)) return@mapNotNull null
            // bare domain nav links (e.g. "Play" -> https://hdplay4u.tv) carry no path
            val hostLen = Regex("""https?://[^/]+""").find(href)?.value?.length ?: 0
            if (href.length <= hostLen + 1) return@mapNotNull null
            label to href
        }.distinctBy { it.second }.toMutableList()

        // old movie pages put the download buttons on plain anchors, not h3/h4/h5
        // headings (e.g. "Indishare.me" / "ClickNupload" greenmotors links);
        // merge them in - the dedupe by href keeps new pages unchanged
        doc.select("a[href]").mapNotNull { a ->
            val href = fixUrlNull(a.attr("href")) ?: return@mapNotNull null
            val label = a.text().trim()
            if (label.isBlank() || !TARGET_HOST.containsMatchIn(href)) return@mapNotNull null
            val hostLen = Regex("""https?://[^/]+""").find(href)?.value?.length ?: 0
            if (href.length <= hostLen + 1) return@mapNotNull null
            label to href
        }.distinctBy { it.second }.forEach { candidate ->
            if (buttons.none { it.second == candidate.second }) buttons.add(candidate)
        }

        val isSeries = url.contains("all-episodes") || url.contains("full-series") ||
            buttons.any {
                EPISODE_TEXT.containsMatchIn(it.first) || E_ROW_TEXT.containsMatchIn(it.first) ||
                    it.second.contains("/ep-")
            } ||
            Regex("""(?i)\bseason\s*\d+""").containsMatchIn(siteTitle)

        if (isSeries) {
            return loadSeries(url, doc, siteTitle, buttons, imdbId, score, sitePlot, sitePoster, titleYear ?: ldYear)
        }
        return loadMovie(url, siteTitle, buttons, imdbId, score, sitePlot, sitePoster, titleYear ?: ldYear)
    }

    /** Movie: every download card + the WATCH ONLINE button as a playable source. */
    private suspend fun loadMovie(
        url: String,
        siteTitle: String,
        buttons: List<Pair<String, String>>,
        imdbId: String?,
        score: Score?,
        sitePlot: String?,
        sitePoster: String?,
        year: Int?
    ): LoadResponse {
        // Watch-online metadata (poster + backdrop + tmdb id) when the page has it
        val watchUrl = buttons.firstOrNull { WATCH_HOST.containsMatchIn(it.second) }?.second
        val play = watchUrl?.let { fetchPlay(it) }
        // 4KHdHub button: routed to Resolver4K at loadLinks time
        val fourkUrl = buttons.firstOrNull { Resolver4K.is4k(it.second) }?.second
        val files = buildList {
            buttons.forEach { (label, href) ->
                when {
                    Resolver4K.is4k(href) -> Unit // handled by Resolver4K
                    WATCH_HOST.containsMatchIn(href) -> add(HubFile("Watch Online", listOf(href)))
                    WATCH2_HOST.containsMatchIn(href) -> add(HubFile("Watch Online", listOf(href)))
                    else -> add(HubFile(label, listOf(href)))
                }
            }
            if (fourkUrl != null) add(HubFile("4K", listOf(fourkUrl)))
        }

        val art = Tmdb.resolve(
            tmdbId = play?.tmdbId,
            imdbId = imdbId ?: play?.imdbId,
            siteTitle = siteTitle,
            year = year,
            isMovie = true
        )
        return newMovieLoadResponse(displayTitle(siteTitle), url, TvType.Movie, files.toJson()) {
            this.posterUrl = upscalePoster(play?.poster ?: play?.thumbnail) ?: sitePoster
            this.backgroundPosterUrl = upscalePoster(play?.landscape) ?: art.backdrop
            this.logoUrl = art.logo
            this.year = play?.releaseDate?.take(4)?.toIntOrNull() ?: year
            this.plot = art.overview ?: play?.overview?.takeIf { it.isNotBlank() } ?: sitePlot
            this.score = score
        }
    }

    /** Series: episodes from the "EPiSODE N" rows, metadata from the watch page. */
    private suspend fun loadSeries(
        url: String,
        doc: org.jsoup.nodes.Document,
        siteTitle: String,
        buttons: List<Pair<String, String>>,
        imdbId: String?,
        score: Score?,
        sitePlot: String?,
        sitePoster: String?,
        year: Int?
    ): LoadResponse {
        // episode rows, in page order:
        //   "EPiSODE 8 | WATCH-1 | 2"          -> episode from the text
        //   "E01 – Drive | Instant | Watch"    -> episode from the E01 text
        //   "720p – Drive | Instant | WATCH"   -> episode from the /ep-N/ in the
        //                                          watch url; the following
        //   "1080p – Drive | Instant" row (no episode, no watch link) belongs
        //   to the SAME episode and is merged into it
        // season pack rows ("480p Pack [1.7GB]") before the first episode carry
        // no episode and no watch link -> dropped
        val rowList = doc.select("h3, h4, h5").mapNotNull { h ->
            val links = h.select("a[href]").mapNotNull { a ->
                val href = fixUrlNull(a.attr("href")) ?: return@mapNotNull null
                val label = a.text().trim()
                if (label.isBlank() || !TARGET_HOST.containsMatchIn(href)) return@mapNotNull null
                label to href
            }
            if (links.isEmpty()) null else h.text() to links
        }

        val rows = LinkedHashMap<Int, MutableList<Pair<String, String>>>()
        // joined episode groups ("[EPISODE 1-4]" files) keep their site name and
        // never take per-episode TMDB/PA metadata - a joined file is not one
        // TMDB episode
        val joinedNames = HashMap<Int, String>()
        var currentEp: Int? = null
        rowList.forEach { (rowText, links) ->
            val epFromText = EPISODE_TEXT.find(rowText)?.groupValues?.get(1)?.toIntOrNull()
                ?: eRowNumber(rowText)
            // /ep-01 watch urls carry no trailing slash
            val epFromUrl = links.firstOrNull {
                WATCH_HOST.containsMatchIn(it.second) || WATCH2_HOST.containsMatchIn(it.second)
            }?.second?.let { Regex("""/ep-(\d+)""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
            val ep = epFromText ?: epFromUrl
            if (ep != null) {
                currentEp = ep
                rows.getOrPut(ep) { mutableListOf() }.addAll(links)
            } else if (currentEp != null) {
                rows[currentEp]!!.addAll(links)
            }
        }
        // fallback: no rows parsed but episode-numbered buttons exist
        if (rows.isEmpty()) {
            buttons.forEach { (label, href) ->
                val ep = EPISODE_TEXT.find(label)?.groupValues?.get(1)?.toIntOrNull()
                    ?: eRowNumber(label)
                    ?: Regex("""/ep-(\d+)""").find(href)?.groupValues?.get(1)?.toIntOrNull()
                    ?: return@forEach
                rows.getOrPut(ep) { mutableListOf() }.add(label to href)
            }
        }
        // unnumbered episode rows (e.g. "720p – Drive | Instant | WATCH" with a
        // plain hdstream4u file link): a row carrying an episode-level watch
        // link starts the next episode, the rows after it merge into it. The
        // series-level "WATCH ONLiNE" url (no /ep-N/) never starts an episode.
        if (rows.isEmpty()) {
            var auto = 0
            rowList.forEach { (rowText, links) ->
                val hasEpWatch = links.any { (_, href) ->
                    (WATCH_HOST.containsMatchIn(href) || WATCH2_HOST.containsMatchIn(href)) &&
                        (Regex("""/ep-\d+""").containsMatchIn(href) || !PA_HOST.containsMatchIn(href))
                }
                if (hasEpWatch) {
                    auto += 1
                    rows.getOrPut(auto) { mutableListOf() }.addAll(links)
                } else if (auto > 0) {
                    rows[auto]!!.addAll(links)
                }
            }
        }
        // joined episode-range markers (cartel shape): a "[EPISODE 1-4]"
        // paragraph starts a group and the h3/h4/h5 rows after it (until the
        // next marker) hold that group's files - the site packs several
        // episodes into ONE joined file per quality. The group's episode
        // number is the range start and joinedNames keeps the site name.
        if (rows.isEmpty()) {
            var group: Int? = null
            doc.select("p, h3, h4, h5").forEach { el ->
                val marker = RANGE_MARKER.find(el.text())
                if (marker != null) {
                    val from = marker.groupValues[1].toIntOrNull() ?: return@forEach
                    val to = marker.groupValues[2].toIntOrNull() ?: from
                    group = from
                    joinedNames[from] = if (to > from) "Episode $from-$to" else "Episode $from"
                } else if (el.tagName() == "h3" || el.tagName() == "h4" || el.tagName() == "h5") {
                    group?.let { g ->
                        val links = el.select("a[href]").mapNotNull { a ->
                            val href = fixUrlNull(a.attr("href")) ?: return@mapNotNull null
                            val label = a.text().trim()
                            if (label.isBlank() || !TARGET_HOST.containsMatchIn(href)) return@mapNotNull null
                            label to href
                        }
                        if (links.isNotEmpty()) rows.getOrPut(g) { mutableListOf() }.addAll(links)
                    }
                }
            }
        }

        // my-demon shape, as a named series fallback: a ": Single Episode
        // 720p x264 Links :" section header followed by ONE h3/h4/h5 row per
        // episode - "E01 – Drive | Instant | Watch" - whose links (hubdrive
        // file, hubcdn file, per-episode greenmotors id) all belong to that
        // exact episode. The section header itself carries no links and is
        // dropped from rowList; only the E-numbered rows below it matter.
        // Quality "Pack" rows before the section carry no episode marker and
        // no watch link, so they are dropped. Runs when the generic loops
        // above found nothing, before any pack/archive expansion could turn
        // the page into a season-pack movie.
        if (rows.isEmpty()) {
            val hasSingleEpSection = doc.select("h3, h4, h5, b, strong, p").any {
                SINGLE_EP_LABEL.containsMatchIn(it.text())
            }
            if (hasSingleEpSection) {
                rowList.forEach { (rowText, links) ->
                    val ep = EPISODE_TEXT.find(rowText)?.groupValues?.get(1)?.toIntOrNull()
                        ?: eRowNumber(rowText)
                        ?: SXXEYY.find(rowText)?.groupValues?.get(1)?.toIntOrNull()
                        ?: return@forEach
                    rows.getOrPut(ep) { mutableListOf() }.addAll(links)
                }
            }
        }

        // per-episode link lists behind quality buttons (punisher / sabrina /
        // earth-at-night shapes): "Single Episode Links" / "Episode Wise
        // Links" anchors - or, when no such label exists, the greenmotors
        // anchors of plain quality rows - open an hblinks archive that lists
        // every episode (Name.S01E03 p rows or "Episode 3 - Drive | Watch"
        // h3 rows). The first archive is probed; only a real per-episode
        // list (>= 2 entries) expands the rest - pack and single-file
        // archives leave the rows empty for the shapes below.
        if (rows.isEmpty()) {
            val labeled = rowList.flatMap { (_, links) ->
                links.filter { SINGLE_EP_LABEL.containsMatchIn(it.first) }
            }
            val candidates = if (labeled.isNotEmpty()) {
                labeled
            } else {
                rowList.flatMap { (rowText, links) ->
                    if (QUALITY_ROW.containsMatchIn(rowText) && !rowText.contains("Pack", true)) {
                        links.filter {
                            !it.first.equals("GDTOT", true) &&
                                (it.second.contains("greenmotors", true) || it.second.contains("hblinks", true))
                        }
                    } else emptyList()
                }.distinctBy { it.second }
            }
            val archives = candidates.amap { (_, href) ->
                runCatching { HubResolver.archiveUrls(href, mainUrl) }.getOrDefault(emptyList())
            }.flatten().distinct()
            if (archives.isNotEmpty()) {
                val probe = archiveEpisodeEntries(archives.first())
                if (probe.size >= 2) {
                    val merged = LinkedHashMap<Int, MutableList<String>>()
                    probe.forEach { (ep, links) -> merged.getOrPut(ep) { mutableListOf() }.addAll(links) }
                    archives.drop(1).amap { archiveEpisodeEntries(it) }.forEach { entries ->
                        entries.forEach { (ep, links) -> merged.getOrPut(ep) { mutableListOf() }.addAll(links) }
                    }
                    if (merged.size >= 2) {
                        merged.forEach { (ep, links) ->
                            rows[ep] = links.distinct().map { "Episode $ep" to it }.toMutableList()
                        }
                        // per-episode watch player urls (punisher "WATCH ONLINE" button)
                        buttons.firstOrNull { PA_HOST.containsMatchIn(it.second) }?.second?.let { pa ->
                            val base = pa.trimEnd('/')
                            rows.keys.sorted().forEach { ep ->
                                rows[ep]!!.add("Watch Online" to "$base/ep-" + "%02d".format(ep))
                            }
                        }
                    }
                }
            }
        }

        // quality-row layout (black-warrant shape): every episode is ONE row
        // "720p – Drive | Instant | Watch" (watch behind greenmotors, no
        // /ep-N/ anywhere) followed by an extra-quality row "1080p – Drive |
        // Instant" of the SAME episode. Rule: a row that starts with the
        // lower quality (480p/720p) AND carries a Drive/Instant/Watch keyword
        // starts a new episode; 1080p/4K extra rows and pack rows
        // ("480p Pack [750MB]", "720p x264 [4.9GB]") merge or drop.
        if (rows.isEmpty()) {
            val startsEp: (String) -> Boolean = { text ->
                Regex("""(?i)^[^a-z]*(480|720)p?\b.*\b(drive|instant|watch)\b""").containsMatchIn(text)
            }
            val epCount = rowList.count { (text, links) -> links.isNotEmpty() && startsEp(text) }
            // only when the count looks like episodes (>= 2 same-shape rows),
            // never for a single loose quality button (that's a movie page)
            if (epCount >= 2) {
                var auto = 0
                rowList.forEach { (rowText, links) ->
                    if (links.isEmpty()) return@forEach
                    if (startsEp(rowText)) {
                        auto += 1
                        rows.getOrPut(auto) { mutableListOf() }.addAll(links)
                    } else if (auto > 0) {
                        // the 1080p/4K extra row of the same episode (pack
                        // rows before the first episode fall out here too)
                        rows[auto]!!.addAll(links)
                    }
                }
            }
        }

        // watch-online metadata: one fetch gives the whole season (PA_SERIES)
        val firstWatch = rows.values.flatten().firstOrNull { PA_HOST.containsMatchIn(it.second) }?.second
            ?: buttons.firstOrNull { PA_HOST.containsMatchIn(it.second) }?.second
        val series = firstWatch?.let { fetchSeries(it) }
        val play = firstWatch?.let { fetchPlay(it) }

        val season = Regex("""\(Season\s*(\d+)\)""", RegexOption.IGNORE_CASE).find(siteTitle)?.groupValues?.get(1)?.toIntOrNull()
            ?: firstWatch?.let { Regex("""/s-(\d+)""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
            ?: series?.season
            ?: play?.season
            ?: 1
        val paSeason = series?.seasons?.get(season.toString())
        val paEpisodes = paSeason?.episodes

        // still no episode rows: pack-based series ("Single Episode x264 Links"
        // with "480p EP - PACK" buttons) - the pack pages hold every episode's
        // file, the PA series page gives the episode list + per-episode watch
        // urls (hdplay4u.tv/series/<imdb>/s-01/ep-NN). Only episodes that
        // exist on the site are built: pack file numbers win, and unaired PA
        // entries (has != 1) never add an episode the site does not carry.
        if (rows.isEmpty()) {
            // pack links can sit on the page outside h3/h4/h5 rows too
            val packLinks = (buttons.map { it.second } +
                doc.select("a[href]").map { it.attr("abs:href").ifBlank { it.attr("href") } })
                .filter { it.contains("/packs/", true) }
                .map { it.substringBefore("#") }
                .distinct()
            val packFiles = packLinks.amap { pack -> packEpisodeFiles(pack) }
                .flatten()
                .groupBy({ it.first }, { it.second })
                .mapValues { (_, v) -> v.distinct() }
            val watchBase = firstWatch?.trimEnd('/')
            val paNumbers = if (packFiles.isEmpty()) {
                paEpisodes?.entries
                    ?.filter { it.value.has == null || it.value.has == 1 }
                    ?.mapNotNull { it.key.toIntOrNull() }
                    .orEmpty()
            } else emptyList()
            (packFiles.keys + paNumbers).distinct().sorted().forEach { ep ->
                val links = mutableListOf<Pair<String, String>>()
                packFiles[ep]?.forEach { fileUrl -> links.add("Episode $ep" to fileUrl) }
                watchBase?.let { links.add("Watch Online" to "$it/ep-" + "%02d".format(ep)) }
                if (links.isNotEmpty()) rows.getOrPut(ep) { mutableListOf() }.addAll(links)
            }
        }

        // 4KHdHub series button ("AVC | HEVC | AV1" / "4K | SDR | HDR | DV | HEVC"):
        // the link is attached to EVERY episode the site carries as a "4K" file,
        // and Resolver4K resolves only the played episode's items at loadLinks
        // time (episode number is carried in the HubFile). The 4khdhub page can
        // list unaired episodes the hdhub4u page does not have, and those never
        // appear here because only the site's own rows drive the episode list.
        val fourkUrl = buttons.firstOrNull { Resolver4K.is4k(it.second) }?.second
        if (fourkUrl != null && rows.isNotEmpty()) {
            rows.keys.forEach { ep ->
                rows[ep]!!.add("4K" to fourkUrl)
            }
        }

        // whole-season pack pages (griha-laxmi shape): no episode rows, no
        // /packs/ links - only quality buttons ("480p Pack [750MB]" ->
        // greenmotors archive) that hold the full season as ONE file per
        // quality. The site marks the post as a series, but the layout is a
        // movie's; loading it as a single playable entry per quality keeps
        // the post usable instead of showing an empty series.
        if (rows.isEmpty()) {
            val packButtons = rowList.flatMap { (_, links) -> links.map { it.second } } +
                buttons.filter { TARGET_HOST.containsMatchIn(it.second) }.map { it.second }
            if (packButtons.isNotEmpty()) {
                val files = buildList {
                    packButtons.distinct().forEach { href ->
                        when {
                            Resolver4K.is4k(href) -> add(HubFile("4K", listOf(href)))
                            WATCH_HOST.containsMatchIn(href) -> add(HubFile("Watch Online", listOf(href)))
                            WATCH2_HOST.containsMatchIn(href) -> add(HubFile("Watch 2", listOf(href)))
                            else -> add(HubFile("Season Pack", listOf(href)))
                        }
                    }
                }
                val art = Tmdb.resolve(
                    tmdbId = play?.tmdbId,
                    imdbId = imdbId ?: series?.imdbId ?: play?.imdbId,
                    siteTitle = siteTitle,
                    year = paSeason?.year?.take(4)?.toIntOrNull() ?: year,
                    isMovie = false
                )
                return newMovieLoadResponse(displayTitle(siteTitle) + " (Season Pack)", url, TvType.Movie, files.toJson()) {
                    this.posterUrl = upscalePoster(series?.poster ?: play?.poster) ?: sitePoster
                    this.backgroundPosterUrl = upscalePoster(series?.backdrop ?: play?.landscape) ?: art.backdrop
                    this.logoUrl = art.logo
                    this.year = paSeason?.year?.take(4)?.toIntOrNull() ?: year
                    this.plot = art.overview
                        ?: series?.overview?.takeIf { it.isNotBlank() }
                        ?: play?.overview?.takeIf { it.isNotBlank() }
                        ?: sitePlot
                    this.score = score
                }
            }
        }

        // TMDB episode metadata (title / description / air date / still) for
        // this exact season; the season number comes from the site title
        val tmdbSeason = Tmdb.seasonEpisodes(
            tmdbId = play?.tmdbId,
            imdbId = imdbId ?: series?.imdbId ?: play?.imdbId,
            siteTitle = siteTitle,
            year = paSeason?.year?.take(4)?.toIntOrNull() ?: year,
            season = season
        )
        val tmdbEps = tmdbSeason?.episodes

        val episodes = rows.entries
            .sortedWith(compareBy({ it.key }))
            .map { (ep, links) ->
                // website episode title: only a row text that actually NAMES the
                // episode ("E01 – Winter Is Coming"); a bare "EPiSODE N" carries
                // nothing beyond the number, so the real title falls through to
                // TMDB / the watch player (both verified sources)
                val siteEpTitle = rowList.firstOrNull { (t, _) ->
                    (EPISODE_TEXT.find(t)?.groupValues?.get(1)?.toIntOrNull() == ep) ||
                        (eRowNumber(t) == ep)
                }?.first?.let { rowText ->
                    val m = EPISODE_TEXT.find(rowText) ?: E_ROW_TEXT.find(rowText)
                    m?.let {
                        val before = rowText.substring(0, it.range.first).trim()
                        val after = rowText.substring(it.range.last + 1)
                            .trim().trimStart('|', '–', '—', '-').trim()
                            .replace(Regex("""(?i)\bwatch\b"""), "").trim()
                        // strip quality/size noise that follows the number
                        val realName = (before + " " + after).trim()
                        val looksBare = realName.isBlank() ||
                            Regex("""(?i)^(ep?i?sode\s*\d*|ep\s*\d*|\d*)$""").matches(realName) ||
                            // "Drive | Instant" style host lists are not names
                            Regex("""(?i)^(drive|instant|direct|watch|online)(\s*[|–—-].*)?$""").matches(realName)
                        if (looksBare) null else realName
                    }
                }
                // joined groups ("[EPISODE 1-4]" files) never take per-episode
                // TMDB/PA metadata: a joined file is not one TMDB episode
                val joined = joinedNames[ep]
                val meta = if (joined == null) paEpisodes?.get(ep.toString()) else null
                val tmeta = if (joined == null) tmdbEps?.get(ep) else null
                val download = links.filter { !WATCH_HOST.containsMatchIn(it.second) && !WATCH2_HOST.containsMatchIn(it.second) && !Resolver4K.is4k(it.second) }
                    .map { it.second }
                val watch = links.filter { WATCH_HOST.containsMatchIn(it.second) }.map { it.second }
                val watch2 = links.filter { WATCH2_HOST.containsMatchIn(it.second) }.map { it.second }
                val fourk = links.filter { Resolver4K.is4k(it.second) }.map { it.second }
                val files = buildList {
                    if (download.isNotEmpty()) add(HubFile("Episode $ep", download))
                    if (watch.isNotEmpty()) add(HubFile("Watch Online", watch))
                    if (watch2.isNotEmpty()) add(HubFile("Watch 2", watch2))
                    if (fourk.isNotEmpty()) add(HubFile("4K", fourk, ep))
                }
                newEpisode(files.toJson()) {
                    this.season = season
                    this.episode = ep
                    // episode title source order: joined site name -> website text -> TMDB -> "Episode N"
                    this.name = joined
                        ?: siteEpTitle?.trim()
                        ?: tmeta?.name?.takeIf { it.isNotBlank() }
                        ?: meta?.title?.takeIf { it.isNotBlank() }
                        ?: "Episode $ep"
                    if (joined == null) {
                        this.description = tmeta?.overview?.takeIf { it.isNotBlank() }
                            ?: meta?.overview?.takeIf { it.isNotBlank() }
                        // air date goes to Cloudstream's own episode date field
                        tmeta?.airDate?.takeIf { it.isNotBlank() }?.let { d -> this.addDate(d, "yyyy-MM-dd") }
                        this.posterUrl = tmeta?.stillPath?.takeIf { it.isNotBlank() }?.let { "https://image.tmdb.org/t/p/w500$it" }
                            ?: meta?.still
                    }
                }
            }

        val art = Tmdb.resolve(
            tmdbId = play?.tmdbId,
            imdbId = imdbId ?: series?.imdbId ?: play?.imdbId,
            siteTitle = siteTitle,
            year = paSeason?.year?.take(4)?.toIntOrNull() ?: year,
            isMovie = false
        )
        return newTvSeriesLoadResponse(displayTitle(siteTitle), url, TvType.TvSeries, episodes) {
            this.posterUrl = upscalePoster(series?.poster ?: play?.poster) ?: tmdbSeason?.poster ?: sitePoster
            this.backgroundPosterUrl = upscalePoster(series?.backdrop ?: play?.landscape) ?: art.backdrop
            this.logoUrl = art.logo
            this.year = tmdbSeason?.year ?: paSeason?.year?.take(4)?.toIntOrNull() ?: year
            this.plot = art.overview ?: series?.overview?.takeIf { it.isNotBlank() } ?: play?.overview?.takeIf { it.isNotBlank() } ?: sitePlot
            this.score = score
        }
    }

    /** window.__PA_PLAY__ of a watch page (movie or single episode). */
    private suspend fun fetchPlay(watchUrl: String): PaPlay? = runCatching {
        val html = app.get(watchUrl, headers = headers).text
        Seal.extractJson(html, "window.__PA_PLAY__")?.let { mapper.treeToValue(it, PaPlay::class.java) }
    }.getOrNull()

    /** window.__PA_SERIES__ of a watch page: the full season/episode map. */
    private suspend fun fetchSeries(watchUrl: String): PaSeries? = runCatching {
        val html = app.get(watchUrl, headers = headers).text
        Seal.extractJson(html, "window.__PA_SERIES__")?.let { mapper.treeToValue(it, PaSeries::class.java) }
    }.getOrNull()

    /**
     * One hblinks archive page -> its per-episode entries: episode number ->
     * playable links. Two layouts exist: p/td rows whose text carries a
     * Name.S01E03 / Name.S01.E03 file name (punisher shape) and "Episode 3
     * - Drive | Watch" h3 rows (sabrina shape). Links no registered
     * extractor can play (gdtot, zippyshare, malformed file-name pseudo
     * urls) are dropped.
     */
    private suspend fun archiveEpisodeEntries(archiveUrl: String): Map<Int, List<String>> = runCatching {
        val doc = app.get(archiveUrl, headers = HubResolver.ua).document
        val out = LinkedHashMap<Int, MutableList<String>>()

        fun takeLinks(el: org.jsoup.nodes.Element): List<String> =
            el.select("a[href]").mapNotNull { a ->
                val href = a.attr("abs:href").ifBlank { a.attr("href") }
                if (href.startsWith("http") && TARGET_HOST.containsMatchIn(href) &&
                    !href.contains("hblinks", true)
                ) href else null
            }.distinct()

        doc.select("p, td").forEach { el ->
            val ep = SXXEYY.find(el.text())?.groupValues?.get(1)?.toIntOrNull() ?: return@forEach
            takeLinks(el).forEach { out.getOrPut(ep) { mutableListOf() }.add(it) }
        }
        if (out.isEmpty()) {
            doc.select("h3, h4, h5").forEach { h ->
                val ep = EPISODE_TEXT.find(h.text())?.groupValues?.get(1)?.toIntOrNull() ?: return@forEach
                takeLinks(h).forEach { out.getOrPut(ep) { mutableListOf() }.add(it) }
            }
        }
        out.mapValues { (_, v) -> v.distinct() }
    }.getOrDefault(emptyMap())

    /**
     * hubdrive.blog/packs/<id> page -> (episode number, /file/<id>) pairs. The
     * pack page lists every episode file; the episode number comes from the
     * SxxEyy part of the file title.
     */
    private suspend fun packEpisodeFiles(packUrl: String): List<Pair<Int, String>> = runCatching {
        val doc = app.get(packUrl, headers = HubResolver.ua).document
        val base = Regex("""https?://[^/]+""").find(packUrl)?.value ?: packUrl
        // pack rows are divs with onclick="window.open('/file/N', '_blank')"
        // and a .pack-clean-title child carrying the file name
        val rows = doc.select("div.pack-clean-file").mapNotNull { div ->
            val onclick = div.attr("onclick")
            val id = Regex("""/file/(\d+)""").find(onclick)?.groupValues?.get(1) ?: return@mapNotNull null
            val title = div.selectFirst(".pack-clean-title")?.text()?.trim().orEmpty()
            val ep = Regex("""S\d+E(\d+)""", RegexOption.IGNORE_CASE).find(title)
                ?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null
            ep to "$base/file/$id"
        }
        if (rows.isEmpty()) {
            // fallback: onclick-anchored scan (the div markup can nest)
            Regex("""onclick="window\.open\('/file/(\d+)'[^)]*\)""").findAll(doc.toString()).mapNotNull { m ->
                val after = doc.toString().substring(m.range.last, minOf(m.range.last + 700, doc.toString().length))
                val title = Regex("""pack-clean-title[^>]*>\s*(.*?)\s*<""").find(after)?.groupValues?.get(1).orEmpty()
                val ep = Regex("""S\d+E(\d+)""", RegexOption.IGNORE_CASE).find(title)
                    ?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null
                ep to "$base/file/${m.groupValues[1]}"
            }.toList()
        } else rows
    }.getOrDefault(emptyList())

    // ---------------- Links ----------------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val files = runCatching { parseJson<List<HubFile>>(data) }.getOrNull().orEmpty()
        if (files.isEmpty()) return false
        // 4KHdHub links are Resolver4K's territory: video url extraction and
        // everything after happens there, with the "4KHdHub • " prefix. An
        // episode-aware file routes the 4K page per-episode (only that
        // episode's items resolve); a movie file resolves every quality.
        val fourkFiles = files.filter { f -> f.links.any { Resolver4K.is4k(it) } }
        val restLinks = files.flatMap { it.links }.filterNot { Resolver4K.is4k(it) }.distinct()

        // shared gate: HubResolver opens it on the FIRST watch/iframe video
        // or subtitle url (or when every watch chain ends, or when the
        // priority window expires - whichever comes first)
        val watchFired = CompletableDeferred<Unit>()
        val downloadGate = CompletableDeferred<Unit>()
        coroutineScope {
            // buttons -> targets -> extractors: watch/iframe sources dispatch
            // immediately, download sources arm behind the gate
            launch {
                HubResolver.resolveAll(restLinks, mainUrl, subtitleCallback, callback, watchFired, downloadGate)
            }
            // 4K resolves TOGETHER with the downloads, never after everything
            // else; every 4K file and every link works at the same time
            launch {
                downloadGate.await()
                fourkFiles.amap { f ->
                    val ep = f.episode
                    f.links.filter { Resolver4K.is4k(it) }.distinct().amap { link ->
                        runCatching {
                            if (ep != null) {
                                // series: only the played episode's items resolve
                                Resolver4K.resolveSeriesEpisode(link, ep, subtitleCallback, callback)
                            } else {
                                Resolver4K.resolveMovie(link, subtitleCallback, callback)
                            }
                        }
                    }
                }
            }
        }
        return true
    }
}

// ===================== Typesense (site search API) models =====================

@JsonIgnoreProperties(ignoreUnknown = true)
data class TsResponse(val found: Int? = null, val page: Int? = null, val hits: List<TsHit>? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TsHit(val document: TsDoc? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TsDoc(
    val id: String? = null,
    @JsonProperty("imdb_id") val imdbId: String? = null,
    val permalink: String? = null,
    @JsonProperty("post_title") val postTitle: String? = null,
    @JsonProperty("post_thumbnail") val postThumbnail: String? = null,
    @JsonProperty("post_type") val postType: String? = null,
)

// ===================== PA player (watch online) models =====================

@JsonIgnoreProperties(ignoreUnknown = true)
data class PaPlay(
    @JsonProperty("tmdb_id") val tmdbId: Int? = null,
    @JsonProperty("imdb_id") val imdbId: String? = null,
    val title: String? = null,
    val overview: String? = null,
    val poster: String? = null,
    val landscape: String? = null,
    val thumbnail: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    @JsonProperty("release_date") val releaseDate: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class PaSeries(
    @JsonProperty("imdb_id") val imdbId: String? = null,
    val title: String? = null,
    val overview: String? = null,
    val poster: String? = null,
    val backdrop: String? = null,
    val season: Int? = null,
    val seasons: Map<String, PaSeasonRef>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class PaSeasonRef(
    val number: Int? = null,
    val name: String? = null,
    val year: String? = null,
    val poster: String? = null,
    val completed: Boolean? = null,
    val episodes: Map<String, PaEpisodeRef>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class PaEpisodeRef(
    val number: Int? = null,
    val title: String? = null,
    val runtime: Int? = null,
    val overview: String? = null,
    val still: String? = null,
    /** 1 = the platform has a stream for this episode; 0/absent = unaired */
    val has: Int? = null,
)

// ===================== TMDB (folded into this provider) =====================

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbSearchResponse(val results: List<TmdbSearchItem>? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbSearchItem(
    val id: Int? = null,
    val title: String? = null,
    val name: String? = null,
    @JsonProperty("original_title") val originalTitle: String? = null,
    @JsonProperty("original_name") val originalName: String? = null,
    @JsonProperty("release_date") val releaseDate: String? = null,
    @JsonProperty("first_air_date") val firstAirDate: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbImagesResponse(
    val logos: List<TmdbImageItem>? = null,
    val backdrops: List<TmdbImageItem>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbImageItem(
    @JsonProperty("file_path") val filePath: String? = null,
    @JsonProperty("iso_639_1") val iso6391: String? = null,
)

/** What TMDB adds to the details page: backdrop, logo and description. */
data class TmdbArtwork(
    val id: Int?,
    val backdrop: String?,
    val logo: String?,
    val overview: String?
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbDetailsResponse(
    val overview: String? = null,
    val images: TmdbImagesResponse? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbSeasonResponse(
    @JsonProperty("air_date") val airDate: String? = null,
    val name: String? = null,
    @JsonProperty("poster_path") val posterPath: String? = null,
    val episodes: List<TmdbEpisode>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbEpisode(
    @JsonProperty("episode_number") val episodeNumber: Int? = null,
    val name: String? = null,
    val overview: String? = null,
    @JsonProperty("air_date") val airDate: String? = null,
    @JsonProperty("still_path") val stillPath: String? = null,
)

/** What TMDB adds to a series: the season's air year, poster and episode meta. */
data class TmdbSeasonData(
    val year: Int? = null,
    val poster: String? = null,
    val episodes: Map<Int, TmdbEpisode> = emptyMap(),
)

/**
 * TMDB for HDHub4u.
 *
 * Resolution order (per spec):
 *  1. A known TMDB id (from the watch-online page __PA_PLAY__.tmdb_id) is used
 *     directly and no search happens.
 *  2. Otherwise an IMDb id is resolved via /find?external_source=imdb_id.
 *  3. Otherwise the title is searched:
 *     - First with the year (primary_release_year / first_air_date_year),
 *       then without the year when nothing came back.
 *     - Only results whose name matches the title exactly (case ignored) are
 *       accepted; a year match alone is never accepted.
 *     - Pick from the exact-name results in this order:
 *       exact year -> within +/- 1 year -> a single exact-name result -> nothing.
 *
 * Title cleaning is only for the TMDB query; the app always shows the cleaned
 * site title (cut after the first bracket, see [displayTitle]). Stripped for
 * the query: "(...)" and "[...]" groups, quality/source markers, everything
 * after the (Year)/(Season N) block and after a pipe.
 *
 * Backdrop language order: no language -> en -> hi -> bn -> any. Logo:
 * en -> no language -> hi -> bn -> any. SVG logos are never used.
 *
 * The details call also carries the overview: it becomes the description of
 * the details page, ahead of the watch platform's overview and the site
 * storyline. Episode descriptions already come from the season metadata.
 */
object Tmdb {
    private const val API = "https://api.themoviedb.org/3"
    private const val KEY = "1865f43a0549ca50d341dd9ab8b29f49"
    private const val IMG = "https://image.tmdb.org/t/p/original"

    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    private val QUALITY_MARKERS = listOf(
        "WEB-DL", "WEB DL", "WEBDL", "WEBRip", "WEB-Rip", "WEB Rip", "HDTC", "HDCam", "CAMRip",
        "HDRip", "HD-Rip", "BluRay", "BRRip", "DS4K", "2160p", "1080p", "720p", "576p", "480p",
        "360p", "x264", "x265", "HEVC", "AV1", "10Bit", "Dual Audio", "Multi Audio",
        "Full Movie", "ALL Episodes", "All Episodes", "Complete", "AMZN", "NF Series",
        "PrimeVideo", "JioHotStar", "JioHotstar", "SonyLiV", "ZEE5", "Voot", "V3", "HQ-HDTC",
        "HQ", "HDTS",
    )

    private fun norm(s: String?): String? =
        s?.trim()?.replace(Regex("\\s+"), " ")?.lowercase()

    private fun TmdbSearchItem.year(): Int? =
        (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull()

    private fun TmdbSearchItem.sameName(title: String): Boolean {
        val t = norm(title)
        return listOf(this.title, name, originalTitle, originalName).any { norm(it) == t }
    }

    /** Clean a site title for the TMDB query only. The app title stays untouched. */
    fun searchTitle(siteTitle: String): String {
        // "Name (2026) DS4K WEB-DL ..." / "Name (Season 5) WEB-DL ..." -> "Name"
        var t = siteTitle
        Regex("^(.*?)\\s*\\((?:\\d{4}|Season\\s*[^)]*)\\)", RegexOption.IGNORE_CASE)
            .find(t)?.let { t = it.groupValues[1] }
        // drop (...) and [...] groups
        t = t.replace(Regex("\\([^)]*\\)|\\[[^]]*\\]"), " ")
        // cut at every quality / source marker
        for (marker in QUALITY_MARKERS) {
            val i = Regex(Regex.escape(marker), RegexOption.IGNORE_CASE).find(t)
            if (i != null && i.range.first >= 2) {
                t = t.substring(0, i.range.first)
            }
        }
        // cut after a pipe and trim separators
        t = t.substringBefore("|")
        return t.replace(Regex("\\s+"), " ").trim(' ', '.', ':', '-', '–', '—', '|').trim()
            .ifBlank { siteTitle.substringBefore("|").trim() }
    }

    private suspend inline fun <reified T> getJson(url: String): T = mapper.readValue(app.get(url).text)

    /** The (year, title) pair the site title carries, used for the year filter. */
    fun yearOf(siteTitle: String): Int? =
        Regex("\\((\\d{4})\\)").find(siteTitle)?.groupValues?.get(1)?.toIntOrNull()

    suspend fun resolve(
        tmdbId: Int?,
        imdbId: String?,
        siteTitle: String,
        year: Int?,
        isMovie: Boolean
    ): TmdbArtwork {
        val kind = if (isMovie) "movie" else "tv"
        return try {
            val id = resolveId(tmdbId, imdbId, siteTitle, year, isMovie)
                ?: return TmdbArtwork(null, null, null, null)
            // details + images in one call: the overview becomes the page
            // description, the appended images carry every language so the
            // backdrop/logo priority below stays unchanged
            val details =
                getJson<TmdbDetailsResponse>("$API/$kind/$id?api_key=$KEY&append_to_response=images")
            val images = details.images
            TmdbArtwork(
                id,
                pickImage(images?.backdrops, nullsFirst = true),
                pickImage(images?.logos, nullsFirst = false),
                details.overview?.trim()?.takeIf { it.isNotBlank() }
            )
        } catch (_: Exception) {
            TmdbArtwork(null, null, null, null)
        }
    }

    /**
     * TMDB season metadata: episode title / description / air date / still for
     * the RIGHT season (the season number the site carries), plus the season's
     * air year and poster. Returns null when the show cannot be resolved.
     */
    suspend fun seasonEpisodes(
        tmdbId: Int?,
        imdbId: String?,
        siteTitle: String,
        year: Int?,
        season: Int
    ): TmdbSeasonData? = try {
        val id = resolveId(tmdbId, imdbId, siteTitle, year, isMovie = false) ?: return null
        val res = getJson<TmdbSeasonResponse>("$API/tv/$id/season/$season?api_key=$KEY")
        TmdbSeasonData(
            year = res.airDate?.take(4)?.toIntOrNull(),
            poster = res.posterPath?.takeIf { it.isNotBlank() }?.let { "$IMG$it" },
            episodes = res.episodes.orEmpty()
                .filter { (it.episodeNumber ?: 0) > 0 }
                .associate { it.episodeNumber!! to it }
        )
    } catch (_: Exception) {
        null
    }

    /** tmdb id from __PA_PLAY__, else /find by imdb id, else the title search. */
    private suspend fun resolveId(
        tmdbId: Int?,
        imdbId: String?,
        siteTitle: String,
        year: Int?,
        isMovie: Boolean
    ): Int? = tmdbId ?: findByImdb(imdbId, isMovie) ?: searchId(siteTitle, year, isMovie)

    /** /find/<imdbId>?external_source=imdb_id -> first movie/tv result id. */
    private suspend fun findByImdb(imdbId: String?, isMovie: Boolean): Int? {
        if (imdbId.isNullOrBlank()) return null
        return try {
            val tree = mapper.readTree(
                app.get("$API/find/$imdbId?api_key=$KEY&external_source=imdb_id").text
            )
            val key = if (isMovie) "movie_results" else "tv_results"
            val arr = tree.get(key) ?: return null
            (0 until arr.size()).mapNotNull { arr.get(it)?.get("id")?.asInt() }.firstOrNull()
        } catch (_: Exception) {
            null
        }
    }

    /** Title search with the spec rules (year first, exact name, year ladder). */
    private suspend fun searchId(siteTitle: String, year: Int?, isMovie: Boolean): Int? {
        val kind = if (isMovie) "movie" else "tv"
        val title = searchTitle(siteTitle)
        if (title.isBlank()) return null
        val query = URLEncoder.encode(title, "UTF-8")
        suspend fun results(extra: String): List<TmdbSearchItem> = try {
            getJson<TmdbSearchResponse>("$API/search/$kind?api_key=$KEY&query=$query$extra")
                .results.orEmpty().filter { it.id != null && it.sameName(title) }
        } catch (_: Exception) {
            emptyList()
        }
        val yearParam = if (isMovie) "primary_release_year" else "first_air_date_year"
        // year first, then name only
        val exact = (year?.let { results("&$yearParam=$it") }.orEmpty())
            .ifEmpty { results("") }
        if (exact.isEmpty()) return null

        return year?.let { y ->
            exact.firstOrNull { it.year() == y }?.id
                ?: exact.firstOrNull { (it.year() ?: 0).let { r -> kotlin.math.abs(r - y) <= 1 } }?.id
        } ?: exact.singleOrNull()?.id
    }

    /** language priority: backdrop null->en->hi->bn->any, logo en->null->hi->bn->any; never svg */
    private fun pickImage(list: List<TmdbImageItem>?, nullsFirst: Boolean): String? {
        val items = list.orEmpty()
            .filter { !it.filePath.isNullOrBlank() && !it.filePath.endsWith(".svg", true) }
        if (items.isEmpty()) return null
        val order = if (nullsFirst) listOf(null, "en", "hi", "bn") else listOf("en", null, "hi", "bn")
        val chosen = order.firstNotNullOfOrNull { l -> items.firstOrNull { it.iso6391 == l } }
            ?: items.first()
        return chosen.filePath?.let { "$IMG$it" }
    }
}
