package com.mlsbd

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
import org.jsoup.nodes.Document

// shared helpers used by the extractors below (kept identical to the original)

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

/** GDFlix file pages: bootstrap list "Name : ...", "Size : ..." */
internal fun isGdflixPage(doc: Document): Boolean {
    return doc.selectFirst("ul > li.list-group-item:containsOwn(Name)") != null
}

/** GdxFiles (Laravel multi-host) pages: every route carries a ?hash= token */
internal fun isGdxFilesPage(doc: Document): Boolean {
    return doc.selectFirst("a[href*=hash=]") != null
}

// ─────────────────────────────────────────────────────────────
// GDFlix  (new10.gdflix.io, gdflix.vip, gdflix.net, ...)
// Buttons: DIRECT SERVER [MGT], FAST CLOUD / ZIPDISK (+ .zip trim),
// CLOUD DOWNLOAD (R2), PixelDrain, GoFile [Multiup -> goflix.sbs], FSL
// Link name format: "Gdflix [source] [quality]"
// ─────────────────────────────────────────────────────────────

open class GdflixBase : ExtractorApi() {
    override var name = "Gdflix"
    override var mainUrl = "https://*.gdflix.*"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val doc = app.get(url).document
            if (isGdxFilesPage(doc)) {
                // fuzzy match sent a GdxFiles page here - hand it over (page shape is the truth)
                extractGdxFilesLinks(url, doc, subtitleCallback, callback)
                return
            }
            extractGdflixLinks(url, doc, subtitleCallback, callback)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}

class Gdflix : GdflixBase()

class GdflixApex : GdflixBase() {
    override var mainUrl = "https://gdflix.*"
}

// robust handle: matches any subdomain and any TLD the brand rotates onto
class GdflixHandle : GdflixBase() {
    override var mainUrl = "gdflix.*"
}

internal suspend fun extractGdflixLinks(
    url: String,
    doc: Document,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
) {
    val base = getBaseUrl(url)
    val fileName = doc.select("ul > li.list-group-item:contains(Name)").text()
        .substringAfter("Name : ").trim()
    val quality = getIndexQuality(fileName)

    // skip exact duplicates (the same anchor can match two selectors below)
    val emitted = mutableSetOf<String>()

    suspend fun emit(link: String, server: String) {
        if (!emitted.add("$server|$link")) return
        callback.invoke(
            newExtractorLink("Gdflix", "Gdflix [$server]", link, ExtractorLinkType.VIDEO) {
                this.quality = quality
                this.headers = mapOf("Referer" to base)
            }
        )
    }

    for (anchor in doc.select("a[href]")) {
        val text = anchor.text().trim()
        val link = anchor.attr("href").trim()
        if (link.isBlank() || text.isBlank()) continue
        val abs = if (link.startsWith("http")) link else "$base$link"

        when {
            // disabled on request - remove the comment markers to re-enable the 10Gbps CDN button
            text.contains("Instant DL", ignoreCase = true) -> {}

            // direct file link (the file name with extension is part of the path)
            text.contains("DIRECT SERVER", ignoreCase = true) -> emit(abs, "mgt")

            // signed R2 redirect - resolve it to the real storage url
            text.contains("CLOUD DOWNLOAD", ignoreCase = true) -> {
                emit(resolveFinalUrl(abs) ?: abs, "r2")
            }

            // FAST CLOUD / ZIPDISK landing page -> the real link ends in ".zip"
            // (optionally followed by "?bytes=<size>"); stripping ".zip" yields the stream
            text.contains("FAST CLOUD", ignoreCase = true) ||
                text.contains("ZIPDISK", ignoreCase = true) ||
                abs.contains("/cflare/", ignoreCase = true) -> {
                runCatching {
                    val page = app.get(abs).document
                    for (a in page.select("a.btn-success, div.card-body a")) {
                        val dlink = a.attr("href").trim()
                            .replace(Regex("""\.zip(?=\?|$)""", RegexOption.IGNORE_CASE), "")
                        if (dlink.startsWith("http")) emit(dlink.replace(" ", "%20"), "fast cloud")
                    }
                }
            }

            text.contains("FSL", ignoreCase = true) -> emit(abs, "fsl")

            // pixeldrain.com / pixeldrain.dev /u/<id> -> the download API lives on the same host
            link.contains("pixeldra", ignoreCase = true) -> {
                val pid = link.trimEnd('/').substringAfterLast('/')
                val host = getBaseUrl(link)
                if (pid.isNotBlank() && host.startsWith("http")) {
                    emit("$host/api/file/$pid?download", "pixeldrain")
                }
            }

            // GoFile mirrors (goflix.sbs/en/mirror/... or gofile.io/d/...) -> registered extractors
            text.contains("GoFile", ignoreCase = true) || link.contains("gofile", ignoreCase = true) -> {
                runCatching { loadExtractor(abs, url, subtitleCallback, callback) }
            }
        }
    }

    // legacy CF backup routes (only exist when the server keeps the file there)
    runCatching {
        val wfileUrl = url.replace("/file/", "/wfile/")
        for (source in gdflixCfBackupLinks(wfileUrl)) {
            val resolved = resolveFinalUrl(source) ?: continue
            emit(resolved, "cf backup")
        }
    }
}

private suspend fun gdflixCfBackupLinks(url: String): List<String> {
    val results = mutableListOf<String>()
    listOf("1", "2").forEach { t ->
        runCatching {
            val doc = app.get("$url?type=$t").document
            doc.select("a.btn-success").mapNotNullTo(results) { it.attr("href").takeIf { h -> h.isNotBlank() } }
        }
    }
    return results
}

// ─────────────────────────────────────────────────────────────
// GoflixSbs - the "GoFile [Multiup]" mirror host used by GDFlix
// ─────────────────────────────────────────────────────────────

class GoflixSbs : ExtractorApi() {
    override var name = "GoflixSbs"
    override var mainUrl = "https://goflix.sbs"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val interceptor = CloudflareKiller()
            val res = app.get(url, interceptor = interceptor).document
            val validLinks = res.select("a").mapNotNull { it.attr("abs:href") }
                .filter {
                    it.contains("gofile") ||
                        it.contains("1fichier") ||
                        it.contains("megaup") ||
                        it.contains("pixeldrain") ||
                        it.contains("filemoon") ||
                        it.contains("streamwish")
                }

            validLinks.forEach { link ->
                loadExtractor(link.replace("&amp;", "&"), subtitleCallback, callback)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}
