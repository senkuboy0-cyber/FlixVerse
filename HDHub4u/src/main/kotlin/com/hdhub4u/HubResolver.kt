package com.hdhub4u

import android.util.Base64
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.net.URLEncoder

/**
 * Link discovery for HDHub4u download buttons. No extraction code lives here:
 * this object only finds the real target urls and dispatches them to the
 * extractors registered in Extractor.kt (via loadExtractor).
 *
 * Button chain:
 *   greenmotors.??/?id=<B64>  -> page stores s('o', payload) where
 *       payload = b64 -> b64 -> rot13 -> b64 -> JSON {w, l, o}
 *       JSON.o = b64(target url - an hblinks archive or a direct link)
 *   hblinks.lol/archives/<id> -> page holds every quality of one episode
 *       (2-4 entries: HubCloud box + HubDrive file pairs, HubDrive only,
 *       HubCDN file)
 *   hubdrive.blog/file/<id>   -> page holds the inner HubCloud link
 *       (/drive/ or /box/ family)
 *
 * Dedup rules (spec):
 *   - a button with only a HubDrive url also yields the HubCloud drive/box
 *     inside it
 *   - when a directly-found HubCloud url equals the HubCloud url found inside
 *     a HubDrive page, the DIRECT HubCloud url is used (resolved once) and the
 *     inner one is not dispatched again; HubDrive still yields its own direct
 *     video urls through its extractor
 *   - all targets are keyed by their drive/box/file id, so mirror TLDs of the
 *     same file resolve only once
 *
 * Ordering + speed (spec):
 *   - watch/iframe sources resolve FIRST, download sources after
 *   - every phase runs its requests in parallel
 */
object HubResolver {
    val ua = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    )

    /** stream players (iframes): resolve before the download hosts */
    private val WATCH_HOST = Regex(
        """(?i)(hdplay4u\.tv|playdrive\.vip|play4u\.org|hdstream4u\.com|hubstream\.art""" +
            """|upns\.live|turboembed\.com|vidaraa\.cc|ogbnequ\.store|streamtape""" +
            """|multicloudlinks\..*/watch/)"""
    )

    private fun b64(s: String): String {
        val clean = s.trim().replace("-", "+").replace("_", "/")
        val padded = clean + "=".repeat((4 - clean.length % 4) % 4)
        return String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
    }

    private fun rot13(s: String): String = buildString(s.length) {
        for (c in s) append(
            when (c) {
                in 'a'..'z' -> 'a' + (c - 'a' + 13) % 26
                in 'A'..'Z' -> 'A' + (c - 'A' + 13) % 26
                else -> c
            }
        )
    }

    /** stable key of a hubcloud / hubdrive / hubcdn target: its drive/box/file id */
    private fun targetKey(url: String): String {
        val id = Regex("""/(?:drive|file|box)/([A-Za-z0-9_-]+)""").find(url)?.groupValues?.get(1)
        val host = Regex("""https?://([^/]+)""").find(url)?.groupValues?.get(1)?.lowercase()
            ?.substringBefore(".") // hubcloud.mov == hubcloud.wiki == hubdrive.blog
        return if (id != null && host != null) "$host/$id" else url.trimEnd('/').lowercase()
    }

    /** greenmotors page -> target url (payload decode, no mediator follow). */
    private suspend fun decodeGreen(url: String, mainUrl: String): String? {
        val id = Regex("""[?&]id=([^&]+)""").find(url)?.groupValues?.get(1)
            ?: url.trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() }
            if (id.isNullOrBlank()) return null
        // restore '+' lost in the site href, then re-encode: a raw '+' in the
        // query string arrives as a space and the site answers
        // "Failed to decode link"
        val rawId = id.replace(" ", "+")
        val full = if (url.contains("id=")) {
            url.substringBefore("id=") + "id=" + URLEncoder.encode(rawId, "UTF-8")
        } else {
            "$url?id=${URLEncoder.encode(rawId, "UTF-8")}"
        }
        val body = app.get(full, headers = ua, referer = "$mainUrl/").text
        val o = Regex("""s\('o','([^']+)'""").find(body)?.groupValues?.get(1) ?: return null
        return runCatching {
            val json = b64(rot13(b64(b64(o))))
            val target = org.json.JSONObject(json).optString("o")
            if (target.isBlank()) null else b64(target)
        }.getOrNull()
    }

    /**
     * hblinks archive page -> every download target it holds (all qualities).
     * Each quality block: "480p - Drive | Instant | Direct" (hubdrive +
     * hubcdn + hubcloud) plus extra WEB-DL rows.
     */
    private suspend fun hblinksLinks(url: String): List<String> {
        val doc = app.get(url, headers = ua).document
        return doc.select("a[href]").mapNotNull { a ->
            val href = a.attr("abs:href").ifBlank { a.attr("href") }
            if (!href.startsWith("http")) return@mapNotNull null
            // the archive page links the known target families, including the
            // mirror platform pages (multicloudlinks view / gdbazar / filepress / gdflix)
            val ok = Regex(
                """(?i)(hubcloud\.|hubdrive\.|hubcdn\.|multicloudlinks\.|gdbazar\.|filepress\.|filebee\.|gdflix\.)"""
            ).containsMatchIn(href)
            if (ok) href else null
        }.distinct()
    }

    /** HubDrive file page -> the HubCloud drive/box url it links to. */
    private suspend fun hubDriveInnerCloud(url: String): String? {
        val doc = app.get(url, headers = ua).document
        return doc.select("a[href*=hubcloud]").mapNotNull { a ->
            a.attr("abs:href").ifBlank { a.attr("href") }
        }.firstOrNull { Regex("""/drive/|/box/""").containsMatchIn(it) }
    }

    /**
     * Expands one button link into its real target urls.
     * greenmotors -> target (hblinks or direct); hblinks -> targets; else as-is.
     * 4KHdHub links are NOT handled here - Resolver4K owns them end to end.
     */
    suspend fun targets(link: String, mainUrl: String): List<String> = when {
        Resolver4K.is4k(link) -> emptyList() // 4KHdHub is Resolver4K's own territory
        link.contains("greenmotors", true) ->
            decodeGreen(link, mainUrl)?.let { targets(it, mainUrl) } ?: emptyList()
        link.contains("hblinks", true) -> hblinksLinks(link)
        else -> listOf(link)
    }

    /**
     * The hblinks ARCHIVE urls behind a button, WITHOUT expanding them:
     * greenmotors -> its decoded target when that is an hblinks archive; an
     * hblinks url -> itself. The per-episode fallback in the provider fetches
     * these pages itself (targets() would already expand an archive into its
     * files and lose the episode structure).
     */
    suspend fun archiveUrls(link: String, mainUrl: String): List<String> {
        val target = when {
            Resolver4K.is4k(link) -> null
            link.contains("hblinks", true) -> link
            link.contains("greenmotors", true) -> decodeGreen(link, mainUrl)
            else -> null
        } ?: return emptyList()
        return if (target.contains("hblinks", true)) listOf(target) else emptyList()
    }

    /**
     * Resolves every link of one movie/episode with the dedup rules and
     * dispatches the final targets to the registered extractors:
     * watch/iframe sources first (in parallel), then the download hosts
     * (in parallel).
     */
    suspend fun resolveAll(
        links: List<String>,
        mainUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) = coroutineScope {
        // 1) expand every button in parallel
        val expanded = links.distinct().amap { link ->
            runCatching { targets(link, mainUrl) }.getOrDefault(emptyList())
        }.flatten().distinct()

        // 2) split by family
        val directClouds = expanded.filter { Regex("""(?i)hubcloud\.""").containsMatchIn(it) }
        val hubDrives = expanded.filter { Regex("""(?i)hubdrive\.""").containsMatchIn(it) }
        val others = expanded.filterNot { it in directClouds || it in hubDrives }

        // 3) HubDrive pages contribute their inner HubCloud (drive or box)
        //    unless the very same drive/box is already a direct target (then
        //    the direct url is used and the inner one is not dispatched again)
        val directKeys = directClouds.map { targetKey(it) }.toSet()
        val innerClouds = hubDrives.amap { drive ->
            runCatching { hubDriveInnerCloud(drive) }.getOrNull()
                ?.takeIf { targetKey(it) !in directKeys }
        }.filterNotNull().distinctBy { targetKey(it) }

        // 4) dispatch in two strictly ordered phases:
        //    a) watch/iframe sources run in parallel but are AWAITED fully, so
        //       their video urls and subtitle urls reach Cloudstream first
        //    b) then every download url works at the same time (parallel)
        val watchTargets = (others + innerClouds + hubDrives)
            .filter { WATCH_HOST.containsMatchIn(it) }
        val downloadTargets = (others + directClouds + innerClouds + hubDrives)
            .filterNot { it in watchTargets }

        val seenKeys: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        suspend fun dispatch(target: String) {
            if (!seenKeys.add(targetKey(target))) return
            runCatching {
                // multicloudlinks hands out per-file subdomains (new3., viking.,
                // pixeldra., ...) that no loadExtractor prefix can match, so the
                // page url is resolved by the extractor class directly
                if (Regex("""(?i)multicloudlinks\.""").containsMatchIn(target)) {
                    Multicloudlinks().getUrl(target, "$mainUrl/", subtitleCallback, callback)
                } else {
                    loadExtractor(target, "$mainUrl/", subtitleCallback, callback)
                }
            }
        }
        watchTargets.map { target -> async { dispatch(target) } }.awaitAll()
        downloadTargets.map { target -> async { dispatch(target) } }.awaitAll()
    }
}
