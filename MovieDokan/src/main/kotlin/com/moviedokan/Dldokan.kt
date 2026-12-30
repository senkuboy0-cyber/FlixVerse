package com.moviedokan

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.delay

// ─────────────────────────────────────────────────────────────
// DL Dokan infrastructure used behind every MovieDokan page.
//
// Stream  : player iframe (?dldokan_play={post}&ep={epId}) injects
//           window.__HLS_SOURCES = [{q, url: dldokan.biz/hls.php?token=..&e=..&s=..}]
//           and window.__DLDOKAN = {..., subs:[{l, lang, src}]}. The hls.php
//           url answers &status=1 with {state, url} -> direct R2 m3u8.
// Tokens  : the hls.php token IS the dldokan file token of the same quality.
//           The file page (/file/<token>) wires one section per host:
//             Instant Download  GET  /download/instant.php?token=  -> page with pub-*.r2.dev direct file
//             Cloud Download    GET  /download/fastcloud.php?token= -> Direct Download (r2.dev) +
//                                                                   One Click Download (presigned S3)
//             Fast Download     POST /download/fastdl.php?go=1&token= -> {url} -> landing page with
//                                                                   googleusercontent link
//             GoFile            GET  /download/gofile.php?token=    -> ajax page
//             Buzzheavier       GET  /download/buzzheavier.php?token=
//             VikingFile        GET  /download/vikingfile.php?token=
//             Pixeldrain        GET  /download/pixeldrain.php?token=
//             Filepress         POST /includes/filepress.php {token} -> {link} (filebee hop)
//             XCloud            POST /file/<token> (xcloud_api=1)    -> 302 xcloud landing
//             Online Play       GET  /download/player1.php?token=    -> DEFAULT_URL m3u8 (+ FAST file)
//           Every mirror ajax page answers POST ajax_action=start_transfer with
//           {urls:{gofile,buzzheavier,vikingfile,pixeldrain}, jobId}; a non-empty
//           jobId is polled with ajax_action=job_status until the urls are ready.
// Series  : /links/<slug> -> linkshield -> dldokan /series/<token> holding one
//           .file-card per episode with .tag.season-tag / .tag.episode-tag and a
//           per-episode /file/<token> download button.
// ─────────────────────────────────────────────────────────────

@PublishedApi
internal val mapper = jacksonObjectMapper().apply {
    configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
}

inline fun <reified T : Any> parseJson(text: String): T? = try {
    mapper.readValue<T>(text)
} catch (_: Exception) {
    null
}

data class HlsSource(
    @JsonProperty("q") val q: String? = null,
    @JsonProperty("url") val url: String? = null
)

data class SubSource(
    @JsonProperty("l") val label: String? = null,
    @JsonProperty("lang") val lang: String? = null,
    @JsonProperty("src") val src: String? = null
)

data class DldokanEpisodeFile(
    val fileName: String,
    val season: Int?,
    val episode: Int?,
    val fileToken: String,
    val size: String?
)

// dldokan hosts: the .com file pages 301 the section endpoints onto .biz
const val DLDOKAN_COM = "https://dldokan.com"
const val DLDOKAN_BIZ = "https://dldokan.biz"

/** browser UA used for every plain request of this plugin */
const val DLDOKAN_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

/** html entity unescape used by the theme pages (&#038; &amp; &quot;) */
fun unescapeHtml(text: String): String {
    return text
        .replace("&#038;", "&")
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("\\u0026", "&")
}

/**
 * Parses a dldokan player iframe document.
 * Returns the quality-labeled hls.php sources and the subtitle list.
 */
fun parsePlayerSources(html: String): Pair<List<HlsSource>, List<SubSource>> {
    val sources = Regex("""window\.__HLS_SOURCES\s*=\s*(\[[^\]]*\])""").find(html)
        ?.groupValues?.get(1)
        ?.let { parseJson<List<HlsSource>>(unescapeHtml(it)) }
        ?: emptyList()

    val subs = Regex("""\"subs\"\s*:\s*(\[[^\]]*\])""").find(html)
        ?.groupValues?.get(1)
        ?.let { parseJson<List<SubSource>>(unescapeHtml(it)) }
        ?: emptyList()

    return sources to subs
}

/** hls.php?url&status=1 -> {state:"ready", url:<direct m3u8>} */
suspend fun resolveHlsUrl(hlsUrl: String): String? {
    return runCatching {
        val sep = if (hlsUrl.contains("?")) "&" else "?"
        val json = app.get("$hlsUrl${sep}status=1", referer = "https://moviedokan.vip/")
            .parsedSafe<Map<String, Any?>>()
        (json?.get("url") as? String)?.takeIf { it.startsWith("http") }
    }.getOrNull()
}

/**
 * Follows the site link-hub chain: /links/<slug> page -> linkshield.cfd/gets/<id>
 * -> dldokan /file/<token> (movie) or /series/<token> (season batch).
 * Returns the dldokan url found on the linkshield page.
 */
suspend fun resolveLinksChain(linksUrl: String): String? {
    return runCatching {
        val doc = app.get(linksUrl, referer = "https://moviedokan.vip/").document
        val shield = doc.selectFirst("a#link")?.attr("abs:href")
            ?: doc.selectFirst("a[href*=linkshield]")?.attr("abs:href")
        dldokanChainFrom(shield, linksUrl)
    }.getOrNull()
}

/** The shield page behind the ticket either forwards to a dldokan file url or not. */
suspend fun dldokanChainFrom(shieldUrl: String?, linksUrl: String): String? {
    if (shieldUrl.isNullOrBlank() || !shieldUrl.startsWith("http")) return null
    return runCatching {
        app.get(shieldUrl, referer = linksUrl).document
            .selectFirst("a[href*=dldokan]")?.attr("abs:href")
    }.getOrNull()
}

/**
 * Old movies: the /links/<slug> ticket page points at fastdokan.top/gets/<id>,
 * the portal forwards to a /views/<token> page listing the direct host
 * buttons (xcloud.click, gdlink.dev -> gdflix, fastdour, ...).
 * Returns the external button urls, or null when the ticket is not a
 * fastdokan one (that keeps the normal dldokan chain intact).
 */
suspend fun fastdokanViews(ticketUrl: String, linksUrl: String): List<String>? {
    return runCatching {
        val portal = app.get(ticketUrl, referer = linksUrl).document
        val view = portal.selectFirst("a[href*=views]")?.attr("abs:href")
            ?: return@runCatching emptyList()
        app.get(view, referer = ticketUrl).document
            .select("button.core-button a[href]").mapNotNull {
                it.attr("abs:href").takeIf { h -> h.startsWith("http") }
            }.distinct()
    }.getOrNull()
}

/** One host button of the old fastdokan views page -> registered extractors.
 *  gdlink.dev 302s onto the rotating gdflix deployment, so its redirect
 *  resolves first; every other url (xcloud.click, fastdour, ...) goes
 *  straight to loadExtractor. */
suspend fun emitFastdokanHost(
    url: String,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
) {
    runCatching {
        val referer = "https://fastdokan.top/"
        val target = if (url.contains("gdlink", true)) {
            resolveFinalUrl(url, referer) ?: url
        } else url
        OwnExtractors.invoke(target, referer, subtitleCallback, callback)
    }
}

/**
 * Parses a dldokan /series/<token> page into its per-episode file cards.
 * The card order and the Season/Episode tags are taken from the page itself.
 */
fun parseSeriesPage(html: String): List<DldokanEpisodeFile> {
    val files = mutableListOf<DldokanEpisodeFile>()
    val cards = Regex("""<div class="file-card"[\s\S]*?</div>\s*</div>\s*<a href="(/file/[^"]+)"[\s\S]*?</div>""").findAll(html)
    for (card in cards) {
        val block = card.value
        val name = Regex("""<h3>([\s\S]*?)</h3>""").find(block)?.groupValues?.get(1)
            ?.let { unescapeHtml(it).trim() } ?: continue
        val season = Regex("""season-tag[\s\S]*?Season\s*(\d+)""").find(block)
            ?.groupValues?.get(1)?.toIntOrNull()
        val episode = Regex("""episode-tag[\s\S]*?Episode\s*(\d+)""").find(block)
            ?.groupValues?.get(1)?.toIntOrNull()
        val token = card.groupValues[1].trimEnd('/').substringAfterLast('/')
        val size = Regex("""<span>([\d.]+\s*[A-Z]+)</span>""").find(block)?.groupValues?.get(1)
        files.add(DldokanEpisodeFile(name, season, episode, token, size))
    }
    return files
}

/**
 * Emits every working video url of one dldokan file token.
 * Covers all sections the site shows: Instant, Cloud, Fast, GoFile, Buzzheavier,
 * VikingFile, Pixeldrain, Filepress, XCloud and the Online Play m3u8.
 *
 * All sections run concurrently and each is isolated in its own runCatching,
 * so one hung section (XCloud crawl, mirror polling, a Cloudflare block)
 * can never hold back the links of the others.
 */
suspend fun emitDldokanFile(
    token: String,
    fileNameHint: String?,
    quality: Int?,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
) {
    listOf(
        suspend { emitInstant(token, fileNameHint, quality, callback) },
        suspend { emitCloud(token, fileNameHint, quality, callback) },
        suspend { emitFast(token, fileNameHint, quality, callback) },
        suspend { emitMirrors(token, fileNameHint, quality, subtitleCallback, callback) },
        suspend { emitFilepress(token, fileNameHint, quality, subtitleCallback, callback) },
        suspend { emitXcloud(token, fileNameHint, quality, callback) },
        suspend { emitOnlinePlay(token, fileNameHint, callback) }
    ).amap { runCatching { it.invoke() } }
}

suspend fun emitLink(
    label: String,
    url: String,
    fileNameHint: String?,
    quality: Int?,
    referer: String? = null,
    callback: (ExtractorLink) -> Unit
) {
    val q = quality ?: getIndexQuality(fileNameHint ?: url)
    callback.invoke(
        newExtractorLink(label, label, url, ExtractorLinkType.VIDEO) {
            this.quality = q
            this.headers = buildMap {
                put("User-Agent", DLDOKAN_UA)
                referer?.let { put("Referer", it) }
            }
        }
    )
}

/** GET a dldokan section page; .com 301s onto .biz, Cloudflare may challenge */
private suspend fun fetchSectionPage(url: String, referer: String): String? {
    return runCatching {
        val res = app.get(url, headers = mapOf("User-Agent" to DLDOKAN_UA), referer = referer, timeout = 60)
        val text = res.text
        // cloudflare interstitials answer 403 without throwing, so a plain
        // "success" is not enough - the section pages never contain these
        // markers when they serve real content (verified against live pages)
        if (res.code in 200..299 &&
            !text.contains("Just a moment") &&
            !text.contains("Attention Required")
        ) text else app.get(
            url,
            headers = mapOf("User-Agent" to DLDOKAN_UA),
            referer = referer,
            timeout = 60,
            interceptor = CloudflareKiller()
        ).text
    }.getOrElse {
        runCatching {
            app.get(url, headers = mapOf("User-Agent" to DLDOKAN_UA), referer = referer, timeout = 60, interceptor = CloudflareKiller()).text
        }.getOrNull()
    }
}

/** Instant Download: the landing page embeds the direct pub-*.r2.dev file url. */
suspend fun emitInstant(token: String, fileNameHint: String?, quality: Int?, callback: (ExtractorLink) -> Unit) {
    runCatching {
        val html = fetchSectionPage(
            "$DLDOKAN_BIZ/download/instant.php?token=$token",
            "$DLDOKAN_BIZ/file/$token"
        ) ?: return

        Regex("""https://[a-z0-9-]+\.r2\.dev/[^"'<>\s]+""").find(html)?.value?.let {
            emitLink("DLDokan [Instant]", unescapeHtml(it), fileNameHint, quality, callback = callback)
        }
    }
}

/**
 * Cloud Download: the page carries two actions.
 * Direct Download -> pub-*.r2.dev direct file (always emitted).
 * One Click Download -> presigned r2.cloudflarestorage url that expires within
 * minutes, so it is probed first and skipped when the signature already died.
 */
suspend fun emitCloud(token: String, fileNameHint: String?, quality: Int?, callback: (ExtractorLink) -> Unit) {
    runCatching {
        val html = fetchSectionPage(
            "$DLDOKAN_BIZ/download/fastcloud.php?token=$token",
            "$DLDOKAN_BIZ/file/$token"
        ) ?: return

        val r2 = Regex("""https://[a-z0-9-]+\.r2\.dev/[^"'<>\s]+""").findAll(html)
            .map { unescapeHtml(it.value) }
            .distinct()
            .toList()
        val s3 = Regex("""https://[a-z0-9.-]+\.r2\.cloudflarestorage\.com/[^"'<>\s]+""").findAll(html)
            .map { unescapeHtml(it.value) }
            .distinct()
            .toList()

        r2.forEachIndexed { i, url ->
            val tag = if (r2.size > 1) "DLDokan [Cloud ${i + 1}]" else "DLDokan [Cloud]"
            emitLink(tag, url, fileNameHint, quality, callback = callback)
        }

        for (url in s3) {
            val alive = runCatching {
                val res = app.head(url, headers = mapOf("User-Agent" to DLDOKAN_UA), timeout = 15000)
                res.code in 200..299
            }.getOrDefault(false)
            if (alive) emitLink("DLDokan [Cloud OneClick]", url, fileNameHint, quality, callback = callback)
        }
    }
}

/**
 * Fast Download: POST fastdl.php returns {url} pointing to a landing page whose
 * anchor holds the direct googleusercontent (Drive serve) link.
 */
suspend fun emitFast(token: String, fileNameHint: String?, quality: Int?, callback: (ExtractorLink) -> Unit) {
    runCatching {
        val json = app.post(
            "$DLDOKAN_BIZ/download/fastdl.php?go=1&token=$token",
            referer = "$DLDOKAN_BIZ/file/$token",
            headers = mapOf(
                "X-Requested-With" to "XMLHttpRequest",
                "User-Agent" to DLDOKAN_UA
            ),
            timeout = 70
        ).parsedSafe<Map<String, Any?>>()

        val landing = ((json?.get("url") as? String) ?: (json?.get("download_url") as? String))
            ?.takeIf { it.startsWith("http") } ?: return
        val html = app.get(landing, headers = mapOf("User-Agent" to DLDOKAN_UA), referer = "$DLDOKAN_BIZ/file/$token", timeout = 60).text
        Regex("""https://video-downloads\.googleusercontent\.com/[^"'<>\s]+""").find(html)?.value?.let {
            emitLink("DLDokan [Fast]", unescapeHtml(it), fileNameHint, quality, callback = callback)
        }
        // fallback: some deployments embed other direct hosts on the landing page
        if (!html.contains("googleusercontent")) {
            Regex("""href="(https://[^"]+\.(?:mkv|mp4|avi|webm)[^"]*)""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)?.let {
                emitLink("DLDokan [Fast]", unescapeHtml(it), fileNameHint, quality, callback = callback)
            }
        }
    }
}

/**
 * The four mirror hosts answer through one ajax endpoint
 * (each /download/<host>.php page posts ajax_action=start_transfer and, when a
 * fresh transfer is queued, ajax_action=job_status is polled until ready).
 */
private suspend fun startMirrorTransfer(token: String): Map<String, Any?>? {
    val json = runCatching {
        app.post(
            "$DLDOKAN_BIZ/download/pixeldrain.php?token=$token",
            referer = "$DLDOKAN_BIZ/download/pixeldrain.php?token=$token",
            data = mapOf("ajax_action" to "start_transfer"),
            headers = mapOf(
                "X-Requested-With" to "XMLHttpRequest",
                "User-Agent" to DLDOKAN_UA
            ),
            timeout = 70
        ).parsedSafe<Map<String, Any?>>()
    }.getOrNull() ?: return null

    // a fresh transfer comes back with a job id, poll it like the page does
    val jobId = json.get("jobId") as? String
    if (!jobId.isNullOrBlank()) {
        repeat(10) {
            delay(3000)
            val status = runCatching {
                app.post(
                    "$DLDOKAN_BIZ/download/pixeldrain.php?token=$token",
                    referer = "$DLDOKAN_BIZ/download/pixeldrain.php?token=$token",
                    data = mapOf("ajax_action" to "job_status", "job" to jobId),
                    headers = mapOf(
                        "X-Requested-With" to "XMLHttpRequest",
                        "User-Agent" to DLDOKAN_UA
                    ),
                    timeout = 70
                ).parsedSafe<Map<String, Any?>>()
            }.getOrNull()

            val urls = status?.get("urls") as? Map<*, *>
            if (urls?.isNotEmpty() == true) return status
        }
    }
    return json
}

suspend fun emitMirrors(
    token: String,
    fileNameHint: String?,
    quality: Int?,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
) {
    val json = startMirrorTransfer(token) ?: return
    val urls = json["urls"] as? Map<*, *> ?: return

    val gofileUrl = (urls["gofile"] as? String)?.takeIf { it.startsWith("http") }
    val buzzUrl = (urls["buzzheavier"] as? String)?.takeIf { it.startsWith("http") }
    val vikingUrl = (urls["vikingfile"] as? String)?.takeIf { it.startsWith("http") }
    val pdUrl = (urls["pixeldrain"] as? String)?.takeIf { it.startsWith("http") }

    // every mirror host resolves concurrently — a slow turnstile or a
    // Cloudflare block on one host cannot delay the others
    listOf(
        // GoFile: hand the url to the extractor - it keeps the store link only
        // while it still serves, otherwise it falls back to the guest-account api flow
        suspend {
            gofileUrl?.let {
                runCatching { OwnExtractors.invoke(unescapeHtml(it), "$DLDOKAN_BIZ/file/$token", subtitleCallback, callback) }
            }
        },
        // Buzzheavier: page url -> the extractor resolves the htmx download step
        suspend {
            buzzUrl?.let {
                runCatching { BuzzHeavierBase().getUrl(unescapeHtml(it), "$DLDOKAN_BIZ/file/$token", subtitleCallback, callback) }
            }
        },
        // VikingFile: turnstile-protected page -> WebView based extractor
        suspend {
            vikingUrl?.let {
                runCatching { VikingFileBase().getUrl(unescapeHtml(it), "$DLDOKAN_BIZ/file/$token", subtitleCallback, callback) }
            }
        },
        // Pixeldrain: /u/<id> page -> api file endpoint
        suspend {
            pdUrl?.let { pd ->
                val clean = unescapeHtml(pd)
                val id = clean.trimEnd('/').substringAfterLast('/')
                if (clean.contains("pixeldrain")) {
                    emitLink("DLDokan [Pixeldrain]", "https://pixeldrain.com/api/file/$id?download", fileNameHint, quality, callback = callback)
                } else {
                    emitLink("DLDokan [Pixeldrain]", clean, fileNameHint, quality, callback = callback)
                }
            }
        }
    ).amap { runCatching { it.invoke() } }
}

/** Filepress: POST {token} -> {link} where link hops onto the current deployment. */
suspend fun emitFilepress(
    token: String,
    fileNameHint: String?,
    quality: Int?,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
) {
    runCatching {
        val json = app.post(
            "$DLDOKAN_BIZ/includes/filepress.php",
            referer = "$DLDOKAN_BIZ/file/$token",
            headers = mapOf(
                "Accept" to "application/json",
                "Origin" to DLDOKAN_BIZ,
                "User-Agent" to DLDOKAN_UA,
                "X-Requested-With" to "XMLHttpRequest"
            ),
            json = mapOf("token" to token),
            timeout = 60
        ).parsedSafe<Map<String, Any?>>()

        val link = (json?.get("link") as? String)?.takeIf { it.startsWith("http") } ?: return
        val final = runCatching { resolveFinalUrl(unescapeHtml(link), "$DLDOKAN_BIZ/file/$token") }
            .getOrNull() ?: unescapeHtml(link)
        Filebee().getUrl(final, "$DLDOKAN_BIZ/file/$token", subtitleCallback, callback)
    }
}

/** XCloud: POST xcloud_api=1 onto the file page 302s to the xcloud landing page. */
suspend fun emitXcloud(token: String, fileNameHint: String?, quality: Int?, callback: (ExtractorLink) -> Unit) {
    runCatching {
        val res = app.post(
            "$DLDOKAN_BIZ/file/$token",
            referer = "$DLDOKAN_BIZ/file/$token",
            data = mapOf("xcloud_api" to "1"),
            headers = mapOf("User-Agent" to DLDOKAN_UA),
            allowRedirects = false,
            timeout = 60
        )
        val location = res.headers["location"] ?: res.headers["Location"]
        if (!location.isNullOrBlank() && location.startsWith("http")) {
            // the landing page crawls itself: streaming iframes + download actions
            XCloudBase().getUrl(unescapeHtml(location), "$DLDOKAN_BIZ/file/$token", { }, callback)
        }
    }
}

/**
 * Online Play: the player1.php page embeds
 *   const DEFAULT_URL="<hls m3u8>"       (empty while the hls is still building)
 *   const FAST={file:"<r2 file>", ...}   (instant fallback file)
 */
suspend fun emitOnlinePlay(token: String, fileNameHint: String?, callback: (ExtractorLink) -> Unit) {
    runCatching {
        val html = fetchSectionPage(
            "$DLDOKAN_BIZ/download/player1.php?token=$token",
            "$DLDOKAN_BIZ/file/$token"
        ) ?: return

        val unescaped = unescapeHtml(html)

        Regex("""DEFAULT_URL\s*=\s*"([^"]+)"""").find(unescaped)
            ?.groupValues?.get(1)
            ?.takeIf { it.startsWith("http") }
            ?.let { url ->
                callback.invoke(
                    newExtractorLink("DLDokan [Online Play]", "DLDokan [Online Play]", url, ExtractorLinkType.M3U8) {
                        this.quality = getIndexQuality(fileNameHint ?: url)
                        this.headers = mapOf("User-Agent" to DLDOKAN_UA)
                    }
                )
            }

        // FAST = {file:"...", type:"mkv"} instant fallback while the hls transcodes
        Regex("""FAST\s*=\s*\{[^}]*file\s*:\s*"([^"]+)"""").find(unescaped)
            ?.groupValues?.get(1)
            ?.takeIf { it.startsWith("http") }
            ?.let { url ->
                emitLink("DLDokan [Online Play Fast]", url, fileNameHint, quality = null, callback = callback)
            }

        // last resort: any r2.dev hls playlist on the page
        if (!unescaped.contains("DEFAULT_URL=\"http") && !unescaped.contains("FAST={file:\"http")) {
            Regex("""https://[a-z0-9-]+\.r2\.dev/[^"'<>\s]+""").find(unescaped)?.value?.let {
                emitLink("DLDokan [Online Play]", unescapeHtml(it), fileNameHint, quality = null, callback = callback)
            }
        }
    }
}

/** Waits shortly for a hls stream that is still transcoding (state != ready). */
suspend fun waitForReady(hlsUrl: String, attempts: Int = 4): String? {
    for (i in 0 until attempts) {
        resolveHlsUrl(hlsUrl)?.let { return it }
        delay(3000L)
    }
    return null
}
