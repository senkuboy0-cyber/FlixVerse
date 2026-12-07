package com.storytv

import com.fasterxml.jackson.annotation.JsonIgnoreProperties

// ===================== API responses =====================

@JsonIgnoreProperties(ignoreUnknown = true)
data class ApiResponse<T>(
    val code: Int? = null,
    val message: String? = null,
    val success: Boolean? = null,
    val data: T? = null
)

/** userservice/v1/languages */
@JsonIgnoreProperties(ignoreUnknown = true)
data class LanguageListData(
    val languages: List<LanguageItem>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class LanguageItem(
    val langId: Int? = null,
    val title: String? = null,
    val thumbnailUrl: String? = null,
    val isPreSelected: Boolean? = null
)

/** One show card; the shape of `content` items on every list endpoint. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class ShowDto(
    val id: String? = null,
    val title: String? = null,
    val imageUrl: String? = null,
    val metadata: ShowMetadata? = null,
    val watchInfo: WatchInfo? = null,
    val numOfEpisodes: Int? = null,
    val epUrl: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class ShowMetadata(
    val genre: String? = null,
    val tags: List<String>? = null,
    val isOriginal: Boolean? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class WatchInfo(
    val totalEpisodes: String? = null,
    val watchedEpisodes: String? = null,
    val vc: String? = null
)

/** feedservice/v1/shows/{section} */
@JsonIgnoreProperties(ignoreUnknown = true)
data class ShowsPageData(
    val content: List<ShowDto>? = null,
    val number: Int? = null,
    val size: Int? = null,
    val first: Boolean? = null,
    val last: Boolean? = null,
    val totalElements: Int? = null,
    val totalPages: Int? = null
)

/** searchservice/v1/search/{query} */
@JsonIgnoreProperties(ignoreUnknown = true)
data class SearchData(
    val content: List<ShowDto>? = null,
    val prevSearch: String? = null,
    val suggestedSearch: List<String>? = null,
    val recommendedSection: String? = null,
    val first: Boolean? = null,
    val last: Boolean? = null,
    val totalElements: Int? = null,
    val totalPages: Int? = null
)

/** feedservice/v1/showInfo/{id} */
@JsonIgnoreProperties(ignoreUnknown = true)
data class ShowInfoData(
    val id: String? = null,
    val title: String? = null,
    val imageUrl: String? = null,
    val metadata: ShowMetadata? = null,
    val watchInfo: WatchInfo? = null,
    val numOfEpisodes: Int? = null,
    val epUrl: String? = null
)

/** feedservice/v1/episode/list/{showId} */
@JsonIgnoreProperties(ignoreUnknown = true)
data class EpisodeListData(
    val showTitle: String? = null,
    val showId: String? = null,
    val genre: String? = null,
    val epCount: Int? = null,
    val nextShowId: String? = null,
    val nextShowTitle: String? = null,
    val data: List<EpisodeIndex>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class EpisodeIndex(
    val index: Int? = null,
    val epTitle: String? = null,
    val lock: Boolean? = null,
    val type: String? = null,
    val isWtch: Boolean? = null
)

/** feedservice/v1/episode/metadata/{showId}?cursor=N&dir=next|prev */
@JsonIgnoreProperties(ignoreUnknown = true)
data class EpisodeWindowData(
    val content: List<EpisodeContent>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class EpisodeContent(
    val index: Int? = null,
    val type: String? = null,
    val contentId: String? = null,
    val epsUrl: String? = null,
    val epsTitle: String? = null,
    val subTxt: String? = null,
    val thumb: String? = null,
    val lkCnt: Any? = null,
    val lkd: Any? = null
)

// ===================== HLS helpers =====================

object StoryTvHls {
    private val streamInfRegex = Regex("""#EXT-X-STREAM-INF:(.*)""")
    private val resolutionRegex = Regex("""RESOLUTION=(\d+)x(\d+)""")

    /**
     * Best variant quality of the master playlist, or null when it has none.
     * Episodes are vertical videos (RESOLUTION=720x1280), so the smaller
     * dimension is the quality.
     */
    fun topResolution(masterText: String): Int? =
        streamInfRegex.findAll(masterText)
            .mapNotNull { m ->
                resolutionRegex.find(m.value)?.let { r ->
                    val w = r.groupValues[1].toIntOrNull()
                    val h = r.groupValues[2].toIntOrNull()
                    if (w != null && h != null) minOf(w, h) else null
                }
            }
            .maxOrNull()

    fun looksLikePlaylist(text: String): Boolean =
        text.isNotBlank() && !text.trimStart().startsWith("<")
}
