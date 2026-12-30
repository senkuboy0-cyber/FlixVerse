package com.movieshunt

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

/** One downloadable entry on a post (a movie quality or one episode in one quality). */
data class HuntFile(
    val label: String = "",
    val links: List<String> = emptyList(),
    /** series only: the season/episode this entry belongs to */
    val season: Int? = null,
    val episode: Int? = null
)

/**
 * A parsed link middle page. It is either
 *  - episode pages (series): "-:Episodes: N:-" h5 headings, each with its own
 *    host buttons, or
 *  - quality pages (movies and single-file packs): "480p [650MB]" h4
 *    headings, each quality with its own host buttons.
 */
data class HuntPage(
    /** (episode number -> host links), empty on quality pages */
    val episodes: Map<Int, List<String>> = emptyMap(),
    /** (quality heading -> host links), empty on episode pages */
    val qualities: List<Pair<String, List<String>>> = emptyList()
)

/** Metadata of the watch player embed (window.__PA_SERIES__). */
data class PaSeriesMeta(
    val imdbId: String? = null,
    val title: String? = null,
    val poster: String? = null,
    val backdrop: String? = null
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
    private val dgDrive   = DgDrive()
    private val vCloud    = VCloud()
    private val hubDrive  = HubDrive()
    private val gdflix    = Gdflix()
    private val gdLink    = GdLink()
    private val driveBot  = DriveBot()
    private val goFile    = GoFile()
    private val filepress = Filepress()
    private val filebee   = Filebee()
    private val fastxyz  = Fastxyz()
    private val playDrive = PlayDrive()
    private val play4u    = Play4u()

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
                h.contains("dgdrive")   -> { dgDrive.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("vcloud")    -> { vCloud.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("hubdrive")  -> { hubDrive.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("gdflix")    -> { gdflix.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("gdlink")    -> { gdLink.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("drivebot")  -> { driveBot.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("gofile")    -> { goFile.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("filepress") -> { filepress.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("filebee")   -> { filebee.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("fastxyz")  -> { fastxyz.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("playdrive") -> { playDrive.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("play4u")    -> { play4u.getUrl(url, referer, subtitleCallback, callback); true }
                else -> loadExtractor(url, referer, subtitleCallback, callback)
            }
        } catch (_: Exception) {
            false
        }
    }
}

class MoviesHuntProvider : MainAPI() {
    override var mainUrl = "https://movieshunt.cam"
    override var name = "MoviesHunt"
    override var lang = "hi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "" to "Latest Release",
        "category/bengali-2/" to "Bangla",
        "category/bollywood/" to "Bollywood",
        "category/hollywood/" to "Hollywood",
        "category/south-hindi-movies/" to "South Indian",
        "category/hindi-dubbed/" to "Hindi Dubbed",
        "category/web-series/" to "Web Series"
    )

    companion object {
        /** the site's own search api (the ?s= page is JS rendered) */
        private const val SEARCH_API = "/lookup.php"

        /** hosts a download/watch button can point at that this extension can play */
        private val TARGET_HOST = Regex(
            """(?i)(hubcloud\.|hubdrive\.|gdflix|gdlink\.|filebee\.|filepress\.|drivebot|gofile\.io""" +
                """|dgdrive\.|playdrive\.vip|play4u\.org|fuckingfast\.net|transfer\.it|pixeldrain|vcloud\.|fastxyz)"""
        )

        private val headers = SITE_UA

        private val mapper = jacksonObjectMapper().apply {
            configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        }

        /**
         * Display title shown everywhere in the app (mainpage, search, details).
         * Keeps the identity parts of the site title and drops the release-note
         * noise:
         *
         *  "The Great Indian Kapil Show (Season 5) 2026 [Hindi] ..." -> "The Great Indian Kapil Show (Season 5)"
         *  "Dark (2017-2019) Season 1-2 Dual Audio ..."             -> "Dark (2017-2019) Season 1-2"
         *  "Ramayana: ... (2026) WEB-DL [Hindi] Full Movie ..."      -> "Ramayana: ... (2026)"
         *  "Name (2026) Season 1 Ep-02 Added ..."                    -> "Name (2026) Season 1"
         *  "[18+] Game of Thrones (Season 1 – 8) ..."                -> "[18+] Game of Thrones (Season 1 – 8)"
         *
         * A "(Season N)" bracket is part of the identity and always kept
         * (a year following it is dropped instead of hiding the season). The
         * "[18+]" tag is part of the title and never cut.
         */
        fun displayTitle(rawTitle: String): String {
            val t = rawTitle.trim()

            // "Name (YYYY) ...": keep name + year + an optional season chunk
            Regex("""^(.*?)\s*\((\d{4})\)\s*(.*)$""").find(t)?.let { m ->
                val name = m.groupValues[1].trim()
                val year = m.groupValues[2]
                val rest = m.groupValues[3].trim()
                // a "(Season N)" already inside the name: the year after it is noise
                if (Regex("""\(\s*Season""", RegexOption.IGNORE_CASE).containsMatchIn(name)) return name
                val season = Regex("""^Season\s*\d+(?:\s*[-–]\s*\d+)?""", RegexOption.IGNORE_CASE)
                    .find(rest)?.value?.trim()
                return if (season != null) "$name ($year) $season" else "$name ($year)"
            }

            // "Name (Season N) ...": keep name + season bracket
            Regex("""^(.*?)\s*\((Season[^)]*)\)""", RegexOption.IGNORE_CASE).find(t)?.let { m ->
                return "${m.groupValues[1].trim()} (${m.groupValues[2].trim()})"
            }

            // no year, no season bracket: cut at the first quality marker
            var cut = t
            for (marker in listOf(
                "WEB-DL", "WEBRip", "HDTC", "HDCam", "CAMRip", "HDRip", "BluRay", "DVDRip",
                "2160p", "1080p", "720p", "480p", "Full Movie", "Complete", "Dual Audio",
                "Multi Audio", "K-Drama", "UNRATED", "WEB Series"
            )) {
                val i = Regex(Regex.escape(marker), RegexOption.IGNORE_CASE).find(cut)
                if (i != null && i.range.first >= 2) cut = cut.substring(0, i.range.first)
            }
            cut = cut.substringBefore("|")
            return cut.trim(' ', '.', ':', '-', '–', '—')
                .ifBlank { t.substringBefore("|").trim() }
        }

        /**
         * Poster-corner badge for mainpage and search cards: 4K / CAMHD / HD /
         * WEB-DL / ... . Sources, best first:
         *  1. the card's own ".video-label" span (the site's clean badge text)
         *  2. quality markers inside the raw title (search api hits carry no
         *     span, only the post title)
         */
        fun badge(label: String?, title: String): SearchQuality? {
            label?.let { getQualityFromString(it)?.let { q -> return q } }
            return badgeFromTitle(title)
        }

        private fun badgeFromTitle(title: String): SearchQuality? = when {
            Regex("""(?i)\bDS4K\b|\b4K\b|2160p|\bUHD\b""").containsMatchIn(title) -> SearchQuality.FourK
            Regex("""(?i)HDTC|HDCam|CAMRip|HDTS|HQ-HDTC""").containsMatchIn(title) -> SearchQuality.HdCam
            Regex("""(?i)BluRay|BRRip""").containsMatchIn(title) -> SearchQuality.BlueRay
            Regex("""(?i)WEB[- ]?DL|WEBRip|HDRip|\bWEB\b""").containsMatchIn(title) -> SearchQuality.WebRip
            Regex("""(?i)\bHDR\b""").containsMatchIn(title) -> SearchQuality.HDR
            Regex("""(?i)\bHD\b""").containsMatchIn(title) -> SearchQuality.HD
            else -> null
        }

        /** image.tmdb.org posters: use original size for the details view. */
        fun upscalePoster(url: String?): String? =
            url?.takeIf { it.contains("image.tmdb.org") }?.replace("/w200/", "/original/")
                ?.replace("/w500/", "/original/")
                ?: url

        /** season number from a "Season N" / "S01" text, quality-heading safe */
        fun seasonOf(text: String): Int? {
            Regex("""(?i)Season\s*(\d{1,2})""").find(text)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
            Regex("""\bS(\d{2})\b""").find(text)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
            return null
        }

        /** episode number from a "-:Episodes: N:-" link page heading */
        fun episodeOf(text: String): Int? =
            Regex("""(?i)Episodes?\s*:\s*(\d{1,3})""").find(text)?.groupValues?.get(1)?.toIntOrNull()

        /** series post detection: slug keywords + season text */
        fun isSeriesPost(href: String, rawTitle: String): Boolean =
            href.contains("-series") || href.contains("web-series") ||
                href.contains("season-") ||
                Regex("""(?i)\bseason\s*\d+""").containsMatchIn(rawTitle)

        /**
         * Route the known dead front domains to the live domain of the same
         * family before the url is handed to the extractors:
         *  - hubcloud.foo        -> hubcloud.mov
         *  - hubdrive.lat        -> hubdrive.blog
         *  - new2.filepress.cloud / new1.filepress.skin -> new6.filepress.lat
         *  - the referrer shortener front around vcloud links is unwrapped
         * Exact host matches only - a new unknown domain must reach its own
         * extractor untouched, never be rewritten.
         */
        fun normalizeDownloadUrl(href: String): String {
            var url = href.trim()
            // unwrap the referrer shortener: https://href.li/?<real url>
            if (url.contains("href.li/?", ignoreCase = true)) {
                url = url.substringAfter("href.li/?")
                if (url.contains("%")) {
                    url = runCatching { java.net.URLDecoder.decode(url, "UTF-8") }.getOrDefault(url)
                }
            }
            url = Regex("""(?i)^https?://hubcloud\.foo/""").replaceFirst(url, "https://hubcloud.mov/")
            url = Regex("""(?i)^https?://hubdrive\.lat/""").replaceFirst(url, "https://hubdrive.blog/")
            url = Regex("""(?i)^https?://new2\.filepress\.cloud/""").replaceFirst(url, "https://new6.filepress.lat/")
            url = Regex("""(?i)^https?://new1\.filepress\.skin/""").replaceFirst(url, "https://new6.filepress.lat/")
            return url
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
        val items = doc.select("article.post").mapNotNull { it.toSearch() }
        val hasMore = items.isNotEmpty() && doc.selectFirst("a.page-numbers.next") != null
        return newHomePageResponse(HomePageList(request.name, items), hasMore)
    }

    // ---------------- Search (the site's lookup api) ----------------

    override suspend fun search(query: String, page: Int): SearchResponseList {
        if (query.isBlank()) return newSearchResponseList(emptyList(), false)
        val res = app.get(
            "$mainUrl$SEARCH_API?q=${URLEncoder.encode(query, "UTF-8")}&page=$page&per_page=30",
            headers = headers + mapOf(
                "Accept" to "application/json, text/plain, */*",
                "Referer" to "$mainUrl/"
            )
        )
        val d = res.parsedSafe<LookupResponse>() ?: return newSearchResponseList(emptyList(), false)
        val items = d.hits.orEmpty().mapNotNull { it.toSearch() }.distinctBy { it.url }
        val totalPages = d.totalPages ?: 1
        return newSearchResponseList(items, items.isNotEmpty() && page < totalPages)
    }

    /** mainpage card */
    private fun Element.toSearch(): SearchResponse? {
        val a = selectFirst("figure a[href], a[href]") ?: return null
        val href = fixUrlNull(a.attr("href")) ?: return null
        val img = a.selectFirst("img")
        val rawTitle = a.attr("aria-label").trim().ifBlank {
            img?.attr("alt")?.trim().orEmpty()
        }.ifBlank {
            selectFirst("h3 a, .entry-title a")?.text()?.trim().orEmpty()
        }.ifBlank { return null }
        val title = displayTitle(rawTitle)
        val poster = upscalePoster(img?.attr("src"))
        val year = Regex("""\((\d{4})""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
        val quality = badge(selectFirst(".video-label")?.text()?.trim(), rawTitle)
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

    /** search api hit */
    private fun LookupHit.toSearch(): SearchResponse? {
        val href = fixUrlNull(permalink ?: return null) ?: return null
        val rawTitle = postTitle?.trim()?.ifBlank { null } ?: return null
        val title = displayTitle(rawTitle)
        val poster = upscalePoster(postThumbnail)
        val year = Regex("""\((\d{4})""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
        val quality = movieQuality?.let { badge(it, rawTitle) } ?: badge(null, rawTitle)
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
        // the post h1 (the first h1 with text - the site logo sits in its own h1)
        val rawTitle = doc.select("h1").mapNotNull { it.text().trim().ifBlank { null } }
            .firstOrNull()
            ?: doc.selectFirst("title")?.text()?.substringBefore(" - ")?.trim().orEmpty()
        // the site's own clean title when present, else the cleaned h1
        val title = infoBlockTitle(doc) ?: displayTitle(rawTitle)

        val year = Regex("""\((\d{4})""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
            ?: infoBlockYear(doc)

        val rating = Regex("""IMDb\s*Rating\s*:?\s*-?\s*([0-9.]+)\s*/\s*10""", RegexOption.IGNORE_CASE)
            .find(doc.body().text())?.groupValues?.get(1)?.toDoubleOrNull()
        val score = Score.from10(rating)

        val imdbId = doc.selectFirst("a[href*=imdb.com/title]")?.attr("href")
            ?.let { Regex("""(tt\d+)""").find(it)?.groupValues?.get(1) }

        val plot = doc.select("h2, h3").firstOrNull {
            it.text().contains("Storyline", ignoreCase = true)
        }?.nextElementSibling()?.text()?.trim()?.takeIf { it.length > 20 }

        val poster = upscalePoster(doc.selectFirst("meta[property=og:image]")?.attr("content")?.ifBlank { null })

        // watch-online iframe - one embed covers the whole series; per-episode
        // urls are built from it in loadSeries
        val watchUrl = doc.selectFirst("iframe[src*=playdrive]")?.attr("abs:src")

        // the watch player embed carries exact metadata (imdb id, artwork, the
        // real show title); it beats guessing from the site title
        val paMeta = watchUrl?.let { fetchPaMeta(it) }

        // download sections: h4 "Season N ... quality [size]" (series) or
        // h4 "Name ... quality [size]" (movie), each followed by button anchors
        val sections = downloadSections(doc)

        // fetch every unique link page once (several headings can share one
        // page) and parse it into either episode entries or quality blocks;
        // all pages in parallel so a 6-quality series loads fast
        val uniqueLinks = sections.flatMap { it.second }.distinct()
        val linkPages = HashMap<String, HuntPage>()
        uniqueLinks.amap { linkPage -> linkPage to fetchLinkPage(linkPage) }.forEach { (k, v) ->
            linkPages[k] = v
        }

        val hasEpisodes = linkPages.values.any { it.episodes.isNotEmpty() }

        return if (hasEpisodes) {
            loadSeries(url, title, year, imdbId ?: paMeta?.imdbId, score, plot, poster, watchUrl, sections, linkPages)
        } else {
            // movies - and "series" posts whose downloads are single-file
            // packs (e.g. "Complete Series 480p [700MB]" with one file per
            // quality): shown as a movie so the files stay playable
            loadMovie(url, title, year, imdbId ?: paMeta?.imdbId, score, plot, poster, watchUrl, sections, linkPages)
        }
    }

    /**
     * Metadata of the watch player embed (window.__PA_SERIES__ on the watch
     * page): exact imdb id, artwork and the real show title.
     */
    private suspend fun fetchPaMeta(watchUrl: String): PaSeriesMeta? {
        return runCatching {
            val html = app.get(watchUrl, headers = headers).text
            val node = Seal.extractJson(html, "window.__PA_SERIES__") ?: return null
            PaSeriesMeta(
                imdbId = node.get("imdb_id")?.takeIf { it.isTextual }?.asText(),
                title = node.get("title")?.takeIf { it.isTextual }?.asText(),
                poster = node.get("poster")?.takeIf { it.isTextual }?.asText(),
                backdrop = node.get("backdrop")?.takeIf { it.isTextual }?.asText()
            )
        }.getOrNull()
    }

    /** The <p> after the "Movie/Series Info" heading. */
    private fun infoBlockElement(doc: Document): Element? =
        doc.selectFirst("h2:contains(Movie/Series Info), h3:contains(Movie/Series Info)")?.nextElementSibling()

    /** "Released Year: 2017" from the info block. */
    private fun infoBlockYear(doc: Document): Int? {
        val info = infoBlockElement(doc) ?: return null
        return Regex("""Released Year\s*:\s*(\d{4})""", RegexOption.IGNORE_CASE)
            .find(info.text())?.groupValues?.get(1)?.toIntOrNull()
    }

    /**
     * The site's own clean title from the info block:
     * "Series Name: Game of Thrones" / "Movie Name: Ramayana: ..." /
     * "Full Name: Perilloor Premier League" (plus "Season: 1-2" when present).
     * Shown as-is on the details page when available; displayTitle of the h1
     * stays the fallback. Fields sit on their own <br> line and may carry html
     * entities, so lines are split and unescaped first.
     */
    private fun infoBlockTitle(doc: Document): String? {
        val info = infoBlockElement(doc) ?: return null
        val lines = info.html()
            .replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), "\n")
            .split('\n')
            .map { Parser.unescapeEntities(it.replace(Regex("""<[^>]+>"""), " "), false).trim() }
        val name = lines.firstNotNullOfOrNull { line ->
            Regex("""^(?:Series Name|Movie Name|Full Name)\s*:\s*(.+)$""", RegexOption.IGNORE_CASE)
                .find(line)?.groupValues?.get(1)?.trim()?.trim(' ', '-')
                ?.takeIf { it.length >= 2 }
        } ?: return null
        val season = lines.firstNotNullOfOrNull { line ->
            Regex("""^Season\s*:\s*(.+)$""", RegexOption.IGNORE_CASE)
                .find(line)?.groupValues?.get(1)?.trim()
        }
        // keep the [18+] tag of the h1 when the site title has one
        val tag = if (Regex("""^\s*\[18\+\]""").containsMatchIn(doc.select("h1").mapNotNull { it.text() }.firstOrNull().orEmpty())) "[18+] " else ""
        return "$tag$name${season?.let { " (Season $it)" } ?: ""}"
    }

    /**
     * Every download section on the page: (heading text, list of button links).
     * Movies: one h4 per quality/variant ("Name 480p [650MB]"). Series: one
     * h4 per season+quality ("Season 1 [Audio] 480p [300MB/E]").
     * The same link page url can sit under several headings (a season zip
     * pack is linked from every quality) - the dedup keeps it on its first
     * heading only; pack pages are recognized and skipped at load time.
     */
    private fun downloadSections(doc: Document): List<Pair<String, List<String>>> {
        val out = mutableListOf<Pair<String, List<String>>>()
        val seenUrls = HashSet<String>()
        for (h in doc.select("div.download-links-div > h4")) {
            // the section's buttons live in the sibling .downloads-btns-div
            var container: Element? = h.nextElementSibling()
            val links = mutableListOf<String>()
            var guard = 0
            while (container != null && guard++ < 3) {
                if (container.tagName() == "h4") break
                for (a in container.select("a[href]")) {
                    val href = fixUrlNull(a.attr("href")) ?: continue
                    if (!href.startsWith("http")) continue
                    if (!href.contains("abhilinks")) continue
                    if (seenUrls.add(href)) links.add(href)
                }
                container = container.nextElementSibling()
            }
            if (links.isNotEmpty()) out.add(h.text().trim() to links)
        }
        return out
    }

    // ---------------- Movie ----------------

    private suspend fun loadMovie(
        url: String,
        title: String,
        year: Int?,
        imdbId: String?,
        score: Score?,
        plot: String?,
        poster: String?,
        watchUrl: String?,
        sections: List<Pair<String, List<String>>>,
        linkPages: Map<String, HuntPage>
    ): LoadResponse {
        val files = mutableListOf<HuntFile>()

        // every quality block of every linked page: each quality ("480p
        // [650MB]", "720p HEVC [1.1GB]", ...) carries its own host links
        // (the hubcloud / gdflix / filepress ids differ per quality)
        val seenQualities = HashSet<String>()
        for ((_, links) in sections) {
            for (linkPage in links) {
                val page = linkPages[linkPage] ?: continue
                for ((qualityHeading, hosts) in page.qualities) {
                    if (!seenQualities.add(qualityHeading.lowercase())) continue
                    if (hosts.isEmpty()) continue
                    files.add(HuntFile(qualityLabel(qualityHeading), hosts))
                }
            }
        }

        if (watchUrl != null) files.add(HuntFile("Watch Online", listOf(watchUrl)))

        val art = Tmdb.resolve(imdbId, title, year, isMovie = true)
        return newMovieLoadResponse(title, url, TvType.Movie, files.toJson()) {
            this.posterUrl = poster ?: art.poster
            this.backgroundPosterUrl = art.backdrop
            this.logoUrl = art.logo
            this.year = art.year ?: year
            this.plot = art.overview ?: plot
            this.score = score
            this.contentRating = art.certification
        }
    }

    /** compact label from a link page quality heading: "480p [650MB]" -> "480p 650MB" */
    private fun qualityLabel(heading: String): String {
        val quality = Regex("""(?i)(2160p|1080p|720p|576p|480p|360p)""").find(heading)?.value
            ?: if (Regex("""(?i)\b4K\b""").containsMatchIn(heading)) "2160p" else null
        val size = Regex("""\[([^\]]+)\]""").findAll(heading).lastOrNull()?.groupValues?.get(1)?.trim()
        return listOfNotNull(quality, size?.removeSuffix("/E")?.removeSuffix("/EP")).joinToString(" ")
    }

    // ---------------- Series ----------------

    private suspend fun loadSeries(
        url: String,
        title: String,
        year: Int?,
        imdbId: String?,
        score: Score?,
        plot: String?,
        poster: String?,
        watchUrl: String?,
        sections: List<Pair<String, List<String>>>,
        linkPages: Map<String, HuntPage>
    ): LoadResponse {
        // files per (season, episode)
        val files = LinkedHashMap<Pair<Int, Int>, MutableList<HuntFile>>()
        var fallbackSeason = seasonOf(title) ?: 1

        for ((heading, links) in sections) {
            val season = seasonOf(heading) ?: seasonOf(title) ?: fallbackSeason
            fallbackSeason = season
            val label = sectionLabel(heading)
            for (linkPage in links) {
                val page = linkPages[linkPage] ?: continue
                for ((ep, hosts) in page.episodes) {
                    if (hosts.isEmpty()) continue
                    files.getOrPut(season to ep) { mutableListOf() }
                        .add(HuntFile("$label · Ep $ep", hosts, season, ep))
                }
            }
        }

        // per-episode watch-online urls from the series iframe: the watch
        // player embed /e/<slug> resolves an episode via /e/<slug>/s-XX/ep-YY
        if (watchUrl != null) {
            val base = watchUrl.trimEnd('/')
            files.keys.forEach { (s, e) ->
                val epUrl = "$base/s-%02d/ep-%02d".format(s, e)
                files.getValue(s to e).add(HuntFile("Watch Online", listOf(epUrl), s, e))
            }
        }

        // TMDB artwork + per-episode metadata
        val art = Tmdb.resolve(imdbId, title, year, isMovie = false)
        val tmdbEps = art.id?.let { Tmdb.episodes(it, files.keys.map { it.first }.distinct()) } ?: emptyMap()

        val episodes = files.entries
            .sortedWith(compareBy({ it.key.first }, { it.key.second }))
            .map { (key, list) ->
                val meta = tmdbEps[key]
                newEpisode(list.toJson()) {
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
            this.contentRating = art.certification
        }
    }

    /** quality + size label of a series download section heading */
    private fun sectionLabel(heading: String): String {
        val quality = Regex("""(?i)(2160p|1080p|720p|576p|480p|360p)""").find(heading)?.value
            ?: if (Regex("""(?i)\b4K\b""").containsMatchIn(heading)) "2160p" else null
        val size = Regex("""\[([^\]]+)\]""").findAll(heading).lastOrNull()?.groupValues?.get(1)?.trim()
        return listOfNotNull(quality, size?.removeSuffix("/E")?.removeSuffix("/EP")).joinToString(" ")
    }

    /**
     * Fetch and parse one link middle page.
     * Episode pages: "-:Episodes: N:-" (h5) headings each with one episode's
     * host buttons. Quality pages: "480p [400MB]" (h4) headings each with one
     * quality's host buttons - the h4 form is also what a season zip pack
     * page uses, so hosts pointing at .zip packs stay inside `qualities` and
     * are simply never consumed by loadSeries.
     */
    private suspend fun fetchLinkPage(linkUrl: String): HuntPage {
        val doc = runCatching {
            app.get(linkUrl, headers = headers, referer = "$mainUrl/").document
        }.getOrNull() ?: return HuntPage()

        val episodes = LinkedHashMap<Int, List<String>>()
        for (h in doc.select("div.download-links-div > h5")) {
            val ep = episodeOf(h.text()) ?: continue
            val hosts = siblingHosts(h, "h5")
            if (hosts.isNotEmpty()) episodes[ep] = hosts
        }
        if (episodes.isNotEmpty()) return HuntPage(episodes = episodes)

        val qualities = mutableListOf<Pair<String, List<String>>>()
        for (h in doc.select("div.download-links-div > h4")) {
            val text = h.text().trim()
            if (text.isBlank()) continue
            val hosts = siblingHosts(h, "h4")
            if (hosts.isNotEmpty()) qualities.add(text to hosts)
        }
        return HuntPage(qualities = qualities)
    }

    /** host links inside the .downloads-btns-div sibling(s) of a heading */
    private fun siblingHosts(h: Element, stopTag: String): List<String> {
        val hosts = mutableListOf<String>()
        var container: Element? = h.nextElementSibling()
        var guard = 0
        while (container != null && guard++ < 3) {
            if (container.tagName() == stopTag) break
            for (a in container.select("a[href]")) {
                val href = a.attr("abs:href").ifBlank { a.attr("href") }
                if (!href.startsWith("http")) continue
                val url = normalizeDownloadUrl(href)
                // our own extractors first; every other http button falls
                // through to loadExtractor, which routes it to whichever
                // built-in extractor knows the host
                if (TARGET_HOST.containsMatchIn(url)) {
                    hosts.add(url)
                } else if (!BUTTON_JUNK.containsMatchIn(url)) {
                    hosts.add(url)
                }
            }
            container = container.nextElementSibling()
        }
        return hosts.distinct()
    }

    /** buttons that are never video sources (site nav, telegram, ads) */
    private val BUTTON_JUNK = Regex(
        """(?i)(t\.me|telegram|winexch|rockybhai|tinyurl|movieshunt\.|abhilinks""" +
            """|gmpg\.org|youtube\.com|youtu\.be|imdb\.com|facebook|twitter|whatsapp|xprime|href\.li)"""
    )

    // ---------------- Links ----------------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val files = parseJson<List<HuntFile>>(data)
        // every link runs through the own-extractor dispatch: an url
        // handled by this plugin's own extractors resolves there, and any
        // OTHER host is automatically handed to the extractor the app
        // itself ships with, so nothing is dropped just because this
        // plugin does not know it.
        files.amap { f ->
            f.links.forEach { link ->
                runCatching { OwnExtractors.invoke(link, mainUrl, subtitleCallback, callback) }
            }
        }
        return true
    }
}

// ===================== lookup api (site search) models =====================

@JsonIgnoreProperties(ignoreUnknown = true)
data class LookupResponse(
    val found: Int? = null,
    @JsonProperty("total_pages") val totalPages: Int? = null,
    val hits: List<LookupHit>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class LookupHit(
    val id: String? = null,
    val permalink: String? = null,
    @JsonProperty("post_title") val postTitle: String? = null,
    @JsonProperty("post_thumbnail") val postThumbnail: String? = null,
    @JsonProperty("movie_quality") val movieQuality: String? = null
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
data class TmdbFindResponse(
    @JsonProperty("movie_results") val movieResults: List<TmdbSearchItem>? = null,
    @JsonProperty("tv_results") val tvResults: List<TmdbSearchItem>? = null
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
 * TMDB for this extension.
 *
 * Resolution order (per spec):
 *  1. An IMDb id (from the post info block or the watch embed metadata) is
 *     resolved via /find?external_source=imdb_id - directly, no name rules.
 *     A wrong/unknown id simply returns no results and the search runs.
 *  2. Otherwise the title is searched:
 *     - First with the year (primary_release_year / first_air_date_year),
 *       then without the year when nothing came back.
 *     - Only results whose name matches the title exactly (case ignored,
 *       punctuation-insensitive) are accepted; a year match alone is never
 *       accepted. Original titles count as a match too.
 *     - Pick from the exact-name results in this order:
 *       exact year -> within +/- 1 year -> a single exact-name result -> nothing.
 *
 * Title cleaning is only for the TMDB query; the app always shows the
 * display title (see [MoviesHuntProvider.displayTitle]).
 *
 * Backdrop language order: no language -> en -> hi -> bn -> any. Logo:
 * en -> no language -> hi -> bn -> any. SVG logos are never used.
 * Age rating: US certification first, then IN, then any non-blank one.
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
        "480p", "360p", "x264", "x265", "HEVC", "AV1", "10Bit", "Dual Audio", "Multi Audio",
        "Full Movie", "Complete", "K-Drama", "JioHotstar", "Netflix", "AMZN", "HQ-HDTC", "HDTS",
        "Ep02 Added", "Ep07 Added", "WEB Series"
    )

    private fun norm(s: String?): String? =
        s?.trim()
            ?.replace(Regex("\\s+"), " ")
            // smart quotes -> plain (site titles carry ’, TMDB has ')
            ?.replace('’', '\'')
            ?.replace('‘', '\'')
            ?.lowercase()

    /** punctuation-insensitive form: every non-alphanumeric char dropped */
    private fun alnum(s: String?): String? =
        norm(s)?.replace(Regex("[^a-z0-9]"), "")

    private fun TmdbSearchItem.year(): Int? =
        (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull()

    private fun TmdbSearchItem.sameName(title: String): Boolean {
        val t = norm(title)
        val a = alnum(title)
        return listOf(this.title, name, originalTitle, originalName).any {
            norm(it) == t || alnum(it) == a
        }
    }

    /** Clean a site title for the TMDB query only. The app title stays untouched. */
    fun searchTitle(siteTitle: String): String {
        var t = siteTitle.trim()
        // "[18+] Name ..." -> "Name ..." (the tag is display-only, TMDB has
        // no such prefix)
        t = Regex("""^\s*\[18\+\]\s*""").replace(t, "")
        // cut at the earliest identity-noise marker: a year bracket
        // "(2026)" / "(2017-2019)", a "(Season N)" bracket, a "Season N"
        // chunk or an "S01" token - everything after it is release noise
        val cuts = mutableListOf<Int>()
        Regex("""\(\s*\d{4}(?:\s*[-–]\s*\d{4})?\s*\)""").find(t)?.let { cuts.add(it.range.first) }
        Regex("""\(\s*Season[^)]*\)""", RegexOption.IGNORE_CASE).find(t)?.let { cuts.add(it.range.first) }
        Regex("""\bSeason\s*\d+""", RegexOption.IGNORE_CASE).find(t)?.let { cuts.add(it.range.first) }
        Regex("""\bS\d{2}\b""").find(t)?.let { cuts.add(it.range.first) }
        t = if (cuts.isNotEmpty()) {
            t.substring(0, cuts.min())
        } else {
            // no year/season: drop (...) and [...] groups instead
            t.replace(Regex("""\([^)]*\)|\[[^\]]*\]"""), " ")
        }
        // cut at every quality / source / audio marker (whole words only,
        // so a marker that is part of a name never cuts)
        for (marker in QUALITY_MARKERS) {
            val i = Regex("""\b${Regex.escape(marker)}\b""", RegexOption.IGNORE_CASE).find(t)
            if (i != null && i.range.first >= 2) {
                t = t.substring(0, i.range.first)
            }
        }
        // cut after a pipe and trim separators
        t = t.substringBefore("|")
        // smart quotes -> plain apostrophe (site titles use ’, TMDB uses ')
        t = t.replace('’', '\'').replace('‘', '\'')
        return t.replace(Regex("\\s+"), " ").trim(' ', '.', ':', '-', '–', '—', '|').trim()
            .ifBlank { siteTitle.substringBefore("|").trim() }
    }

    private suspend inline fun <reified T> getJson(url: String): T = mapper.readValue(app.get(url).text)

    suspend fun resolve(
        imdbId: String?,
        siteTitle: String,
        year: Int?,
        isMovie: Boolean
    ): TmdbArtwork {
        return try {
            // resolveId returns the tmdb id together with the kind it was
            // found under - a single-file "series" post (shown as a movie)
            // can resolve as a tv show on TMDB and vice versa
            val id = resolveId(imdbId, siteTitle, year, isMovie)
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
                details.posterPath?.takeIf { it.isNotBlank() }?.let { "$IMG$it" },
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

    /** Episode title / description / air date / thumbnail keyed by (season, episode). */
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
     * Order: /find by imdb id (both kinds, direct - no name rules) ->
     * title search (preferred kind, then the other kind - a single-file
     * "series" post is shown as a movie but TMDB may only know it as a tv
     * show).
     */
    private suspend fun resolveId(
        imdbId: String?,
        siteTitle: String,
        year: Int?,
        isMovie: Boolean
    ): Pair<Int, String>? {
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
