package com.moviedokan

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.delay

// ─────────────────────────────────────────────────────────────
// Shared helpers (same pattern as the Mlsbd plugin extractors)
// ─────────────────────────────────────────────────────────────

/** scheme + host of a url, falls back to the input on parse errors */
fun getBaseUrl(url: String): String {
    return try {
        java.net.URI(url).let { "${it.scheme}://${it.host}" }
    } catch (e: Exception) {
        url
    }
}

/** numeric quality (720 / 1080 / 2160) from a file name, or Qualities.Unknown */
fun getIndexQuality(str: String?): Int {
    if (str.isNullOrBlank()) return Qualities.Unknown.value
    Regex("""(\d{3,4})[pP]""").find(str)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
    return when {
        str.lowercase().contains("4k") -> 2160
        str.lowercase().contains("2k") -> 1440
        else -> Qualities.Unknown.value
    }
}

/** Follows a redirect chain (max 7 hops) to the final url */
suspend fun resolveFinalUrl(startUrl: String, referer: String? = null): String? {
    var currentUrl = startUrl
    repeat(7) {
        val res = runCatching {
            app.head(currentUrl, allowRedirects = false, timeout = 2500L, referer = referer)
        }.getOrNull() ?: return null

        val location = res.headers["Location"] ?: res.headers["location"]
        if (location.isNullOrEmpty()) return currentUrl
        currentUrl = location
    }
    return currentUrl
}

// ─────────────────────────────────────────────────────────────
// Filepress (filepress.lat / filepress.link / filebee.live renames)
//
// "Watch Online in High Quality" (/video/<id> player flow):
//   GET /file/video/<id>/        -> {status, data:{thirdPartyDetails:[...], name}}
//   GET /file/video/<index>/<id> -> {status, data:{url}}     (per-source stream)
//   GET /file/video/fastCDN/<id> -> {status, data:{fileCode}} -> https://bhdrive.xyz/<code>
//
// Download buttons - the API gates every method; status:false or a missing
// answer means unavailable and NOTHING is emitted (no url is ever guessed).
// Link name format: "Filepress [quality]" / "Filepress [Online]"
// ─────────────────────────────────────────────────────────────

open class FilepressBase : ExtractorApi() {
    override var name = "Filepress"
    override var mainUrl = "https://*.filepress.*"
    override val requiresReferer = false

    companion object {
        // the platform's own SPA refuses anything that is not a 24 char id
        private val FILE_ID_REGEX = Regex("""([0-9a-fA-F]{24})""")
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val fileId = FILE_ID_REGEX.find(url)?.groupValues?.get(1) ?: return
            val base = getBaseUrl(url)
            val apiHeaders = mapOf(
                "Accept" to "application/json, text/plain, */*",
                "Origin" to base,
                "Referer" to "$base/file/$fileId"
            )

            // file name for the quality tag (public file-details API)
            var fileName: String? = null
            runCatching {
                val details = app.get("$base/api/file/get/$fileId", headers = apiHeaders)
                    .parsedSafe<Map<String, Any?>>()
                val data = details?.get("data") as? Map<*, *>
                fileName = ((data?.get("name") ?: data?.get("fileName")) as? String)
                    ?.takeIf { it.isNotBlank() }
            }

            // 1) "Watch Online in High Quality" - strictly server-gated: sources only
            //    exist when the server prepared the watch stream, otherwise nothing.
            runCatching {
                val details = app.get("$base/file/video/$fileId/", headers = apiHeaders)
                    .parsedSafe<Map<String, Any?>>()
                if (details?.get("status") == true) {
                    val data = details["data"] as? Map<*, *>
                    val name = (data?.get("name") as? String)?.takeIf { it.isNotBlank() } ?: fileName
                    val sources = data?.get("thirdPartyDetails") as? List<*> ?: emptyList<Any>()
                    val emitted = mutableSetOf<String>()
                    for (i in 0 until minOf(3, sources.size)) {
                        val source = sources[i] as? Map<*, *> ?: continue
                        val link = resolveWatchSource(base, fileId, i, source, apiHeaders) ?: continue
                        if (emitted.add(link)) {
                            callback.invoke(
                                newExtractorLink("Filepress", "Filepress [Online]", link, ExtractorLinkType.VIDEO) {
                                    this.quality = getIndexQuality(name ?: link)
                                }
                            )
                        }
                    }
                }
            }

            // 2) "Fast Download" (gpixelFastDownload) - two-stage, strictly server-gated:
            //    stage 1: POST /api/file/downlaod/  {id, method:"gpixelFastDownload"}
            //             -> a 24-hex copy-job id when a new job is accepted, OR a
            //                {"status":"pending|downloading|uploading"} progress object
            //                when one is already running for this file (RACE: both shapes
            //                occur for the same file depending on timing)
            //    stage 2: POST /api/file/downlaod2/ {id:<job id>} -> the direct link once
            //             the server-side copy has finished, progress object before that
            //    Both stages need polling: a single immediate call almost always lands
            //    mid-job and the link would silently never be emitted.
            runCatching {
                var jobId: String? = null

                // stage 1: wait until the server accepts the job and hands out its id
                for (attempt in 0 until 5) {
                    val init = app.post(
                        "$base/api/file/downlaod/",
                        headers = apiHeaders,
                        json = mapOf("id" to fileId, "method" to "gpixelFastDownload", "captchaValue" to "")
                    ).parsedSafe<Map<String, Any?>>()

                    val data = init?.takeIf { it["status"] == true }?.get("data")
                    if (data is String) {
                        if (data.startsWith("http")) {
                            emitDownload(data, fileName, callback)
                            return
                        }
                        if (data.matches(Regex("^[0-9a-f]{24}$"))) {
                            jobId = data
                            break
                        }
                        // unexpected string -> do not spin on it
                        break
                    }
                    // progress object -> the job is running, ask again shortly
                    delay(4000)
                }

                val job = jobId ?: return

                // stage 2: poll the job to completion (~40s budget)
                for (attempt in 0 until 8) {
                    val result = app.post(
                        "$base/api/file/downlaod2/",
                        headers = apiHeaders,
                        json = mapOf("id" to job, "method" to "gpixelFastDownload", "captchaValue" to "")
                    ).parsedSafe<Map<String, Any?>>()

                    val link = result?.takeIf { it["status"] == true }
                        ?.let { it["data"] as? String }
                        ?.takeIf { it.startsWith("http") }

                    if (link != null) {
                        emitDownload(link, fileName, callback)
                        return
                    }
                    delay(5000)
                }
            }

            // 3) remaining download methods - the server answers "Method Not Found" /
            //    status:false when the file does not have them
            val methodsToTry = listOf("dotFlixDownlaod", "telegramDownload")
            for (method in methodsToTry) {
                val response = runCatching {
                    app.post(
                        "$base/api/file/downlaod/",
                        headers = apiHeaders,
                        json = mapOf("id" to fileId, "method" to method, "captchaValue" to "")
                    ).parsedSafe<Map<String, Any?>>()
                }.getOrNull() ?: continue

                if (response["status"] != true) continue
                val link = (response["data"] as? String)?.takeIf { it.startsWith("http") } ?: continue

                when {
                    // dotFlixDownlaod -> https://new3.dotflix.shop/share/<code> (needs Turnstile verification)
                    link.contains("dotflix", true) -> {
                        val resolved = resolveDotflix(link)
                        if (resolved != null) {
                            emitDownload(resolved.first, resolved.second ?: fileName, callback)
                            return
                        }
                    }
                    // telegramDownload -> https://tgfiles.space?start=<token> (cloudflare protected)
                    link.contains("tgfiles", true) -> {
                        val resolved = resolveTgfiles(link)
                        if (resolved != null) {
                            emitDownload(resolved, fileName, callback)
                            return
                        }
                    }
                    // any other method that hands out a direct link
                    else -> {
                        emitDownload(link, fileName, callback)
                        return
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private suspend fun emitDownload(
        link: String,
        fileName: String?,
        callback: (ExtractorLink) -> Unit
    ) {
        callback.invoke(
            newExtractorLink("Filepress", "Filepress", link, ExtractorLinkType.VIDEO) {
                this.quality = getIndexQuality(fileName)
            }
        )
    }

    /**
     * One watch source. FASTCDN / RCLOUD entries with a file code stream through the
     * telegram-backed CDN; every other type goes through the per-index stream API.
     * Returns null whenever the server does not hand out a real url.
     */
    private suspend fun resolveWatchSource(
        base: String,
        fileId: String,
        index: Int,
        source: Map<*, *>,
        apiHeaders: Map<String, String>
    ): String? {
        val type = source["type"] as? String
        val filecode = (source["filecode"] ?: source["fileCode"]) as? String

        if ((type == "FASTCDN" || type == "RCLOUD") && !filecode.isNullOrBlank() && filecode.length > 5) {
            if (filecode.startsWith("http")) return filecode
        }

        // per-index stream endpoint (server-gated)
        runCatching {
            val res = app.get("$base/file/video/$index/$fileId", headers = apiHeaders)
                .parsedSafe<Map<String, Any?>>()
            if (res?.get("status") == true) {
                val link = (res["data"] as? Map<*, *>)?.get("url") as? String
                if (link != null && link.startsWith("http")) return link
            }
        }

        // fastCDN fallback (telegram-backed stream)
        runCatching {
            val res = app.get("$base/file/video/fastCDN/$fileId", headers = apiHeaders)
                .parsedSafe<Map<String, Any?>>()
            val code = (res?.get("data") as? Map<*, *>)?.get("fileCode") as? String
            if (!code.isNullOrBlank() && code.length > 5) return "https://bhdrive.xyz/$code"
        }

        return null
    }

    /**
     * dotFlixDownlaod returns https://new3.dotflix.shop/share/<code>.
     * The share page needs a Cloudflare Turnstile verification before
     * POST /api/extract-download returns the real downloadUrl, so the verification
     * page is run in a WebView and its session cookie is reused for the API call.
     */
    private suspend fun resolveDotflix(shareUrl: String): Pair<String, String?>? {
        return try {
            val sharingCode = shareUrl.trimEnd('/').substringAfterLast('/')

            val shareHtml = app.get(shareUrl, interceptor = CloudflareKiller()).text
            val verifyUrl = Regex("""https://[a-z0-9.-]*dotflix\.[a-z.]+/share/[A-Za-z0-9]{4,16}\b""")
                .findAll(shareHtml).map { it.value }.firstOrNull { it != shareUrl } ?: return null

            var fileName: String? = null
            runCatching {
                fileName = Regex("""<h1[^>]*>([^<]{5,200})</h1>""")
                    .find(app.get(verifyUrl).text)?.groupValues?.get(1)?.trim()
            }

            WebViewResolver(
                interceptUrl = Regex(".^"), // never match: closing happens via the request callback below
                additionalUrls = listOf(Regex("api/extract-download")),
                useOkhttp = false, // keep the challenge in the real WebView network stack
                timeout = 30_000L
            ).resolveUsingWebView(verifyUrl, referer = shareUrl) { request ->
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
                (result["downloadUrl"] as? String)?.takeIf { it.startsWith("http") }?.let { it to fileName }
            } else null
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    /**
     * telegramDownload returns https://tgfiles.space?start=<token> which is cloudflare
     * protected. Best effort: let the WebView pass cloudflare and capture the first
     * video stream request. Returns null when no media request is seen (nothing emitted).
     */
    private suspend fun resolveTgfiles(tgUrl: String): String? {
        return try {
            val pattern = Regex("""\.(mkv|mp4|avi|webm|ts|m3u8)(\?|$)""")
            val (fixed, extras) = WebViewResolver(
                interceptUrl = pattern,
                useOkhttp = false,
                timeout = 45_000L
            ).resolveUsingWebView(tgUrl, referer = "https://new4.filepress.lat/")
            (fixed?.url?.toString() ?: extras.firstOrNull()?.url?.toString())
                ?.takeIf { it.startsWith("http") }
        } catch (e: Exception) {
            null
        }
    }
}

class Filepress : FilepressBase()

class FilepressApex : FilepressBase() {
    override var mainUrl = "https://filepress.*"
}

// robust handle: matches any subdomain and any TLD the brand rotates onto
class FilepressHandle : FilepressBase() {
    override var mainUrl = "filepress.*"
}
