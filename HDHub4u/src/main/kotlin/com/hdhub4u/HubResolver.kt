package com.hdhub4u

import android.util.Base64
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor

/**
 * Link discovery for HDHub4u download buttons. No extraction code lives here:
 * this object only finds the real target urls and dispatches them to the
 * extractors registered in Extractor.kt (via loadExtractor).
 *
 * Button chain:
 *   greenmotors.??/?id=<B64>  -> page stores s('o', payload) where
 *       payload = b64 -> b64 -> rot13 -> b64 -> JSON {w, l, o}
 *       JSON.o = b64(hblinks.lol/archives/<id>)
 *   hblinks.lol/archives/<id> -> page holds 2-3 links (HubCloud drive,
 *       HubDrive file, HubCDN file)
 *   hubdrive.blog/file/<id>   -> page holds the inner HubCloud drive link
 *
 * Dedup rules (spec):
 *   - a button with only a HubDrive url also yields the HubCloud drive inside it
 *   - when a directly-found HubCloud url equals the HubCloud url found inside a
 *     HubDrive page, the DIRECT HubCloud url is used (resolved once) and the
 *     inner one is not dispatched again; HubDrive still yields its own direct
 *     video urls through its extractor
 *   - all targets are keyed by their drive/file id, so mirror TLDs of the same
 *     file resolve only once
 */
object HubResolver {
    val ua = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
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

    /** stable key of a hubcloud / hubdrive / hubcdn target: its drive/file id */
    private fun targetKey(url: String): String {
        val id = Regex("""/(?:drive|file|box)/([A-Za-z0-9_-]+)""").find(url)?.groupValues?.get(1)
        val host = Regex("""https?://([^/]+)""").find(url)?.groupValues?.get(1)?.lowercase()
            ?.substringBefore(".") // hubcloud.mov == hubcloud.wiki
        return if (id != null && host != null) "$host/$id" else url.trimEnd('/').lowercase()
    }

    /** greenmotors page -> hblinks.lol/archives/<id> url (payload decode, no redirects followed). */
    private suspend fun decodeGreen(url: String, mainUrl: String): String? {
        val body = app.get(url, headers = ua, referer = "$mainUrl/").text
        val o = Regex("""s\('o','([^']+)'""").find(body)?.groupValues?.get(1) ?: return null
        return runCatching {
            val json = b64(rot13(b64(b64(o))))
            val target = org.json.JSONObject(json).optString("o")
            if (target.isBlank()) null else b64(target)
        }.getOrNull()
    }

    /** hblinks archive page -> the 2-3 download targets it holds. */
    private suspend fun hblinksLinks(url: String): List<String> {
        val doc = app.get(url, headers = ua).document
        return doc.select("a[href]").mapNotNull { a ->
            val href = a.attr("abs:href").ifBlank { a.attr("href") }
            if (!href.startsWith("http")) return@mapNotNull null
            // only the three known target families live on the archive page
            val ok = Regex("""(?i)(hubcloud\.|hubdrive\.|hubcdn\.)""").containsMatchIn(href)
            if (ok) href else null
        }.distinct()
    }

    /** HubDrive file page -> the HubCloud drive url it links to. */
    private suspend fun hubDriveInnerCloud(url: String): String? {
        val doc = app.get(url, headers = ua).document
        return doc.select("a[href*=hubcloud]").mapNotNull { a ->
            a.attr("abs:href").ifBlank { a.attr("href") }
        }.firstOrNull { Regex("""/drive/""").containsMatchIn(it) }
    }

    /**
     * Expands one button link into its real target urls.
     * greenmotors -> hblinks -> targets; hblinks -> targets; anything else stays.
     */
    suspend fun targets(link: String, mainUrl: String): List<String> = when {
        link.contains("greenmotors", true) ->
            decodeGreen(link, mainUrl)?.let { targets(it, mainUrl) } ?: emptyList()
        link.contains("hblinks.lol", true) -> hblinksLinks(link)
        else -> listOf(link)
    }

    /**
     * Resolves every link of one movie/episode with the dedup rules and
     * dispatches the final targets to the registered extractors.
     */
    suspend fun resolveAll(
        links: List<String>,
        mainUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        // 1) expand every button (greenmotors/hblinks) into raw targets
        val expanded = LinkedHashSet<String>()
        links.distinct().forEach { link ->
            runCatching { targets(link, mainUrl) }.getOrDefault(emptyList()).forEach { expanded.add(it) }
        }

        // 2) split by family
        val directClouds = expanded.filter { Regex("""(?i)hubcloud\.""").containsMatchIn(it) }
        val hubDrives = expanded.filter { Regex("""(?i)hubdrive\.""").containsMatchIn(it) }
        val others = expanded.filterNot { it in directClouds || it in hubDrives }

        // 3) HubDrive pages contribute their inner HubCloud drive unless the very
        //    same drive is already present as a direct target (then the direct
        //    url is used and the inner one is not dispatched again)
        val directKeys = directClouds.map { targetKey(it) }.toSet()
        val innerClouds = LinkedHashSet<String>()
        hubDrives.forEach { drive ->
            runCatching { hubDriveInnerCloud(drive) }.getOrNull()?.let { inner ->
                if (targetKey(inner) !in directKeys) innerClouds.add(inner)
            }
        }

        // 4) dispatch everything exactly once (watch pages keep their own host)
        val seenKeys = HashSet<String>()
        (directClouds + innerClouds + hubDrives + others).forEach { target ->
            if (!seenKeys.add(targetKey(target))) return@forEach
            runCatching {
                loadExtractor(target, "$mainUrl/", subtitleCallback, callback)
            }
        }
    }
}
