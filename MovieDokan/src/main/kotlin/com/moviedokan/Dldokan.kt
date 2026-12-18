package com.moviedokan

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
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
// Tokens  : the hls.php token IS the dldokan file token of the same quality
//           (verified: /links/<slug> -> linkshield -> dldokan /file/<same token>).
//           Every download section therefore works directly with those tokens:
//             Instant Download  GET  /download/instant.php?token=      -> page with pub-*.r2.dev direct file
//             Cloud Download    GET  /download/fastcloud.php?token=    -> page with R2 / presigned S3 url
//             Fast Download     POST /download/fastdl.php?go=1&token=  -> {url} -> page with googleusercontent link
//             GoFile/Buzz/Viking/Pixel
//                               POST /download/pixeldrain.php?token=   (ajax_action=start_transfer)
//                                                                      -> {urls:{gofile,buzzheavier,vikingfile,pixeldrain}}
//             Filepress         POST /includes/filepress.php {token}   -> {link} (filebee 301-hops)
//             XCloud            POST /file/<token> (xcloud_api=1)      -> 302 xcloud landing
//             Online Play       GET  /download/player1.php?token=      -> page with DEFAULT_URL m3u8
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
            ?: return@runCatching null
        val shieldDoc = app.get(shield, referer = linksUrl).document
        shieldDoc.selectFirst("a[href*=dldokan]")?.attr("abs:href")
    }.getOrNull()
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
 */
suspend fun emitDldokanFile(
    token: String,
    fileNameHint: String?,
    quality: Int?,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
) {
    emitInstant(token, fileNameHint, quality, callback)
    emitCloud(token, fileNameHint, quality, callback)
    emitFast(token, fileNameHint, quality, callback)
    emitMirrors(token, fileNameHint, quality, subtitleCallback, callback)
    emitFilepress(token, fileNameHint, quality, subtitleCallback, callback)
    emitXcloud(token, fileNameHint, quality, callback)
    emitOnlinePlay(token, fileNameHint, callback)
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
            referer?.let { this.headers = mapOf("Referer" to it) }
        }
    )
}

/** Instant Download: the landing page embeds the direct pub-*.r2.dev file url. */
suspend fun emitInstant(token: String, fileNameHint: String?, quality: Int?, callback: (ExtractorLink) -> Unit) {
    runCatching {
        val html = app.get(
            "$DLDOKAN_COM/download/instant.php?token=$token",
            referer = "$DLDOKAN_COM/file/$token"
        ).text
        Regex("""https://[a-z0-9-]+\.r2\.dev/[^"'<>\s]+""").find(html)?.value?.let {
            emitLink("DLDokan [Instant]", unescapeHtml(it), fileNameHint, quality, callback = callback)
        }
    }
}

/** Cloud Download: page carries the pub-*.r2.dev url and/or a presigned R2 S3 url. */
suspend fun emitCloud(token: String, fileNameHint: String?, quality: Int?, callback: (ExtractorLink) -> Unit) {
    runCatching {
        val html = app.get(
            "$DLDOKAN_COM/download/fastcloud.php?token=$token",
            referer = "$DLDOKAN_COM/file/$token"
        ).text
        val found = mutableSetOf<String>()
        Regex("""https://[a-z0-9-]+\.r2\.dev/[^"'<>\s]+""").findAll(html)
            .forEach { found.add(unescapeHtml(it.value)) }
        Regex("""https://[a-z0-9.-]+\.r2\.cloudflarestorage\.com/[^"'<>\s]+""").findAll(html)
            .forEach { found.add(unescapeHtml(it.value)) }
        found.forEachIndexed { i, url ->
            val tag = if (found.size > 1) "DLDokan [Cloud ${i + 1}]" else "DLDokan [Cloud]"
            emitLink(tag, url, fileNameHint, quality, callback = callback)
        }
    }
}

/**
 * Fast Download: POST fastdl.php returns {url} pointing to a landing page whose
 * #dl anchor holds the direct googleusercontent (Drive serve) link.
 */
suspend fun emitFast(token: String, fileNameHint: String?, quality: Int?, callback: (ExtractorLink) -> Unit) {
    runCatching {
        val json = app.post(
            "$DLDOKAN_BIZ/download/fastdl.php?go=1&token=$token",
            referer = "$DLDOKAN_COM/file/$token",
            headers = mapOf("X-Requested-With" to "XMLHttpRequest")
        ).parsedSafe<Map<String, Any?>>()

        val landing = (json?.get("url") as? String)?.takeIf { it.startsWith("http") } ?: return
        val html = app.get(landing, referer = "$DLDOKAN_COM/file/$token").text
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
 * One AJAX call answers for the four mirror hosts at once
 * (gofile direct/page, buzzheavier, vikingfile, pixeldrain).
 */
suspend fun emitMirrors(
    token: String,
    fileNameHint: String?,
    quality: Int?,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
) {
    runCatching {
        val json = app.post(
            "$DLDOKAN_BIZ/download/pixeldrain.php?token=$token",
            referer = "$DLDOKAN_COM/file/$token",
            data = mapOf("ajax_action" to "start_transfer"),
            headers = mapOf("X-Requested-With" to "XMLHttpRequest")
        ).parsedSafe<Map<String, Any?>>()

        val urls = json?.get("urls") as? Map<*, *> ?: return

        // GoFile: direct store link when ready, otherwise hand the page to the GoFile extractor
        (urls["gofile"] as? String)?.takeIf { it.startsWith("http") }?.let { gofile ->
            if (gofile.contains("gofile.io/download") || gofile.contains(".gofile.io/download/web/")) {
                emitLink("DLDokan [GoFile]", unescapeHtml(gofile), fileNameHint, quality, callback = callback)
            } else {
                runCatching { loadExtractor(unescapeHtml(gofile), "$DLDOKAN_COM/file/$token", subtitleCallback, callback) }
            }
        }

        // Buzzheavier: protected by cloudflare - emit the page, the app WebView pool resolves it
        (urls["buzzheavier"] as? String)?.takeIf { it.startsWith("http") }?.let {
            emitLink("DLDokan [Buzzheavier]", unescapeHtml(it), fileNameHint, quality, callback = callback)
        }

        // VikingFile: Turnstile-protected page, resolved by the app WebView
        (urls["vikingfile"] as? String)?.takeIf { it.startsWith("http") }?.let {
            emitLink("DLDokan [VikingFile]", unescapeHtml(it), fileNameHint, quality, callback = callback)
        }

        // Pixeldrain: /u/<id> page -> api file endpoint; may be null when the mirror is absent
        (urls["pixeldrain"] as? String)?.takeIf { it.startsWith("http") }?.let { pd ->
            val clean = unescapeHtml(pd)
            val id = clean.trimEnd('/').substringAfterLast('/')
            if (clean.contains("pixeldrain")) {
                emitLink("DLDokan [Pixeldrain]", "https://pixeldrain.com/api/file/$id?download", fileNameHint, quality, callback = callback)
            } else {
                emitLink("DLDokan [Pixeldrain]", clean, fileNameHint, quality, callback = callback)
            }
        }
    }
}

/** Filepress: POST {token} -> {link} where link 301-hops onto the current Filepress deployment. */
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
            referer = "$DLDOKAN_COM/file/$token",
            headers = mapOf(
                "Accept" to "application/json",
                "Origin" to DLDOKAN_COM
            ),
            json = mapOf("token" to token)
        ).parsedSafe<Map<String, Any?>>()

        val link = (json?.get("link") as? String)?.takeIf { it.startsWith("http") } ?: return
        val final = resolveFinalUrl(unescapeHtml(link), "$DLDOKAN_COM/file/$token") ?: unescapeHtml(link)
        FilepressHandle().getUrl(final, null, subtitleCallback, callback)
    }
}

/** XCloud: POST xcloud_api=1 onto the file page 302s to the xcloud landing page. */
suspend fun emitXcloud(token: String, fileNameHint: String?, quality: Int?, callback: (ExtractorLink) -> Unit) {
    runCatching {
        val res = app.post(
            "$DLDOKAN_BIZ/file/$token",
            referer = "$DLDOKAN_COM/file/$token",
            data = mapOf("xcloud_api" to "1"),
            allowRedirects = false
        )
        val location = res.headers["location"] ?: res.headers["Location"]
        if (!location.isNullOrBlank() && location.startsWith("http")) {
            emitLink("DLDokan [XCloud]", unescapeHtml(location), fileNameHint, quality, callback = callback)
        }
    }
}

/** Online Play: the player1.php page embeds DEFAULT_URL = "<m3u8>". */
suspend fun emitOnlinePlay(token: String, fileNameHint: String?, callback: (ExtractorLink) -> Unit) {
    runCatching {
        val html = app.get(
            "$DLDOKAN_COM/download/player1.php?token=$token",
            referer = "$DLDOKAN_COM/file/$token"
        ).text
        val unescaped = unescapeHtml(html)
        Regex("""DEFAULT_URL\s*=\s*"([^"]+)""").find(unescaped)?.groupValues?.get(1)?.let {
            callback.invoke(
                newExtractorLink("DLDokan [Online Play]", "DLDokan [Online Play]", it, ExtractorLinkType.M3U8) {
                    this.quality = getIndexQuality(fileNameHint ?: it)
                }
            )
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
