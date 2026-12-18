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
 * Streams (three per item, all verified):
 *   1. HLS master on its primary worker host
 *   2. HLS mirror - the master token is host-independent, hlsPool hosts are interchangeable
 *   3. Direct MP4 on the download CDN
 *
 * Downloads: quality buttons carry data-dl/data-ds/data-dr (LCG + XOR cipher in the
 * page script). Decoding yields a relative /file/<token> gateway url. Each gateway
 * page lists sections (FSL / GP promo / Telegram); only the FSL row leads to a second
 * /file/ hop page that contains the direct https://fsl-cdn.../d/<token> file url.
 *
 * Subtitles: __PD2 subs[] per episode (label + .vtt url) when the episode has them.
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

        /** One consistent desktop Chrome UA everywhere (site sits behind Cloudflare). */
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private const val DOWNLOAD_CDN = "fsl-cdn.movielinkbdcdn1.workers.dev"
        private const val SITE_SUFFIX = " | MovieLinkBD"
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
                    activeBase = base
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
                    activeBase = base
                    return res.text
                }
            } catch (_: Exception) {
                // try the next domain
            }
        }
        return null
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

    private fun parseCards(doc: Document): List<SearchResponse> =
        doc.select("div.movie-card").mapNotNull { it.toSearchResponse() }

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
        downloads: List<Pair<String, String>>
    ): String {
        val node = mapper.createObjectNode()
        node.put("m", master ?: "")
        node.put("p", mp4 ?: "")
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
        val infoLines = doc.select("div.info-line").map { it.text() }

        val score = infoLines.firstOrNull { it.contains("IMDb", true) }
            ?.let { Regex("""([0-9]+(?:\.[0-9]+)?)\s*/\s*10""").find(it)?.groupValues?.get(1) }
            ?.let { Score.from10(it) }

        val tags = infoLines.firstOrNull { it.contains("Genre", true) }
            ?.substringAfter("Genre:", "")
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.takeIf { it.isNotEmpty() }

        val year = Regex("""\((\d{4})\)""").find(title)?.groupValues?.get(1)?.toIntOrNull()
            ?: infoLines.firstOrNull { it.contains("Released", true) }
                ?.let { Regex("""(19|20)\d{2}""").find(it)?.value?.toIntOrNull() }

        val plot = doc.selectFirst("h3:contains(Storyline)")?.nextElementSibling()?.text()?.trim()
            ?.takeIf { it.isNotBlank() }

        val recommendations = ArrayList<SearchResponse>()
        doc.select("h2:containsOwn(Also Download) ~ * div.movie-card").forEach { el ->
            el.toSearchResponse()?.let { recommendations.add(it) }
        }
        val recs = recommendations.distinctBy { it.url }

        // Player payload from the embedded iframe page
        val iframeSrc = doc.selectFirst("iframe#mlbdHdFrame")?.attr("src")?.takeIf { it.isNotBlank() }
        val pd2 = iframeSrc?.let { src -> requestText(pathOf(src))?.let { extractPd2(it) } }
        val pool = pd2?.get("hlsPool")?.map { it.asText("") }?.filter { it.isNotBlank() } ?: emptyList()

        if (path.startsWith("/movie/")) {
            // Movie pages have exactly one player entry (label "Movie") and plain buttons
            val ep = parsePlayerEpisodes(pd2).firstOrNull()
            val downloads = doc.select("a[data-dl]").mapNotNull { it.toDownloadButton() }
            val data = buildData(ep?.master, ep?.mp4, pool, ep?.subs ?: emptyList(), ep?.audio ?: emptyList(), downloads)
            return newMovieLoadResponse(title, url, TvType.Movie, data) {
                this.posterUrl = poster
                this.backgroundPosterUrl = poster
                this.plot = plot
                this.score = score
                this.year = year
                this.tags = tags
                this.recommendations = recs
            }
        }

        // Series: merge player episodes with the episode-wise download cards.
        // Cards carry data-episode-number/data-range-start/data-range-end; the
        // player carries number/num_end. Combined episodes ("Episode 1227-1228")
        // match on the shared start number. Some numbers exist only as a card
        // (download-only) or only in the player - both are kept.
        val cards = doc.select("div.ep-card").mapNotNull { it.toEpisodeCard() }
        val downloadsByNumber = cards.associate { it.number to it.buttons }
        val playerEps = parsePlayerEpisodes(pd2)
        val episodes = ArrayList<Episode>()
        val covered = HashSet<Int>()

        playerEps.forEach { e ->
            covered.add(e.number)
            val name = when {
                e.numEnd > e.number -> e.label.ifBlank { "Episode ${e.number}-${e.numEnd}" }
                else -> e.label.ifBlank { "Episode ${e.number}" }
            }
            episodes.add(
                newEpisode(
                    buildData(e.master, e.mp4, pool, e.subs, e.audio, downloadsByNumber[e.number] ?: emptyList())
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
                newEpisode(buildData(null, null, pool, emptyList(), emptyList(), card.buttons)) {
                    this.name = card.name
                    this.episode = card.number
                    this.season = 1
                    this.posterUrl = poster
                }
            )
        }
        episodes.sortBy { it.episode }

        val tvType = if (path.startsWith("/anime/")) TvType.Anime else TvType.TvSeries
        return newTvSeriesLoadResponse(title, url, tvType, episodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = poster
            this.plot = plot
            this.score = score
            this.year = year
            this.tags = tags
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

    private fun directFsl(doc: Document): String? =
        doc.selectFirst("""a[href*="$DOWNLOAD_CDN"]""")?.attr("abs:href")?.takeIf { it.contains(DOWNLOAD_CDN) }
            ?: Regex("""https://$DOWNLOAD_CDN[^"'<>\s\\]+""").find(doc.outerHtml())?.value

    /**
     * /file/<token> gateway -> pick the FSL row -> second /file/ hop ->
     * direct https://fsl-cdn.../d/<token> file url.
     * GP rows are promo redirects (no file), Telegram rows are app-only deep links.
     */
    private suspend fun resolveDownload(token: String): String? = try {
        val gateway = requestDoc(token) ?: return null
        directFsl(gateway)?.let { return it }
        val rows = gateway.select("a.dlh-arow").sortedBy { el ->
            when {
                el.text().contains("FSL", true) -> 0
                el.text().contains("Telegram", true) -> 2
                else -> 1
            }
        }
        for (row in rows) {
            val href = row.attr("href")
            if (!href.startsWith("/file/")) continue
            val hop = requestDoc(href) ?: continue
            directFsl(hop)?.let { return it }
        }
        null
    } catch (_: Exception) {
        null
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
        val subs = namedUrls(node, "s")
        val audio = namedUrls(node, "a")
        val downloads = node.get("d")?.mapNotNull { entry ->
            if (entry == null || !entry.isObject) return@mapNotNull null
            val quality = entry.get("q")?.asText(null) ?: return@mapNotNull null
            val token = entry.get("t")?.asText(null)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            quality to token
        } ?: emptyList()

        emitStreams(master, mp4, pool, subs, audio, null, subtitleCallback, callback)

        // Resolve every download section in parallel; GP/Telegram rows are skipped
        // inside resolveDownload because neither serves a direct file.
        downloads.amap { (qualityLabel, token) ->
            val direct = resolveDownload(token)
            if (direct != null) {
                callback(
                    newExtractorLink(name, "Download $qualityLabel", direct, ExtractorLinkType.VIDEO) {
                        this.quality = getQualityFromName(qualityLabel)
                        this.referer = activeBase ?: mainUrl
                    }
                )
            }
        }
        return true
    }
}
