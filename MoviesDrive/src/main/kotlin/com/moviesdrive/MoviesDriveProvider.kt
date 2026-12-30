package com.moviesdrive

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
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.net.URLEncoder

/** One downloadable entry: the playable host links of one file / one episode quality. */
data class MdFile(
    val label: String = "",
    val links: List<String> = emptyList()
)

/**
 * One download button row of a post, with the context it appeared in:
 * the season of the heading above it and the button's own text (quality,
 * size, "Single Episode" ...). The url itself is a middle page
 * (mdrive.lol archive) or a hubcloud file search - both are resolved
 * separately, because the page behind the button decides whether it
 * holds one file or one episode per block.
 */
data class MdSource(
    val season: Int? = null,
    val label: String = "",
    val url: String = ""
)

/**
 * What one resolved source holds:
 *  - episodes: playable links keyed by (season, episode) - archive pages
 *    with "EP01/EP02 ..." blocks and hubcloud file searches;
 *  - file: the single playable file of a movie-style button.
 */
data class Resolved(
    val episodes: Map<Pair<Int, Int>, MdFile> = emptyMap(),
    val file: MdFile? = null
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
// of one family (hubcloud.foo/new6.filepress.lat/...) all route to their
// own extractor while a token appearing only in a path or query can
// never trigger a match.
// ───────────────────────────────────────────────────────────
internal object OwnExtractors {

    // one instance per extractor family this extension ships
    private val hubCloud  = HubCloud()
    private val hubDrive  = HubDrive()
    private val vCloud    = VCloud()
    private val gdflix    = Gdflix()
    private val gdLink    = GdLink()
    private val driveBot  = DriveBot()
    private val goFile    = GoFile()
    private val filepress = Filepress()
    private val filebee   = Filebee()
    private val fastxyz  = Fastxyz()
    private val playDrive = PlayDrive()
    private val play4u    = Play4u()
    private val m4uPlay   = M4uPlay()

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
                h.contains("hubcloud")  -> { hubCloud.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("hubdrive")  -> { hubDrive.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("vcloud")    -> { vCloud.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("gdflix")    -> { gdflix.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("gdlink")    -> { gdLink.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("drivebot")  -> { driveBot.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("gofile")    -> { goFile.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("filepress") -> { filepress.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("filebee")   -> { filebee.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("fastxyz")  -> { fastxyz.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("playdrive") -> { playDrive.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("play4u")    -> { play4u.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("m4uplay")   -> { m4uPlay.getUrl(url, referer, subtitleCallback, callback); true }
                else -> loadExtractor(url, referer, subtitleCallback, callback)
            }
        } catch (_: Exception) {
            false
        }
    }
}

class MoviesDriveProvider : MainAPI() {
    override var mainUrl = "https://new8.moviesdrive.cyou"
    override var name = "MoviesDrive"
    override var lang = "hi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "" to "Latest Releases",
        "category/bollywood/" to "Bollywood",
        "category/hollywood/" to "Hollywood",
        "category/south/" to "South Indian",
        "category/hindi-dubbed/" to "Hindi Dubbed",
        "category/web/" to "Web Series",
        "category/k-drama/" to "K-Drama"
    )

    companion object {
        /** the site's search endpoint (the ?s= page is JS rendered) */
        private const val SEARCH_API = "/search.php"

        /** the hubcloud file search that some older posts link instead of archives */
        private const val RECOVER_API = "https://hubcloud.mov/drive/search-recover.php"

        /** hosts a download/watch button can point at that this plugin can play */
        private val TARGET_HOST = Regex(
            """(?i)(mdrive\.lol|hubcloud\.|hubdrive\.|gdflix|gdlink\.|filebee\.|filepress\.|drivebot""" +
                """|gofile\.io|playdrive\.vip|play4u\.org|m4uplay|fuckingfast\.net|transfer\.it""" +
                """|pixeldrain|vcloud\.my|fastxyz|only-apis\.com)"""
        )

        private val headers = SITE_UA

        /** season chunk: "(Season 2)", "Season 1 & 3", "(Season1 - 8)" */
        private val SEASON_RE =
            Regex("""(?i)\(?\s*Season\s*(\d{1,2}(?:\s*[-–&+]\s*\d{1,2})*)\s*\)?""")

        /** "S01" / "(S02 Ep08 Added)" style season markers */
        private val SXX_RE = Regex("""(?i)\bS(\d{1,2})\b""")

        /** tag words the display title stops at (matched as whole words only,
         *  so a word that is part of a name never cuts) */
        private val DISPLAY_MARKERS = listOf(
            "WEB-DL", "WEB DL", "WEBDL", "WEBRip", "WEB Rip", "HDTC", "HDCam", "CAMRip", "HDTS",
            "HDRip", "HD-Rip", "BluRay", "BRRip", "DVDRip", "DS4K", "2160p", "1080p", "720p",
            "576p", "480p", "360p", "4K", "IMAX", "UNRATED", "SDR", "x264", "x265", "HEVC",
            "AV1", "10Bit", "Dual Audio", "Multi Audio", "Full Movie", "Complete", "ESubs",
            "ESub", "Sub", "Hindi", "English", "Korean", "Tagalog", "Chinese", "Tamil", "Telugu",
            "Kannada", "Malayalam", "Bengali", "Punjabi", "Marathi", "Dubbed", "ORG", "LiNE",
            "CLEAN", "NETFLIX", "AMZN", "HBO", "Hotstar", "JioHotstar", "Jio-Hotstar", "Disney",
            "MX Player", "HunGama", "Hoichoi", "ULLU", "SonyLIV", "ZEE5", "ZEE", "Voot",
            "JioCinema", "Aha", "Kdrama", "K-Drama", "Korean Drama", "Series", "Movie", "Anime",
            "DD5.1"
        )

        /** labels of the info block fields (a value may follow on the next line) */
        private val INFO_LABEL = Regex(
            """(?i)(?:Movie Name|Series Name|Full Name|Season|Episodes?|Language|Subtitles?""" +
                """|Released Year|Release Year|Country|Genres?|Director|Writer|Stars|Quality|Format|Size""" +
                """|Awards|Original Language|IMDb?\s*Rating|Rated|Complete Zip|Episode Size)\s*:?\s*$"""
        )

        /**
         * Display title shown everywhere in the app (mainpage, search,
         * recommendations, details fallback). Keeps the identity parts of the
         * raw site title and drops the release-note noise:
         *
         *  "The Great Indian Kapil Show (Season 5) 2026 [Hindi] NETFLIX ..."
         *      -> "The Great Indian Kapil Show (Season 5)"
         *  "Download Worlds End Harem Season 1 (2021) Hindi Sub [Anime ..."
         *      -> "Worlds End Harem Season 1 (2021)"
         *  "Ramayana: Rise of a Legend (2026) WEB-DL [Hindi ...] Full Movie"
         *      -> "Ramayana: Rise of a Legend (2026)"
         *  "[18+] Game of Thrones (Season1 - 8) Dual Audio ..."
         *      -> "[18+] Game of Thrones (Season1 - 8)"
         *
         * Rules:
         *  - the season chunk is always kept (bracketed or plain);
         *  - a bracketed year right after the season chunk is kept
         *    ("Season 1 (2021)"), a plain one is dropped
         *    ("(Season 5) 2026" - release info);
         *  - tag words between the name and the season are cut and the season
         *    is re-attached to the clean name, so network words never survive;
         *  - the [18+] tag is part of the title and always kept.
         */
        fun displayTitle(rawTitle: String): String {
            var t = rawTitle.trim()
            t = Regex("""(?i)^Download\s+""").replace(t, "")
            if (t.isBlank()) return rawTitle.trim()

            val season = SEASON_RE.find(t)
            if (season != null) {
                val chunk = season.value.trim()
                val before = t.substring(0, season.range.first)
                val after = t.substring(season.range.last + 1)
                // a bracketed year directly after the season belongs to the identity
                val yearAfter = Regex("""^\s*\(\d{4}\)""").find(after)?.value ?: ""
                val name = cutAtMarker(before).trim(' ', '.', ':', '-', '–', '—')
                return if (name.isBlank()) {
                    (chunk + yearAfter).trim()
                } else {
                    listOfNotNull(name, chunk, yearAfter.ifBlank { null }).joinToString(" ").trim()
                }
            }

            // no season chunk: cut at the first tag word, keep the rest
            val cut = cutAtMarker(t).trim(' ', '.', ':', '-', '–', '—')
            return cut.ifBlank { t }
        }

        /** first index of any whole-word marker inside s, or s.length */
        private fun cutAtMarker(s: String): String {
            var best = s.length
            for (marker in DISPLAY_MARKERS) {
                val i = Regex("""(?i)(?:^|[^A-Za-z0-9])${Regex.escape(marker)}\b""")
                    .find(s)?.range?.first ?: continue
                if (i in 2 until best) best = i
            }
            return s.substring(0, best)
        }

        /**
         * Poster-corner badge for mainpage and search cards. Sources, best
         * first: the card's own badge span (CAM / 4K / FHD / BluRay ...),
         * then the quality markers inside the raw title.
         */
        fun badge(label: String?, title: String): SearchQuality? {
            val t = label?.trim()?.takeIf { it.isNotBlank() }
            if (t != null) {
                val q = when {
                    t.contains("4K", true) || t.contains("2160", true) -> SearchQuality.FourK
                    t.contains("CAM", true) || t.contains("TC", true) || t.contains("TS", true) ->
                        SearchQuality.HdCam
                    t.contains("BluRay", true) || t.contains("BR", true) -> SearchQuality.BlueRay
                    t.contains("HDR", true) -> SearchQuality.HDR
                    t.contains("FHD", true) || t.contains("1080", true) || t.contains("HD", true) ||
                        t.contains("720", true) -> SearchQuality.HD
                    t.contains("WEB", true) -> SearchQuality.WebRip
                    else -> null
                }
                if (q != null) return q
            }
            return badgeFromTitle(title)
        }

        private fun badgeFromTitle(title: String): SearchQuality? = when {
            Regex("""(?i)\bDS4K\b|\b4K\b|2160p|\bUHD\b""").containsMatchIn(title) -> SearchQuality.FourK
            Regex("""(?i)HDTC|HDCam|CAMRip|HDTS|HQ-HDTC""").containsMatchIn(title) -> SearchQuality.HdCam
            Regex("""(?i)BluRay|BRRip""").containsMatchIn(title) -> SearchQuality.BlueRay
            Regex("""(?i)\bHDR\b""").containsMatchIn(title) -> SearchQuality.HDR
            Regex("""(?i)WEB[- ]?DL|WEBRip|HDRip|\bWEB\b""").containsMatchIn(title) -> SearchQuality.WebRip
            Regex("""(?i)\bHD\b""").containsMatchIn(title) -> SearchQuality.HD
            else -> null
        }

        /** image.tmdb.org posters: use original size for the details view. */
        fun upscalePoster(url: String?): String? =
            url?.takeIf { it.contains("image.tmdb.org") }?.replace("/w200/", "/original/")
                ?.replace("/w400/", "/original/")
                ?.replace("/w500/", "/original/")
                ?: url

        /** season number of a "Season N" / "(Season N - M)" text, null when absent */
        fun seasonOf(text: String): Int? =
            SEASON_RE.find(text)?.groupValues?.get(1)?.substringBefore(" ")?.trim()?.toIntOrNull()
                ?: SXX_RE.find(text)?.groupValues?.get(1)?.toIntOrNull()

        /** episode number of an archive block header: "EP01 - 480p [207 MB]" */
        fun episodeOfHeader(text: String): Int? =
            Regex("""(?i)(?:^|[\s/)\]])E[Pp]\s*0*(\d{1,3})\b""").find(text)?.groupValues?.get(1)
                ?.toIntOrNull()

        /** (season, episode) pair of a file name: "Show.S01E11.720p.mkv" */
        fun seasonEpisodeOf(fileName: String): Pair<Int, Int>? {
            Regex("""(?i)[._ ]S(\d{1,2})[._ ]?E(\d{1,3})\b""").find(fileName)?.let {
                val s = it.groupValues[1].toIntOrNull() ?: return null
                val e = it.groupValues[2].toIntOrNull() ?: return null
                return s to e
            }
            val e = episodeOfHeader(fileName) ?: return null
            return (SXX_RE.find(fileName)?.groupValues?.get(1)?.toIntOrNull() ?: 1) to e
        }

        /**
         * A file that covers a range of episodes ("S01E01 TO 12", "E01-E04")
         * carries no single-episode data: those files are skipped entirely.
         */
        fun isPairedEpisodes(fileName: String): Boolean =
            Regex("""(?i)[._ ]S\d{1,2}E\d{1,3}\s*(?:TO|[-])[._ ]*(?:E?\s*\d{1,3})""")
                .containsMatchIn(fileName) ||
                Regex("""(?i)\bE\d{1,3}\s*[-]\s*E\d{1,3}\b""").containsMatchIn(fileName) ||
                Regex("""(?i)\bEp\s*\d{1,3}\s*(?:TO|[-])\s*\d{1,3}\b""").containsMatchIn(fileName)

        /** series post detection: slug keywords + season text */
        fun isSeriesPost(href: String, rawTitle: String): Boolean =
            href.contains("season") || href.contains("web-series") ||
                SEASON_RE.containsMatchIn(rawTitle) ||
                Regex("""(?i)\(S\d{1,2}\b""").containsMatchIn(rawTitle) ||
                Regex("""(?i)\bseries\b""").containsMatchIn(rawTitle) ||
                Regex("""(?i)\bkdrama\b|\bk-drama\b""").containsMatchIn(rawTitle)

        /**
         * Domain fixes before an url reaches an extractor:
         *  - hubcloud.foo mirrors serve through hubcloud.mov;
         *  - new2.filepress.cloud serves through new6.filepress.lat;
         *  - the only-apis.com front answers the same files as gdflix.vip.
         */
        fun normalize(url: String): String {
            var u = url
            u = u.replace(Regex("""(?i)(https?://)hubcloud\.foo(/)""")) { m ->
                "${m.groupValues[1]}hubcloud.mov${m.groupValues[2]}"
            }
            u = u.replace(Regex("""(?i)(https?://)new2\.filepress\.cloud(/)""")) { m ->
                "${m.groupValues[1]}new6.filepress.lat${m.groupValues[2]}"
            }
            u = u.replace(Regex("""(?i)(https?://)only-apis\.com(/file/)""")) { m ->
                "${m.groupValues[1]}gdflix.vip${m.groupValues[2]}"
            }
            return u
        }

        /** quality + size label of a button or block header: "480p [207 MB]" -> "480p 207MB" */
        fun qualityLabel(text: String): String {
            val quality = Regex("""(?i)(2160p|1440p|1080p|720p|576p|480p|360p)""").find(text)?.value
                ?: if (Regex("""(?i)\b4K\b""").containsMatchIn(text)) "2160p" else null
            val size = Regex("""\[([^\]]*)\]""").findAll(text).lastOrNull()?.groupValues?.get(1)
                ?.let { Regex("""(?i)(\d+(?:\.\d+)?\s*(?:GB|MB))""").find(it)?.groupValues?.get(1) }
                ?: Regex("""(?i)\b(\d+(?:\.\d+)?\s*(?:GB|MB))\b""").find(text)?.groupValues?.get(1)
            return listOfNotNull(quality, size).joinToString(" ").ifBlank { "Video" }
        }
    }

    // ---------------- Home ----------------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = when {
            request.data.isEmpty() -> if (page <= 1) "$mainUrl/" else "$mainUrl/page/$page/"
            page <= 1 -> "$mainUrl/${request.data}"
            else -> "$mainUrl/${request.data}page/$page/"
        }
        val doc = app.get(url, headers = headers).document
        val items = doc.select("a:has(div.poster-card)").mapNotNull { it.toCard() }
        // the numbered pagination bar links the next page only while it exists
        val hasMore = items.isNotEmpty() &&
            doc.selectFirst("nav.pagination a[href*='/page/${page + 1}/']") != null
        return newHomePageResponse(HomePageList(request.name, items), hasMore)
    }

    // ---------------- Search (the site's search.php api) ----------------

    override suspend fun search(query: String, page: Int): SearchResponseList {
        if (query.isBlank()) return newSearchResponseList(emptyList(), false)
        val res = app.get(
            "$mainUrl$SEARCH_API?q=${URLEncoder.encode(query, "UTF-8")}&page=$page",
            headers = headers + mapOf(
                "Accept" to "application/json",
                "Referer" to "$mainUrl/"
            )
        )
        val d = res.parsedSafe<LookupResponse>() ?: return newSearchResponseList(emptyList(), false)
        val items = d.hits.orEmpty().mapNotNull { it.toHit() }.distinctBy { it.url }
        val perPage = maxOf(1, d.hits?.size ?: 1)
        val hasMore = items.isNotEmpty() && page * perPage < (d.found ?: 0)
        return newSearchResponseList(items, hasMore)
    }

    /** mainpage card (the a wraps div.poster-card) */
    private fun Element.toCard(): SearchResponse? {
        val href = fixUrlNull(attr("href")) ?: return null
        val img = selectFirst("img")
        val rawTitle = selectFirst(".poster-title")?.text()?.trim()?.ifBlank { null }
            ?: img?.attr("alt")?.trim()?.ifBlank { null }
            ?: return null
        val title = displayTitle(rawTitle)
        val poster = upscalePoster(img?.attr("src")?.ifBlank { null } ?: img?.attr("data-src"))
        val year = Regex("""\b(\d{4})\b""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
        val quality = badge(selectFirst(".poster-quality")?.text()?.trim(), rawTitle)
        return searchResponse(title, href, rawTitle, poster, year, quality)
    }

    /** search api hit */
    private fun LookupHit.toHit(): SearchResponse? {
        val docc = document ?: return null
        val href = fixUrlNull(docc.permalink ?: return null) ?: return null
        val rawTitle = docc.postTitle?.trim()?.ifBlank { null } ?: return null
        val title = displayTitle(rawTitle)
        val poster = upscalePoster(docc.postThumbnail)
        val year = Regex("""\b(\d{4})\b""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
        val quality = badge(null, rawTitle)
        return searchResponse(title, href, rawTitle, poster, year, quality)
    }

    /** one card result: series cards use the series constructor */
    private fun searchResponse(
        title: String,
        href: String,
        rawTitle: String,
        poster: String?,
        year: Int?,
        quality: SearchQuality?
    ): SearchResponse {
        return if (isSeriesPost(href, rawTitle)) {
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
        val rawTitle = doc.selectFirst("h1")?.text()?.trim().orEmpty()
        val info = infoLines(doc)

        // the site's own clean title when present, else the cleaned h1;
        // the season chunk of the raw title is kept so the post's own
        // season stays visible ("Dark" + "(Season 2)")
        val siteName = infoName(info)
        val title = siteName?.let { name ->
            val chunk = if (isSeriesPost(url, rawTitle)) {
                SEASON_RE.find(rawTitle)?.value?.trim()
                    ?: SXX_RE.find(rawTitle)?.let { "(Season ${it.groupValues[1]})" }
            } else null
            listOfNotNull(name, chunk).joinToString(" ").trim()
        } ?: displayTitle(rawTitle).ifBlank { rawTitle }

        val year = Regex("""\b(\d{4})\b""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
            ?: infoYear(info)
        val score = Score.from10(infoRating(info))
        val imdbId = doc.selectFirst("a[href*=imdb.com/title]")?.attr("href")
            ?.let { Regex("""(tt\d+)""").find(it)?.groupValues?.get(1) }
        val siteRated = infoRated(info)
        val plot = storyline(doc)
        val poster = upscalePoster(doc.selectFirst("img[src*=image.tmdb.org]")?.attr("abs:src"))
        // recommendations: the sidebar links carry no poster urls, so each
        // one is resolved through TMDB (poster language order en -> hi ->
        // bn -> no language -> any)
        val recs = doc.select("ul.recent-posts li a[href]").mapNotNull { it.toRecData() }
            .filter { it.href != url }
            .amap { it.toRecResponse() }

        // watch-online embed: one link for the whole post; per-episode urls
        // are derived from it below (the embed resolves s-XX/ep-YY itself)
        val watchUrl = doc.selectFirst("a[href*=playdrive]")?.attr("abs:href")

        // download sources with their section context, in page order
        val sources = collectSources(doc)

        // resolve every unique source in parallel (several sections can share
        // one archive url); the first occurrence carries the season context
        val resolved = HashMap<String, Resolved>()
        sources.distinctBy { it.url }.amap { src ->
            src.url to runCatching { resolveSource(src) }.getOrDefault(Resolved())
        }.forEach { (k, v) -> resolved[k] = v }

        // episodes per (season, episode): every source states its own season
        val files = LinkedHashMap<Pair<Int, Int>, MutableList<MdFile>>()
        for (src in sources) {
            val r = resolved[src.url] ?: continue
            for ((key, file) in r.episodes) {
                files.getOrPut(key) { mutableListOf() }.add(file)
            }
        }

        // single-file entries (movie-style buttons: every quality links one
        // full file through its own archive)
        val singleFiles = mutableListOf<MdFile>()
        for (src in sources) {
            val r = resolved[src.url] ?: continue
            r.file?.let { singleFiles.add(MdFile(qualityLabel(src.label), it.links)) }
        }

        return if (isSeriesPost(url, rawTitle)) {
            if (files.isNotEmpty() || singleFiles.isEmpty()) {
                // episode lists - and zip-only posts: a series with no
                // episode list at all (nothing playable is invented for them)
                loadSeries(url, title, year, imdbId, watchUrl, score, plot, poster, siteRated, recs, files)
            } else {
                // a series post whose downloads are single full files: shown
                // as a movie so the files stay playable
                loadMovie(url, title, year, imdbId, watchUrl, score, plot, poster, siteRated, recs, singleFiles)
            }
        } else {
            loadMovie(url, title, year, imdbId, watchUrl, score, plot, poster, siteRated, recs, singleFiles)
        }
    }

    // ---------------- Movie ----------------

    private suspend fun loadMovie(
        url: String,
        title: String,
        year: Int?,
        imdbId: String?,
        watchUrl: String?,
        score: Score?,
        plot: String?,
        poster: String?,
        siteRated: String?,
        recs: List<SearchResponse>,
        singleFiles: List<MdFile>
    ): LoadResponse {
        val files = singleFiles.toMutableList()
        if (watchUrl != null) files.add(MdFile("Watch Online", listOf(watchUrl)))

        val art = Tmdb.resolve(null, imdbId, title, year, isMovie = true)
        return newMovieLoadResponse(title, url, TvType.Movie, files.toJson()) {
            this.posterUrl = poster ?: art.poster
            this.backgroundPosterUrl = art.backdrop
            this.logoUrl = art.logo
            this.year = art.year ?: year
            this.plot = art.overview ?: plot
            this.score = score
            this.recommendations = recs
            this.contentRating = art.certification ?: siteRated
        }
    }

    // ---------------- Series ----------------

    private suspend fun loadSeries(
        url: String,
        title: String,
        year: Int?,
        imdbId: String?,
        watchUrl: String?,
        score: Score?,
        plot: String?,
        poster: String?,
        siteRated: String?,
        recs: List<SearchResponse>,
        files: LinkedHashMap<Pair<Int, Int>, MutableList<MdFile>>
    ): LoadResponse {
        // per-episode watch-online urls from the post embed: the player
        // resolves /e/<code>/s-XX/ep-YY for itself
        if (watchUrl != null && files.isNotEmpty()) {
            val base = watchUrl.trimEnd('/')
            files.keys.forEach { (s, e) ->
                files.getValue(s to e).add(
                    MdFile("Watch Online", listOf("$base/s-%02d/ep-%02d".format(s, e)))
                )
            }
        }

        val art = Tmdb.resolve(null, imdbId, title, year, isMovie = false)
        // TMDB episode data lands on the site's own episodes only - one
        // request per season, the episode_number decides which entry belongs
        // to which episode (list order is never used, gaps get nothing)
        val tmdbEps = art.id?.let { Tmdb.episodes(it, files.keys.map { it.first }.distinct()) }
            ?: emptyMap()

        val episodes = files.entries
            .sortedWith(compareBy({ it.key.first }, { it.key.second }))
            .map { (key, list) ->
                val meta = tmdbEps[key]
                newEpisode(list.distinctBy { it.links.first() }.toJson()) {
                    this.season = key.first
                    this.episode = key.second
                    this.name = meta?.name
                    this.description = meta?.description
                    this.posterUrl = meta?.still
                    meta?.airDate?.let { addDate(it) }
                }
            }

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster ?: art.poster
            this.backgroundPosterUrl = art.backdrop
            this.logoUrl = art.logo
            this.year = art.year ?: year
            this.plot = art.overview ?: plot
            this.score = score
            this.recommendations = recs
            this.contentRating = art.certification ?: siteRated
        }
    }

    // ---------------- Info block helpers ----------------

    /**
     * The post's info block as flat lines ("Series Name:" / "Released Year:" /
     * "IMDb Rating:- 8.7/10" ...). The block layout varies between posts (own
     * paragraphs, br-lines inside one heading, one div per field), so every
     * block boundary of the content area becomes a line; the label emojis
     * stay in front of the labels and the matching below never anchors at 0.
     */
    private fun infoLines(doc: Document): List<String> {
        val scope = doc.selectFirst("main, article, .entry-content") ?: doc
        return scope.html()
            .replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("""</(?:div|p|h\d|li|table|tr)>""", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("""<[^>]+>"""), " ")
            .let { Parser.unescapeEntities(it, false) }
            .split('\n')
            .map { it.replace(Regex("""\s+"""), " ").trim() }
            .filter { it.isNotBlank() }
    }

    /** "Movie Name" / "Series Name" / "Full Name" - the value can share the line or follow it. */
    private fun infoName(lines: List<String>): String? {
        for ((i, line) in lines.withIndex()) {
            val m = Regex("""(?i)(?:Movie Name|Series Name|Full Name)\s*:?\s*(.*)$""")
                .find(line) ?: continue
            val own = m.groupValues[1].trim().trim(' ', ':', '-').trim()
            if (own.length >= 2) return own
            val next = lines.getOrNull(i + 1)?.trim()?.trim(' ', ':', '-')?.trim() ?: continue
            if (next.length >= 2 && !INFO_LABEL.containsMatchIn(next)) return next
        }
        return null
    }

    /** "Released Year: 2017" / "Release Year" - the year can follow the label on the next line. */
    private fun infoYear(lines: List<String>): Int? {
        for ((i, line) in lines.withIndex()) {
            val m = Regex("""(?i)(?:Released Year|Release Year)\s*:?\s*(\d{4})""").find(line)
            if (m != null) return m.groupValues[1].toIntOrNull()
            if (Regex("""(?i)(?:Released Year|Release Year)\s*:?\s*$""").containsMatchIn(line)) {
                lines.getOrNull(i + 1)?.let {
                    Regex("""(\d{4})""").find(it)?.groupValues?.get(1)?.toIntOrNull()
                }?.let { return it }
            }
        }
        return null
    }

    /** "IMDb Rating:- 8.7/10" anywhere in the info block. */
    private fun infoRating(lines: List<String>): Double? {
        val joined = lines.joinToString(" ")
        return Regex("""(?i)IM[D]?[Bb]?\s*Rating\s*[:\-]?\s*([0-9.]+)\s*/""").find(joined)
            ?.groupValues?.get(1)?.toDoubleOrNull()
    }

    /** "Rated: TV-MA" / "Rated: PG-13" - the site's own age rating. */
    private fun infoRated(lines: List<String>): String? =
        lines.firstNotNullOfOrNull { line ->
            Regex("""(?i)\bRated\s*:?\s*([A-Za-z0-9+\-]{2,12})""").find(line)?.groupValues?.get(1)
        }

    /** the text after the "Storyline" heading (skips empty siblings). */
    private fun storyline(doc: Document): String? {
        val h = doc.selectFirst("h2:contains(Storyline), h3:contains(Storyline), h4:contains(Storyline)")
            ?: return null
        var el: Element? = h.nextElementSibling()
        var guard = 0
        while (el != null && guard++ < 3) {
            val t = el!!.text().trim()
            if (t.length > 20) return t
            el = el!!.nextElementSibling()
        }
        return null
    }

    /** sidebar recommendation raw data (the site links carry no poster urls) */
    private class RecEntry(
        val title: String,
        val href: String,
        val year: Int?,
        val series: Boolean
    )

    private fun Element.toRecData(): RecEntry? {
        val href = fixUrlNull(attr("href")) ?: return null
        val rawTitle = text().trim().ifBlank { return null }
        return RecEntry(
            displayTitle(rawTitle),
            href,
            Regex("""\b(\d{4})\b""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull(),
            isSeriesPost(href, rawTitle)
        )
    }

    /**
     * One recommendation card with its TMDB poster (the sidebar itself has
     * no images). Artwork failures simply leave the card without a poster.
     */
    private suspend fun RecEntry.toRecResponse(): SearchResponse {
        val art = runCatching {
            Tmdb.resolve(null, null, title, year, isMovie = !series)
        }.getOrNull()
        return if (series) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.year = year
                this.posterUrl = art?.poster
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.year = year
                this.posterUrl = art?.poster
            }
        }
    }

    // ---------------- Download sources ----------------

    /**
     * Every download button of the post in page order, with the season of
     * the heading above it. Zip packs are dropped here (a zip of a whole
     * season is not a playable entry), the watch-online link is separate.
     */
    private fun collectSources(doc: Document): List<MdSource> {
        val out = mutableListOf<MdSource>()
        var season: Int? = null
        val scope = doc.selectFirst("main, article, .entry-content") ?: doc
        for (el in scope.select("h4, h5, a[href]")) {
            when (el.tagName()) {
                "h4", "h5" -> seasonOf(el.text())?.let { season = it }
                else -> {
                    val href = el.attr("abs:href").ifBlank { el.attr("href") }
                    if (!href.startsWith("http")) continue
                    if (!TARGET_HOST.containsMatchIn(href)) continue
                    if (href.contains("playdrive")) continue // handled as the watch link
                    val label = el.text().trim()
                    if (label.contains("Zip", true)) continue
                    out.add(MdSource(season, label, normalize(href)))
                }
            }
        }
        return out.distinctBy { it.url }
    }

    /**
     * One source: an mdrive archive page or a hubcloud file search. The
     * page behind the link decides the shape:
     *  - "EP01" blocks -> one entry per episode (its host links);
     *  - plain host buttons -> a single full file;
     *  - a file search -> one entry per returned non-zip file, the episode
     *    numbers come from the file names themselves.
     */
    private suspend fun resolveSource(src: MdSource): Resolved {
        return if (src.url.contains("search-recover")) {
            resolveSearchRecover(src.url)
        } else {
            val page = app.get(src.url, headers = headers, referer = "$mainUrl/").document
            parseArchivePage(page, src.season)
        }
    }

    /** an mdrive archive page: "EP01" blocks per episode, else one file. */
    private fun parseArchivePage(doc: Document, fallbackSeason: Int?): Resolved {
        var season = seasonOf(doc.title().orEmpty()) ?: fallbackSeason
        val episodes = LinkedHashMap<Pair<Int, Int>, MutableList<String>>()
        val fileLinks = mutableListOf<String>()
        var currentEp: Int? = null

        val scope = doc.selectFirst(".entry-content, main, article") ?: doc
        for (el in scope.select("h4, h5, a[href]")) {
            when (el.tagName()) {
                "h4", "h5" -> {
                    val text = el.text()
                    seasonOf(text)?.let { season = it }
                    // only a block header names an episode; a heading that
                    // merely wraps a host button carries no episode text
                    episodeOfHeader(text)?.let { currentEp = it }
                }
                else -> {
                    val href = el.attr("abs:href").ifBlank { el.attr("href") }
                    if (!href.startsWith("http")) continue
                    if (!TARGET_HOST.containsMatchIn(href)) continue
                    if (el.text().contains("Zip", true)) continue
                    val link = normalize(href)
                    if (currentEp != null) {
                        val s = season ?: 1
                        episodes.getOrPut(s to currentEp!!) { mutableListOf() }.add(link)
                    } else {
                        fileLinks.add(link)
                    }
                }
            }
        }

        val base = qualityLabel(doc.title().orEmpty())
        return if (episodes.isNotEmpty()) {
            Resolved(episodes.mapValues { (_, links) -> MdFile(base, links.distinct()) })
        } else if (fileLinks.isNotEmpty()) {
            Resolved(file = MdFile(base, fileLinks.distinct()))
        } else {
            Resolved()
        }
    }

    /**
     * The hubcloud file search some posts link ("Single Episode" buttons
     * whose from_ac token unlocks the uploader's file list). The query is
     * the base64 q parameter; the answer carries the file names, sizes
     * and one drive url per file. Zip packs and paired-episode files are
     * skipped; the (season, episode) pair of every other file comes from
     * its own name.
     */
    private suspend fun resolveSearchRecover(url: String): Resolved {
        val fromAc = Regex("[?&]from_ac=([^&]+)").find(url)?.groupValues?.get(1) ?: return Resolved()
        val q = Regex("[?&]q=([^&]+)").find(url)?.groupValues?.get(1) ?: return Resolved()
        val query = runCatching {
            java.net.URLDecoder.decode(q, "UTF-8").let { b64d(it.replace(" ", "+")) }
        }.getOrNull() ?: return Resolved()

        val res = app.get(
            RECOVER_API + "?api=search&q=" + URLEncoder.encode(query, "UTF-8") +
                "&page=1&from_ac=" + URLEncoder.encode(fromAc, "UTF-8"),
            headers = headers + mapOf("Accept" to "application/json")
        )
        val d = res.parsedSafe<RecoverResponse>() ?: return Resolved()

        val out = LinkedHashMap<Pair<Int, Int>, MdFile>()
        for (hit in d.hits.orEmpty()) {
            val name = hit.fileName?.trim()?.ifBlank { null } ?: continue
            if (hit.mimeType?.contains("zip", true) == true) continue
            if (name.endsWith(".zip", true)) continue
            if (isPairedEpisodes(name)) continue
            val link = hit.url?.takeIf { it.startsWith("http") } ?: continue
            val key = seasonEpisodeOf(name) ?: continue
            out[key] = MdFile(qualityLabel(name), listOf(normalize(link)))
        }
        return Resolved(episodes = out)
    }

    // ---------------- Links ----------------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val files = parseJson<List<MdFile>>(data)
        // every host link runs through the own-extractor dispatch: urls
        // handled by this plugin's own extractors resolve there, anything
        // else is handed to whichever built-in extractor knows the host
        files.amap { f ->
            f.links.forEach { link ->
                runCatching { OwnExtractors.invoke(normalize(link), mainUrl, subtitleCallback, callback) }
            }
        }
        return true
    }
}

// ===================== search.php models =====================

@JsonIgnoreProperties(ignoreUnknown = true)
data class LookupResponse(
    val found: Int? = null,
    val hits: List<LookupHit>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class LookupHit(
    val document: LookupDoc? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class LookupDoc(
    val permalink: String? = null,
    @JsonProperty("post_title") val postTitle: String? = null,
    @JsonProperty("post_thumbnail") val postThumbnail: String? = null,
    @JsonProperty("imdb_id") val imdbId: String? = null,
    val category: List<String>? = null
)

// ===================== hubcloud file search models =====================

@JsonIgnoreProperties(ignoreUnknown = true)
data class RecoverResponse(
    val found: Int? = null,
    val hits: List<RecoverHit>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class RecoverHit(
    @JsonProperty("file_name") val fileName: String? = null,
    @JsonProperty("mimeType") val mimeType: String? = null,
    val size: String? = null,
    val url: String? = null
)

// ===================== TMDB =====================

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
    val posters: List<TmdbImageItem>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbImageItem(
    @JsonProperty("file_path") val filePath: String? = null,
    @JsonProperty("iso_639_1") val iso6391: String? = null,
)

/** What TMDB adds to the details page. */
data class TmdbArtwork(
    val id: Int? = null,
    val backdrop: String? = null,
    val logo: String? = null,
    val poster: String? = null,
    val overview: String? = null,
    val year: Int? = null,
    val certification: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbDetailsResponse(
    val overview: String? = null,
    @JsonProperty("release_date") val releaseDate: String? = null,
    @JsonProperty("first_air_date") val firstAirDate: String? = null,
    @JsonProperty("poster_path") val posterPath: String? = null,
    val images: TmdbImagesResponse? = null,
    @JsonProperty("release_dates") val releaseDates: TmdbReleaseDates? = null,
    @JsonProperty("content_ratings") val contentRatings: TmdbContentRatings? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbReleaseDates(val results: List<TmdbReleaseDateItem>? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbReleaseDateItem(
    @JsonProperty("iso_3166_1") val iso: String? = null,
    @JsonProperty("release_dates") val dates: List<TmdbReleaseDateEntry>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbReleaseDateEntry(val certification: String? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbContentRatings(val results: List<TmdbContentRatingItem>? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbContentRatingItem(
    @JsonProperty("iso_3166_1") val iso: String? = null,
    val rating: String? = null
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

/** What TMDB adds to one episode: title, description, thumbnail, air date. */
data class TmdbEpisodeMeta(
    val name: String?,
    val description: String?,
    val still: String?,
    val airDate: String?
)

/**
 * TMDB for MoviesDrive.
 *
 * Resolution order (per spec):
 *  1. An IMDb id (from the post info block) is resolved via
 *     /find?external_source=imdb_id. A wrong/unknown id simply returns no
 *     results and the title search runs.
 *  2. Otherwise the title is searched:
 *     - First with the year (primary_release_year / first_air_date_year),
 *       then without the year when nothing came back.
 *     - Only results whose name matches the title exactly (case ignored) are
 *       accepted; a year match alone is never accepted.
 *     - Pick from the exact-name results in this order:
 *       exact year -> within +/- 1 year -> a single exact-name result -> nothing.
 *
 * Title cleaning is only for the TMDB query; the app always shows the
 * site's own title (see [MoviesDriveProvider.displayTitle]).
 *
 * Backdrop language order: no language -> en -> hi -> bn -> any. Logo:
 * en -> no language -> hi -> bn -> any. Poster: en -> hi -> bn -> no
 * language -> any (the recommendations have no site poster, TMDB is their
 * only source). SVG images are never used.
 * Age rating: US certification first, then IN, then any.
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
        "HDRip", "HD-Rip", "BluRay", "BRRip", "DVDRip", "DS4K", "2160p", "1080p", "720p", "576p",
        "480p", "360p", "4K", "x264", "x265", "HEVC", "AV1", "10Bit", "Dual Audio", "Multi Audio",
        "Full Movie", "Complete", "K-Drama", "JioHotstar", "Netflix", "AMZN", "HQ-HDTC", "HDTS",
        "Hindi", "English", "Korean", "Tagalog", "Chinese", "Tamil", "Telugu", "Kannada",
        "Malayalam", "Bengali", "Punjabi", "Dubbed", "Sub", "ESub", "ESubs", "ORG", "HBO",
        "Hotstar", "Disney", "MX Player", "HunGama", "Hoichoi", "ULLU", "SonyLIV", "ZEE5",
        "Voot", "JioCinema", "Anime", "Series", "Movie"
    )

    private fun norm(s: String?): String? =
        s?.trim()
            ?.replace(Regex("\\s+"), " ")
            // smart quotes -> plain (site titles carry ’, TMDB has ')
            ?.replace('\u2019', '\'')
            ?.replace('\u2018', '\'')
            ?.lowercase()

    private fun TmdbSearchItem.year(): Int? =
        (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull()

    private fun TmdbSearchItem.sameName(title: String): Boolean {
        val t = norm(title)
        return listOf(this.title, name, originalTitle, originalName).any { norm(it) == t }
    }

    /** Clean a site title for the TMDB query only. The app title stays untouched. */
    fun searchTitle(siteTitle: String): String {
        var t = siteTitle.trim()
        // "[18+] Name ..." -> "Name ..." (the tag is display-only)
        t = Regex("""^\s*\[18\+\]\s*""").replace(t, "")
        // the season chunk and everything after it ("Season 2", "S01")
        Regex("""(?i)\(?\s*Season\s*\d""").find(t)?.let { t = t.substring(0, it.range.first) }
        Regex("""(?i)\bS\d{1,2}\b""").find(t)?.let { t = t.substring(0, it.range.first) }
        // drop (...) , [...] and {...} groups
        t = t.replace(Regex("""\([^)]*\)|\[[^\]]*\]|\{[^}]*\}"""), " ")
        // cut at every quality / source / language marker (whole words only,
        // so a word that is part of the name never cuts)
        for (marker in QUALITY_MARKERS) {
            val i = Regex("""(?i)(?:^|[^A-Za-z0-9])${Regex.escape(marker)}\b""")
                .find(t)?.range?.first
            if (i != null && i >= 2) t = t.substring(0, i)
        }
        // cut after a pipe
        t = t.substringBefore("|")
        // a trailing standalone year is release info, not part of the name
        val noYear = t.replace(Regex("""\s*\d{4}\s*$"""), " ").trim()
        if (noYear.length >= 2) t = noYear
        t = t.replace('\u2019', '\'').replace('\u2018', '\'')
        return t.replace(Regex("\\s+"), " ").trim(' ', '.', ':', '-', '–', '—', '|').trim()
            .ifBlank { siteTitle.substringBefore("|").trim() }
    }

    private suspend inline fun <reified T> getJson(url: String): T = mapper.readValue(app.get(url).text)

    suspend fun resolve(
        tmdbId: Int?,
        imdbId: String?,
        siteTitle: String,
        year: Int?,
        isMovie: Boolean
    ): TmdbArtwork {
        return try {
            // resolveId returns the tmdb id together with the kind it was
            // found under - a single-file "series" post (shown as a movie)
            // can resolve as a tv show on TMDB and vice versa
            val id = resolveId(tmdbId, imdbId, siteTitle, year, isMovie)
                ?: return TmdbArtwork()
            // details + images in one call; the appended images carry every
            // language so the backdrop/logo priority below stays unchanged
            val details = getJson<TmdbDetailsResponse>(
                "$API/${id.second}/${id.first}?api_key=$KEY&append_to_response=images,release_dates,content_ratings"
            )
            TmdbArtwork(
                id.first,
                pickImage(details.images?.backdrops, nullsFirst = true),
                pickImage(details.images?.logos, nullsFirst = false),
                pickPoster(details.images?.posters)
                    ?: details.posterPath?.takeIf { it.isNotBlank() }?.let { "$IMG$it" },
                details.overview?.trim()?.takeIf { it.isNotBlank() },
                (details.releaseDate ?: details.firstAirDate)?.take(4)?.toIntOrNull(),
                certification(details, id.second == "movie")
            )
        } catch (_: Exception) {
            TmdbArtwork()
        }
    }

    /** US certification first, then IN, then any non-blank one. */
    private fun certification(details: TmdbDetailsResponse, isMovie: Boolean): String? {
        if (isMovie) {
            val list = details.releaseDates?.results.orEmpty()
            return (list.firstOrNull { it.iso == "US" } ?: list.firstOrNull { it.iso == "IN" })
                ?.dates?.firstOrNull { !it.certification.isNullOrBlank() }?.certification
                ?: list.firstOrNull()?.dates?.firstOrNull { !it.certification.isNullOrBlank() }?.certification
        }
        val list = details.contentRatings?.results.orEmpty()
        return (list.firstOrNull { it.iso == "US" } ?: list.firstOrNull { it.iso == "IN" })
            ?.rating?.takeIf { it.isNotBlank() }
            ?: list.firstOrNull()?.rating?.takeIf { it.isNotBlank() }
    }

    /**
     * Episode title / description / air date / thumbnail keyed by
     * (season, episode). Only the site's own episodes receive data - one
     * request per season, the episode_number of each site episode decides
     * which TMDB entry lands on it (list order is never used).
     */
    suspend fun episodes(tvId: Int, seasons: List<Int>): Map<Pair<Int, Int>, TmdbEpisodeMeta> {
        if (seasons.isEmpty()) return emptyMap()
        return try {
            val map = HashMap<Pair<Int, Int>, TmdbEpisodeMeta>()
            seasons.distinct().amap { s ->
                s to runCatching {
                    getJson<TmdbSeasonResponse>("$API/tv/$tvId/season/$s?api_key=$KEY").episodes.orEmpty()
                }.getOrDefault(emptyList())
            }.forEach { (s, eps) ->
                eps.forEach { ep ->
                    ep.episodeNumber?.let { n ->
                        map[s to n] = TmdbEpisodeMeta(
                            ep.name?.trim()?.ifBlank { null },
                            ep.overview?.trim()?.ifBlank { null },
                            ep.stillPath?.takeIf { it.isNotBlank() }?.let { "$IMG$it" },
                            ep.airDate?.takeIf { it.isNotBlank() }
                        )
                    }
                }
            }
            map
        } catch (_: Exception) {
            emptyMap()
        }
    }

    /**
     * tmdb id + the kind it was found under ("movie" / "tv"), else null.
     * Order: known tmdb id -> /find by imdb id (both kinds) -> title search
     * (preferred kind, then the other kind - a single-file "series" post is
     * shown as a movie but TMDB may only know it as a tv show).
     */
    private suspend fun resolveId(
        tmdbId: Int?,
        imdbId: String?,
        siteTitle: String,
        year: Int?,
        isMovie: Boolean
    ): Pair<Int, String>? {
        tmdbId?.let { return it to if (isMovie) "movie" else "tv" }
        findByImdb(imdbId, isMovie)?.let { return it }
        searchId(siteTitle, year, isMovie)?.let { return it }
        return searchId(siteTitle, year, !isMovie)
    }

    /** /find/<imdbId>?external_source=imdb_id -> first movie/tv result id. */
    private suspend fun findByImdb(imdbId: String?, isMovie: Boolean): Pair<Int, String>? {
        if (imdbId.isNullOrBlank()) return null
        return try {
            val tree = mapper.readTree(
                app.get("$API/find/$imdbId?api_key=$KEY&external_source=imdb_id").text
            )
            val preferred = if (isMovie) "movie_results" else "tv_results"
            val other = if (isMovie) "tv_results" else "movie_results"
            val kind = if (isMovie) "movie" else "tv"
            val otherKind = if (isMovie) "tv" else "movie"
            for ((key, k) in listOf(preferred to kind, other to otherKind)) {
                val id = tree.get(key)
                    ?.takeIf { it.isArray }
                    ?.get(0)?.get("id")?.asInt()
                if (id != null) return id to k
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    /** Title search with the spec rules (year first, exact name, year ladder). */
    private suspend fun searchId(siteTitle: String, year: Int?, isMovie: Boolean): Pair<Int, String>? {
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

        val id = year?.let { y ->
            exact.firstOrNull { it.year() == y }?.id
                ?: exact.firstOrNull { (it.year() ?: 0).let { r -> kotlin.math.abs(r - y) <= 1 } }?.id
        } ?: exact.singleOrNull()?.id
        return id?.let { it to kind }
    }

    /**
     * Poster language order: en -> hi -> bn -> no language -> any one.
     * The sidebar recommendations have no site poster, so TMDB is their
     * only source. SVG files are never used.
     */
    private fun pickPoster(list: List<TmdbImageItem>?): String? {
        val items = list.orEmpty()
            .filter { !it.filePath.isNullOrBlank() && !it.filePath.endsWith(".svg", true) }
        if (items.isEmpty()) return null
        val order = listOf("en", "hi", "bn", null)
        val chosen = order.firstNotNullOfOrNull { l -> items.firstOrNull { it.iso6391 == l } }
            ?: items.first()
        return chosen.filePath?.let { "$IMG$it" }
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
