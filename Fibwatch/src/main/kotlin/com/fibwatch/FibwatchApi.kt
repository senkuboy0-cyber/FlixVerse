package com.fibwatch

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.app
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder

/**
 * Fibwatch is a multi-site network. Every site runs the same private API
 * (reverse engineered from the Fibwatch Android app, v2.0):
 *
 *   POST {domain}/api/v1.0/?type=app_feed       action=home|categories|search|list|video...
 *   POST {domain}/api/v1.0/?type=app_switchers  video_id=... (no action param)
 *
 * All requests are form-urlencoded POSTs with the User-Agent "FibwatchApp/2.0"
 * and must carry the per-site server_key. Playback urls are direct MKV/MP4 files
 * on b-cdn.net hosts; the main fibwatch CDN requires a fibwatch Referer.
 *
 * Every site answers on several mirror domains. Requests walk the mirror list
 * until one responds, and the mirror that answered last is tried first, so a
 * dead domain never breaks the extension. The network also publishes its live
 * domain + server_key list on GET {domain}/app-admin/api/config.php - that
 * config is re-pulled every 10 minutes and merged into the hardcoded fallbacks,
 * so new mirrors and keys are picked up without an extension update.
 */

/**
 * One site of the Fibwatch network. Mirrors are tried in order; the one that
 * answered last stays first while it keeps working.
 */
class FibSite(
    val id: String,
    /** host fragment that identifies this site inside the live config */
    val hostHint: String,
    /** hardcoded mirrors; the live config can add more at runtime */
    domains: List<String>,
    /** hardcoded server_key; refreshed from the live config */
    @Volatile var serverKey: String,
) {
    /** every known mirror of this site */
    @Volatile
    var domains: List<String> = domains.distinct()

    /** the mirror that answered last, tried first while it keeps working */
    @Volatile
    var activeDomain: String? = null

    /** active mirror first, then the remaining mirrors in their usual order. */
    fun domainOrder(): List<String> {
        val active = activeDomain
        return if (active != null && domains.contains(active)) {
            listOf(active) + domains.filter { it != active }
        } else {
            domains
        }
    }

    /**
     * Headers the app must send to load images of this site: the fibwatch
     * image CDN (xwerfv.b-cdn.net) answers 403 without a fibwatch Referer -
     * any mirror domain of the site is accepted. The fibdrama CDN and TMDB
     * ignore headers entirely, so one map fits every artwork source.
     */
    fun refererHeaders(): Map<String, String> =
        mapOf("Referer" to "${domainOrder().first()}/")
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class FeedItem(
    val id: Long? = null,
    @JsonProperty("video_id") val videoId: String? = null,
    val title: String? = null,
    val thumbnail: String? = null,
    val duration: String? = null,
    val views: Long? = null,
    val time: Long? = null,
    val quality: String? = null,
    val label: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class ListData(
    val items: List<FeedItem>? = null,
    val page: Int? = null,
    val pages: Int? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class Owner(
    val id: Long? = null,
    val name: String? = null,
    val avatar: String? = null,
    val verified: Int? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class VideoData(
    @JsonProperty("video_id") val videoId: String? = null,
    val id: Long? = null,
    val title: String? = null,
    val description: String? = null,
    val thumbnail: String? = null,
    val url: String? = null,
    @JsonProperty("download_url") val downloadUrl: String? = null,
    val subtitle: String? = null,
    val duration: String? = null,
    val views: Long? = null,
    val time: Long? = null,
    val likes: Long? = null,
    val size: Long? = null,
    val gate: String? = null,
    @JsonProperty("share_url") val shareUrl: String? = null,
    @JsonProperty("watch_url") val watchUrl: String? = null,
    val owner: Owner? = null,
    val related: List<FeedItem>? = null,
)

/** One entry of the episode / quality switcher. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class Switcher(
    val label: String? = null,
    @JsonProperty("video_id") val videoId: String? = null,
    val current: Boolean? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class SwitchersData(
    val episodes: List<Switcher>? = null,
    val qualities: List<Switcher>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class ListResponse(
    @JsonProperty("api_status") val apiStatus: String? = null,
    val data: ListData? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class VideoResponse(
    @JsonProperty("api_status") val apiStatus: String? = null,
    val data: VideoData? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class SwitchersResponse(
    @JsonProperty("api_status") val apiStatus: String? = null,
    val data: SwitchersData? = null,
)

/** Live config.php payload: the network's current domains and server keys. */
@JsonIgnoreProperties(ignoreUnknown = true)
private data class AppConfigResponse(
    val domains: AppConfigDomains? = null,
    val sections: List<AppConfigSection>? = null,
    @JsonProperty("site_keys") val siteKeys: List<AppConfigSiteKey>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class AppConfigDomains(
    val primary: String? = null,
    val backups: List<String>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class AppConfigSection(
    val name: String? = null,
    val mode: String? = null,
    val url: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class AppConfigSiteKey(
    val url: String? = null,
    val key: String? = null,
)

object FibwatchApi {
    /**
     * Main movie / series library. ".art" answers from every network so it goes
     * first; ".fit" / ".world" are mirrors and ".buzz" (the live primary) sits
     * behind a Cloudflare challenge on some networks, so it is the last resort.
     * The live config can append more mirrors at runtime.
     */
    val FIBWATCH = FibSite(
        id = "fibwatch",
        hostHint = "fibwatch",
        domains = listOf(
            "https://fibwatch.art",
            "https://fibwatch.fit",
            "https://fibwatch.world",
            "https://fibwatch.buzz",
        ),
        serverKey = "1312a113c58715637a94437389326a49",
    )

    /** The Drama site of the network (Korean / Chinese / Thai dramas with English subs). */
    val FIBDRAMA = FibSite(
        id = "fibdrama",
        hostHint = "fibdrama",
        domains = listOf("https://fibdrama.top"),
        serverKey = "6e7c1ada7819090554b42554d599080e",
    )

    val SITES = listOf(FIBWATCH, FIBDRAMA)

    /** The app's own User-Agent, accepted by every endpoint. */
    const val APP_UA = "FibwatchApp/2.0"

    /** Playback UA the app uses for ExoPlayer requests. */
    const val PLAYER_UA = "Mozilla/5.0 (Linux; Android) FibwatchApp/1.0"

    /**
     * The main fibwatch CDN (zertgb.b-cdn.net) answers 403 without a fibwatch
     * Referer; any mirror domain of the main site is accepted, other sites'
     * domains are not. Harmless on the CDNs that need no Referer at all.
     */
    val PLAY_REFERER: String
        get() = "${FIBWATCH.domainOrder().first()}/"

    /** Live domain + key list of the whole network. */
    private const val CONFIG_PATH = "/app-admin/api/config.php"

    /** How long one fetched config stays fresh. */
    private const val CONFIG_TTL_MS = 10 * 60 * 1000L

    @Volatile
    private var configFetchedAt = 0L

    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    fun siteById(id: String): FibSite = SITES.firstOrNull { it.id == id } ?: FIBWATCH

    /** "https://www.fibwatch.art/x" -> "fibwatch.art" (lowercase host only). */
    private fun hostOf(url: String): String =
        url.substringAfter("://", "").substringBefore('/').lowercase().removePrefix("www.")

    /**
     * Pulls the network's own config and merges new mirrors / server keys into
     * the sites. Runs at most once per TTL window; on any failure the previous
     * values stay untouched.
     */
    private suspend fun refreshConfig() {
        val now = System.currentTimeMillis()
        if (now - configFetchedAt < CONFIG_TTL_MS) return
        configFetchedAt = now
        runCatching {
            for (domain in FIBWATCH.domainOrder()) {
                val text = runCatching {
                    app.get("$domain$CONFIG_PATH", headers = mapOf("User-Agent" to APP_UA)).text
                }.getOrNull() ?: continue
                val cfg = runCatching { mapper.readValue<AppConfigResponse>(text) }.getOrNull() ?: continue

                // main site mirrors: keep the hardcoded order, append anything new
                val live = listOfNotNull(cfg.domains?.primary?.takeIf { it.startsWith("http") }) +
                    cfg.domains?.backups.orEmpty().filter { it.startsWith("http") }
                if (live.isNotEmpty()) FIBWATCH.domains = (FIBWATCH.domains + live).distinct()

                // fresh server keys and mirrors, matched by host
                for (entry in cfg.siteKeys.orEmpty()) {
                    val url = entry.url?.takeIf { it.startsWith("http") } ?: continue
                    val key = entry.key?.takeIf { it.isNotBlank() } ?: continue
                    val host = hostOf(url)
                    when {
                        host.contains(FIBDRAMA.hostHint) -> {
                            FIBDRAMA.serverKey = key
                            FIBDRAMA.domains = (FIBDRAMA.domains + url).distinct()
                        }
                        host.contains(FIBWATCH.hostHint) -> FIBWATCH.serverKey = key
                    }
                }
                // native sections can announce api mirrors as well (tab/browser ones never are)
                for (section in cfg.sections.orEmpty()) {
                    if (section.mode != "native") continue
                    val url = section.url?.takeIf { it.startsWith("http") } ?: continue
                    val host = hostOf(url)
                    when {
                        host.contains(FIBDRAMA.hostHint) ->
                            FIBDRAMA.domains = (FIBDRAMA.domains + url).distinct()
                        host.contains(FIBWATCH.hostHint) ->
                            FIBWATCH.domains = (FIBWATCH.domains + url).distinct()
                    }
                }
                FIBWATCH.activeDomain = domain // this mirror just answered
                break
            }
        }
    }

    /** form-urlencoded POST with mirror fallback; the server_key rides on every call. */
    private suspend fun postForm(site: FibSite, type: String, params: Map<String, String>): String {
        refreshConfig()
        val body = (params + ("server_key" to site.serverKey))
            .map { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
            }
            .joinToString("&")
        val headers = mapOf(
            "User-Agent" to APP_UA,
            "Accept" to "*/*",
        )
        val mediaType = "application/x-www-form-urlencoded".toMediaType()
        var lastError: Exception? = null
        for (domain in site.domainOrder()) {
            try {
                val text = app.post(
                    "$domain/api/v1.0/?type=$type",
                    headers = headers,
                    requestBody = body.toRequestBody(mediaType),
                ).text
                site.activeDomain = domain
                return text
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("no mirror of ${site.id} answered")
    }

    /** action=list&kind=category - one category page of one site. */
    suspend fun listCategory(site: FibSite, category: String, page: Int): ListData? {
        val text = postForm(
            site, "app_feed", mapOf(
                "action" to "list",
                "kind" to "category",
                "period" to "all_time",
                "category" to category,
                "page" to page.toString(),
            )
        )
        return runCatching { mapper.readValue<ListResponse>(text).data }.getOrNull()
    }

    /** action=search - keyword search ("|" means OR on the server side). */
    suspend fun search(site: FibSite, keyword: String, page: Int): ListData? {
        val text = postForm(
            site, "app_feed", mapOf(
                "action" to "search",
                "keyword" to keyword,
                "page" to page.toString(),
            )
        )
        return runCatching { mapper.readValue<ListResponse>(text).data }.getOrNull()
    }

    /** action=video - details + the direct file url of one video_id. */
    suspend fun video(site: FibSite, videoId: String): VideoData? {
        val text = postForm(
            site, "app_feed", mapOf(
                "action" to "video",
                "video_id" to videoId,
            )
        )
        return runCatching { mapper.readValue<VideoResponse>(text).data }.getOrNull()
    }

    /** type=app_switchers (no action param) - episode and quality switchers of one video_id. */
    suspend fun switchers(site: FibSite, videoId: String): SwitchersData? {
        val text = postForm(
            site, "app_switchers", mapOf(
                "video_id" to videoId,
            )
        )
        return runCatching { mapper.readValue<SwitchersResponse>(text).data }.getOrNull()
    }
}
