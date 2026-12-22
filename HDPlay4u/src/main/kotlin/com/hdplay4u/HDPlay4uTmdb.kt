package com.hdplay4u

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.amap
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

/** What TMDB adds to the details page: backdrop and logo. */
data class TmdbArtwork(val id: Int?, val backdrop: String?, val logo: String?)

/**
 * TMDB for HDPlay4u.
 *
 * - The site already carries a TMDB id on every details page (movie.tmdb_id / item.tmdb_id).
 *   When it is known, the id is used directly and no search happens.
 * - Only when the id is missing does the fallback search run, with these rules:
 *   1. Search with the year first (primary_release_year / first_air_date_year),
 *      then without the year if nothing came back.
 *   2. Keep only results whose name matches the title exactly (case ignored);
 *      a year match alone is never accepted.
 *   3. Pick from the exact-name results in this order:
 *      exact year -> within +/- 1 year -> a single exact-name result -> nothing.
 * - Title cleaning is only for the TMDB search query; the app always shows the
 *   full site title. Stripped: "*V3Cam" / "*HDCam" style markers, "(...)" and "[...]" parts.
 * - Backdrop language order: no language -> en -> hi -> bn -> any. Logo: en -> no language -> hi -> bn -> any.
 *   SVG logos are never used.
 */
object HDPlay4uTmdb {
    private const val API = "https://api.themoviedb.org/3"
    private const val KEY = "1865f43a0549ca50d341dd9ab8b29f49"
    private const val IMG = "https://image.tmdb.org/t/p/original"

    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    private fun norm(s: String?): String? = s?.trim()?.replace(Regex("\\s+"), " ")?.lowercase()

    private fun TmdbSearchItem.year(): Int? = (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull()

    private fun TmdbSearchItem.sameName(title: String): Boolean {
        val t = norm(title)
        return listOf(this.title, name, originalTitle, originalName).any { norm(it) == t }
    }

    /** Clean a site title for the TMDB query only. The app title stays untouched. */
    fun searchTitle(title: String): String =
        title
            .replace(Regex("\\s*\\*\\S+"), " ")                       // *V3Cam / *HDCam markers
            .replace(Regex("\\([^)]*\\)|\\[[^\\]]*\\]"), " ")         // (2026), [Hindi], ...
            .replace(Regex("\\s+"), " ")
            .trim()
            .ifEmpty { title }

    private suspend inline fun <reified T> getJson(url: String): T = mapper.readValue(app.get(url).text)

    private suspend fun images(kind: String, tmdbId: Int): TmdbArtwork? = try {
        val images = getJson<TmdbImagesResponse>("$API/$kind/$tmdbId/images?api_key=$KEY")
        fun TmdbImageItem.isSvg() = filePath?.endsWith(".svg", ignoreCase = true) == true
        fun pick(list: List<TmdbImageItem>?, order: List<String?>): String? {
            val items = list?.filter { !it.filePath.isNullOrBlank() && !it.isSvg() }.orEmpty()
            return (order.firstNotNullOfOrNull { l -> items.firstOrNull { it.iso6391 == l } } ?: items.firstOrNull())
                ?.filePath?.let { "$IMG$it" }
        }
        TmdbArtwork(
            tmdbId,
            pick(images.backdrops, listOf(null, "en", "hi", "bn")),
            pick(images.logos, listOf("en", null, "hi", "bn"))
        )
    } catch (_: Exception) {
        null
    }

    suspend fun artwork(tmdbId: Int?, originalTitle: String, year: Int?, isMovie: Boolean): TmdbArtwork {
        // Known TMDB id: use it directly, never search.
        if (tmdbId != null && tmdbId > 0) {
            return images(if (isMovie) "movie" else "tv", tmdbId) ?: TmdbArtwork(tmdbId, null, null)
        }

        // Fallback search.
        val kind = if (isMovie) "movie" else "tv"
        val title = searchTitle(originalTitle)
        return try {
            val query = java.net.URLEncoder.encode(title, "UTF-8")
            suspend fun exactResults(extra: String) = getJson<TmdbSearchResponse>(
                "$API/search/$kind?api_key=$KEY&query=$query$extra"
            ).results.orEmpty().filter { it.id != null && it.sameName(title) }
            val yearParam = if (isMovie) "primary_release_year" else "first_air_date_year"
            val exact = (year?.let { exactResults("&$yearParam=$it") }.orEmpty())
                .ifEmpty { exactResults("") }
            if (exact.isEmpty()) return TmdbArtwork(null, null, null)

            val match = year?.let { y ->
                exact.firstOrNull { it.year() == y }
                    ?: exact.firstOrNull { it.year()?.let { r -> kotlin.math.abs(r - y) <= 1 } == true }
            } ?: exact.singleOrNull() ?: return TmdbArtwork(null, null, null)

            images(kind, match.id!!) ?: TmdbArtwork(match.id, null, null)
        } catch (_: Exception) {
            TmdbArtwork(null, null, null)
        }
    }

    /**
     * Read one node of the site JSON-LD graph (for example "TVSeries" or "Movie").
     * Used as a fallback for the series year / poster when __PA_PLAY__ has no data.
     */
    fun jsonLdNode(html: String, type: String): JsonNode? = try {
        val regex = Regex("<script type=\"application/ld\\+json\">(.*?)</script>", RegexOption.DOT_MATCHES_ALL)
        for (match in regex.findAll(html)) {
            val root = mapper.readTree(match.groupValues[1])
            val graph = root.get("@graph") ?: root
            val nodes = if (graph.isArray) graph else mapper.createArrayNode().add(graph)
            for (node in nodes) {
                if (node.get("@type")?.asText() == type) return node
            }
        }
        null
    } catch (_: Exception) {
        null
    }
}
