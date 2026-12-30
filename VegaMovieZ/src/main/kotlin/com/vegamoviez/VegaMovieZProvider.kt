package com.vegamoviez

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import org.jsoup.nodes.Element

// ───────────────────────────────────────────────────────────
// Title clean - ONLY for the TMDB search. Never shown in the app.
//  - year (2024), "Season 2" / Season 2 / S02 and everything after is cut
//  - (...) and [...] groups are dropped
//  - quality / source / codec / audio / language tags are cut as whole
//    words only (never a name part), plus everything after "|"
// ───────────────────────────────────────────────────────────
private val TMDB_TAGS = listOf(
    "WEB-DL", "WEB", "WEBRip", "BluRay", "Blu-Ray", "BRRip", "HDRip", "HDTC",
    "HDCAM", "CAMRip", "CAM", "HDTS", "TS", "TELESYNC", "Dual", "Audio", "Multi",
    "MULTi", "Hindi", "English", "Korean", "Japanese", "Chinese", "Tamil",
    "Telugu", "Bengali", "Dubbed", "Sub", "ESub", "ORG", "UNCUT", "UNRATED",
    "x264", "x265", "H264", "H265", "HEVC", "AVC", "AV1", "AMZN", "NF", "UHD",
    "SDR", "HDR", "DV", "DDP", "DD", "AAC", "10Bit", "60FPS", "1080p", "1080P",
    "720p", "480p", "2160p", "1440p", "4K", "2K", "3D", "Complete", "Added",
    "Full", "Series", "Anime", "Netflix", "NetFlix", "Prime", "Video",
    "JioHotstar", "Hotstar", "Original"
)

internal fun tmdbQuery(rawTitle: String): String {
    var t = rawTitle.trim()
    t = Regex("""(?i)^download\s+""").replace(t, "")

    // cut at the earliest of: year / Season N / S02 / "|"
    val cuts = listOf(
        Regex("""\(\s*\d{4}\s*\)"""),
        Regex("""(?i)\bseason\s*\d"""),
        Regex("""(?i)\bS\d{1,2}\s*[-–Ee]"""),
        Regex("""(?i)\bS\d{2}\b"""),
        Regex("""\|""")
    ).mapNotNull { r -> r.find(t)?.range?.first() }
    cuts.minOrNull()?.let { if (it > 0) t = t.substring(0, it) }

    // drop (...) / [...] / {...} groups
    t = t.replace(Regex("""\[[^\]]*]"""), " ")
        .replace(Regex("""\([^)]*\)"""), " ")
        .replace(Regex("""\{[^}]*}"""), " ")

    // drop release tags as whole words only
    for (tag in TMDB_TAGS) {
        t = t.replace(Regex("""(?i)\b${Regex.escape(tag)}\b"""), " ")
    }
    return t.replace(Regex("""[\s·•:,]+"""), " ")
        .trim(' ', '-', '_', '.', '"', '\'', '!', '?')
        .replace(Regex("""\s+"""), " ")
        .ifBlank { rawTitle }
}

/**
 * One downloadable unit of a post:
 *  - movie: one quality group of the page (all hosts that serve that file)
 *  - series: one quality group of one episode (all hosts that serve it)
 * The label is short ("1080p H265"); the playable hosts are resolved from
 * the intermediate link pages at load() time so loadLinks only dispatches.
 */
data class VegaFile(
    val label: String = "",
    val links: List<String> = emptyList()
)

// ───────────────────────────────────────────────────────────
// Own-extractor dispatch
//
// The extractors this extension ships itself. Their urls are dispatched
// to these instances directly, so they are always resolved by the code
// written for them and never reach the app's shared built-in extractor
// pool. Only hosts this extension has no extractor for fall through to
// loadExtractor (the app's own extractors). Every handoff inside this
// extension (provider, extractors, extractor-to-extractor) routes
// through here, so an own-extractor url never reaches the built-in
// pool even by mistake.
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
    private val vCloud    = VCloud()
    private val hubDrive  = HubDrive()
    private val gdflix    = Gdflix()
    private val gdLink    = GdLink()
    private val driveBot  = DriveBot()
    private val goFile    = GoFile()
    private val filepress = Filepress()
    private val filebee   = Filebee()
    private val fastxyz   = Fastxyz()
    private val fastDl    = FastDl()
    private val vegaPlay  = VegaPlay()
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
                h.contains("vcloud")    -> { vCloud.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("hubdrive")  -> { hubDrive.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("gdflix")    -> { gdflix.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("gdlink")    -> { gdLink.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("drivebot")  -> { driveBot.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("gofile")    -> { goFile.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("filepress") -> { filepress.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("filebee")   -> { filebee.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("fastxyz")  -> { fastxyz.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("fastdl")    -> { fastDl.getUrl(url, referer, subtitleCallback, callback); true }
                h.contains("vegaplay")  -> { vegaPlay.getUrl(url, referer, subtitleCallback, callback); true }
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

class VegaMovieZProvider : MainAPI() {
    override var mainUrl = "https://vegamoviez.im"
    override var name = "VegaMovieZ"
    override var lang = "hi"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "" to "Latest Releases",
        "dual-audio-movies/" to "Dual Audio Movies",
        "dual-audio-series/" to "Dual Audio Series",
        "korean-series/" to "K-Drama",
        "chinese-series/" to "C-Drama",
        "web-series/netflix/" to "Netflix"
    )

    companion object {
        /** the site's own search API (the ?s= page is JS rendered) */
        private const val SEARCH_API = "/ts-search.php"

        /** the intermediate link host every download button points at */
        private val NEXDRIVE = Regex("""(?i)https?://(?:[a-z0-9-]+\.)*nexdrive\.[a-z]+/""")

        /** watch-online hosts the posts embed */
        private val WATCH_HOST = Regex(
            """(?i)https?://(?:[a-z0-9-]+\.)*(?:vegaplay\.im|playdrive\.vip|play4u\.org|m4uplay\.quest)/"""
        )

        /** hosts a download/watch button can point at that this extension can play */
        private val PLAYABLE_HOST = Regex(
            """(?i)(hubcloud\.|vcloud\.|hubdrive\.|gdflix|gdlink\.|filebee\.|filepress\.|drivebot""" +
                """|gofile\.io|fastdl\.|fuckingfast\.net|transfer\.it|pixeldrain|vegaplay\.im""" +
                """|playdrive\.vip|play4u\.org|m4uplay|fastxyz)"""
        )

        /** a "-:Episodes: N:-" heading of an intermediate link page */
        private val EPISODE_HEAD = Regex("""(?i)^\s*-\s*:\s*episodes?\s*:\s*(\d{1,3})\s*[:-]+\s*$""")

        private val headers = SITE_UA

        private val mapper = jacksonObjectMapper().apply {
            configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        }

        // ───────────────────────────────────────────────────────────
        // Title clean - the display title everywhere in the app
        // (mainpage, search, details fallback).
        //
        //  "The Great Indian Kapil Show (Season 5) 2026 [Hindi] NETFLIX …" -> "The Great Indian Kapil Show (Season 5)"
        //  "Download Worlds End Harem Season 1 (2021) Hindi Sub …"          -> "Worlds End Harem Season 1 (2021)"
        //  "[18+] Game of Thrones (Season 1 - 8) Dual Audio …"              -> "[18+] Game of Thrones (Season 1 - 8)"
        // ───────────────────────────────────────────────────────────
        fun displayTitle(rawTitle: String): String {
            var t = rawTitle.trim()
            t = Regex("""(?i)^download\s+""").replace(t, "")

            // a leading bracket tag ("[18+]") is part of the title and kept
            var prefix = ""
            Regex("""^(\[[^\]]{1,12}])\s*(.*)$""").find(t)?.let { m ->
                prefix = m.groupValues[1] + " "
                t = m.groupValues[2].trim()
            }

            // "Name (YYYY) Season N ..." -> "Name (YYYY) Season N"
            Regex("""^(.*?)\s*\((\d{4})\)\s*(.*)$""").find(t)?.let { m ->
                val name = m.groupValues[1].trim()
                val year = m.groupValues[2]
                val rest = m.groupValues[3].trim()
                val season = Regex("""(?i)^Season\s*\d+(?:\s*[-–—]\s*\d+)?""")
                    .find(rest)?.value?.trim()
                return prefix + if (season != null) "$name ($year) $season" else "$name ($year)"
            }

            // "Name (Season N) ..." -> "Name (Season N)"
            Regex("""^(.*?)\s*\((Season[^)]*)\)""", RegexOption.IGNORE_CASE).find(t)?.let { m ->
                return prefix + "${m.groupValues[1].trim()} (${m.groupValues[2].trim()})"
            }

            // "Name Season N (YYYY) ..." -> "Name Season N (YYYY)"
            Regex("""^(.*?)\s+(Season\s*\d+(?:\s*[-–—]\s*\d+)?)\s*\((\d{4})\)""", RegexOption.IGNORE_CASE)
                .find(t)?.let { m ->
                    return prefix + "${m.groupValues[1].trim()} ${m.groupValues[2].trim()} (${m.groupValues[3]})"
                }

            // "Name Season N ..." (no year) -> "Name Season N"
            Regex("""^(.*?)\s+(Season\s*\d+(?:\s*[-–—]\s*\d+)?)\b""", RegexOption.IGNORE_CASE)
                .find(t)?.let { m ->
                    return prefix + "${m.groupValues[1].trim()} ${m.groupValues[2].trim()}"
                }

            // no year and no season: cut at the first release-note marker
            var cut = t
            for (marker in listOf(
                "WEB-DL", "WEBRip", "HDTC", "HDCAM", "CAMRIP", "HDTS", "TELESYNC", "HDRip",
                "BluRay", "Blu-Ray", "DVDRip", "2160p", "1080p", "720p", "480p", "4K",
                "Dual Audio", "Dual-Audio", "Multi Audio", "MULTi-Audio", "Hindi Dubbed",
                "Hindi ORG", "Hindi Sub", "Full Movie", "Complete", "Anime Series",
                "Netflix", "NetFlix", "Prime Video", "JioHotstar", "Original Series", "UNRATED"
            )) {
                val i = Regex(Regex.escape(marker), RegexOption.IGNORE_CASE).find(cut)
                if (i != null && i.range.first >= 3) cut = cut.substring(0, i.range.first)
            }
            cut = cut.substringBefore("|")
                .substringBefore("{")
                .substringBefore("[")
            return (prefix + cut.trim()).trim(' ', '.', ':', '-', '–', '—')
                .ifBlank { rawTitle.trim() }
        }

        /** season number from a "Season N" (or "Season N-M") text */
        fun seasonOf(text: String?): Int? =
            Regex("""(?i)Season\s*(\d{1,2})""").find(text.orEmpty())?.groupValues?.get(1)?.toIntOrNull()

        /**
         * Short quality label of a download heading:
         * "Season 1 {Hindi-English} 1080p 10Bit WEB-DL x265 [800MB/E]" -> "1080p 10Bit H265"
         */
        fun qualityLabel(heading: String): String {
            val q = Regex("""(?i)(2160p|1440p|1080p|720p|576p|480p|360p)""").find(heading)?.value?.lowercase()
                ?: if (Regex("""(?i)\b4K\b|UHD""").containsMatchIn(heading)) "2160p" else null
            val codec = when {
                Regex("""(?i)H\.?265|x265|HEVC""").containsMatchIn(heading) -> "H265"
                Regex("""(?i)H\.?264|x264|AVC""").containsMatchIn(heading) -> "H264"
                Regex("""(?i)AV1""").containsMatchIn(heading) -> "AV1"
                else -> null
            }
            val extras = listOfNotNull(
                if (Regex("""(?i)10\s*Bit|10Bit""").containsMatchIn(heading)) "10Bit" else null,
                if (Regex("""(?i)60\s*FPS|60FPS""").containsMatchIn(heading)) "60FPS" else null
            )
            return (listOfNotNull(q) + extras + listOfNotNull(codec)).joinToString(" ")
                .ifBlank { "Video" }
        }

        /**
         * Poster-corner badge for mainpage and search cards. Sources, best first:
         *  1. the card's own ".poster-quality" span (the site's clean badge text)
         *  2. quality markers inside the raw title
         */
        fun badge(label: String?, title: String): SearchQuality? {
            label?.let { l ->
                when {
                    Regex("""(?i)4K|2160""").containsMatchIn(l) -> return SearchQuality.FourK
                    Regex("""(?i)HDTC|HDCAM|CAM|TS\b""").containsMatchIn(l) -> return SearchQuality.HdCam
                    Regex("""(?i)BluRay|Blu-Ray|BR""").containsMatchIn(l) -> return SearchQuality.BlueRay
                    Regex("""(?i)WEB""").containsMatchIn(l) -> return SearchQuality.WebRip
                    Regex("""(?i)HDR\b""").containsMatchIn(l) -> return SearchQuality.HDR
                    Regex("""(?i)\bHD\b""").containsMatchIn(l) -> return SearchQuality.HD
                }
            }
            return badgeFromTitle(title)
        }

        private fun badgeFromTitle(title: String): SearchQuality? = when {
            Regex("""(?i)\b4K\b|2160p|\bUHD\b""").containsMatchIn(title) -> SearchQuality.FourK
            Regex("""(?i)HDTC|HDCAM|CAMRIP|HDTS|TELESYNC""").containsMatchIn(title) -> SearchQuality.HdCam
            Regex("""(?i)BluRay|BRRip|Blu-Ray""").containsMatchIn(title) -> SearchQuality.BlueRay
            Regex("""(?i)WEB[- ]?DL|WEBRip|HDRip|\bWEB\b""").containsMatchIn(title) -> SearchQuality.WebRip
            Regex("""(?i)\bHDR\b""").containsMatchIn(title) -> SearchQuality.HDR
            Regex("""(?i)\bHD\b""").containsMatchIn(title) -> SearchQuality.HD
            else -> null
        }

        /** series post detection: slug keywords + season text */
        fun isSeriesPost(href: String, rawTitle: String): Boolean =
            href.contains("-series-", true) || href.contains("/series/", true) ||
                href.contains("season-", true) ||
                Regex("""(?i)\bseason\s*\d+""").containsMatchIn(rawTitle) ||
                Regex("""(?i)\bS\d{2}\s*E\d{2}\b""").containsMatchIn(rawTitle)

        /** anime detection for the TvType */
        fun isAnimePost(href: String, rawTitle: String): Boolean =
            href.contains("anime", true) ||
                Regex("""(?i)\banime\b""").containsMatchIn(rawTitle)

        /** absolute href of an anchor (abs:href with manual fallback) */
        fun Element.absHref(): String {
            attr("abs:href").takeIf { it.startsWith("http") }?.let { return it }
            val raw = attr("href")
            return when {
                raw.startsWith("http") -> raw
                raw.startsWith("/") -> (ownerDocument()?.baseUri() ?: "").trimEnd('/') + raw
                else -> raw
            }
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
        val items = doc.select("div.movies-grid a[href]").mapNotNull { it.toSearch() }
        val hasMore = items.isNotEmpty() && doc.selectFirst("a.next-btn") != null
        return newHomePageResponse(HomePageList(request.name, items), hasMore)
    }

    /** one grid card: <a> wrapping div.poster-card */
    private fun Element.toSearch(): SearchResponse? {
        val href = absHref()
        if (!href.startsWith("http")) return null
        val card = selectFirst(".poster-card") ?: this
        val rawTitle = card.selectFirst("p.poster-title")?.text()?.trim()
            ?: card.selectFirst("img")?.attr("alt")?.trim() ?: return null
        val poster = card.selectFirst("img")?.let {
            it.attr("abs:src").ifBlank { it.attr("src") }
        }
        val score = card.selectFirst(".imdb-score")?.text()
            ?.let { Regex("""(\d+(?:\.\d+)?)\s*/\s*10""").find(it)?.groupValues?.get(1) }
        val qualityText = card.selectFirst(".poster-quality")?.text()?.trim()
        val year = Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
        val title = displayTitle(rawTitle)
        return if (isSeriesPost(href, rawTitle)) {
            val type = if (isAnimePost(href, rawTitle)) TvType.Anime else TvType.TvSeries
            newTvSeriesSearchResponse(title, href, type) {
                this.posterUrl = poster
                this.year = year
                this.score = Score.from10(score)
                this.quality = badge(qualityText, rawTitle)
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                this.score = Score.from10(score)
                this.quality = badge(qualityText, rawTitle)
            }
        }
    }

    // ---------------- Search (the site's ts-search.php API) ----------------

    override suspend fun search(query: String, page: Int): SearchResponseList {
        if (query.isBlank()) return newSearchResponseList(emptyList(), false)
        val url = "$mainUrl$SEARCH_API?q=${java.net.URLEncoder.encode(query, "UTF-8")}&page=$page"
        val res = runCatching {
            mapper.readValue<TsSearchResponse>(app.get(url, headers = headers).text)
        }.getOrNull() ?: return newSearchResponseList(emptyList(), false)

        val items = res.hits.orEmpty().mapNotNull { it.document?.toSearch() }
        val perPage = 15
        val found = res.found ?: 0
        val hasMore = items.size >= perPage && found > page * perPage
        return newSearchResponseList(items, hasMore)
    }

    /** one search api hit */
    private fun TsDocument.toSearch(): SearchResponse? {
        val permalink = permalink ?: return null
        val href = if (permalink.startsWith("http")) permalink else "$mainUrl$permalink"
        val rawTitle = postTitle?.trim() ?: return null
        val poster = postThumbnail
        val cats = category.orEmpty()
        val year = Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
            ?: cats.firstOrNull { Regex("""^\d{4}$""").matches(it) }?.toIntOrNull()
        val title = displayTitle(rawTitle)
        val qualityText = cats.joinToString(" ")
        return if (isSeriesPost(href, rawTitle) || cats.any { it.contains("series", true) }) {
            val type = if (isAnimePost(href, rawTitle)) TvType.Anime else TvType.TvSeries
            newTvSeriesSearchResponse(title, href, type) {
                this.posterUrl = poster
                this.year = year
                this.quality = badge(qualityText, rawTitle)
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                this.quality = badge(qualityText, rawTitle)
            }
        }
    }

    // ---------------- Details ----------------

    /** one heading-driven block of the post body: heading + its links */
    private class Section(
        val heading: String,
        val nexdrive: List<String>,
        val watch: List<String>
    )

    override suspend fun load(url: String): LoadResponse {
        val doc = app.get(url, headers = headers).document
        val main = doc.selectFirst("main") ?: doc

        // ── info block rows ("Movie Name: X", "Series Name: X", …) ──────────
        val infoHeading = main.select("h2, h3, h4").firstOrNull {
            val t = it.text().lowercase()
            t.contains("movie info") || t.contains("series info")
        }
        var infoP: Element? = null
        if (infoHeading != null) {
            var el = infoHeading.nextElementSibling()
            while (el != null && el.tagName() != "p") el = el.nextElementSibling()
            infoP = el
        }
        val rows = LinkedHashMap<String, String>()
        infoP?.select("strong")?.forEach { s ->
            val label = s.text()
            val idx = label.indexOf(':')
            if (idx <= 0) return@forEach
            val key = label.substring(0, idx).trim()
                .replace(Regex("""^[^A-Za-z]+"""), "").trim().lowercase()
            val value = StringBuilder()
            var node = s.nextSibling()
            while (node != null) {
                if (node is Element && node.tagName() == "strong") break
                value.append(
                    when (node) {
                        is org.jsoup.nodes.TextNode -> node.text()
                        is Element -> if (node.tagName() == "br") " " else node.text()
                        else -> " "
                    }
                )
                node = node.nextSibling()
            }
            val v = value.toString().replace(Regex("""\s+"""), " ").trim(' ', '|', '·')
            if (key.isNotBlank() && v.isNotBlank()) rows[key] = v
        }

        // IMDb id + rating (the rating row is a link whose text holds the score)
        val imdbAnchor = infoP?.selectFirst("a[href*=imdb.com/title/]")
            ?: main.selectFirst("a[href*=imdb.com/title/]")
        val imdbId = imdbAnchor?.attr("abs:href")?.let { Regex("""(tt\d+)""").find(it)?.groupValues?.get(1) }
        val rating = imdbAnchor?.text()
            ?.let { Regex("""(\d+(?:\.\d+)?)\s*/\s*10""").find(it)?.groupValues?.get(1) }

        val isSeries = infoHeading?.text()?.contains("Series", true) == true ||
            rows.containsKey("series name") ||
            main.select("h2, h3").any { Regex("""(?i)series\s*info""").containsMatchIn(it.text()) }

        // title: Movie Name / Series Name row first, H1 as the fallback
        val h1 = main.selectFirst("h1.post-title")?.text()?.trim()
            ?: doc.selectFirst("h1")?.text()?.trim().orEmpty()
        val title = (rows["movie name"] ?: rows["series name"])
            ?.trim()?.ifBlank { null }
            ?: displayTitle(h1.ifBlank { doc.title() })

        // year: info row first (a range keeps its first number = season 1 year)
        val year = (rows["release year"] ?: rows["released year"])
            ?.let { Regex("""(\d{4})""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
            ?: Regex("""\((\d{4})\)""").find(h1)?.groupValues?.get(1)?.toIntOrNull()

        // plot: the paragraph after the SYNOPSIS heading
        val plot = main.select("h2, h3").firstOrNull { it.text().contains("SYNOPSIS", true) }
            ?.let { h ->
                var el = h.nextElementSibling()
                var p: String? = null
                while (el != null && el.tagName() != "h2" && el.tagName() != "h3") {
                    if (el.tagName() == "p" && el.text().trim().length > 20) {
                        p = el.text().trim()
                        break
                    }
                    el = el.nextElementSibling()
                }
                p
            }
            ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim()

        // poster: the ld+json Movie image (direct TMDB), then og:image
        val poster = doc.select("script[type=application/ld+json]").asSequence()
            .mapNotNull {
                runCatching { mapper.readTree(it.data()).get("image")?.asText() }.getOrNull()
            }
            .firstOrNull { it.startsWith("http") }
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")

        // ── heading-driven sections: quality groups + watch links ───────────
        val sections = mutableListOf<Section>()
        for (h in main.select("h2, h3, h4, h5, h6")) {
            val nexdrive = mutableListOf<String>()
            val watch = mutableListOf<String>()
            var el = h.nextElementSibling()
            while (el != null && !el.tagName().matches(Regex("h[1-6]"))) {
                el.select("a[href]").forEach { a ->
                    val href = a.absHref()
                    when {
                        NEXDRIVE.containsMatchIn(href) -> nexdrive.add(href)
                        WATCH_HOST.containsMatchIn(href) -> watch.add(href)
                    }
                }
                el = el.nextElementSibling()
            }
            if (nexdrive.isNotEmpty() || watch.isNotEmpty()) {
                sections.add(Section(h.text().trim(), nexdrive.distinct(), watch.distinct()))
            }
        }

        // ── resolve the intermediate link pages (parallel, capped per group) ──
        val nxUrls = sections.flatMap { it.nexdrive.take(2) }.distinct()
        val nxDocs: Map<String, Element> = nxUrls.amap { nx ->
            nx to (runCatching { app.get(nx, headers = headers).document }.getOrNull()
                ?: return@amap nx to Element("div"))
        }.toMap()

        // TMDB (artwork, logo, episode metadata, age rating)
        val tmdbMatch = VegaTmdb.resolve(title, year, isSeries, imdbId)
        val art = tmdbMatch?.let { VegaTmdb.artwork(it) } ?: TmdbArtwork(null, null, null)
        val contentRating = tmdbMatch?.let { VegaTmdb.certification(it) }

        if (isSeries) {
            return seriesLoad(url, title, sections, nxDocs, rows, plot, poster, rating, year,
                art, contentRating)
        }
        return movieLoad(url, title, sections, nxDocs, plot, poster, rating, year, art, contentRating)
    }

    /** the movie details: one VegaFile per quality group + the watch link */
    private suspend fun movieLoad(
        url: String,
        title: String,
        sections: List<Section>,
        nxDocs: Map<String, Element>,
        plot: String?,
        poster: String?,
        rating: String?,
        year: Int?,
        art: TmdbArtwork,
        contentRating: String?
    ): LoadResponse {
        val files = mutableListOf<VegaFile>()
        for (s in sections) {
            if (s.nexdrive.isEmpty()) continue
            val label = qualityLabel(s.heading)
            val hosts = s.nexdrive.take(2).flatMap { nx ->
                hostsOfSingleFile(nxDocs[nx] ?: continue)
            }.distinct()
            if (hosts.isNotEmpty()) files.add(VegaFile(label, hosts))
        }
        // watch online button (a whole-post embed)
        val watch = sections.firstOrNull { it.watch.isNotEmpty() }?.watch?.firstOrNull()
        if (watch != null) files.add(VegaFile("Watch", listOf(watch)))

        return newMovieLoadResponse(title, url, TvType.Movie, files.toJson()) {
            this.posterUrl = poster
            this.backgroundPosterUrl = art.backdrop
            this.logoUrl = art.logo
            this.year = year
            this.plot = plot
            this.score = Score.from10(rating)
            this.contentRating = contentRating
        }
    }

    /** the series details: per-episode quality groups + per-episode watch links */
    private suspend fun seriesLoad(
        url: String,
        title: String,
        sections: List<Section>,
        nxDocs: Map<String, Element>,
        rows: Map<String, String>,
        plot: String?,
        poster: String?,
        rating: String?,
        year: Int?,
        art: TmdbArtwork,
        contentRating: String?
    ): LoadResponse {
        val defaultSeason = seasonOf(rows["season"]) ?: 1

        // episode -> quality groups
        val episodeFiles = LinkedHashMap<Pair<Int, Int>, MutableList<VegaFile>>()
        for (s in sections) {
            if (s.nexdrive.isEmpty()) continue
            // zip packs hold the whole season in one archive - not playable per episode
            if (s.heading.contains("Zip", true)) continue
            val season = seasonOf(s.heading) ?: defaultSeason
            val label = qualityLabel(s.heading)
            val sizeToken = Regex("""\[([^\]]+)]""").findAll(s.heading).lastOrNull()?.groupValues?.get(1)

            for (nx in s.nexdrive.take(2)) {
                val doc = nxDocs[nx] ?: continue
                for ((ep, hosts) in episodesOf(doc)) {
                    if (hosts.isEmpty()) continue
                    val list = episodeFiles.getOrPut(season to ep) { mutableListOf() }
                    var lab = label
                    if (list.any { it.label == lab }) {
                        lab = if (sizeToken != null) "$lab · $sizeToken" else "$lab ${list.size + 1}"
                    }
                    list.add(VegaFile(lab, hosts))
                }
            }
        }

        // watch-online bases: season specific first, then the generic one
        val watchBySeason = HashMap<Int, String>()
        var genericWatch: String? = null
        for (s in sections) {
            if (s.watch.isEmpty()) continue
            val link = s.watch.first()
            val season = seasonOf(s.heading)
            if (season != null) watchBySeason[season] = link
            else if (genericWatch == null) genericWatch = link
        }

        // TMDB episode metadata (per season, matched by episode_number)
        val siteSeasons = episodeFiles.keys.map { it.first }.distinct()
        val tmdbEpisodes = if (art.id != null && siteSeasons.isNotEmpty()) {
            VegaTmdb.episodes(art.id!!, siteSeasons)
        } else emptyMap()

        val episodes = episodeFiles.entries
            .sortedWith(compareBy({ it.key.first }, { it.key.second }))
            .map { (key, files) ->
                val (season, ep) = key
                val meta = tmdbEpisodes[season]?.get(ep)
                val allFiles = files.toMutableList()
                // per-episode watch link: /series/<id>/s-NN/ep-NN (series embeds only)
                val base = watchBySeason[season] ?: genericWatch
                if (base != null && base.contains("/series/")) {
                    val sb = StringBuilder(base.trimEnd('/'))
                    if (!Regex("""/s-\d+$""").containsMatchIn(sb)) {
                        sb.append("/s-").append("%02d".format(season))
                    }
                    sb.append("/ep-").append("%02d".format(ep))
                    allFiles.add(0, VegaFile("Watch", listOf(sb.toString())))
                }
                newEpisode(allFiles.toJson()) {
                    this.season = season
                    this.episode = ep
                    this.name = meta?.name
                    this.description = meta?.description
                    this.posterUrl = meta?.still
                }
            }

        val type = if (isAnimePost(url, title)) TvType.Anime else TvType.TvSeries
        return newTvSeriesLoadResponse(title, url, type, episodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = art.backdrop
            this.logoUrl = art.logo
            this.year = year
            this.plot = plot
            this.score = Score.from10(rating)
            this.contentRating = contentRating
        }
    }

    // ---------------- intermediate link pages ----------------

    /**
     * A single-file link page (movie quality): every playable host button of
     * the page serves the same file. Episode-list pages answer empty.
     */
    private fun hostsOfSingleFile(doc: Element): List<String> {
        if (doc.select("h4").any { EPISODE_HEAD.containsMatchIn(it.text().trim()) }) return emptyList()
        return doc.select("a[href]").mapNotNull { a ->
            val href = a.absHref()
            href.takeIf {
                it.startsWith("http") &&
                    PLAYABLE_HOST.containsMatchIn(it) &&
                    !NEXDRIVE.containsMatchIn(it) &&
                    !it.contains("t.me") && !it.contains("vglist")
            }
        }.map { HostFix.fix(it) }.distinct()
    }

    /**
     * An episode-list link page (series quality): "-:Episodes: N:-" headings,
     * each followed by its host buttons. Episode ranges ("1-4" packs) and zip
     * pack pages answer empty - they never map to a single episode.
     */
    private fun episodesOf(doc: Element): List<Pair<Int, List<String>>> {
        val out = mutableListOf<Pair<Int, MutableList<String>>>()
        for (h in doc.select("h4")) {
            val m = EPISODE_HEAD.find(h.text().trim()) ?: continue
            val ep = m.groupValues[1].toIntOrNull() ?: continue
            val hosts = mutableListOf<String>()
            var el = h.nextElementSibling()
            while (el != null && el.tagName() != "h4" && el.tagName() != "div") {
                el.select("a[href]").forEach { a ->
                    val href = a.absHref()
                    if (href.startsWith("http") &&
                        PLAYABLE_HOST.containsMatchIn(href) &&
                        !NEXDRIVE.containsMatchIn(href) &&
                        !href.contains("t.me") && !href.contains("vglist")
                    ) {
                        hosts.add(HostFix.fix(href))
                    }
                }
                el = el.nextElementSibling()
            }
            out.add(ep to hosts)
        }
        // merge duplicate episode headings (rare) keeping every host
        val merged = LinkedHashMap<Int, MutableList<String>>()
        for ((ep, hosts) in out) {
            merged.getOrPut(ep) { mutableListOf() }.addAll(hosts)
        }
        return merged.map { (ep, hosts) -> ep to hosts.distinct() }
    }

    // ---------------- Links ----------------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val files = runCatching { parseJson<List<VegaFile>>(data) }.getOrNull() ?: return false
        files.amap { f ->
            f.links.forEach { link ->
                runCatching {
                    OwnExtractors.invoke(HostFix.fix(link), mainUrl, subtitleCallback, callback)
                }
            }
        }
        return true
    }
}

// ===================== search api models =====================

data class TsSearchResponse(
    val found: Int? = null,
    val hits: List<TsHit>? = null
)

data class TsHit(val document: TsDocument? = null)

data class TsDocument(
    val permalink: String? = null,
    @JsonProperty("post_title") val postTitle: String? = null,
    @JsonProperty("post_thumbnail") val postThumbnail: String? = null,
    @JsonProperty("imdb_id") val imdbId: String? = null,
    val category: List<String>? = null
)

// ===================== TMDB =====================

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

data class TmdbFindResponse(
    @JsonProperty("movie_results") val movieResults: List<TmdbSearchItem>? = null,
    @JsonProperty("tv_results") val tvResults: List<TmdbSearchItem>? = null,
)

data class TmdbImagesResponse(
    val logos: List<TmdbImageItem>? = null,
    val backdrops: List<TmdbImageItem>? = null,
)

data class TmdbImageItem(
    @JsonProperty("file_path") val filePath: String? = null,
    @JsonProperty("iso_639_1") val iso6391: String? = null,
)

data class TmdbSeason(val episodes: List<TmdbEpisode>? = null)

data class TmdbEpisode(
    val name: String? = null,
    val overview: String? = null,
    @JsonProperty("still_path") val stillPath: String? = null,
    @JsonProperty("episode_number") val episodeNumber: Int? = null,
)

/** What TMDB adds to one episode: title, description, thumbnail. */
data class TmdbEpisodeMeta(val name: String?, val description: String?, val still: String?)

data class TmdbArtwork(val id: Int?, val backdrop: String?, val logo: String?)

/**
 * TMDB helper for this site:
 * - IMDb ID first: /find answers the exact entry, no search rules needed.
 * - Title for search only (tmdbQuery): the app title is never changed.
 * - Search name + year first, then name only (series search with the season 1
 *   year - the info row keeps the first year of a range).
 * - Only results whose name is exactly the title (case ignored) are accepted,
 *   original titles count too. Among those: exact year, then one year either
 *   side, then a single name-matched result, otherwise nothing from TMDB.
 * - Backdrop language order: no language, en, hi, bn. Logo: en, no language,
 *   hi, bn. Never svg.
 * - Episodes (series): per site season, matched by episode_number - the list
 *   order never drives the mapping, and one season's data never lands on
 *   another. Episodes the site does not have are never added.
 * - Age rating: release_dates (movies) / content_ratings (series);
 *   IN first, then US, then any country.
 */
object VegaTmdb {
    private const val API = "https://api.themoviedb.org/3"
    private const val KEY = "1865f43a0549ca50d341dd9ab8b29f49"
    private const val IMG = "https://image.tmdb.org/t/p/original"

    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    class Match(val id: Int, val kind: String)

    /** name comparison: case and punctuation insensitive
     *  ("Avengers: Doomsday" == "Avengers Doomsday", "World's End Harem" == "Worlds End Harem") */
    private fun norm(s: String?) = s?.trim()
        ?.replace(Regex("""[''`ʼ]"""), "")
        ?.replace(Regex("""[^\p{L}\p{Nd}]+"""), " ")
        ?.replace(Regex("""\s+"""), " ")
        ?.trim()
        ?.lowercase()

    private fun TmdbSearchItem.year(): Int? = (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull()

    private fun TmdbSearchItem.sameName(title: String): Boolean {
        val t = norm(title)
        return listOf(this.title, name, originalTitle, originalName).any { norm(it) == t }
    }

    private suspend inline fun <reified T> getJson(url: String): T =
        mapper.readValue(app.get(url).text)

    /** the full match: IMDb /find first, then the cleaned-title search */
    suspend fun resolve(rawTitle: String, year: Int?, isSeries: Boolean, imdbId: String?): Match? {
        return try {
            val kind = if (isSeries) "tv" else "movie"

            // 1) IMDb id -> /find (no name rules needed)
            if (!imdbId.isNullOrBlank()) {
                val found = runCatching {
                    getJson<TmdbFindResponse>("$API/find/$imdbId?api_key=$KEY&external_source=imdb_id")
                }.getOrNull()
                val id = if (isSeries) found?.tvResults?.firstOrNull { it.id != null }?.id
                else found?.movieResults?.firstOrNull { it.id != null }?.id
                if (id != null) return Match(id, kind)
            }

            // 2) search by cleaned title
            val clean = tmdbQuery(rawTitle)
            if (clean.isBlank()) return null
            val query = java.net.URLEncoder.encode(clean, "UTF-8")
            val yearParam = if (isSeries) "first_air_date_year" else "primary_release_year"

            suspend fun exact(extra: String): List<TmdbSearchItem> =
                getJson<TmdbSearchResponse>("$API/search/$kind?api_key=$KEY&query=$query$extra")
                    .results.orEmpty().filter { it.id != null && it.sameName(clean) }

            // name + year first, then name only
            val withYear = year?.let { exact("&$yearParam=$it") }.orEmpty()
            val exact = if (withYear.isNotEmpty()) withYear else exact("")
            if (exact.isEmpty()) return null

            val match = year?.let { y ->
                exact.firstOrNull { it.year() == y }
                    ?: exact.firstOrNull { r -> r.year()?.let { yy -> kotlin.math.abs(yy - y) <= 1 } == true }
            } ?: exact.singleOrNull() ?: return null
            Match(match.id ?: return null, kind)
        } catch (_: Exception) {
            null
        }
    }

    /** backdrop + logo of a match */
    suspend fun artwork(match: Match): TmdbArtwork {
        return try {
            val images = runCatching {
                getJson<TmdbImagesResponse>("$API/${match.kind}/${match.id}/images?api_key=$KEY")
            }.getOrNull()

            fun TmdbImageItem.isSvg() = filePath?.endsWith(".svg", true) == true
            fun pick(list: List<TmdbImageItem>?, order: List<String?>): String? {
                val items = list?.filter { !it.filePath.isNullOrBlank() && !it.isSvg() }.orEmpty()
                return (order.firstNotNullOfOrNull { l -> items.firstOrNull { it.iso6391 == l } }
                    ?: items.firstOrNull())
                    ?.filePath?.let { "$IMG$it" }
            }
            TmdbArtwork(
                match.id,
                pick(images?.backdrops, listOf(null, "en", "hi", "bn")),
                pick(images?.logos, listOf("en", null, "hi", "bn"))
            )
        } catch (_: Exception) {
            TmdbArtwork(match.id, null, null)
        }
    }

    /** details-page age rating: IN first, then US, then any country */
    suspend fun certification(match: Match): String? {
        return runCatching {
            val endpoint = if (match.kind == "tv") "content_ratings" else "release_dates"
            val root = mapper.readTree(app.get("$API/${match.kind}/${match.id}/$endpoint?api_key=$KEY").text)
            val results = root.get("results") ?: return null

            fun certOf(country: String): String? {
                for (i in 0 until results.size()) {
                    val node = results.get(i) ?: continue
                    if (node.get("iso_3166_1")?.asText() != country) continue
                    if (match.kind == "tv") return node.get("rating")?.asText()?.takeIf { it.isNotBlank() }
                    val dates = node.get("release_dates") ?: continue
                    for (j in 0 until dates.size()) {
                        val c = dates.get(j)?.get("certification")?.asText()
                        if (!c.isNullOrBlank()) return c
                    }
                }
                return null
            }
            certOf("IN") ?: certOf("US") ?: run {
                for (i in 0 until results.size()) {
                    val node = results.get(i) ?: continue
                    if (match.kind == "tv") {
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

    /**
     * Episode metadata keyed by episode_number, per season. Each site season
     * is fetched on its own; nothing is invented and nothing is shifted.
     */
    suspend fun episodes(tvId: Int, siteSeasons: List<Int>): Map<Int, Map<Int, TmdbEpisodeMeta>> {
        if (siteSeasons.isEmpty()) return emptyMap()
        return try {
            siteSeasons.distinct().sorted().amap { s ->
                s to runCatching {
                    getJson<TmdbSeason>("$API/tv/$tvId/season/$s?api_key=$KEY").episodes.orEmpty()
                }.getOrDefault(emptyList())
            }.mapNotNull { (s, eps) ->
                val map = eps.mapNotNull { ep ->
                    ep.episodeNumber?.let { n ->
                        n to TmdbEpisodeMeta(
                            ep.name?.trim()?.ifBlank { null },
                            ep.overview?.trim()?.ifBlank { null },
                            ep.stillPath?.takeIf { it.isNotBlank() }?.let { "$IMG$it" }
                        )
                    }
                }.toMap()
                if (map.isEmpty()) null else s to map
            }.toMap()
        } catch (_: Exception) {
            emptyMap()
        }
    }
}
