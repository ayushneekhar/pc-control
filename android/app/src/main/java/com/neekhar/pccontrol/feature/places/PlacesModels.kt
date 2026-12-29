package com.neekhar.pccontrol.feature.places

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.net.URLEncoder

@Serializable
enum class PlaceStatus(val wire: String, val label: String) {
    @SerialName("want_to_go") Wanted("want_to_go", "Want to go"),
    @SerialName("visited") Visited("visited", "Visited"),
}

@Serializable
enum class Verdict(val label: String) {
    @SerialName("loved") Loved("Loved"),
    @SerialName("good") Good("Good"),
    @SerialName("meh") Meh("Meh"),
    @SerialName("skip") Skip("Skip"),
}

@Serializable
data class PlaceItem(
    val id: Long,
    val name: String,
    val verdict: Verdict? = null,
    val note: String? = null,
    @SerialName("added_by") val addedBy: String,
    @SerialName("added_by_name") val addedByName: String,
    val position: Int,
    @SerialName("created_at") val createdAt: Long,
    @SerialName("updated_at") val updatedAt: Long,
)

/** A comment on anything in the scrapbook. */
@Serializable
data class Comment(
    val id: Long,
    val body: String,
    @SerialName("added_by") val addedBy: String,
    @SerialName("added_by_name") val addedByName: String,
    @SerialName("created_at") val createdAt: Long,
)

@Serializable
data class CommentRequest(val body: String)

@Serializable
data class Place(
    override val id: Long,
    val name: String,
    val status: PlaceStatus,
    val category: String,
    @SerialName("category_label") val categoryLabel: String,
    val area: String? = null,
    val city: String,
    @SerialName("maps_url") val mapsUrl: String? = null,
    @SerialName("instagram_url") val instagramUrl: String? = null,
    @SerialName("thumbnail_url") val thumbnailUrl: String? = null,
    val thumbnail: String? = null,
    val notes: String? = null,
    val lat: Double? = null,
    val lng: Double? = null,
    @SerialName("rating_ayush") val ratingAyush: Int? = null,
    @SerialName("rating_amrita") val ratingAmrita: Int? = null,
    @SerialName("rating_avg") val ratingAvg: Double? = null,
    @SerialName("added_by") val addedBy: String,
    @SerialName("added_by_name") val addedByName: String,
    @SerialName("visited_at") val visitedAt: String? = null,
    @SerialName("created_at") val createdAt: Long,
    @SerialName("updated_at") val updatedAt: Long,
    val items: List<PlaceItem> = emptyList(),
    override val pinned: Boolean = false,
    @SerialName("board_x") override val boardX: Float? = null,
    @SerialName("board_y") override val boardY: Float? = null,
    val comments: List<Comment> = emptyList(),
    val photos: List<PlacePhoto> = emptyList(),
    @SerialName("best_dish") val bestDish: String? = null,
    @SerialName("cover_url") val coverUrl: String? = null,
    @SerialName("cover_thumb_url") val coverThumbUrl: String? = null,
) : BoardCard {
    override val lattice get() = when {
        status == PlaceStatus.Wanted -> Lattice.Ticket
        picture(thumb = true) != null -> Lattice.Polaroid
        else -> Lattice.Keepsake
    }

    /** The category worth showing: "Other" says nothing. */
    val kindLabel get() = categoryLabel.takeUnless { category == OTHER_CATEGORY }

    val coverPhoto get() = photos.firstOrNull { it.isCover } ?: photos.firstOrNull()

    fun picture(thumb: Boolean): String? {
        coverPhoto?.let { return if (thumb) it.thumbUrl else it.url }
        return (if (thumb) coverThumbUrl else coverUrl) ?: thumbnail ?: thumbnailUrl
    }

    fun rating(amrita: Boolean) = if (amrita) ratingAmrita else ratingAyush

    fun withRating(amrita: Boolean, stars: Int?): Place {
        val other = rating(!amrita)
        val average = if (stars != null && other != null) (stars + other) / 2.0 else null
        return if (amrita) copy(ratingAmrita = stars, ratingAvg = average)
        else copy(ratingAyush = stars, ratingAvg = average)
    }

    fun mapsLink(): String {
        val query = if (lat != null && lng != null) "$lat,$lng" else listOfNotNull(name, area, city).joinToString(", ")
        return mapsUrl ?: "https://www.google.com/maps/search/?api=1&query=${encode(query)}"
    }
}

@Serializable
data class PlacesResponse(val places: List<Place>, val meta: PlacesMeta)

@Serializable
data class PlacesMeta(
    val areas: List<String>,
    val cities: List<String>,
    val categories: List<PlaceCategory>,
    val people: List<PlacePerson>,
    val counts: PlaceCounts,
)

@Serializable
data class PlaceCategory(val id: String, val label: String, val count: Int = 0)

@Serializable
data class PlacePerson(val id: String, val name: String)

@Serializable
data class PlaceCounts(
    val all: Int,
    @SerialName("want_to_go") val wantToGo: Int,
    val visited: Int,
    val ayush: Int,
    val amrita: Int,
    val total: Int,
    val pinned: Int = 0,
    val photos: Int = 0,
)

@Serializable
data class PlaceResponse(
    val place: Place,
    val ok: Boolean = true,
    val item: PlaceItem? = null,
    val deleted: Long? = null,
    val who: String? = null,
    val rating: Int? = null,
)

@Serializable
data class DeletePlaceResponse(val ok: Boolean, val deleted: Long)

// Both fields are required, including for a reset. Ordinary edits never include them.
@Serializable
data class PlacePatch(
    @SerialName("board_x") val boardX: Float?,
    @SerialName("board_y") val boardY: Float?,
) {
    init {
        require((boardX == null && boardY == null) ||
            (boardX != null && boardY != null && boardX in -BOARD_LIMIT..BOARD_LIMIT && boardY in -BOARD_LIMIT..BOARD_LIMIT))
    }
}

// Shared by create and partial updates. Null fields are omitted by PcApiClient.
// Empty strings clear optional text fields without updating unrelated fields.
@Serializable
data class PlaceRequest(
    val name: String? = null,
    val status: PlaceStatus? = null,
    val category: String? = null,
    val area: String? = null,
    val city: String? = null,
    @SerialName("maps_url") val mapsUrl: String? = null,
    @SerialName("instagram_url") val instagramUrl: String? = null,
    @SerialName("thumbnail_url") val thumbnailUrl: String? = null,
    val notes: String? = null,
    val lat: Double? = null,
    val lng: Double? = null,
    @SerialName("visited_at") val visitedAt: String? = null,
    @SerialName("added_by") val addedBy: String? = null,
    val rating: Int? = null,
    @SerialName("rating_ayush") val ratingAyush: Int? = null,
    @SerialName("rating_amrita") val ratingAmrita: Int? = null,
    val items: List<PlaceItemRequest>? = null,
    val pinned: Boolean? = null,
)

@Serializable
data class PlaceItemRequest(val name: String? = null, val verdict: Verdict? = null, val note: String? = null)

@Serializable
data class RateRequest(val rating: Int?, val who: String? = null)

@Serializable
data class ResolveUrlRequest(val url: String)

@Serializable
data class ResolveUrlResponse(
    val ok: Boolean,
    val source: String,
    val url: String,
    @SerialName("resolved_url") val resolvedUrl: String,
    val fetched: Boolean,
    val suggestion: PlaceSuggestion,
    val preview: PlacePreview,
    val warnings: List<String> = emptyList(),
)

@Serializable
data class PlaceSuggestion(
    val name: String? = null,
    val area: String? = null,
    val city: String = "Bengaluru",
    val category: String? = null,
    @SerialName("maps_url") val mapsUrl: String? = null,
    @SerialName("instagram_url") val instagramUrl: String? = null,
    @SerialName("thumbnail_url") val thumbnailUrl: String? = null,
    val lat: Double? = null,
    val lng: Double? = null,
    val notes: String? = null,
)

@Serializable
data class PlacePreview(
    val title: String? = null,
    val description: String? = null,
    val image: String? = null,
    @SerialName("site_name") val siteName: String? = null,
    val handle: String? = null,
    val author: String? = null,
)

internal const val PLACES_PATH = "/pc/api/places"
internal const val OTHER_CATEGORY = "other"

internal fun encode(text: String) = URLEncoder.encode(text, "UTF-8")

data class PlacesFilters(
    val status: PlaceStatus? = PlaceStatus.Wanted,
    val addedBy: String? = null,
    val category: String? = null,
    val area: String? = null,
    val query: String = "",
    val sort: String = "recent",
) {
    fun path(): String {
        val params = mapOf(
            "status" to status?.wire, "added_by" to addedBy, "category" to category,
            "area" to area, "q" to query.trim(), "sort" to sort,
        )
        return params.filterValues { !it.isNullOrBlank() }.entries.joinToString("&", "$PLACES_PATH?") {
            "${it.key}=${encode(it.value.orEmpty())}"
        }
    }
}

/** A photo of a place or an activity. [placeId] and the dish tag only exist for places. */
@Serializable
data class PlacePhoto(
    val id: Long,
    @SerialName("place_id") val placeId: Long = 0,
    @SerialName("uploaded_by") val uploadedBy: String,
    @SerialName("uploaded_by_name") val uploadedByName: String,
    val caption: String? = null,
    @SerialName("item_id") val itemId: Long? = null,
    @SerialName("item_name") val itemName: String? = null,
    @SerialName("is_cover") val isCover: Boolean,
    val position: Int,
    val width: Int? = null,
    val height: Int? = null,
    val url: String,
    @SerialName("thumb_url") val thumbUrl: String,
    @SerialName("taken_at") val takenAt: Long? = null,
    @SerialName("created_at") val createdAt: Long,
)

@Serializable
data class OrderAgainResponse(val count: Int, val items: List<OrderAgainItem>)

@Serializable
data class OrderAgainItem(
    val key: String,
    @SerialName("item_id") val itemId: Long,
    val name: String,
    val note: String? = null,
    @SerialName("loved_by") val lovedBy: String,
    @SerialName("loved_by_name") val lovedByName: String,
    val item: PlaceItem,
    @SerialName("place_id") val placeId: Long,
    @SerialName("place_name") val placeName: String,
    val area: String? = null,
    val city: String,
    val category: String,
    @SerialName("category_label") val categoryLabel: String,
    val status: PlaceStatus,
    @SerialName("visited_at") val visitedAt: String? = null,
    @SerialName("maps_url") val mapsUrl: String? = null,
    @SerialName("instagram_url") val instagramUrl: String? = null,
    @SerialName("rating_ayush") val ratingAyush: Int? = null,
    @SerialName("rating_amrita") val ratingAmrita: Int? = null,
    @SerialName("rating_avg") val ratingAvg: Double? = null,
    @SerialName("photo_id") val photoId: Long? = null,
    @SerialName("photo_url") val photoUrl: String? = null,
    @SerialName("photo_thumb_url") val photoThumbUrl: String? = null,
    @SerialName("photo_source") val photoSource: String? = null,
) {
    fun mapsLink(): String = mapsUrl ?: "https://www.google.com/maps/search/?api=1&query=" +
        encode(listOfNotNull(placeName, area, city).joinToString(", "))
}
