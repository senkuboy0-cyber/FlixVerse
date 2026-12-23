package com.hdmovie2

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.app

/**
 * TMDB for HDMovie2 (same matching rules as the Castle / 4K-HDHub extensions):
 *
 * 1. Search with the year first (primary_release_year / first_air_date_year),
 *    then again with the name only when the year search comes back empty.
 * 2. Name filter (mandatory): only results whose title / original title is an
 *    exact match (case-insensitive) survive. A year match never overrides a
 *    name mismatch.
 * 3. Final pick among the exact-name results, in this order:
 *      a. exact year match
 *      b. otherwise ±1 year
 *      c. otherwise the single exact-name result (year ignored)
 *      d. otherwise nothing is taken from TMDB.
 *
 * Artwork language order:
 *      backdrop: no language (null) -> en -> hi -> bn -> any
 *      logo:     en -> no language (null) -> hi -> bn -> any (never svg)
 * Episodes: TMDB title, description, still (thumbnail) and air date per
 * season/episode of the site page.
 */
object HdmTmdb {
    private const val API = "https://api.themoviedb.org/3"
    private const val KEY = "1865f43a0549ca50d341dd9ab8b29f49"
    private const val IMG = "https://image.tmdb.org/t/p/original"

    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    data class TmdbArtwork(val id: Int?, val backdrop: String?, val logo: String?)

    /** normalized name for comparison */
    private fun norm(s: String?) = s?.trim()?.replace(Regex("\\s+"), " ")?.lowercase()

    private fun TmdbSearchItem.year(): Int? =
        (releaseDate ?: firstAirDate)?.take(4)?.toIntOrNull()

    private fun TmdbSearchItem.sameName(query: String): Boolean {
        val q = norm(query)
        return listOf(title, name, originalTitle, originalName).any { norm(it) == q }
    }

    private suspend inline fun <reified T> getJson(url: String): T =
        mapper.readValue(app.get(url).text)

    suspend fun artwork(title: String, year: Int?, isMovie: Boolean): TmdbArtwork {
        val kind = if (isMovie) "movie" else "tv"
        return try {
            if (title.isBlank()) return TmdbArtwork(null, null, null)
            val query = java.net.URLEncoder.encode(title, "UTF-8")

            suspend fun exactResults(extra: String) = getJson<TmdbSearchResponse>(
                "$API/search/$kind?api_key=$KEY&query=$query$extra"
            ).results.orEmpty().filter { it.id != null && it.sameName(title) }

            // step 1: name + year, then name only
            val yearParam = if (isMovie) "primary_release_year" else "first_air_date_year"
            val exact = (year?.let { exactResults("&$yearParam=$it") }.orEmpty())
                .ifEmpty { exactResults("") }
            if (exact.isEmpty()) return TmdbArtwork(null, null, null)

            // step 3: exact year -> +-1 year -> single exact-name result
            val match = year?.let { y ->
                exact.firstOrNull { it.year() == y }
                    ?: exact.firstOrNull { it.year()?.let { r -> kotlin.math.abs(r - y) <= 1 } == true }
            } ?: exact.singleOrNull() ?: return TmdbArtwork(null, null, null)

            val images = getJson<TmdbImagesResponse>("$API/$kind/${match.id}/images?api_key=$KEY")
            fun TmdbImageItem.isSvg() = filePath?.endsWith(".svg", ignoreCase = true) == true
            fun pick(list: List<TmdbImageItem>?, order: List<String?>): String? {
                val items = list?.filter { !it.filePath.isNullOrBlank() && !it.isSvg() }.orEmpty()
                return (order.firstNotNullOfOrNull { l -> items.firstOrNull { it.iso6391 == l } }
                    ?: items.firstOrNull())?.filePath?.let { "$IMG$it" }
            }
            TmdbArtwork(
                match.id,
                pick(images.backdrops, listOf(null, "en", "hi", "bn")),
                pick(images.logos, listOf("en", null, "hi", "bn"))
            )
        } catch (_: Exception) {
            TmdbArtwork(null, null, null)
        }
    }

    private fun TmdbEpisode.meta() = HdmEpisodeMeta(
        name?.trim()?.ifBlank { null },
        overview?.trim()?.ifBlank { null },
        stillPath?.takeIf { it.isNotBlank() }?.let { "$IMG$it" },
        airDate?.takeIf { it.isNotBlank() }
    )

    /** Episode title / description / thumbnail / air date keyed by site episode number. */
    suspend fun episodes(
        tvId: Int,
        season: Int,
        siteEpisodes: List<Int>
    ): Map<Int, HdmEpisodeMeta> {
        if (siteEpisodes.isEmpty()) return emptyMap()
        return try {
            val json = getJson<TmdbSeason>("$API/tv/$tvId/season/$season?api_key=$KEY")
            json.episodes.orEmpty()
                .mapNotNull { ep -> ep.episodeNumber?.let { it to ep.meta() } }
                .toMap()
        } catch (_: Exception) {
            emptyMap()
        }
    }
}
