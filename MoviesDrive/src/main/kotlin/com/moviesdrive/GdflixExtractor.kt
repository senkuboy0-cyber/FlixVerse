package com.moviesdrive

// ═════════════════════════════════════════════════════════════════════════════════════
//  GDFlix file page extractor — MGT, GoFile, MegaUp and 1Fichier are resolved
//  inside this file; no extra classes and no extra registrations are needed.
// ═════════════════════════════════════════════════════════════════════════════════════
//
//  Registration: a single bare-brand mainUrl covers every domain rotation
//  (new12.gdflix.io, new10.gdflix.io, gdflix.vip, gdflix.net, …). Cloudstream
//  matches extractors in two passes (loadExtractor in the library):
//    1. startsWith:  "gdflix.lat/file/…" style apex urls match "gdflix"
//    2. fuzzy:       Levenshtein.partialRatio("gdflix", "new12.gdflix.io/…") = 100
//
//  Button map:
//   DIRECT SERVER [MGT]    https://transfer.it/t/<id>
//     → MEGA web api: POST g.api.mega.co.nz/cs?x=<id>  [{"a":"f","c":1,"r":1}]
//       pick the biggest file node (t==0) → GET …/cs/g?x=<id>&n=<node>&fn=video.mkv
//       (Referer https://transfer.it/, no redirects) → 302 Location =
//       a signed userstorage.mega.co.nz file, range capable.
//       Old pages link the file directly in the href — emitted as-is.
//   CLOUD DOWNLOAD [R2]    https://fastcdn-dl.pages.dev/?url=<urlencoded r2 url>
//     → decode the `url` param → the signed pub-*.r2.dev/<hash>?token=<ts> file.
//       Old pages use a signed redirect — followed instead.
//   FAST CLOUD / QUICK DL  /cflare/<ts>/<fileId> landing page
//     → the a.btn anchors ("Cloud Resume Download" / "Quick Download") end in
//       ".mkv.zip?bytes=<size>" on the gdflix workers.dev / quick.cloudpaglu.site
//       mirrors → strip ".zip", %20-encode the spaces.
//   GOFILE [MIRRORS]       https://validate.multiup2.workers.dev/<hash>
//   GOFILE [GENERATE]      /realtime/multiup.php?upload=<id> → goflix.sbs/en/mirror/<hash>
//   GOFILE [MULTIUP]       (older pages) goflix.sbs/… mirror lists
//     The mirror page carries one section per host (nameHost= / link= attributes):
//       gofile.io    → https://gofile.io/d/<code> … api flow:
//                      POST api.gofile.io/accounts → anonymous token;
//                      wt = sha256("<ua>::en-US::<token>::<4h-bucket>::<salt>");
//                      GET api.gofile.io/contents/<code> (Bearer + X-Website-Token
//                      + X-BL) → data.children[].link =
//                      file-<region>.gofile.io/download/web/…, played with the
//                      Cookie "accountToken=<token>".
//       megaup.net   → the page embeds the direct link inside its countdown JS:
//                      https://download.megaup.net/?url=<blob> — a plain regex
//                      finds it, no countdown wait. The download host is behind a
//                      Cloudflare challenge, so the link is warmed through
//                      CloudflareKiller with a 1-byte range request and emitted
//                      with the solved cookie + WebView UA + Referer. When the
//                      challenge cannot be solved nothing is emitted (the link
//                      would be refused anyway).
//       1fichier.com → the file page form posts the hidden `adz` token to
//                      https://<id>.1fichier.com/ whose 302 Location is the file.
//                      The host hides the form from datacenter IPs — on a normal
//                      client this either works or nothing is emitted.
//       UseNet       → /download-fast/… is an ad redirect — skipped.
//   PixelDrain DL          pixeldrain.*/u/<id> → <host>/api/file/<id>?download
//   FSL / ZIPDISK / the legacy DIRECT SERVER button stay supported.
//   DRIVEBOT [50MB/S]      host unreachable — skipped.
//   Telegram File          webapp that ad-redirects without a full browser — skipped.
//   Login To DL [10GBPS]   login gated — skipped.   Instant DL — disabled.
//
//  Naming: link names are "Gdflix•<Server>•<quality>" — e.g. Gdflix•Mgt•1080,
//  Gdflix•R2•720, Gdflix•Gofile•720, Gdflix•Pixle•720. The quality token
//  (1080/720/4K …) comes from the file name and is part of the link name, so the
//  numeric quality stays Unknown — the app renders
//  "$name ${Qualities.getStringByInt(quality)}" and Unknown renders empty, which
//  keeps the resolution from appearing twice. GDFlix pages carry no subtitles.
// ═════════════════════════════════════════════════════════════════════════════════════

import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

// ─────────────────────────────────────────────────────────────────────────────────────
// gd- prefixed helpers (no clash when this file sits beside other extractors)
// ─────────────────────────────────────────────────────────────────────────────────────

/** scheme + host of a url, falls back to the input on parse errors */
private fun gdBaseUrl(url: String): String {
    return try {
        java.net.URI(url).let { "${it.scheme}://${it.host}" }
    } catch (e: Exception) {
        url
    }
}

/** quality token out of a file name ("…1080p…" -> "1080", "…4K…" -> "4K") — the
 *  third bullet segment of the link name; null when the name has no resolution */
private fun gdQualityToken(str: String?): String? {
    if (str.isNullOrBlank()) return null
    Regex("""(\d{3,4})[pP]""").find(str)?.groupValues?.getOrNull(1)?.let { return it }
    return when {
        str.contains("4k", ignoreCase = true) -> "4K"
        str.contains("2160", ignoreCase = true) -> "2160"
        str.contains("1440", ignoreCase = true) -> "1440"
        else -> null
    }
}

/** hex sha-256 of a utf-8 string (GoFile website-token hash) */
private fun gdSha256Hex(input: String): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

private const val GD_MEGA_API = "https://g.api.mega.co.nz/cs"

// the direct megaup download url hides in the countdown JS of every file page
private val GD_MEGAUP_DL = Regex("""https://download\.megaup\.net/\?url=[^"'\s<>]+""")

// mirror hosts a gdflix "GoFile [Mirrors/Generate/Multiup]" page may carry
private val GD_MIRROR_HOSTS = listOf(
    "gofile", "megaup", "1fichier", "pixeldra", "filemoon", "streamwish", "transfer.it"
)

// ─────────────────────────────────────────────────────────────────────────────────────
// Extractor
// ─────────────────────────────────────────────────────────────────────────────────────

open class GdflixBase : ExtractorApi() {
    override var name = "Gdflix"
    override var mainUrl = "gdflix" // bare brand handle — one registration covers all
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val base = gdBaseUrl(url)
            val doc = app.get(url).document

            // "Name : <file>" list row drives the quality label
            val fileName = doc.select("ul > li.list-group-item:contains(Name)").text()
                .substringAfter("Name :").trim()
            val qualityToken = gdQualityToken(fileName)

            val emitted = mutableSetOf<String>()

            /**
             * Link name = "Gdflix•<Server>•<quality>" (e.g. Gdflix•Mgt•1080). The
             * quality token is part of the name, so the numeric quality stays
             * Unknown — otherwise the app would append a second "1080p" to the
             * rendered label.
             */
            suspend fun emit(server: String, link: String, headers: Map<String, String> = emptyMap()) {
                if (!link.startsWith("http") || !emitted.add(link)) return
                val label = listOfNotNull(name, server, qualityToken).joinToString("•")
                callback.invoke(
                    newExtractorLink(name, label, link, ExtractorLinkType.VIDEO) {
                        if (headers.isNotEmpty()) this.headers = headers
                    }
                )
            }

            for (anchor in doc.select("a[href]")) {
                val text = anchor.text().trim()
                val link = anchor.attr("href").trim()
                if (link.isBlank()) continue
                val abs = if (link.startsWith("http")) link else "$base$link"

                when {
                    // disabled — re-enable by removing this line
                    text.contains("Instant DL", ignoreCase = true) -> {}

                    // ── DIRECT SERVER [MGT] ─────────────────────────────────────────
                    // new pages: transfer.it/t/<id> (MEGA backed, resolved below);
                    // old pages: the href is the direct file itself
                    text.contains("MGT", ignoreCase = true) ||
                        text.contains("DIRECT SERVER", ignoreCase = true) ||
                        link.contains("transfer.it", ignoreCase = true) -> {
                        if (link.contains("transfer.it", ignoreCase = true)) {
                            mgt(abs)?.let { emit("Mgt", it) }
                        } else {
                            emit("Mgt", abs)
                        }
                    }

                    // ── CLOUD DOWNLOAD [R2] ──────────────────────────────────────────
                    // new pages: fastcdn-dl.pages.dev/?url=<encoded signed r2 url>;
                    // old pages: a signed redirect — follow it to the storage url
                    text.contains("CLOUD DOWNLOAD", ignoreCase = true) -> {
                        val direct = r2FromWrapper(abs) ?: gdResolveFinal(abs)
                        direct?.let { emit("R2", it) }
                    }

                    // ── FAST CLOUD / ZIPDISK landing page ────────────────────────────
                    // the cflare page's download buttons (a.btn — btn-success "Cloud
                    // Resume Download" / btn-danger "Quick Download") end in ".zip"
                    // (optionally "?bytes=<size>"); stripping ".zip" yields the stream.
                    // Spaces must be %20-encoded. Nav/footer links carry no .btn class.
                    text.contains("FAST CLOUD", ignoreCase = true) ||
                        text.contains("ZIPDISK", ignoreCase = true) ||
                        link.contains("/cflare/", ignoreCase = true) -> {
                        runCatching {
                            val page = app.get(abs).document
                            for (a in page.select("a.btn")) {
                                val dlink = a.attr("href").trim()
                                if (!dlink.startsWith("http")) continue
                                val clean = dlink
                                    .replace(Regex("""\.zip(?=\?|$)""", RegexOption.IGNORE_CASE), "")
                                    .replace(" ", "%20")
                                emit("FastCloud", clean)
                            }
                        }
                    }

                    // ── FSL ─────────────────────────────────────────────────────────
                    text.contains("FSL", ignoreCase = true) -> emit("Fsl", abs)

                    // ── PixelDrain (any TLD: .com/.dev/…) ───────────────────────────
                    link.contains("pixeldra", ignoreCase = true) -> {
                        val pid = link.trimEnd('/').substringAfterLast('/')
                        val host = gdBaseUrl(link)
                        if (pid.isNotBlank() && host.startsWith("http")) {
                            emit("Pixle", "$host/api/file/$pid?download")
                        }
                    }

                    // ── GoFile [Mirrors] / [Generate] / [Multiup] ────────────────────
                    // mirror list pages (multiup worker, goflix.sbs, realtime hop).
                    // EVERY mirror section on the page is resolved — gofile, megaup
                    // and 1fichier with the embedded flows below, everything else
                    // through the shared extractor pool.
                    text.contains("GoFile", ignoreCase = true) ||
                        link.contains("gofile", ignoreCase = true) ||
                        link.contains("multiup", ignoreCase = true) ||
                        link.contains("goflix", ignoreCase = true) -> {
                        for (mirror in collectMirrors(abs)) {
                            when {
                                mirror.contains("gofile", ignoreCase = true) -> {
                                    gofile(mirror)?.let { (dl, headers) -> emit("Gofile", dl, headers) }
                                }
                                mirror.contains("megaup", ignoreCase = true) -> {
                                    megaup(mirror)?.let { (dl, headers) -> emit("Megaup", dl, headers) }
                                }
                                mirror.contains("1fichier", ignoreCase = true) -> {
                                    fichier(mirror)?.let { emit("Fichier", it) }
                                }
                                mirror.contains("pixeldra", ignoreCase = true) -> {
                                    val pid = mirror.trimEnd('/').substringAfterLast('/')
                                    val host = gdBaseUrl(mirror)
                                    if (pid.isNotBlank()) emit("Pixle", "$host/api/file/$pid?download")
                                }
                                mirror.contains("transfer.it", ignoreCase = true) -> {
                                    mgt(mirror)?.let { emit("Mgt", it) }
                                }
                                else -> runCatching {
                                    loadExtractor(mirror, url, subtitleCallback = subtitleCallback, callback = callback)
                                }
                            }
                        }
                    }

                    // ── intentionally skipped ────────────────────────────────────────
                    // DRIVEBOT (unreachable host) and Telegram File (webapp that
                    // ad-redirects without a full browser) never yield playable
                    // urls headlessly.
                    text.contains("DRIVEBOT", ignoreCase = true) ||
                        text.contains("Telegram", ignoreCase = true) -> {}
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    // ── MGT resolver (transfer.it -> MEGA) ──────────────────────────────────────────

    /**
     * transfer.it/t/<id>: the transfer's file list comes from the MEGA api
     * (cs?x=<id>, command f); the biggest file node handle goes into
     * cs/g?x=<id>&n=<node>&fn=… which 302s to a signed userstorage.mega.co.nz
     * url — a plain file with range support.
     */
    private suspend fun mgt(href: String): String? {
        return runCatching {
            val xh = href.trimEnd('/').substringAfterLast('/').takeIf { it.isNotEmpty() }
                ?: return@runCatching null

            val res = app.post(
                "$GD_MEGA_API?x=$xh",
                headers = mapOf("Content-Type" to "application/json"),
                requestBody = """[{"a":"f","c":1,"r":1}]"""
                    .toRequestBody("application/json".toMediaType())
            )
            val nodes = jacksonObjectMapper().readTree(res.text).get(0)?.get("f")
                ?: return@runCatching null

            var bestH: String? = null
            var bestS = -1L
            for (node in nodes) {
                if (node.get("t")?.asInt(1) != 0) continue // 0 = file, 1 = folder
                val h = node.get("h")?.asText().orEmpty()
                if (h.isBlank()) continue
                val s = node.get("s")?.asLong(0L) ?: 0L
                if (s > bestS) {
                    bestS = s
                    bestH = h
                }
            }
            val node = bestH ?: return@runCatching null

            val red = app.get(
                "$GD_MEGA_API/g?x=$xh&n=$node&fn=video.mkv",
                headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Referer" to "https://transfer.it/"
                ),
                allowRedirects = false
            )
            val direct = red.headers["Location"] ?: red.headers["location"] ?: return@runCatching null
            if (!direct.startsWith("http") || direct.contains("transfer.it")) return@runCatching null
            direct
        }.getOrNull()
    }

    // ── GoFile resolver (api.gofile.io) ─────────────────────────────────────────────

    /**
     * gofile.io/d/<code>: anonymous account token + website token + contents
     * listing. Returns the direct download/web link and the Cookie header it
     * needs (accountToken).
     */
    private suspend fun gofile(url: String): Pair<String, Map<String, String>>? {
        return runCatching {
            val code = Regex("""/d/([A-Za-z0-9]{4,})""").find(url)?.groupValues?.get(1)
                ?: url.trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() }
                ?: return@runCatching null

            val token = app.post(
                "https://api.gofile.io/accounts",
                headers = mapOf("Content-Type" to "application/json"),
                json = emptyMap<String, String>(),
                timeout = 60
            ).parsedSafe<Map<String, Any?>>()
                ?.let { (it["data"] as? Map<*, *>)?.get("token") as? String }
                ?: return@runCatching null

            // sha256("<ua>::<lang>::<token>::<4h-bucket>::<salt>")
            val bucket = System.currentTimeMillis() / 1000 / 14400L
            val wt = gdSha256Hex("$USER_AGENT::en-US::$token::$bucket::12af056dacea0b")

            val res = app.get(
                "https://api.gofile.io/contents/$code?page=1&pageSize=100&sortField=name&sortDirection=1",
                headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Authorization" to "Bearer $token",
                    "X-Website-Token" to wt,
                    "X-BL" to "en-US"
                ),
                timeout = 60
            )
            val tree = jacksonObjectMapper().readTree(res.text)
            if (tree.get("status")?.asText() != "ok") return@runCatching null
            val children = tree.get("data")?.get("children") ?: return@runCatching null

            val cookie = mapOf("Cookie" to "accountToken=$token")
            if (children.isObject) {
                children.fields().forEach { (_, child) ->
                    val link = child.get("link")?.asText() ?: return@forEach
                    if (link.startsWith("http")) return@runCatching link to cookie
                }
            }
            null
        }.getOrNull()
    }

    // ── MegaUp resolver (megaup.net -> download.megaup.net) ─────────────────────────

    /**
     * megaup.net/f<id>/<name>: the direct link is already embedded in the page's
     * countdown JS (the display() function rewrites div.download-timer with the
     * anchor) — no waiting needed, a plain regex finds
     * https://download.megaup.net/?url=<blob>. That host answers with a
     * Cloudflare challenge, so the link is warmed through CloudflareKiller with
     * a 1-byte range request and emitted with the solved cookie + the WebView
     * UA (cf_clearance is bound to the UA) + the file page as Referer. When
     * the challenge cannot be solved nothing is emitted (the link would be
     * refused anyway).
     */
    private suspend fun megaup(pageUrl: String): Pair<String, Map<String, String>>? {
        return runCatching {
            val page = app.get(pageUrl).text
            val dl = GD_MEGAUP_DL.find(page)?.value ?: return@runCatching null

            val killer = CloudflareKiller()
            runCatching {
                app.get(
                    dl,
                    interceptor = killer,
                    referer = pageUrl,
                    headers = mapOf("Range" to "bytes=0-0")
                )
            }
            val host = java.net.URI(dl).host
            val cookie = killer.savedCookies[host]
                ?.entries?.joinToString("; ") { "${it.key}=${it.value}" }
                ?.takeIf { it.contains("cf_clearance") } ?: return@runCatching null

            val headers = buildMap {
                put("Cookie", cookie)
                put("Referer", pageUrl)
                (WebViewResolver.webViewUserAgent ?: USER_AGENT).let { put("User-Agent", it) }
            }
            dl to headers
        }.getOrNull()
    }

    // ── 1Fichier resolver ──────────────────────────────────────────────────────────

    /**
     * 1fichier.com/?<id>: the file page holds a form posting the hidden `adz`
     * token to https://<id>.1fichier.com/ whose 302 Location is the direct file.
     * The host hides the form from datacenter IPs, so this either works and
     * returns the Location or nothing is emitted.
     */
    private suspend fun fichier(url: String): String? {
        return runCatching {
            val doc = app.get(url, referer = "https://goflix.sbs/").document

            val form = doc.selectFirst("form[action]") ?: return@runCatching null
            val action = form.attr("abs:action").takeIf { it.startsWith("http") }
                ?: return@runCatching null
            val adz = form.selectFirst("input[name=adz]")?.attr("value")
                ?: return@runCatching null

            val red = app.post(
                action,
                referer = url,
                headers = mapOf("Content-Type" to "application/x-www-form-urlencoded"),
                requestBody = "adz=${java.net.URLEncoder.encode(adz, "UTF-8")}"
                    .toRequestBody("application/x-www-form-urlencoded".toMediaType()),
                allowRedirects = false
            )
            val location = red.headers["Location"] ?: red.headers["location"]
            location?.takeIf { it.startsWith("http") && it.contains("1fichier") }
        }.getOrNull()
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────

    /**
     * fastcdn-dl.pages.dev/?url=<urlencoded signed r2 url> -> the decoded direct
     * pub-*.r2.dev url. Old pages put the r2.dev url (or a signed redirect) in
     * the href directly — handled by the caller's fallback. NOTE: the wrapper's
     * encoded param keeps the literal "r2.dev" host, so the param is decoded
     * FIRST and the wrapper itself is never mistaken for the direct url.
     */
    private fun r2FromWrapper(w: String): String? {
        if (!w.startsWith("http")) return null
        val encoded = Regex("""[?&]url=([^&]+)""").find(w)?.groupValues?.get(1)
        if (encoded != null) {
            val decoded = runCatching { java.net.URLDecoder.decode(encoded, "UTF-8") }.getOrNull()
            if (decoded != null && decoded.startsWith("http") &&
                decoded.contains("r2.dev", ignoreCase = true)
            ) return decoded
        }
        // no wrapper param — the url itself may be the signed r2.dev file
        return w.takeIf { it.contains("r2.dev", ignoreCase = true) }
    }

    /**
     * Mirror-list pages behind the GoFile buttons:
     *   validate.multiup2.workers.dev/<hash>        (GoFile [Mirrors])
     *   /realtime/multiup.php?upload=<id> -> goflix.sbs/en/mirror/<hash>  ([Generate])
     *   goflix.sbs/…                                 (old [Multiup])
     * Each section carries its link in a nameHost/link attribute AND in a plain
     * anchor — both are collected (app.get follows the realtime redirect;
     * CloudflareKiller handles goflix). The UseNet /download-fast sections are
     * ad redirects and are filtered out by the host whitelist.
     */
    private suspend fun collectMirrors(link: String): List<String> {
        return runCatching {
            val res = app.get(link, interceptor = CloudflareKiller()).document
            val candidates = res.select("a[href]").map { it.attr("abs:href").ifBlank { it.attr("href") } } +
                res.select("[link]").map { it.attr("link") }
            candidates
                .filter { h -> h.startsWith("http") && GD_MIRROR_HOSTS.any { h.contains(it, ignoreCase = true) } }
                .distinct()
        }.getOrDefault(emptyList())
    }

    /** Follows a redirect chain (max 7 hops) to the final url. */
    private suspend fun gdResolveFinal(startUrl: String): String? {
        var currentUrl = startUrl
        repeat(7) {
            val res = runCatching {
                app.head(currentUrl, allowRedirects = false, timeout = 4000L)
            }.getOrNull() ?: return null
            val location = res.headers["Location"] ?: res.headers["location"]
            if (location.isNullOrEmpty()) return currentUrl
            currentUrl = location
        }
        return currentUrl
    }
}

// single registration — the bare "gdflix" handle covers every subdomain and TLD
class Gdflix : GdflixBase()
