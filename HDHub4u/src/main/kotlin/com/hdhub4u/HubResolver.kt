package com.hdhub4u

import android.util.Base64
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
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
 *     a HubDrive page, the target resolves once (seenKeys) and HubDrive
 *     still yields its own direct video urls through its extractor
 *   - all targets are keyed by their drive/box/file id, so mirror TLDs of the
 *     same file resolve only once
 *
 * Ordering + speed (streaming pipeline, NO phase barriers):
 *   - every button (greenmotors / hblinks / direct) expands on its own from
 *     t=0; the targets a button finds are dispatched the moment they exist,
 *     so a slow button never delays the fast ones, and iframe extraction
 *     runs WHILE the other buttons are still decoding
 *   - watch/iframe targets dispatch immediately: their video and subtitle
 *     urls are the first links Cloudstream receives
 *   - download targets arm behind a gate that opens on the FIRST watch
 *     video/subtitle url, when every watch chain has ended without emitting,
 *     or after WATCH_PRIORITY_WINDOW_MS - whichever comes first. Once open
 *     the gate stays open (latch): every download, and the provider's 4K
 *     files, run fully in parallel from that moment while still-running
 *     watch chains keep running. Nothing is cancelled or re-ordered.
 */
object HubResolver {
    val ua = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    )

    /** stream players (iframes): their video/subtitle urls go out first */
    private val WATCH_HOST = Regex(
        """(?i)(hdplay4u\.tv|playdrive\.vip|play4u\.org|hdstream4u\.com|hubstream\.art""" +
            """|upns\.live|turboembed\.com|vidaraa\.cc|ogbnequ\.store|streamtape""" +
            """|multicloudlinks\..*/watch/)"""
    )

    /**
     * Hard cap on how long download targets (and the provider's 4K files)
     * wait for the first watch/iframe video or subtitle url. The gate
     * normally opens in 1-4s (first watch link); this window only matters
     * when every watch host is slow or hanging. Lower it to start downloads
     * sooner, raise it for a stricter watch-first ordering.
     */
    private const val WATCH_PRIORITY_WINDOW_MS = 10_000L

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
     * dispatches the final targets to the registered extractors as a
     * streaming pipeline (see the object doc above).
     *
     * [watchFired] / [downloadGate] are a pair (pass both or neither): the
     * first video or subtitle url out of any watch source completes
     * [watchFired], which opens [downloadGate] together with the window
     * releaser inside. Download targets suspend on the gate; without a gate
     * every target dispatches immediately (plain parallel mode).
     */
    suspend fun resolveAll(
        links: List<String>,
        mainUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        watchFired: CompletableDeferred<Unit>? = null,
        downloadGate: CompletableDeferred<Unit>? = null
    ) = coroutineScope {
        val root = this
        val seenKeys: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        suspend fun dispatch(target: String, isWatch: Boolean) {
            if (!seenKeys.add(targetKey(target))) return
            // the first video or subtitle url out of a watch source opens the
            // download gate (complete is idempotent, later calls are no-ops)
            val cb: (ExtractorLink) -> Unit =
                if (isWatch) ({ link -> watchFired?.complete(Unit); callback(link) }) else callback
            val scb: (SubtitleFile) -> Unit =
                if (isWatch) ({ sub -> watchFired?.complete(Unit); subtitleCallback(sub) }) else subtitleCallback
            runCatching {
                // multicloudlinks hands out per-file subdomains (new3., viking.,
                // pixeldra., ...) that no loadExtractor prefix can match, so the
                // page url is resolved by the extractor class directly
                if (Regex("""(?i)multicloudlinks\.""").containsMatchIn(target)) {
                    Multicloudlinks().getUrl(target, "$mainUrl/", scb, cb)
                } else {
                    loadExtractor(target, "$mainUrl/", scb, cb)
                }
            }
        }

        // deadline releaser: the first watch url is the normal way out; the
        // window is only the hard cap so one slow/hanging watch host can
        // never freeze the downloads behind the gate
        if (downloadGate != null) {
            launch {
                withTimeoutOrNull(WATCH_PRIORITY_WINDOW_MS) { watchFired?.await() }
                downloadGate.complete(Unit)
            }
        }

        // one coroutine per button, all started at once: each expands and
        // dispatches ITS targets the moment they exist, while the other
        // buttons are still fetching/decoding their greenmotors pages
        val buttonJobs: List<Job> = links.distinct().map { link ->
            launch {
                val expanded = runCatching { targets(link, mainUrl) }.getOrDefault(emptyList())
                val (watchTargets, downloadTargets) = expanded.partition { WATCH_HOST.containsMatchIn(it) }

                // watch/iframe sources leave immediately (children of this
                // button, so the button only ends when its watch chains end)
                watchTargets.forEach { target -> launch { dispatch(target, isWatch = true) } }

                // download sources arm behind the gate; they are launched on
                // the ROOT scope so they never keep the button (and through it
                // the all-buttons-done releaser below) alive - that would be
                // a gate <-> button deadlock
                downloadTargets.forEach { target ->
                    root.launch {
                        downloadGate?.await() // null gate = dispatch now
                        dispatch(target, isWatch = false)
                    }
                }

                // HubDrive pages contribute their inner HubCloud (drive or
                // box) unless the very same drive/box is already a direct
                // target of this button (seenKeys still dedups across
                // buttons); the hubdrive targets themselves already left above
                val hubDrives = downloadTargets.filter { Regex("""(?i)hubdrive\.""").containsMatchIn(it) }
                val directCloudKeys = downloadTargets.filter { Regex("""(?i)hubcloud\.""").containsMatchIn(it) }
                    .map { targetKey(it) }.toSet()
                hubDrives.amap { drive ->
                    runCatching { hubDriveInnerCloud(drive) }.getOrNull()
                        ?.takeIf { targetKey(it) !in directCloudKeys }
                }.filterNotNull().distinctBy { targetKey(it) }.forEach { inner ->
                    root.launch {
                        downloadGate?.await()
                        dispatch(inner, isWatch = false)
                    }
                }
            }
        }

        // every button expanded and every watch chain finished without a
        // single video url -> nothing is left to wait for: open the gate
        // (button jobs end only after their watch children, so this covers
        // both "no watch target existed" and "all watch chains failed")
        if (downloadGate != null) {
            launch {
                buttonJobs.awaitAll()
                downloadGate.complete(Unit)
            }
        }
    }
}
