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
        val body = app.get(url, headers = ua, referer = "$mainUrl/").text
        val o = Regex("""s\('o','([^']+)'""").find(body)?.groupValues?.get(1) ?: return null
        return runCatching {
            val json = b64(rot13(b64(b64(o))))
            val target = org.json.JSONObject(json).optString("o")
            if (target.isBlank()) null else b64(target)
        }.getOrNull()
    }

    /** hblinks archive page -> every download target it holds (all qualities). */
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

    private val FOURK_PAGE = Regex("""(?i)4khdhub\.""")

    /** same link with "4KHdHub • " in front of its name */
    @Suppress("DEPRECATION")
    private fun fourkNamed(link: ExtractorLink): ExtractorLink = ExtractorLink(
        source = link.source,
        name = "4KHdHub • ${link.name}",
        url = link.url,
        referer = link.referer,
        quality = link.quality,
        headers = link.headers,
        extractorData = link.extractorData,
        type = link.type
    )

    /**
     * Expands one button link into its real target urls.
     * greenmotors -> target (hblinks or direct); hblinks -> targets; else as-is.
     */
    suspend fun targets(link: String, mainUrl: String): List<String> = when {
        link.contains("greenmotors", true) ->
            decodeGreen(link, mainUrl)?.let { targets(it, mainUrl) } ?: emptyList()
        link.contains("hblinks.lol", true) -> hblinksLinks(link)
        else -> listOf(link)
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
        callback: (ExtractorLink) -> Unit,
        fourkLinks: Set<String> = emptySet()
    ) = coroutineScope {
        // 1) expand every button in parallel
        //    and remember whether each target came from 4khdhub
        val found = links.distinct().amap { link ->
            val isFourk = link in fourkLinks || FOURK_PAGE.containsMatchIn(link)
            runCatching { targets(link, mainUrl) }.getOrDefault(emptyList()).map { it to isFourk }
        }.flatten()
        val expanded = found.map { it.first }.distinct()
        // a target the site itself also links keeps its normal name
        val (fromFourk, fromSite) = found.partition { it.second }
        val fourkKeys = fromFourk.map { targetKey(it.first) }.toMutableSet()
        fourkKeys.removeAll(fromSite.map { targetKey(it.first) }.toSet())

        // 2) split by family
        val directClouds = expanded.filter { Regex("""(?i)hubcloud\.""").containsMatchIn(it) }
        val hubDrives = expanded.filter { Regex("""(?i)hubdrive\.""").containsMatchIn(it) }
        val others = expanded.filterNot { it in directClouds || it in hubDrives }

        // 3) HubDrive pages contribute their inner HubCloud (drive or box)
        //    unless the very same drive/box is already a direct target (then
        //    the direct url is used and the inner one is not dispatched again)
        val directKeys = directClouds.map { targetKey(it) }.toSet()
        val inner = hubDrives.amap { drive ->
            runCatching { hubDriveInnerCloud(drive) }.getOrNull()
                ?.takeIf { targetKey(it) !in directKeys }
                ?.let { it to (targetKey(drive) in fourkKeys) }
        }.filterNotNull()
        val innerClouds = inner.map { it.first }.distinctBy { targetKey(it) }
        val (innerFourk, innerSite) = inner.partition { it.second }
        val innerSiteKeys = innerSite.map { targetKey(it.first) }.toSet()
        fourkKeys.addAll(innerFourk.map { targetKey(it.first) }.filterNot { it in innerSiteKeys })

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
            val linkCallback: (ExtractorLink) -> Unit =
                if (targetKey(target) in fourkKeys) { link -> callback(fourkNamed(link)) } else callback
            runCatching {
                // multicloudlinks hands out per-file subdomains (new3., viking.,
                // pixeldra., ...) that no loadExtractor prefix can match, so the
                // page url is resolved by the extractor class directly
                if (Regex("""(?i)multicloudlinks\.""").containsMatchIn(target)) {
                    Multicloudlinks().getUrl(target, "$mainUrl/", subtitleCallback, linkCallback)
                } else {
                    loadExtractor(target, "$mainUrl/", subtitleCallback, linkCallback)
                }
            }
        }
        watchTargets.map { target -> async { dispatch(target) } }.awaitAll()
        downloadTargets.map { target -> async { dispatch(target) } }.awaitAll()
    }
}
