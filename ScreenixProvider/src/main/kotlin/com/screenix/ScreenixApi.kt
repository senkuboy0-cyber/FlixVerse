package com.screenix

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.app
import java.net.URLEncoder

/**
 * Screenix (ottbangla.top) mobile API client.
 *
 * The base path, the versioned segment and the API-KEY header value were extracted
 * from the Screenix Android app (AppConfig.API_SERVER_URL + "/v130/" and the API key
 * constant). Every endpoint answers with plain JSON, either a list or a single object.
 * Pagination style: every list endpoint takes a `page` query parameter and returns an
 * empty array once the last page is reached, so scrolling works with page increments.
 */
object ScreenixApi {
    const val SITE = "https://ottbangla.top"
    private const val API = "$SITE/rest-api/v130/"
    private const val API_KEY = "ott5\$%\$ff-*)( piry ."

    private val mapper = jacksonObjectMapper()

    private val headers = mapOf(
        "API-KEY" to API_KEY,
        "User-Agent" to "okhttp/4.9.0",
        "Accept" to "application/json",
    )

    private suspend fun get(path: String): JsonNode? = runCatching {
        val res = app.get(API + path, headers = headers)
        if (res.code != 200) return@runCatching null
        mapper.readTree(res.text)
    }.getOrNull()

    suspend fun movies(page: Int): List<JsonNode>? =
        get("movies?page=$page")?.toList()

    suspend fun tvseries(page: Int): List<JsonNode>? =
        get("tvseries?page=$page")?.toList()

    suspend fun byGenre(genreId: String, page: Int): List<JsonNode>? =
        get("content_by_genre_id?id=$genreId&page=$page")?.toList()

    /** Returns an object with the "movie", "tvseries" and "tv_channels" arrays. */
    suspend fun search(query: String, page: Int): JsonNode? =
        get("search?q=${URLEncoder.encode(query, "UTF-8")}&page=$page&type=movieserieslive")

    /** type is "movie" or "tvseries"; returns the full single details object. */
    suspend fun singleDetails(type: String, id: String): JsonNode? =
        get("single_details?type=$type&id=$id")
}
