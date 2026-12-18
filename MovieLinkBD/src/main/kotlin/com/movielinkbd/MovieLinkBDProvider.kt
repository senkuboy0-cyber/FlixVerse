package com.movielinkbd

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * MovieLinkBD (movielinkbd.cx / movielinkbd.tv / movielinkbd.shop)
 *
 * Everything is server-rendered HTML except the player payload:
 *   detail page -> <iframe id="mlbdHdFrame" src="/p/<token>">
 *   /p/<token>  -> inline JSON  window.__PD2 = { master, episodes[], subs[], hlsPool[], ... }
 *
 * Streams (all verified):
 *   1. HLS master on its primary worker host
 *   2. HLS mirror - the master token is host-independent, hlsPool hosts are interchangeable
 *   3. Direct MP4 on the download CDN
 * The master playlist carries exactly one video variant plus embedded audio/subtitle
 * groups; the player payload exposes no further stream urls.
 *
 * Downloads: quality buttons carry data-dl/data-ds/data-dr (LCG + XOR cipher in the
 * page script). Decoding yields a relative /file/<token> gateway url. A gateway page
 * lists server sections as rows (FSL, ONE CLICK DOWNLOAD, MP4 DOWNLOAD - ALL DEVICES,
 * Instant Cloud, mirrors, GP promo, Telegram). GP promo rows redirect to an ad page and
 * Telegram rows open a bot, so they can never yield a file; every other row is followed
 * (2 gateway levels deep, One Click chains) and every direct url (fsl-cdn /d/, /p/,
 * .mp4/.mkv) found on the way is emitted as "MovieLinkBD • <quality> • <Section>"
 * (Fsl / Fast Cloud / Super Fast / MP4 / mirror names). If every gateway token has
 * expired (LINK-INVALID), the detail page is re-fetched once for fresh tokens.
 *
 * Movie vs series is decided by page content (episode cards / player episodes), never
 * by the path alone: the site serves some series under /movie/ paths.
 *
 * Subtitles: __PD2 subs[] top-level and per episode (label + .vtt url), merged and deduped.
 * Details page: rating (IMDb), plot, year, recommendations - no tags. Backdrop and
 * title logo come from TMDB (TmdbHelper); the displayed title is never altered,
 * only the TMDB query is cleaned.
 * List pages: only the page's own <div class="movie-cards-container"> feed is
 * parsed - the rail sections below it reuse the same card markup and belong to
 * other categories, so they must not leak into Recently Updated etc.
 */
class MovieLinkBD : MainAPI() {
    override var mainUrl = "https://qk7qvg.movielinkbd.cx"
    override var name = "MovieLinkBD"
    override var lang = "bn"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    companion object {
        /** Main domain first, then the two backups. Rotation happens in requestDoc()/requestText(). */
        private val DOMAINS = listOf(
            "https://qk7qvg.movielinkbd.cx",
            "https://movielinkbd.tv",
            "https://movielinkbd.shop"
        )

        /** One consistent mobile Chrome UA everywhere: the site sits behind Cloudflare,
         * is mobile-first, and serves the fullest download-section list to mobile clients. */
        private const val UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        private const val DOWNLOAD_CDN = "fsl-cdn.movielinkbdcdn1.workers.dev"
        private const val SITE_SUFFIX = " | MovieLinkBD"

        /** Gateway row types that can never yield a direct file: GP promo redirects and
         * Telegram app deep links. Every other row (FSL / One Click / MP4 / Instant Cloud /
         * mirrors / anything new the site adds) is followed and mined for direct urls. */
        private val SKIP_ROW_HOSTS = listOf("gphotos", "telegram")
    }

    @Volatile
    private var activeBase: String? = null

    private val mapper = jacksonObjectMapper().configure(
        DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false
    )

    // ─────────────────────────────────────────────
    // Networking with domain rotation
    // ─────────────────────────────────────────────

    /**
     * GET a path on the currently working domain and return the parsed document.
     * If the main domain dies the next request tries backup 1, then backup 2,
     * and remembers whichever answered so later calls go straight to it.
     * When the site redirects to a new subdomain the new base is adopted.
     */
    private suspend fun requestDoc(path: String, timeoutSeconds: Int = 60): Document? {
        val bases = listOfNotNull(activeBase) + DOMAINS.filter { it != activeBase }
        for (base in bases) {
            try {
                val res = app.get(
                    base + path,
                    headers = mapOf("User-Agent" to UA, "Referer" to "$base/"),
                    timeout = timeoutSeconds.toLong()
                )
                if (res.code in 200..299) {
                    activeBase = adoptRedirectBase(base, res.url)
                    return res.document
                }
            } catch (_: Exception) {
                // try the next domain
            }
        }
        return null
    }

    /** Same rotation as requestDoc, but returns the raw body text. */
    private suspend fun requestText(path: String, timeoutSeconds: Int = 60): String? {
        val bases = listOfNotNull(activeBase) + DOMAINS.filter { it != activeBase }
        for (base in bases) {
            try {
                val res = app.get(
                    base + path,
                    headers = mapOf("User-Agent" to UA, "Referer" to "$base/"),
                    timeout = timeoutSeconds.toLong()
                )
                if (res.code in 200..299) {
                    activeBase = adoptRedirectBase(base, res.url)
                    return res.text
                }
            } catch (_: Exception) {
                // try the next domain
            }
        }
        return null
    }

    /**
     * The site rotates its *.movielinkbd.cx subdomains (qk7qvg -> pwjn5j -> ...) by
     * 302-redirecting. Adopt the final base so later requests skip the redirect.
     */
    private fun adoptRedirectBase(requestedBase: String, finalUrl: String?): String {
        val url = finalUrl ?: return requestedBase
        if (!url.startsWith("http")) return requestedBase
        val schemeEnd = url.indexOf("://")
        if (schemeEnd < 0) return requestedBase
        val pathStart = url.indexOf('/', schemeEnd + 3)
        val base = if (pathStart > 0) url.substring(0, pathStart) else url
        return if (base.endsWith(".movielinkbd.cx") || base.endsWith(".movielinkbd.tv") || base.endsWith(".movielinkbd.shop")) {
            base
        } else {
            requestedBase
        }
    }

    /** "/movie/x" | "https://host/movie/x" -> "/movie/x" (relative path for requestDoc()). */
    private fun pathOf(url: String): String = when {
        url.startsWith("/") -> url
        url.startsWith(mainUrl) -> url.removePrefix(mainUrl)
        else -> "/" + url.substringAfter("://", "").substringAfter('/', "")
    }

    private fun hostOf(url: String): String =
        url.substringAfter("://", "").substringBefore('/', "")

    // ─────────────────────────────────────────────
    // Ciphers (ported from the site's inline scripts)
    // ─────────────────────────────────────────────

    /** JS Math.imul equivalent: low 32 bits of the 32x32 unsigned product. */
    private fun imul(a: Int, b: Int): Int =
        ((a.toLong() and 0xFFFFFFFFL) * (b.toLong() and 0xFFFFFFFFL)).toInt()

    /**
     * Download button cipher: seed = parseInt(data-ds, 16), warm the LCG up
     * data-dr rounds, then XOR every base64-decoded byte with the LCG high byte.
     * Result is a relative /file/<token> url.
     */
    private fun decodeDownloadLink(dataDl: String, dataDs: String, dataDr: String): String? = try {
        var x = java.lang.Long.parseLong(dataDs, 16).toInt()
        repeat(dataDr.toIntOrNull() ?: 0) { x = imul(x, 1103515245) + 12345 }
        val raw = android.util.Base64.decode(dataDl, android.util.Base64.DEFAULT)
        val out = ByteArray(raw.size)
        for (i in raw.indices) {
            x = imul(x, 1103515245) + 12345
            out[i] = (raw[i].toInt() xor ((x ushr 16) and 0xFF)).toByte()
        }
        String(out, Charsets.UTF_8)
    } catch (_: Exception) {
        null
    }

    // ─────────────────────────────────────────────
    // Card parsing (list pages, search, recommendations)
    // ─────────────────────────────────────────────

    private fun Element.toSearchResponse(): SearchResponse? {
        val anchor = selectFirst("a.title") ?: selectFirst("div.image-container a[href]") ?: return null
        val href = anchor.attr("href")
            .takeIf { Regex("""/(movie|series|drama|anime)/\S+""").containsMatchIn(it) }
            ?: return null
        val title = anchor.attr("title").ifBlank { anchor.text() }
            .ifBlank { selectFirst("img")?.attr("title") ?: "" }
            .trim()
        if (title.isBlank()) return null
        val poster = selectFirst("img")?.attr("data-src")?.takeIf { it.isNotBlank() }
            ?: selectFirst("img")?.attr("src")
        val ratingText = selectFirst(".rating-badge")?.text()?.replace("⭐", "")?.trim()
        val qualityText = selectFirst(".quality")?.text()?.trim()
        val year = Regex("""\((\d{4})\)""").find(title)?.groupValues?.get(1)?.toIntOrNull()
        val cleanTitle = title.replace(Regex("""\s+"""), " ")
        return if (href.startsWith("/movie/")) {
            newMovieSearchResponse(cleanTitle, href, TvType.Movie) {
                this.posterUrl = poster
                this.score = Score.from10(ratingText)
                this.quality = getQualityFromString(qualityText)
                this.year = year
            }
        } else {
            newTvSeriesSearchResponse(cleanTitle, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.score = Score.from10(ratingText)
                this.quality = getQualityFromString(qualityText)
                this.year = year
            }
        }
    }

    /**
     * Cards of the page's own listing only. Every list page wraps its feed in
     * one <div class="movie-cards-container">; the rail sections below it
     * (Top 10 This Week, Movies, Series, Anime Zone, ...) reuse the same
     * movie-card markup, so parsing the whole document would leak other
     * categories into Recently Updated and every other list.
     */
    private fun parseCards(doc: Document): List<SearchResponse> {
        val container = doc.selectFirst("div.movie-cards-container")
            ?: return doc.select("div.movie-card").mapNotNull { it.toSearchResponse() }
        return container.select("div.movie-card").mapNotNull { it.toSearchResponse() }
    }

    /**
     * Cards of a section like "Also Download": the heading sits in its own wrapper
     * (<div class="mlbd-page-head"><h2>...</h2></div>) and the cards live in one or
     * more sibling containers after it. Walk up from the heading until an ancestor
     * has following siblings that contain cards.
     */
    private fun cardsAfterHeading(doc: Document, headingText: String): List<Element> {
        val heading = doc.selectFirst("""h2:containsOwn($headingText)""") ?: return emptyList()
        var ancestor: Element? = heading.parent()
        while (ancestor != null && ancestor.tagName() != "#root") {
            val found = ArrayList<Element>()
            var sibling: Element? = ancestor.nextElementSibling()
            while (sibling != null) {
                sibling.select("div.movie-card").forEach { found.add(it) }
                sibling = sibling.nextElementSibling()
            }
            if (found.isNotEmpty()) return found
            ancestor = ancestor.parent()
        }
        return emptyList()
    }

    // ─────────────────────────────────────────────
    // Download button / episode card parsing
    // ─────────────────────────────────────────────

    /** (quality label like "480p - 1022 MB", /file/<token>) */
    private fun Element.toDownloadButton(): Pair<String, String>? {
        val encrypted = attr("data-dl").takeIf { it.isNotBlank() } ?: return null
        val token = decodeDownloadLink(encrypted, attr("data-ds"), attr("data-dr"))
            ?.takeIf { it.startsWith("/file/") }
            ?: return null
        val label = selectFirst(".btn-text")?.text()?.trim().takeUnless { it.isNullOrBlank() }
            ?: text().trim()
        val quality = Regex("""\[([^\]]+)\]""").find(label)?.groupValues?.get(1)?.trim() ?: label
        return quality to token
    }

    private data class EpisodeCard(val number: Int, val name: String, val buttons: List<Pair<String, String>>)

    private fun Element.toEpisodeCard(): EpisodeCard? {
        val number = attr("data-episode-number").toIntOrNull() ?: return null
        val name = selectFirst("h5.mlbd-episode-title")?.text()?.trim().takeUnless { it.isNullOrBlank() }
            ?: "Episode $number"
        val buttons = select("a[data-dl]").mapNotNull { it.toDownloadButton() }
        return EpisodeCard(number, name, buttons)
    }

    // ─────────────────────────────────────────────
    // Player payload (__PD2)
    // ─────────────────────────────────────────────

    private fun extractPd2(html: String): JsonNode? {
        val match = Regex("""window\.__PD2\s*=\s*(\{.*?\})\s*;\s*</script>""", RegexOption.DOT_MATCHES_ALL)
            .find(html)
            ?: Regex("""window\.__PD2\s*=\s*(\{.*?\})\s*;""", RegexOption.DOT_MATCHES_ALL).find(html)
            ?: return null
        return try {
            mapper.readTree(match.groupValues[1])
        } catch (_: Exception) {
            null
        }
    }

    /** [ [label, url], ... ] from a __PD2 array field (subs / audio). */
    private fun namedUrls(node: JsonNode?, key: String): List<Pair<String, String>> {
        val array = node?.get(key) ?: return emptyList()
        return array.mapNotNull { entry ->
            if (entry == null || !entry.isObject) return@mapNotNull null
            val label = entry.get("label")?.asText(null) ?: return@mapNotNull null
            val url = entry.get("url")?.asText(null)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            label to url
        }
    }

    /** Same as namedUrls but for the compact arrays buildData() writes (keys "l"/"u"). */
    private fun compactNamedUrls(node: JsonNode?, key: String): List<Pair<String, String>> {
        val array = node?.get(key) ?: return emptyList()
        return array.mapNotNull { entry ->
            if (entry == null || !entry.isObject) return@mapNotNull null
            val label = entry.get("l")?.asText(null) ?: return@mapNotNull null
            val url = entry.get("u")?.asText(null)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            label to url
        }
    }

    private data class PlayerEpisode(
        val label: String,
        val number: Int,
        val numEnd: Int,
        val season: Int,
        val master: String,
        val mp4: String,
        val subs: List<Pair<String, String>>,
        val audio: List<Pair<String, String>>
    )

    private fun parsePlayerEpisodes(pd2: JsonNode?): List<PlayerEpisode> {
        val array = pd2?.get("episodes") ?: return emptyList()
        return array.mapNotNull { ep ->
            if (ep == null || !ep.isObject) return@mapNotNull null
            val master = ep.get("master")?.asText(null)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val number = ep.get("number")?.asInt(0) ?: 0
            val numEnd = ep.get("num_end")?.asInt(number) ?: number
            val season = (ep.get("season")?.asInt(0) ?: 0).takeIf { it > 0 } ?: 1
            val label = ep.get("label")?.asText(null)?.takeIf { it.isNotBlank() } ?: "Episode $number"
            val mp4 = ep.get("mp4")?.asText(null)?.takeIf { it.isNotBlank() } ?: ""
            PlayerEpisode(label, number, numEnd, season, master, mp4, namedUrls(ep, "subs"), namedUrls(ep, "audio"))
        }
    }

    /** Compact per-episode payload that loadLinks() consumes. */
    private fun buildData(
        master: String?,
        mp4: String?,
        pool: List<String>,
        subs: List<Pair<String, String>>,
        audio: List<Pair<String, String>>,
        downloads: List<Pair<String, String>>,
        detailUrl: String? = null,
        episodeNumber: Int = -1
    ): String {
        val node = mapper.createObjectNode()
        node.put("m", master ?: "")
        node.put("p", mp4 ?: "")
        node.put("u", detailUrl ?: "")
        node.put("e", episodeNumber)
        val poolArray = node.putArray("hp")
        pool.forEach { poolArray.add(it) }
        val subArray = node.putArray("s")
        subs.forEach { (label, url) -> subArray.addObject().put("l", label).put("u", url) }
        val audioArray = node.putArray("a")
        audio.forEach { (label, url) -> audioArray.addObject().put("l", label).put("u", url) }
        val downloadArray = node.putArray("d")
        downloads.forEach { (quality, token) -> downloadArray.addObject().put("q", quality).put("t", token) }
        return node.toString()
    }

    // ─────────────────────────────────────────────
    // MainAPI overrides
    // ─────────────────────────────────────────────

    override val mainPage = mainPageOf(
        "/" to "Recently Updated",
        "/type/movies" to "Movie",
        "/type/series" to "Series",
        "/drama" to "Drama",
        "/language/bangla" to "Bangla",
        "/language/bangla-dubbed" to "Bangla Dubbed",
        "/ott/bongo" to "Bongo",
        "/ott/hoichoi" to "Hoichoi"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val path = if (page <= 1) request.data else request.data.trimEnd('/') + "/page/$page"
        val doc = requestDoc(path)
            ?: throw ErrorLoadingException("MovieLinkBD: '$path' unreachable on every domain")
        val items = parseCards(doc)
        return newHomePageResponse(HomePageList(request.name, items, isHorizontalImages = false), items.isNotEmpty())
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val doc = requestDoc("/search?q=$encoded&page=$page")
        val items = doc?.let { parseCards(it) } ?: emptyList()
        return newSearchResponseList(items, items.isNotEmpty())
    }

    override suspend fun load(url: String): LoadResponse {
        val path = pathOf(url)
        val doc = requestDoc(path)
            ?: throw ErrorLoadingException("MovieLinkBD: detail page '$path' unreachable on every domain")

        // Title: detail h1 first, page <title> as fallback (site suffix stripped)
        val h1Title = doc.selectFirst("h1")?.text()?.trim()?.replace(Regex("""\s+"""), " ")
        val pageTitle = doc.selectFirst("title")?.text()?.trim()
        val title = h1Title?.takeIf { it.isNotBlank() }
            ?: pageTitle?.substringBefore(SITE_SUFFIX)?.trim()
            ?: throw ErrorLoadingException("MovieLinkBD: no title on '$path'")

        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.isNotBlank() }
        // The info lines are <p class="info-line"> elements, so match the class on any tag
        val infoLines = doc.select(".info-line").map { it.text() }

        val score = infoLines.firstOrNull { it.contains("IMDb", true) }
            ?.let { Regex("""([0-9]+(?:\.[0-9]+)?)\s*/\s*10""").find(it)?.groupValues?.get(1) }
            ?.let { Score.from10(it) }

        val year = Regex("""\((\d{4})\)""").find(title)?.groupValues?.get(1)?.toIntOrNull()
            ?: infoLines.firstOrNull { it.contains("Released", true) }
                ?.let { Regex("""(19|20)\d{2}""").find(it)?.value?.toIntOrNull() }

        val plot = doc.selectFirst("h3:contains(Storyline)")?.nextElementSibling()?.text()?.trim()
            ?.takeIf { it.isNotBlank() }

        val recs = cardsAfterHeading(doc, "Also Download")
            .mapNotNull { it.toSearchResponse() }
            .distinctBy { it.url }

        // Player payload from the embedded iframe page
        val iframeSrc = doc.selectFirst("iframe#mlbdHdFrame")?.attr("src")?.takeIf { it.isNotBlank() }
        val pd2 = iframeSrc?.let { src -> requestText(pathOf(src))?.let { extractPd2(it) } }
        val pool = pd2?.get("hlsPool")?.map { it.asText("") }?.filter { it.isNotBlank() } ?: emptyList()
        // Subtitles exist both at top level and per episode; keep both, deduped by url
        val topSubs = namedUrls(pd2, "subs")

        // The site serves some series under /movie/ paths (e.g. Gopal Bhar S02), so the
        // path alone cannot decide movie vs series: prefer the page's own episode signals.
        val cards = doc.select("div.ep-card").mapNotNull { it.toEpisodeCard() }
        val playerEps = parsePlayerEpisodes(pd2)
        val isSeries = when {
            cards.isNotEmpty() -> true
            playerEps.size > 1 -> true
            playerEps.size == 1 && (playerEps[0].number > 0 || !playerEps[0].label.equals("Movie", true)) -> true
            path.startsWith("/movie/") -> false
            else -> true
        }

        if (!isSeries) {
            // Movie pages have exactly one player entry (label "Movie") and plain buttons
            val ep = playerEps.firstOrNull()
            val downloads = doc.select("a[data-dl]").mapNotNull { it.toDownloadButton() }
            val subs = ((ep?.subs ?: emptyList()) + topSubs).distinctBy { it.first }
            val data = buildData(ep?.master, ep?.mp4, pool, subs, ep?.audio ?: emptyList(), downloads, detailUrl = url)
            // Backdrop + logo from TMDB (title cleaned for the query only)
            val tmdb = TmdbHelper.artwork(title, year, isMovie = true)
            return newMovieLoadResponse(title, url, TvType.Movie, data) {
                this.posterUrl = poster
                this.backgroundPosterUrl = tmdb.backdrop ?: poster
                this.logoUrl = tmdb.logo
                this.plot = plot
                this.score = score
                this.year = year
                this.recommendations = recs
            }
        }

        // Series: merge player episodes with the episode-wise download cards.
        // Cards carry data-episode-number/data-range-start/data-range-end; the
        // player carries number/num_end. Combined episodes ("Episode 1227-1228")
        // match on the shared start number. Some numbers exist only as a card
        // (download-only) or only in the player - both are kept.
        val downloadsByNumber = cards.associate { it.number to it.buttons }
        val episodes = ArrayList<Episode>()
        val covered = HashSet<Int>()

        playerEps.forEach { e ->
            covered.add(e.number)
            val name = when {
                e.numEnd > e.number -> e.label.ifBlank { "Episode ${e.number}-${e.numEnd}" }
                else -> e.label.ifBlank { "Episode ${e.number}" }
            }
            val subs = (e.subs + topSubs).distinctBy { it.first }
            episodes.add(
                newEpisode(
                    buildData(
                        e.master, e.mp4, pool, subs, e.audio,
                        downloadsByNumber[e.number] ?: emptyList(),
                        detailUrl = url, episodeNumber = e.number
                    )
                ) {
                    this.name = name
                    this.episode = e.number
                    this.season = e.season
                    this.posterUrl = poster
                }
            )
        }
        cards.forEach { card ->
            if (card.number in covered) return@forEach
            episodes.add(
                newEpisode(
                    buildData(null, null, pool, emptyList(), emptyList(), card.buttons, detailUrl = url, episodeNumber = card.number)
                ) {
                    this.name = card.name
                    this.episode = card.number
                    this.season = 1
                    this.posterUrl = poster
                }
            )
        }
        episodes.sortBy { it.episode }

        val tvType = if (path.startsWith("/anime/")) TvType.Anime else TvType.TvSeries
        val tmdb = TmdbHelper.artwork(title, year, isMovie = false)
        return newTvSeriesLoadResponse(title, url, tvType, episodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = tmdb.backdrop ?: poster
            this.logoUrl = tmdb.logo
            this.plot = plot
            this.score = score
            this.year = year
            this.recommendations = recs
        }
    }

    // ─────────────────────────────────────────────
    // Link loading
    // ─────────────────────────────────────────────

    private suspend fun hlsHeight(master: String): Int? = try {
        val base = activeBase ?: mainUrl
        val text = app.get(
            master,
            headers = mapOf("User-Agent" to UA, "Referer" to "$base/"),
            timeout = 30
        ).text
        Regex("""RESOLUTION=\d+x(\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()
    } catch (_: Exception) {
        null
    }

    /** True for direct playable file urls: the fsl-cdn /d/ and /p/ endpoints, or plain .mp4/.mkv files. */
    private fun isDirectFileUrl(url: String): Boolean {
        if (!url.startsWith("http")) return false
        if (hostOf(url).contains("fsl-cdn")) return true
        val clean = url.substringBefore('?').substringBefore('#')
        val ext = clean.substringAfterLast('.', "").lowercase()
        return ext in setOf("mp4", "mkv", "webm")
    }

    /** A direct file url plus the data-btn of the anchor it was found on (if any). */
    private data class DirectFile(val url: String, val anchorBtn: String?)

    /** Every direct file url reachable from a download section page (anchors first, raw source fallback). */
    private fun directFileLinks(doc: Document): List<DirectFile> {
        val out = LinkedHashMap<String, String?>()
        doc.select("a[href]").forEach { a ->
            val href = a.attr("abs:href")
            if (isDirectFileUrl(href) && href !in out) {
                out[href] = a.attr("data-btn").trim().takeIf { it.isNotBlank() }
            }
        }
        Regex("""https://fsl-cdn[^"'<>\s\\]+""").findAll(doc.outerHtml()).forEach { out.putIfAbsent(it.value, null) }
        return out.map { DirectFile(it.key, it.value) }
    }

    /** Human label for a gateway row: prefer data-btn ("FSL - FASTEST DOWNLOAD"), else data-host. */
    private fun Element.rowLabel(): String =
        attr("data-btn").trim().takeIf { it.isNotBlank() }
            ?: attr("data-host").trim().takeIf { it.isNotBlank() }
            ?: text().trim().lineSequence().firstOrNull()?.take(24) ?: "Download"

    private fun Element.isSkippableRow(): Boolean {
        val host = attr("data-host").lowercase()
        if (host.isNotEmpty()) return SKIP_ROW_HOSTS.any { host.startsWith(it) }
        val text = text().uppercase()
        return text.contains("TELEGRAM") || text.contains("GOOGLE সার্ভার") || text.contains("GP ")
    }

    /** Short section name shown in the link label after the quality, e.g. "MovieLinkBD • ... • Fsl". */
    private fun sectionLabel(host: String, rowBtn: String, anchorBtn: String?, index: Int): String = when {
        host.contains("fsl") -> "Fsl"
        host.contains("mp4") -> "MP4"
        host.contains("oneclick") -> when (index) {
            0 -> "Fast Cloud"
            1 -> "Super Fast"
            else -> "Fast Cloud ${index + 1}"
        }
        host.contains("instantcloud") -> "Fast Cloud"
        host.startsWith("mirror-") -> host.removePrefix("mirror-").replace(Regex("[-_]?entry$"), "")
            .replaceFirstChar { it.uppercase() }
        host.contains("xcloud") -> "XCloud"
        anchorBtn != null -> anchorBtn.take(24)
        host.isNotBlank() -> host.replaceFirstChar { it.uppercase() }
        else -> rowBtn.take(24)
    }

    /**
     * Walk every download section of a /file/<token> gateway and emit a link for each
     * direct file url found. The site rotates which sections it serves (FSL, ONE CLICK
     * DOWNLOAD, MP4 DOWNLOAD - ALL DEVICES, Instant Cloud, mirrors...) and One Click
     * pages can chain one more gateway level deep, so rows are followed generically:
     * every row that is not a GP promo or a Telegram deep link is visited (2 levels),
     * and all direct urls on each page are collected and deduped.
     *
     * @return the number of links emitted (0 when the gateway served nothing usable,
     * e.g. an expired LINK-INVALID page).
     */
    private suspend fun resolveDownloadSections(
        token: String,
        qualityLabel: String,
        callback: (ExtractorLink) -> Unit
    ): Int {
        val seen = HashSet<String>()
        var emitted = 0
        suspend fun emit(url: String, section: String) {
            if (!seen.add(url)) return
            emitted++
            val suffix = if (section.isBlank()) "" else " • $section"
            callback(
                newExtractorLink(name, "MovieLinkBD • $qualityLabel$suffix", url, ExtractorLinkType.VIDEO) {
                    this.quality = Regex("""(\d{3,4})p""").find(qualityLabel)?.groupValues?.get(1)?.toIntOrNull()
                        ?: if (qualityLabel.contains("4K", true)) 2160 else getQualityFromName(qualityLabel)
                    this.referer = activeBase ?: mainUrl
                }
            )
        }
        try {
            val gateway = requestDoc(token) ?: return 0
            directFileLinks(gateway).forEachIndexed { i, f -> emit(f.url, sectionLabel("", "Download", f.anchorBtn, i)) }
            val rows = gateway.select("a.dlh-arow").filter { !it.isSkippableRow() }.take(6)
            for (row in rows) {
                val href = row.attr("href")
                if (!href.startsWith("/file/")) continue
                val host = row.attr("data-host").lowercase()
                val rowBtn = row.rowLabel()
                val hop = requestDoc(href) ?: continue
                directFileLinks(hop).forEachIndexed { i, f ->
                    emit(f.url, sectionLabel(host, rowBtn, f.anchorBtn, i))
                }
                // chained gateways (e.g. One Click -> page with its own rows)
                val nested = hop.select("a.dlh-arow").filter { !it.isSkippableRow() }.take(6)
                for (inner in nested) {
                    val href2 = inner.attr("href")
                    if (!href2.startsWith("/file/")) continue
                    val innerHost = inner.attr("data-host").lowercase()
                    val innerHop = requestDoc(href2) ?: continue
                    directFileLinks(innerHop).forEachIndexed { i, f ->
                        emit(f.url, sectionLabel(innerHost, inner.rowLabel(), f.anchorBtn, i))
                    }
                }
            }
        } catch (_: Exception) {
            // download sections are best-effort; streams still work without them
        }
        return emitted
    }

    /** Fallback when the data payload is a detail page url instead of JSON. */
    private suspend fun loadFromDetailPage(
        url: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val doc = requestDoc(pathOf(url)) ?: return
            val iframeSrc = doc.selectFirst("iframe#mlbdHdFrame")?.attr("src")?.takeIf { it.isNotBlank() }
            val pd2 = iframeSrc?.let { src -> requestText(pathOf(src))?.let { extractPd2(it) } } ?: return
            val pool = pd2.get("hlsPool")?.map { it.asText("") }?.filter { it.isNotBlank() } ?: emptyList()
            val ep = parsePlayerEpisodes(pd2).firstOrNull() ?: return
            emitStreams(ep.master, ep.mp4, pool, ep.subs, ep.audio, null, subtitleCallback, callback)
        } catch (_: Exception) {
        }
    }

    private suspend fun emitStreams(
        master: String?,
        mp4: String?,
        pool: List<String>,
        subs: List<Pair<String, String>>,
        audio: List<Pair<String, String>>,
        quality: Int?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val referer = activeBase ?: mainUrl

        // Subtitles straight from the player payload
        subs.forEach { (label, url) ->
            subtitleCallback(newSubtitleFile(label, url))
        }

        val resolvedQuality = quality ?: master?.let { hlsHeight(it) }
        val streamQuality = resolvedQuality ?: Qualities.Unknown.value
        if (master != null) {
            callback(
                newExtractorLink(name, "$name HLS", master, ExtractorLinkType.M3U8) {
                    this.quality = streamQuality
                    this.referer = referer
                }
            )
            // Mirror host: the master token is host-independent, so only the
            // hostname needs swapping for the backup worker.
            if (pool.size >= 2) {
                val masterBase = pool.firstOrNull { master.startsWith(it) } ?: pool.first()
                val mirrorBase = pool.firstOrNull { it != masterBase }
                if (mirrorBase != null && master.startsWith(masterBase)) {
                    val mirror = mirrorBase + master.removePrefix(masterBase)
                    callback(
                        newExtractorLink(name, "$name HLS Mirror", mirror, ExtractorLinkType.M3U8) {
                            this.quality = streamQuality
                            this.referer = referer
                        }
                    )
                }
            }
        }
        if (mp4 != null) {
            callback(
                newExtractorLink(name, "$name MP4 (Direct)", mp4, ExtractorLinkType.VIDEO) {
                    this.quality = streamQuality
                    this.referer = referer
                }
            )
        }
        audio.forEach { (label, url) ->
            callback(
                newExtractorLink(name, "Audio: $label", url, ExtractorLinkType.VIDEO) {
                    this.quality = streamQuality
                    this.referer = referer
                }
            )
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (data.isBlank()) return false

        val node = try {
            mapper.readTree(data)
        } catch (_: Exception) {
            null
        }
        if (node == null || !node.isObject) {
            if (data.startsWith("http") || data.startsWith("/")) {
                loadFromDetailPage(data, subtitleCallback, callback)
                return true
            }
            return false
        }

        val master = node.get("m")?.asText(null)?.takeIf { it.isNotBlank() }
        val mp4 = node.get("p")?.asText(null)?.takeIf { it.isNotBlank() }
        val pool = node.get("hp")?.map { it.asText("") }?.filter { it.isNotBlank() } ?: emptyList()
        // buildData stores subs/audio with compact keys ("l"/"u")
        val subs = compactNamedUrls(node, "s")
        val audio = compactNamedUrls(node, "a")
        val downloads = node.get("d")?.mapNotNull { entry ->
            if (entry == null || !entry.isObject) return@mapNotNull null
            val quality = entry.get("q")?.asText(null) ?: return@mapNotNull null
            val token = entry.get("t")?.asText(null)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            quality to token
        } ?: emptyList()
        val detailUrl = node.get("u")?.asText(null)?.takeIf { it.isNotBlank() }
        val episodeNumber = node.get("e")?.asInt(-1) ?: -1

        emitStreams(master, mp4, pool, subs, audio, null, subtitleCallback, callback)

        // Resolve every download section in parallel; each quality button can expose
        // several direct urls (FSL / One Click / MP4 / mirrors) and every one of them
        // is emitted. GP promo and Telegram rows are skipped inside the resolver.
        val emitted = java.util.concurrent.atomic.AtomicInteger(0)
        downloads.amap { (qualityLabel, token) ->
            emitted.addAndGet(resolveDownloadSections(token, qualityLabel, callback))
        }

        // Download gateway tokens are short-lived. If nothing resolved (e.g. the app
        // sat on the details page for a while and every gateway now answers
        // LINK-INVALID), re-fetch the detail page for fresh tokens and retry once.
        if (emitted.get() == 0 && detailUrl != null) {
            try {
                val freshDoc = requestDoc(pathOf(detailUrl)) ?: return true
                val freshButtons: List<Pair<String, String>> = if (episodeNumber >= 0) {
                    freshDoc.select("div.ep-card")
                        .mapNotNull { it.toEpisodeCard() }
                        .firstOrNull { it.number == episodeNumber }?.buttons
                        ?: freshDoc.select("a[data-dl]").mapNotNull { it.toDownloadButton() }
                } else {
                    freshDoc.select("a[data-dl]").mapNotNull { it.toDownloadButton() }
                }
                freshButtons.amap { (qualityLabel, token) ->
                    resolveDownloadSections(token, qualityLabel, callback)
                }
            } catch (_: Exception) {
            }
        }
        return true
    }
}
