package com.moviesdrive

// ═════════════════════════════════════════════════════════════════════════════════════
//  Filepress / FileBee file page extractor
// ═════════════════════════════════════════════════════════════════════════════════════
//
//  Standalone file — adjust only the package line if your plugin uses a different
//  one. Every helper is fp-prefixed so it can live beside other files without
//  redeclaration clashes.
//
//  Platform:
//   * React SPA; every JSON route lives under /api and is not Cloudflare-gated.
//     The page shells themselves are behind the challenge — the api prefix is
//     what makes everything below work.
//   * Active deployment: new6.filepress.lat. filepress.lat, new1–new5 and
//     rt.filepress.lat all 301 there. filebee.live runs the same bundle with
//     the same database (independent mirror). Telegram edge: tgfiles.baby
//     301 -> tgfiles.space.
//
//  API surface used here:
//   GET  /api/file/get/<id>            details: name, downloadOptions,
//                                     alternativeSource, hasTelegramFile …
//   GET  /api/file/telegram/get/<id>   Telegram Vault file details (own id
//                                     space, /telegram/file/<id>)
//   GET  /api/file/video/<id>/         thirdPartyDetails + subtitle_List
//   GET  /api/file/video/<type>/<id>   per-source: streamWish | doodStream |
//                                     streamTape | fileMoon -> embedUrl/filecode
//   GET  /api/file/video/fastCDN/<id>  FASTCDN/RCLOUD -> bhdrive stream code
//   POST /api/file/downlaod/           {id, method, captchaValue, poll:true}
//                                     -> direct url | 24-hex jobId | progress
//   POST /api/file/downlaod2/          {id: jobId, method, captchaValue}
//                                     -> url | url-list | drive id (V2 methods)
//   POST /api/downloads/attempts       cloudR2Downlaod attempt flow
//   POST /api/downloads/attempts/<id>/link   mint the time-limited R2 url
//   GET  /api/service-status           maintenance check (public)
//
//  Naming: the numeric quality is the only quality data given to the app — it
//  appends "1080p"/"4K" to the name itself
//  ("$name ${Qualities.getStringByInt(quality)}", Unknown renders empty), so no
//  resolution is written into the link name. The quality int is derived with the
//  app's getQualityFromName(). SubtitleFile.lang is both the display name and
//  the language code the player uses for auto-selection — only the language
//  string that actually came with the data is passed through.
// ═════════════════════════════════════════════════════════════════════════════════════

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.delay

// ─────────────────────────────────────────────────────────────────────────────────────
// fp- prefixed helpers (no redeclaration clash when dropped beside other files)
// ─────────────────────────────────────────────────────────────────────────────────────

/** scheme + host of a url, falls back to the input on parse errors */
private fun fpBaseUrl(url: String): String {
    return try {
        java.net.URI(url).let { "${it.scheme}://${it.host}" }
    } catch (e: Exception) {
        url
    }
}

/**
 * Quality token out of a file name ("1080p", "4k", …) handed to Cloudstream's
 * own getQualityFromName() — the app derives the int and writes the label
 * itself. Names without a resolution return null
 * (getQualityFromName(null) = Qualities.Unknown).
 */
private fun fpQualityToken(str: String?): String? {
    if (str.isNullOrBlank()) return null
    Regex("""(\d{3,4})[pP]""").find(str)?.groupValues?.getOrNull(1)?.let { return it }
    return when {
        str.contains("4k", ignoreCase = true) -> "4k"
        str.contains("2160", ignoreCase = true) -> "2160"
        str.contains("1440", ignoreCase = true) -> "1440"
        else -> null
    }
}

// ids and route shapes (mirror the SPA's own regexes)
private val FP_FILE_ID = Regex("""([0-9a-fA-F]{24})""")
private val FP_JOB_ID = Regex("""^[0-9a-fA-F]{24}$""")
private val FP_ATTEMPT_ID = Regex("""^[0-9a-fA-F]{32}$""")
private val FP_MEDIA_EXT = Regex("""\.(mkv|mp4|avi|webm|ts|m3u8)(\?|$)""")

// download method constants (DownloadType enum in the SPA — note the brand-wide
// "downlaod" typo: these exact strings are the API's method names)
private const val M_FAST = "gpixelFastDownload"    // Fast Download   -> googleusercontent
private const val M_R2 = "cloudR2Downlaod"          // Cloud Download  -> R2 (challenge gated)
private const val M_INDEX = "indexDownlaod"        // Direct Download -> url list
private const val M_PUBLIC = "publicDownlaod"     // Direct Download -> drive uc id
private const val M_CLOUD = "cloudDownlaod"        // legacy cloud    -> url list
private const val M_DOTFLIX = "dotFlixDownlaod"   // Instant Download -> dotflix share page
private const val M_TELEGRAM = "telegramDownload" // Telegram bot    -> tgfiles.space

/** one embed source: API segment + fallback embed-url builder */
private class FpSourceType(
    val apiSegment: String,
    val build: (code: String, customDomain: String?) -> String
)

private val FP_SOURCE_TYPES: Map<String, FpSourceType> = mapOf(
    "STREAMWISH" to FpSourceType("streamWish") { code, custom ->
        "${custom ?: "https://embedwish.com"}/e/$code"
    },
    "DOODSTREAM" to FpSourceType("doodStream") { code, _ -> "https://dooood.com/e/$code" },
    "STREAMTAPE" to FpSourceType("streamTape") { code, _ -> "https://streamtape.to/e/$code" },
    "FILEMOON" to FpSourceType("fileMoon") { code, _ -> "https://filemoon.org/$code/embed" }
)

/** result of the initial POST /api/file/downlaod/ call */
private class FpStart(val url: String? = null, val jobId: String? = null)

// ─────────────────────────────────────────────────────────────────────────────────────
// Extractor
// ─────────────────────────────────────────────────────────────────────────────────────

open class FilepressBase : ExtractorApi() {
    override var name = "Filepress"
    override var mainUrl = "filepress"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val base = fpBaseUrl(url)
            val apiHeaders = mapOf(
                "Accept" to "application/json, text/plain, */*",
                "Origin" to base,
                "Referer" to "$base/file/"
            )

            val emitted = mutableSetOf<String>()       // link-level dedup
            val resolvedTypes = mutableSetOf<String>() // watch host types already emitted

            /** Emits a link — only the numeric quality is given to the app, it
             *  writes the resolution into the rendered label itself. */
            suspend fun emit(link: String, label: String, quality: Int) {
                if (!link.startsWith("http") || !emitted.add(link)) return
                callback.invoke(
                    newExtractorLink(name, "$name [$label]", link, ExtractorLinkType.VIDEO) {
                        this.quality = quality
                    }
                )
            }

            /** hand an embed / watch page to the shared extractor pool (streamwish,
             *  doodstream, streamtape, filemoon all have built-in extractors) */
            suspend fun emitExtractable(link: String, label: String, quality: Int) {
                if (!link.startsWith("http") || !emitted.add(link)) return
                runCatching {
                    loadExtractor(link, url, subtitleCallback = subtitleCallback, callback = callback)
                }
            }

            // ── 0) confirm-page shortcuts ───────────────────────────────────────────
            // /download/<name>?d=<jobId>&m=<method>  |  ?a=<attemptId>&m=cloudR2Downlaod
            val confirmD = Regex("""[?&]d=([0-9a-fA-F]{24})""").find(url)?.groupValues?.get(1)
            val confirmA = Regex("""[?&]a=([0-9a-fA-F]{32})""").find(url)?.groupValues?.get(1)
            val confirmM = Regex("""[?&]m=([A-Za-z]+)""").find(url)?.groupValues?.get(1)
            if (confirmD != null && confirmM != null) {
                runCatching {
                    val final = pollFinal(base, confirmD, confirmM, apiHeaders) ?: return@runCatching
                    val link = when {
                        final.startsWith("http") -> final
                        confirmM == M_PUBLIC -> "https://drive.google.com/uc?id=$final"
                        else -> return@runCatching
                    }
                    emit(link, "Direct", getQualityFromName(fpQualityToken(url)))
                }
                return
            }
            if (confirmA != null && confirmM == M_R2) {
                runCatching {
                    val link = mintAttemptLink(base, confirmA, apiHeaders)
                    if (link != null) emit(link, "Cloud", getQualityFromName(fpQualityToken(url)))
                }
                return
            }

            val fileId = FP_FILE_ID.find(url)?.groupValues?.get(1) ?: return

            // ── 1) file details: name, quality, downloadOptions, alternativeSource ──
            // Regular drive files answer at /file/get/<id>; Telegram Vault files
            // (the /telegram/file/<id> links) have their own id space and answer
            // at /file/telegram/get/<id> — try the second when the first misses.
            var fileName: String? = null
            val flags = HashMap<String, Boolean>()
            val altSources = mutableListOf<Pair<String, String>>() // NAME -> url
            runCatching {
                val details = app.get("$base/api/file/get/$fileId", headers = apiHeaders)
                    .parsedSafe<Map<String, Any?>>()
                val data = when {
                    details?.get("status") == true -> details["data"] as? Map<*, *>
                    url.contains("/telegram/") -> {
                        val tg = app.get("$base/api/file/telegram/get/$fileId", headers = apiHeaders)
                            .parsedSafe<Map<String, Any?>>()
                        tg?.get("data") as? Map<*, *>
                    }
                    else -> null
                } ?: return@runCatching
                fileName = (data["name"] ?: data["fileName"]) as? String
                (data["downloadOptions"] as? Map<*, *>)?.forEach { (k, v) ->
                    if (k is String) flags[k] = v == true
                }
                (data["alternativeSource"] as? List<*>)?.forEach { alt ->
                    val m = alt as? Map<*, *> ?: return@forEach
                    val n = ((m["name"] as? String) ?: "").trim().uppercase()
                    val u = (m["url"] as? String).orEmpty().trim()
                    if (n.isNotBlank()) altSources.add(n to u)
                }
            }
            val quality = getQualityFromName(fpQualityToken(fileName))

            // A method is worth calling when its flag is true, or when the flag is
            // unknown (older deployments). A flag that is explicitly false answers
            // METHOD_HIDDEN — skip those without a request.
            fun want(flag: String): Boolean = flags[flag] ?: true

            // ── 2) "Watch Online in High Quality" — iframe embed sources ────────────
            runCatching {
                val watch = app.get("$base/api/file/video/$fileId/", headers = apiHeaders)
                    .parsedSafe<Map<String, Any?>>()
                if (watch?.get("status") == true) {
                    val wd = watch["data"] as? Map<*, *>
                    // subtitles: only the language string that actually came with
                    // the data is passed through — the player derives the display
                    // name and the language tag from it on its own; for bare urls
                    // the lang may be derived from the file name
                    // (…/<name>.<lang>.vtt)
                    (wd?.get("subtitle_List") as? List<*>)?.forEach { sub ->
                        when (sub) {
                            is Map<*, *> -> {
                                val surl = (sub["url"] ?: sub["file"] ?: sub["link"]) as? String
                                    ?: return@forEach
                                val slang = (sub["lang"] ?: sub["language"] ?: sub["label"]
                                    ?: sub["name"]) as? String
                                subtitleCallback.invoke(newSubtitleFile(slang ?: "", surl))
                            }
                            is String -> if (sub.startsWith("http")) {
                                val fileName = sub.substringBefore('?').substringAfterLast('/')
                                val fromName = fileName.substringBeforeLast('.').substringAfterLast('.')
                                subtitleCallback.invoke(newSubtitleFile(fromName, sub))
                            }
                        }
                    }
                    val sources = wd?.get("thirdPartyDetails") as? List<*> ?: emptyList<Any>()
                    for (src in sources) {
                        val s = src as? Map<*, *> ?: continue
                        resolveWatchSource(base, fileId, apiHeaders, s, quality, url,
                            subtitleCallback, callback, emitted, resolvedTypes)
                    }
                }
            }

            // ── 3) download buttons (each isolated — a failure never blocks the rest)

            // Fast Download -> presigned googleusercontent link
            if (want(M_FAST)) runCatching {
                download(base, apiHeaders, fileId, M_FAST, quality) { link, label -> emit(link, label, quality) }
            }

            // Direct Download (index proxy) -> ip-bound signed token url list
            if (want(M_INDEX)) runCatching {
                download(base, apiHeaders, fileId, M_INDEX, quality) { link, label -> emit(link, label, quality) }
            }

            // Direct Download (google drive) -> https://drive.google.com/uc?id=<driveId>
            if (want(M_PUBLIC)) runCatching {
                download(base, apiHeaders, fileId, M_PUBLIC, quality) { link, label -> emit(link, label, quality) }
            }

            // legacy Cloud Download -> url list
            if (want("cloudDownload")) runCatching {
                download(base, apiHeaders, fileId, M_CLOUD, quality) { link, label -> emit(link, label, quality) }
            }

            // Cloud Download (Cloudflare R2) -> attempt flow. Anonymous calls
            // usually get kind=CHALLENGE (Turnstile) — skipped in that case; the
            // Fast Download link carries the same content anyway.
            if (want("cloudR2Download")) runCatching {
                val attempt = app.post(
                    "$base/api/downloads/attempts",
                    headers = apiHeaders,
                    json = mapOf(
                        "fileId" to fileId,
                        "method" to M_R2,
                        "idempotencyKey" to java.util.UUID.randomUUID().toString()
                    )
                ).parsedSafe<Map<String, Any?>>()
                val ad = attempt?.get("data") as? Map<*, *>
                when (ad?.get("kind") as? String) {
                    "LINK" -> (ad["url"] as? String)?.let { emit(it, "Cloud", quality) }
                    "PREPARING", "AUTHORIZED" -> {
                        val attemptId = ad["attemptId"] as? String ?: return@runCatching
                        var link: String? = null
                        for (i in 0 until 8) {
                            val st = app.get("$base/api/downloads/attempts/$attemptId", headers = apiHeaders)
                                .parsedSafe<Map<String, Any?>>()
                            val sd = st?.get("data") as? Map<*, *>
                            when (sd?.get("kind") as? String) {
                                "LINK" -> { link = sd["url"] as? String; break }
                                "READY" -> { link = mintAttemptLink(base, attemptId, apiHeaders); break }
                                "REFUSED", "FALLBACK", "ABANDONED", "EXPIRED", "CHALLENGE" -> break
                                else -> {}
                            }
                            delay(5000L)
                        }
                        link?.let { emit(it, "Cloud", quality) }
                    }
                    else -> {} // CHALLENGE / REFUSED — nothing usable without a Turnstile token
                }
            }

            // Instant Download -> dotflix share page (Cloudflare Turnstile in a WebView)
            if (want(M_DOTFLIX)) runCatching {
                val start = startJob(base, apiHeaders, fileId, M_DOTFLIX)
                start?.url?.let { share ->
                    resolveDotflix(share)?.let { (link, _) -> emit(link, "Dotflix", quality) }
                }
            }

            // Telegram Download -> tgfiles.space webapp (WebView captures the media url)
            if (want(M_TELEGRAM)) runCatching {
                val start = startJob(base, apiHeaders, fileId, M_TELEGRAM)
                start?.url?.let { tg -> resolveTgfiles(base, tg)?.let { emit(it, "Telegram", quality) } }
            }

            // alternativeSource buttons (StreamWish / DoodStream / StreamTape / FileMoon
            // watch pages + custom href mirrors). Types already emitted by the watch
            // flow above are not repeated.
            for ((type, altUrl) in altSources) {
                if (type == "GOFILE") continue // the SPA skips GoFile mirrors here too
                val method = when (type) {
                    "STREAMWISH" -> "streamWishDownload"
                    "DOODSTREAM" -> "doodStreamDownload"
                    "STREAMTAPE" -> "streamTapeDownload"
                    "FILEMOON" -> "fileMoonDownload"
                    else -> null
                }
                if (method != null) {
                    if (type in resolvedTypes) continue
                    runCatching {
                        startJob(base, apiHeaders, fileId, method)?.url?.let { raw ->
                            // the API answers watch/download landing pages — normalise
                            // them to the embed form the shared extractors understand
                            val embed = raw
                                .replace(Regex("""/d/([a-z0-9]+)""", RegexOption.IGNORE_CASE), "/e/$1")
                                .replace(Regex("""^(https?://[^/]+)/([a-z0-9]{8,})/?$"""), "$1/e/$2")
                            emitExtractable(
                                embed,
                                type.substring(0, 1) + type.substring(1).lowercase(),
                                quality
                            )
                        }
                    }
                } else if (altUrl.startsWith("http")) {
                    // G_WATCHONLINE or any custom mirror with a ready url
                    emitExtractable(altUrl, type.replace('_', ' '), quality)
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    // ── internals ────────────────────────────────────────────────────────────────────

    /**
     * One watch source, exactly how the SPA's getMeVideoFile() resolves it:
     *  FASTCDN / RCLOUD -> direct filecode url, or fastCDN api -> bhdrive stream
     *  embed hosts      -> per-type api -> embedUrl (preferred) or built from filecode
     * The per-type API answers 404/400 for sources this file does not have — that
     * is a normal "skip this source" case, never an error.
     */
    private suspend fun resolveWatchSource(
        base: String,
        fileId: String,
        apiHeaders: Map<String, String>,
        source: Map<*, *>,
        quality: Int,
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        emitted: MutableSet<String>,
        resolvedTypes: MutableSet<String>
    ) {
        val type = (source["type"] as? String)?.uppercase() ?: return
        val filecode = (source["filecode"] ?: source["fileCode"]) as? String

        if (type == "FASTCDN" || type == "RCLOUD") {
            // the SPA plays the filecode itself when it already is a full url
            val link = if (!filecode.isNullOrBlank() && filecode.startsWith("http") && filecode.length > 5) {
                filecode
            } else {
                // otherwise the fastCDN api mints a fresh code -> direct bhdrive stream
                runCatching {
                    val r = app.get("$base/api/file/video/fastCDN/$fileId", headers = apiHeaders)
                        .parsedSafe<Map<String, Any?>>()
                    if (r?.get("status") != true) return@runCatching null
                    val code = (r["data"] as? Map<*, *>)?.get("fileCode") as? String
                    if (!code.isNullOrBlank() && code.length > 5) "https://bhdrive.xyz/$code" else null
                }.getOrNull()
            }
            if (link != null && emitted.add(link)) {
                callback.invoke(
                    newExtractorLink(name, "$name [$type]", link, ExtractorLinkType.VIDEO) {
                        this.quality = quality
                    }
                )
            }
            return
        }

        val st = FP_SOURCE_TYPES[type] ?: return
        runCatching {
            val r = app.get("$base/api/file/video/${st.apiSegment}/$fileId", headers = apiHeaders)
                .parsedSafe<Map<String, Any?>>()
            if (r?.get("status") != true) return@runCatching
            val d = r["data"] as? Map<*, *> ?: return@runCatching
            val embedUrl = d["embedUrl"] as? String
            val code = d["filecode"] as? String
            val custom = d["customDomain"] as? String
            val state = d["state"] as? String
            val link = when {
                state == "ready" && !embedUrl.isNullOrBlank() -> embedUrl
                !code.isNullOrBlank() -> st.build(code, custom) // state may be absent
                else -> null
            } ?: return@runCatching
            if (emitted.add(link)) {
                resolvedTypes.add(type)
                runCatching {
                    loadExtractor(link, pageUrl, subtitleCallback = subtitleCallback, callback = callback)
                }
            }
        }
    }

    /**
     * Stage 1 of every download button:
     *   POST /api/file/downlaod/ {id: fileId, method, captchaValue, poll: true}
     * Answers one of: a direct url, a 24-hex job id, or a progress object (a
     * copy job is already running — retry). Returns null when the method is
     * hidden / not found / refused for this file.
     */
    private suspend fun startJob(
        base: String,
        apiHeaders: Map<String, String>,
        fileId: String,
        method: String
    ): FpStart? {
        for (attempt in 0 until 5) {
            val r = app.post(
                "$base/api/file/downlaod/",
                headers = apiHeaders,
                json = mapOf(
                    "id" to fileId,
                    "method" to method,
                    "captchaValue" to "",
                    "poll" to true
                )
            ).parsedSafe<Map<String, Any?>>() ?: return null

            if (r["status"] != true) return null

            when (val data = r["data"]) {
                is String -> when {
                    data.startsWith("http") -> return FpStart(url = data)
                    FP_JOB_ID.matches(data) -> return FpStart(jobId = data)
                    else -> return null
                }
                // progress object {status: pending|downloading|uploading, progress}
                is Map<*, *> -> delay(4000L)
                else -> return null
            }
        }
        return null
    }

    /**
     * Stage 2 for the V2 methods (fast / index / public / cloud):
     *   POST /api/file/downlaod2/ {id: jobId, method, captchaValue}
     * polled until data becomes the final url (or the first entry of a url list).
     */
    private suspend fun pollFinal(
        base: String,
        jobId: String,
        method: String,
        apiHeaders: Map<String, String>
    ): String? {
        for (attempt in 0 until 12) {
            val r = app.post(
                "$base/api/file/downlaod2/",
                headers = apiHeaders,
                json = mapOf("id" to jobId, "method" to method, "captchaValue" to "")
            ).parsedSafe<Map<String, Any?>>() ?: return null
            if (r["status"] != true) return null
            when (val data = r["data"]) {
                is String -> if (data.isNotBlank()) return data
                is List<*> -> data.filterIsInstance<String>().firstOrNull()?.let { return it }
                else -> {}
            }
            delay(5000L)
        }
        return null
    }

    /** full two-stage download for a V2 method, finishing per method type */
    private suspend fun download(
        base: String,
        apiHeaders: Map<String, String>,
        fileId: String,
        method: String,
        quality: Int,
        onEmit: suspend (link: String, label: String) -> Unit
    ) {
        val start = startJob(base, apiHeaders, fileId, method) ?: return
        val label = when (method) {
            M_FAST -> "Fast"
            M_INDEX -> "Index"
            M_PUBLIC -> "Drive"
            else -> "Cloud"
        }
        // some methods answer the final url already at stage 1
        start.url?.let { finishFinal(it, method, label, onEmit); return }
        val jobId = start.jobId ?: return
        val final = pollFinal(base, jobId, method, apiHeaders) ?: return
        finishFinal(final, method, label, onEmit)
    }

    private suspend fun finishFinal(
        final: String,
        method: String,
        label: String,
        onEmit: suspend (link: String, label: String) -> Unit
    ) {
        val link = if (final.startsWith("http")) final
        // drive-uc-id finish: the poll answers the Google Drive file id
        else if (method == M_PUBLIC) "https://drive.google.com/uc?id=$final"
        else return
        onEmit(link, label)
    }

    /** POST /api/downloads/attempts/<id>/link -> the minted time-limited url */
    private suspend fun mintAttemptLink(
        base: String,
        attemptId: String,
        apiHeaders: Map<String, String>
    ): String? {
        val mint = app.post(
            "$base/api/downloads/attempts/$attemptId/link",
            headers = apiHeaders,
            json = emptyMap<String, String>()
        ).parsedSafe<Map<String, Any?>>() ?: return null
        val d = mint["data"] as? Map<*, *>
        return (d?.get("url") ?: mint["url"]) as? String
    }

    // ── WebView helpers (best effort — a failure emits nothing, never throws) ────────

    /**
     * dotFlixDownlaod answers https://<host>.dotflix.<tld>/share/<code>. The share
     * page demands a Cloudflare Turnstile verification, so the verification page
     * runs in a WebView, its session cookie is harvested, and the
     * extract-download api call is replayed with that cookie.
     */
    private suspend fun resolveDotflix(shareUrl: String): Pair<String, String?>? {
        return try {
            val sharingCode = shareUrl.trimEnd('/').substringAfterLast('/')
            val shareHtml = app.get(shareUrl, interceptor = CloudflareKiller()).text
            val verifyUrl = Regex(
                """https://[a-z0-9.-]*dotflix\.[a-z.]+/share/[A-Za-z0-9]{4,16}\b"""
            ).findAll(shareHtml).map { it.value }.firstOrNull { it != shareUrl } ?: return null

            var fileName: String? = null
            runCatching {
                fileName = Regex("""<h1[^>]*>([^<]{5,200})</h1>""")
                    .find(app.get(verifyUrl).text)?.groupValues?.get(1)?.trim()
            }

            val resolver = WebViewResolver(
                interceptUrl = Regex(".^"), // never match — closing via the callback below
                additionalUrls = listOf(Regex("api/extract-download")),
                useOkhttp = false, // keep the challenge inside the real WebView stack
                timeout = 30_000L
            )
            resolver.resolveUsingWebView(verifyUrl, referer = shareUrl) { request ->
                request.url.toString().contains("api/extract-download")
            }

            val verifyHost = java.net.URI(verifyUrl).host
            var cookie: String? = null
            var attempts = 0
            while (cookie.isNullOrBlank() && attempts < 12) {
                delay(500)
                cookie = runCatching {
                    android.webkit.CookieManager.getInstance().getCookie("https://$verifyHost/")
                }.getOrNull()
                attempts++
            }

            val headers = mutableMapOf(
                "Accept" to "application/json, text/plain, */*",
                "Origin" to "https://$verifyHost",
                "Referer" to shareUrl
            )
            cookie?.takeIf { it.isNotBlank() }?.let { headers["Cookie"] = it }
            WebViewResolver.webViewUserAgent?.let { headers["User-Agent"] = it }

            val result = app.post(
                "https://$verifyHost/api/extract-download",
                headers = headers,
                json = mapOf("sharingCode" to sharingCode)
            ).parsedSafe<Map<String, Any?>>()

            if (result?.get("success") == true) {
                (result["downloadUrl"] as? String)?.takeIf { it.startsWith("http") }
                    ?.let { it to fileName }
            } else null
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    /**
     * telegramDownload answers https://tgfiles.space?start=<token> (cloudflare
     * protected). The WebView runs the webapp and the first video request is
     * captured — nothing is emitted when no media request is seen.
     */
    private suspend fun resolveTgfiles(base: String, tgUrl: String): String? {
        return try {
            val (fixed, extras) = WebViewResolver(
                interceptUrl = FP_MEDIA_EXT,
                useOkhttp = false,
                timeout = 45_000L
            ).resolveUsingWebView(tgUrl, referer = base)
            (fixed?.url?.toString() ?: extras.firstOrNull()?.url?.toString())
                ?.takeIf { it.startsWith("http") }
        } catch (e: Exception) {
            null
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────────────
//  Registration — one class per brand is enough.
//
//  Cloudstream matches extractors in two passes (loadExtractor in the library):
//    1. startsWith:  <url-with-scheme-stripped>.startsWith(mainUrl-scheme-stripped)
//    2. fuzzy:       Levenshtein.partialRatio(mainUrl, url) > 80
//  A bare brand handle therefore covers every rotation:
//    "filepress" -> pass 1 matches filepress.lat / filepress.link / any apex TLD,
//                   pass 2 (partialRatio = 100 for any subdomain) matches
//                   new6.filepress.lat, new12.filepress.lat, … any subdomain/TLD.
//  partialRatio("filepress","new6.filepress.lat/…") = 100 while unrelated hosts
//  score ~20 — no false positives.
// ─────────────────────────────────────────────────────────────────────────────────────
class Filepress : FilepressBase()

// FileBee mirrors (filebee.live etc.) run the same app and api — one optional
// class; register only if no other plugin already owns the filebee pattern.
class Filebee : FilepressBase() {
    override var mainUrl = "filebee"
}
