package com.einthusan

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.delay
import org.jsoup.nodes.Document

private const val USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

/**
 * The site rate-limits bursts: listing pages requested too fast in parallel come back
 * without their section markup (one category loads, the next stays empty), and the CDN
 * 403s an HLS playlist requested right after earlier ones. Therefore every call goes
 * through [getDoc] (retry with growing delays, validated against a required element)
 * and explicit spacing delays are added between listing / search / tier calls.
 */
private const val CALL_DELAY_MS = 500L
private val RETRY_DELAYS_MS = longArrayOf(600L, 1500L, 3000L, 5000L)

/** cdn1 is what the site itself hands out in every server-minted link. */
private const val DEFAULT_CDN = "https://cdn1.einthusan.io"

/**
 * Einthusan (einthusan.tv) - Indian movies in eight languages, served from einthusan CDN.
 *
 * Site notes:
 * - /movie/browse/ is only a shell; every listing lives on /movie/results/ and the
 *   "find" parameter is mandatory (a bare /movie/results/ request 307-redirects to /e500/).
 * - Recently Added  = /movie/results/?lang=X&find=Recent&page=N
 * - Most Watched    = /movie/results/?lang=X&find=Popularity&ptype=View&tp=l30d&page=N
 * - Search          = /movie/results/?lang=X&find=Title&query=Q&page=N
 * - Every listing page renders 6 cards and reports "Page N of M ( T results )".
 * - The watch page #UIVideoPlayer carries data-mp4-link / data-hls-link with a fake
 *   IP host that must be replaced by a pinged CDN host (cdn1..cdn4.einthusan.io/ping.m4v).
 *   The link tokens (e= + md5=) expire in a few minutes, so links are resolved at play time.
 * - &uhd=true on the watch page serves the UltraHD/True4K encode (B<ID>.mp4 instead of
 *   D<ID>.mp4) whenever the movie has one; otherwise the player attributes come back
 *   empty (new blockbusters can even show the "Go Premium" page - premium-only tier).
 * - The direct MP4 endpoint never rate-limits; the HLS playlist endpoint can briefly
 *   403 right after other HLS calls, so links are emitted with MP4 first and requests
 *   stay spaced out.
 */
class EinthusanProvider : MainAPI() {
    override var mainUrl = "https://einthusan.tv"
    override var name = "Einthusan"
    override var lang = "bn"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie)

    override val mainPage = mainPageOf(
        "recent|bengali" to "Bengali - Recently Added",
        "popular|bengali" to "Bengali - Most Watched",
        "recent|hindi" to "Hindi - Recently Added",
        "popular|hindi" to "Hindi - Most Watched",
        "recent|tamil" to "Tamil - Recently Added",
        "recent|telugu" to "Telugu - Recently Added"
    )

    private val headers = mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to "$mainUrl/"
    )

    /** Languages scanned by search (the four languages exposed as categories). */
    private val searchLangs = listOf("bengali", "hindi", "tamil", "telugu")

    private fun resultsUrl(kind: String, lang: String, page: Int): String =
        if (kind == "popular")
            "$mainUrl/movie/results/?lang=$lang&find=Popularity&ptype=View&tp=l30d&page=$page"
        else
            "$mainUrl/movie/results/?lang=$lang&find=Recent&page=$page"

    /**
     * GET with retries until the response really contains the expected element.
     * Rate-limited / challenge responses never contain it, so the marker doubles as
     * the validity check. [tries] counts the attempts; 0 means no retry.
     * [goPremiumFastFail]: the site answers premium-gated tiers with a "Go Premium"
     * page (sometimes redirected to /buy/) that can never contain [marker] - stop
     * retrying at once instead of burning the full backoff on a guaranteed miss.
     */
    private suspend fun getDoc(
        url: String,
        marker: String,
        tries: Int = RETRY_DELAYS_MS.size + 1,
        goPremiumFastFail: Boolean = false
    ): Document? {
        for (attempt in 1..tries) {
            if (attempt > 1) delay(RETRY_DELAYS_MS[attempt - 2])
            val res = runCatching { app.get(url, headers = headers) }.getOrNull() ?: continue
            if (res.code != 200) continue
            val doc = res.document
            if (goPremiumFastFail && (res.url.contains("/buy/") ||
                        doc.title().contains("Go Premium", ignoreCase = true))
            ) return null
            if (doc.selectFirst(marker) != null) return doc
        }
        return null
    }

    // ---------------- Home ----------------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val (kind, lang) = request.data.split("|")
        val safePage = page.coerceAtLeast(1)
        // Space out the category calls so every category fills instead of the
        // site's rate limiter silently dropping some of them.
        delay(CALL_DELAY_MS)
        val doc = getDoc(resultsUrl(kind, lang, safePage), "#UIMovieSummary")
        val (items, lastPage) = doc?.parseResults() ?: (emptyList<SearchResponse>() to null)
        val hasMore = lastPage?.let { safePage < it } ?: items.isNotEmpty()
        return newHomePageResponse(HomePageList(request.name, items), hasMore)
    }

    // ---------------- Search ----------------

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val q = java.net.URLEncoder.encode(query, "UTF-8")
        val safePage = page.coerceAtLeast(1)
        val items = mutableListOf<SearchResponse>()
        var hasMore = false
        // Sequential with a delay per language: four parallel searches trip the limiter.
        for (lang in searchLangs) {
            delay(CALL_DELAY_MS)
            val doc = getDoc("$mainUrl/movie/results/?lang=$lang&find=Title&query=$q&page=$safePage", "#UIMovieSummary")
            val (langItems, lastPage) = doc?.parseResults() ?: (emptyList<SearchResponse>() to null)
            items += langItems
            if ((lastPage ?: 0) > safePage) hasMore = true
        }
        return newSearchResponseList(items.distinctBy { it.url }, hasMore)
    }

    /**
     * Card markup on every listing page (section #UIMovieSummary):
     * block1 = cover link + img, block2 = a.title h3 + .info p ("2026 Bengali" + quality icons).
     */
    private fun Document.parseResults(): Pair<List<SearchResponse>, Int?> {
        val items = select("#UIMovieSummary li").mapNotNull { li ->
            val href = (li.selectFirst(".block1 a[href]") ?: li.selectFirst("a.title[href]"))
                ?.attr("href") ?: return@mapNotNull null
            val title = li.selectFirst("a.title")?.text()?.trim()?.ifBlank { null }
                ?: return@mapNotNull null
            val poster = li.selectFirst("img[src]")?.attr("src")?.let {
                if (it.startsWith("//")) "https:$it" else it
            }
            val year = li.selectFirst(".info p")?.text()
                ?.let { Regex("(\\d{4})").find(it)?.value?.toIntOrNull() }
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }.distinctBy { it.url }
        // "Page 1 of 146 ( 874 results )" -> 146
        val lastPage = selectFirst(".results-info p")?.text()
            ?.let { Regex("of (\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull() }
        return items to lastPage
    }

    // ---------------- Details ----------------

    override suspend fun load(url: String): LoadResponse {
        // Details page: the player only exists for anonymously watchable titles.
        val doc = getDoc(url, "#UIVideoPlayer", goPremiumFastFail = true)
            ?: app.get(url, headers = headers).document
        val player = doc.selectFirst("#UIVideoPlayer")
            ?: throw IllegalStateException("No anonymous stream for this title (premium-only on the site)")
        // Site title kept untouched (e.g. "Adhikar (1939)"); only the TMDB search cleans it.
        val title = player.attr("data-content-title").trim().ifBlank { null }
            ?: doc.selectFirst("h1")?.text()?.trim()?.ifBlank { null }
            ?: "Unknown"
        val year = Regex("\\((\\d{4})\\)").find(title)?.groupValues?.get(1)?.toIntOrNull()
            ?: doc.select(".info").firstNotNullOfOrNull {
                Regex("(\\d{4})").find(it.text())?.value?.toIntOrNull()
            }
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.let {
            if (it.startsWith("//")) "https:$it" else it
        }
        val plot = doc.selectFirst("p.synopsis")?.text()?.trim()?.ifBlank { null }
        // Five rating criteria out of 5 -> average doubled onto a 10 scale.
        val ratings = doc.select("ul.average-rating li p[data-value]")
            .mapNotNull { it.attr("data-value").toDoubleOrNull() }
        val score = if (ratings.isEmpty()) null
        else Score.from10(String.format(java.util.Locale.US, "%.1f", ratings.average() * 2))
        // Tag and cast are intentionally not sent on details load.
        val art = EinthusanTmdb.artwork(title, year)
        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            this.posterUrl = poster
            this.backgroundPosterUrl = art.backdrop
            this.logoUrl = art.logo
            this.year = year
            this.plot = plot
            this.score = score
        }
    }

    // ---------------- Links ----------------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val base = if (data.contains("?")) data else "$data?lang=bengali"
        val cdn = workingCdn()
        // Every existing video URL: base tier (mp4 + hls) and the UltraHD/True4K tier
        // when present. Both tiers resolve fresh at play time (short-lived tokens) and
        // are spaced out so the CDN never 403s them.
        emitTier(base, cdn, callback)
        delay(CALL_DELAY_MS)
        emitTier("$base&uhd=true", cdn, callback)
        return true
    }

    private suspend fun emitTier(url: String, cdn: String?, callback: (ExtractorLink) -> Unit) {
        // Two tries: the tier page either works at once or (rarely) is rate limited.
        // Premium-gated tiers answer with a Go Premium page - fail at once (fast-skip).
        val doc = getDoc(url, "#UIVideoPlayer", tries = 2, goPremiumFastFail = true) ?: return
        val player = doc.selectFirst("#UIVideoPlayer") ?: return
        val mp4 = player.attr("data-mp4-link").trim()
        val hls = player.attr("data-hls-link").trim()
        // A movie without an UltraHD variant (or a premium-gated one) has no player attrs.
        if (mp4.isBlank() && hls.isBlank()) return
        val label = qualityLabel(doc.title())
        val quality = getQualityFromName(label.second)
        // The page host is a decoy IP; replace it with a real CDN host. Never emit the
        // decoy link - that is what made players fail with connection errors.
        val host = cdn ?: DEFAULT_CDN
        if (mp4.isNotBlank()) callback(
            newExtractorLink("Einthusan", "Einthusan · ${label.first}", rewriteHost(host, mp4), ExtractorLinkType.VIDEO) {
                this.quality = quality
                this.referer = "$mainUrl/"
            }
        )
        if (hls.isNotBlank()) callback(
            newExtractorLink("Einthusan", "Einthusan · ${label.first} (HLS)", rewriteHost(host, hls), ExtractorLinkType.M3U8) {
                this.quality = quality
                this.referer = "$mainUrl/"
            }
        )
    }

    /** "Kidnap (2019) Bengali in HD - Einthusan" -> ("HD", "720p"); also SD / Ultra HD / True 4K. */
    private fun qualityLabel(pageTitle: String): Pair<String, String> = when {
        pageTitle.contains("True 4K", ignoreCase = true) -> "True 4K" to "2160p"
        pageTitle.contains("UltraHD", ignoreCase = true) || pageTitle.contains("Ultra HD", ignoreCase = true) -> "UltraHD" to "1080p"
        pageTitle.contains(" in SD", ignoreCase = true) -> "SD" to "480p"
        else -> "HD" to "720p"
    }

    /** The page carries a fake IP host; the real host is a pinged cdn1..cdn4.einthusan.io. */
    private fun rewriteHost(cdn: String, link: String): String =
        Regex("^https?://[^/]+").replace(link, cdn)

    /** HEAD ping first, then GET ping (some networks block HEAD). Falls back to cdn1. */
    private suspend fun workingCdn(): String? {
        for (n in 1..4) {
            val cdn = "https://cdn$n.einthusan.io"
            val ok = runCatching {
                app.head("$cdn/ping.m4v", headers = headers, timeout = 5000L).isSuccessful ||
                    app.get("$cdn/ping.m4v", headers = headers, timeout = 5000L).isSuccessful
            }.getOrDefault(false)
            if (ok) return cdn
        }
        return null
    }
}
