package com.einthusan

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.app

// ===================== TMDB models =====================

data class TmdbSearchResponse(val results: List<TmdbSearchItem>? = null)

data class TmdbSearchItem(
    val id: Int? = null,
    val title: String? = null,
    val name: String? = null,
    @JsonProperty("original_title") val originalTitle: String? = null,
    @JsonProperty("original_name") val originalName: String? = null,
    @JsonProperty("release_date") val releaseDate: String? = null,
    @JsonProperty("first_air_date") val firstAirDate: String? = null,
)

data class TmdbImagesResponse(
    val logos: List<TmdbImageItem>? = null,
    val backdrops: List<TmdbImageItem>? = null,
)

data class TmdbImageItem(
    @JsonProperty("file_path") val filePath: String? = null,
    @JsonProperty("iso_639_1") val iso6391: String? = null,
)

data class TmdbArtwork(val id: Int?, val backdrop: String?, val logo: String?)

/**
 * TMDB for Einthusan (movies only), same rules as the Castle extension:
 * - The cleaned title is used for the search only; the app keeps the site title untouched.
 * - Search with the year first (primary_release_year), then by name only.
 * - Only results whose name is exactly the cleaned title (case ignored) are accepted;
 *   a year match never rescues a name mismatch.
 * - Among the exact-name results pick by year: exact -> within one year ->
 *   if there is only one exact-name result take it even when the year does not fit ->
 *   otherwise take nothing from TMDB.
 * - Backdrop language order: no language, en, hi, bn, then any. Logo: en, no language, hi, bn, then any.
 */
object EinthusanTmdb {
    private const val API = "https://api.themoviedb.org/3"
    private const val KEY = "1865f43a0549ca50d341dd9ab8b29f49"
    private const val IMG = "https://image.tmdb.org/t/p/original"

    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    private fun norm(s: String?) = s?.trim()?.replace(Regex("\\s+"), " ")?.lowercase()

    private fun TmdbSearchItem.year(): Int? = (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull()

    private fun TmdbSearchItem.sameName(title: String): Boolean {
        val t = norm(title)
        return listOf(this.title, name, originalTitle, originalName).any { norm(it) == t }
    }

    /**
     * Title used for the TMDB search only. Site examples this must handle:
     *  "Adhikar (1939) (1939)"   -> "Adhikar"        (duplicated year)
     *  "Love Birds (Hindi)"      -> "Love Birds"     (language tag inside parentheses)
     *  "Saheb Biwi Aur Gangster " -> trimmed spaces
     *  "1920: Evil Returns"      -> kept as is
     */
    private fun searchTitle(title: String): String =
        title.replace(Regex("\\([^)]*\\)|\\[[^\\]]*\\]"), " ").replace(Regex("\\s+"), " ").trim()
            .ifEmpty { title.trim() }

    private suspend inline fun <reified T> getJson(url: String): T = mapper.readValue(app.get(url).text)

    suspend fun artwork(originalTitle: String, year: Int?): TmdbArtwork {
        val title = searchTitle(originalTitle)
        return try {
            val query = java.net.URLEncoder.encode(title, "UTF-8")
            suspend fun exactResults(extra: String) = getJson<TmdbSearchResponse>(
                "$API/search/movie?api_key=$KEY&query=$query$extra"
            ).results.orEmpty().filter { it.id != null && it.sameName(title) }

            // 1. Search with the year first, then without it.
            val exact = (year?.let { exactResults("&primary_release_year=$it") }.orEmpty())
                .ifEmpty { exactResults("") }
            if (exact.isEmpty()) return TmdbArtwork(null, null, null)

            // 2. Name filter (mandatory, applied above). 3. Final pick by year.
            val match = year?.let { y ->
                exact.firstOrNull { it.year() == y }
                    ?: exact.firstOrNull { it.year()?.let { r -> kotlin.math.abs(r - y) <= 1 } == true }
            // 3c. A single exact-name result wins even when the year does not match.
            } ?: exact.singleOrNull() ?: return TmdbArtwork(null, null, null)

            val images = getJson<TmdbImagesResponse>("$API/movie/${match.id}/images?api_key=$KEY")
            fun TmdbImageItem.isSvg() = filePath?.endsWith(".svg", ignoreCase = true) == true
            fun pick(list: List<TmdbImageItem>?, order: List<String?>): String? {
                val items = list?.filter { !it.filePath.isNullOrBlank() && !it.isSvg() }.orEmpty()
                return (order.firstNotNullOfOrNull { l -> items.firstOrNull { it.iso6391 == l } } ?: items.firstOrNull())
                    ?.filePath?.let { "$IMG$it" }
            }
            TmdbArtwork(
                match.id,
                // Backdrop: no language -> en -> hi -> bn -> any
                pick(images.backdrops, listOf(null, "en", "hi", "bn")),
                // Logo: en -> no language -> hi -> bn -> any
                pick(images.logos, listOf("en", null, "hi", "bn"))
            )
        } catch (e: Exception) {
            TmdbArtwork(null, null, null)
        }
    }
}
