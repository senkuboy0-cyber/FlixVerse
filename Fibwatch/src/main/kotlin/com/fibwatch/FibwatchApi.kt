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
 *   POST {domain}/api/v1.0/?type=app_feed       action=home|categories|search|list|video|...
 *   POST {domain}/api/v1.0/?type=app_switchers  video_id=... (no action param)
 *
 * All requests are form-urlencoded POSTs with the User-Agent "FibwatchApp/2.0"
 * and must carry the per-site server_key. Playback urls are direct MKV/MP4 files
 * on b-cdn.net hosts; the main fibwatch CDN requires "Referer: https://fibwatch.art/".
 *
 * Live tested 2026-12-26 against fibwatch.art and fibdrama.top.
 */

/** One site of the Fibwatch network with its own domain and server_key. */
data class FibSite(
    val id: String,
    val domain: String,
    val serverKey: String,
)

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

object FibwatchApi {
    /** Main movie / series library. ".art" works from datacenter IPs; ".fit" / ".world" are backups. */
    val FIBWATCH = FibSite("fibwatch", "https://fibwatch.art", "1312a113c58715637a94437389326a49")

    /** The Drama site of the network (Korean / Chinese / Thai dramas with English subs). */
    val FIBDRAMA = FibSite("fibdrama", "https://fibdrama.top", "6e7c1ada7819090554b42554d599080e")

    val SITES = listOf(FIBWATCH, FIBDRAMA)

    /** The app's own User-Agent, accepted by every endpoint. */
    const val APP_UA = "FibwatchApp/2.0"

    /** Playback UA the app uses for ExoPlayer requests. */
    const val PLAYER_UA = "Mozilla/5.0 (Linux; Android) FibwatchApp/1.0"

    /** The main fibwatch CDN (zertgb.b-cdn.net) answers 403 without this referer; it is harmless elsewhere. */
    const val PLAY_REFERER = "https://fibwatch.art/"

    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    fun siteById(id: String): FibSite = SITES.firstOrNull { it.id == id } ?: FIBWATCH

    /** form-urlencoded POST; the server_key is appended to every call. */
    private suspend fun postForm(site: FibSite, type: String, params: Map<String, String>): String {
        val body = (params + ("server_key" to site.serverKey))
            .map { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
            }
            .joinToString("&")
        return app.post(
            "${site.domain}/api/v1.0/?type=$type",
            headers = mapOf(
                "User-Agent" to APP_UA,
                "Accept" to "*/*",
            ),
            requestBody = body.toRequestBody("application/x-www-form-urlencoded".toMediaType()),
        ).text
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
