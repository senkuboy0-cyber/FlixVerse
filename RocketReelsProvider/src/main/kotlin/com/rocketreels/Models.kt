package com.rocketreels

import com.fasterxml.jackson.annotation.JsonIgnoreProperties

// ===================== API responses =====================

@JsonIgnoreProperties(ignoreUnknown = true)
data class LoginResponse(
    val success: Boolean? = null,
    val data: LoginData? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class LoginData(
    val token: String? = null,
    val userId: String? = null,
    val isNew: Boolean? = null
)

/** /content/homeLayout */
@JsonIgnoreProperties(ignoreUnknown = true)
data class HomeLayoutResponse(
    val data: HomeLayoutData? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class HomeLayoutData(
    val sections: List<HomeSection>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class HomeSection(
    val id: String? = null,
    val title: String? = null,
    val type: String? = null,
    val source: String? = null,
    val endpoint: String? = null,
    val method: String? = null,
    val query: Map<String, Any?>? = null
)

/** Shared shape of the list-type endpoints (contentList / result). */
@JsonIgnoreProperties(ignoreUnknown = true)
data class ContentListResponse(
    val data: ContentListData? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class ContentListData(
    val result: List<ContentItem>? = null,
    val contentList: List<ContentItem>? = null,
    val trailers: List<ContentItem>? = null,
    val hasNext: Boolean? = null,
    val currentPage: Int? = null,
    val totalCount: Int? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class ContentItem(
    val _id: String? = null,
    val title: String? = null,
    val type: String? = null,
    val description: String? = null,
    val posterImage: String? = null,
    val backdropImage: String? = null,
    val releasingDate: String? = null,
    val maturityRating: String? = null,
    val maturityAge: String? = null,
    val favourites: Int? = null,
    val views: Any? = null,
    val avgRating: Any? = null,
    val totalRatings: Int? = null,
    val genres: List<Genre>? = null,
    val casts: List<Cast>? = null,
    val directors: List<NameRef>? = null,
    val languages: List<LabelValue>? = null,
    val trailerUrl: TrailerUrl? = null,
    val episodes: List<EpisodeItem>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class Genre(
    val _id: String? = null,
    val name: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class Cast(
    val reelName: String? = null,
    val realName: NameRef? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NameRef(
    val _id: String? = null,
    val name: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class LabelValue(
    val label: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TrailerUrl(
    val video: String? = null,
    val media: TrailerMedia? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TrailerMedia(
    val video_urls: Map<String, String>? = null
)

/** /content/genre/list */
@JsonIgnoreProperties(ignoreUnknown = true)
data class GenreListEnvelope(
    val data: List<Genre>? = null
)

/** /content/details/{id} */
@JsonIgnoreProperties(ignoreUnknown = true)
data class DetailsResponse(
    val data: ContentItem? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class EpisodeItem(
    val _id: String? = null,
    val title: String? = null,
    val episodeNo: Int? = null,
    val videoUrl: String? = null,
    val thumbnail: String? = null
)
