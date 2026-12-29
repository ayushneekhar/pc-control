package com.neekhar.pccontrol.feature.places

import androidx.compose.runtime.Immutable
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
@Immutable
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
@Immutable
data class Comment(
    val id: Long,
    val body: String,
    @SerialName("added_by") val addedBy: String,
    @SerialName("added_by_name") val addedByName: String,
    @SerialName("created_at") val createdAt: Long,
)

@Serializable
@Immutable
data class CommentRequest(val body: String)

@Serializable
@Immutable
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
@Immutable
data class PlacesResponse(val places: List<Place>, val meta: PlacesMeta)

@Serializable
@Immutable
data class PlacesMeta(
    val areas: List<String>,
    val cities: List<String>,
    val categories: List<PlaceCategory>,
    val people: List<PlacePerson>,
    val counts: PlaceCounts,
)

@Serializable
@Immutable
data class PlaceCategory(val id: String, val label: String, val count: Int = 0)

@Serializable
@Immutable
data class PlacePerson(val id: String, val name: String)

@Serializable
@Immutable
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
@Immutable
data class PlaceResponse(
    val place: Place,
    val ok: Boolean = true,
    val item: PlaceItem? = null,
    val deleted: Long? = null,
    val who: String? = null,
    val rating: Int? = null,
)

@Serializable
@Immutable
data class DeletePlaceResponse(val ok: Boolean, val deleted: Long)

// Both fields are required, including for a reset. Ordinary edits never include them.
@Serializable
@Immutable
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
@Immutable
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
@Immutable
data class PlaceItemRequest(val name: String? = null, val verdict: Verdict? = null, val note: String? = null)

@Serializable
@Immutable
data class RateRequest(val rating: Int?, val who: String? = null)

@Serializable
@Immutable
data class ResolveUrlRequest(val url: String)

@Serializable
@Immutable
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
@Immutable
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
@Immutable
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

@Immutable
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
@Immutable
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
@Immutable
data class OrderAgainResponse(val count: Int, val items: List<OrderAgainItem>)

@Serializable
@Immutable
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

// The server returns complete cards on list and write. Keep its pin and tie-break rules locally.
internal fun ratingScore(ayush: Int?, amrita: Int?): Double = when {
    ayush == null -> amrita?.toDouble() ?: -1.0
    amrita == null -> ayush.toDouble()
    else -> (ayush + amrita) / 2.0
}

internal fun placeOrder(sort: String): Comparator<Place> {
    val pinned = compareByDescending<Place> { it.pinned }
    return when (sort) {
        "name" -> pinned.thenBy { it.name.lowercase() }
        "rating" -> pinned.thenByDescending { ratingScore(it.ratingAyush, it.ratingAmrita) }.thenByDescending { it.updatedAt }
        "visited" -> pinned.thenByDescending { it.visitedAt.orEmpty() }.thenByDescending { it.updatedAt }
        else -> pinned.thenByDescending { it.createdAt }
    }.thenByDescending { it.id }
}

internal fun <T : BoardCard> List<T>.replacingCard(card: T, order: Comparator<T>): List<T> {
    val index = indexOfFirst { it.id == card.id }
    if (index >= 0 && get(index) == card) return this
    val rows = toMutableList()
    if (index >= 0 && order.compare(rows[index], card) == 0) {
        rows[index] = card
    } else {
        if (index >= 0) rows.removeAt(index)
        rows.add(rows.binarySearch(card, order).inv(), card)
    }
    return rows
}

// Only one write is in flight on each board. Server-assigned comment IDs are positive.
internal fun pendingComment(body: String, amrita: Boolean) = Comment(
    id = -1L, body = body.trim(), addedBy = if (amrita) "amrita" else "ayush",
    addedByName = if (amrita) "Amrita" else "Ayush", createdAt = System.currentTimeMillis() / 1000,
)

/** Same projection as order-again, so a verdict or photo change is visible without another GET. */
internal fun List<Place>.lovedDishes(): List<OrderAgainItem> = filter { place ->
    place.items.any { it.verdict == Verdict.Loved }
}.sortedWith(
    compareByDescending<Place> { it.visitedAt.orEmpty() }.thenByDescending { it.id },
).flatMap { place ->
    val tagged = place.photos.filter { it.itemId != null }.groupBy { it.itemId }
    val cover = place.photos.firstOrNull { it.isCover }
    val fallback = place.thumbnail ?: place.thumbnailUrl
    place.items.mapNotNull { item ->
        if (item.verdict != Verdict.Loved) return@mapNotNull null
        val choices = tagged[item.id].orEmpty()
        val dish = choices.firstOrNull { it.isCover } ?: choices.firstOrNull()
        val photo = dish ?: cover
        OrderAgainItem(
            key = "${place.id}:${item.id}", itemId = item.id, name = item.name, note = item.note,
            lovedBy = item.addedBy, lovedByName = item.addedByName, item = item,
            placeId = place.id, placeName = place.name, area = place.area, city = place.city,
            category = place.category, categoryLabel = place.categoryLabel, status = place.status,
            visitedAt = place.visitedAt, mapsUrl = place.mapsUrl, instagramUrl = place.instagramUrl,
            ratingAyush = place.ratingAyush, ratingAmrita = place.ratingAmrita, ratingAvg = place.ratingAvg,
            photoId = photo?.id, photoUrl = photo?.url ?: fallback, photoThumbUrl = photo?.thumbUrl ?: fallback,
            photoSource = when {
                dish != null -> "dish"
                cover != null -> "cover"
                fallback != null -> "thumbnail"
                else -> null
            },
        )
    }
}

internal fun PlacesMeta.forPlaces(rows: List<Place>): PlacesMeta {
    val areasByName = rows.mapNotNull { it.area }.groupBy { it.lowercase() }
    val areas = areasByName.entries.sortedWith(compareByDescending<Map.Entry<String, List<String>>> { it.value.size }
        .thenBy { it.key }).map { it.value.first() }
    val byCategory = rows.groupingBy { it.category }.eachCount()
    val visited = rows.count { it.status == PlaceStatus.Visited }
    val ayush = rows.count { it.addedBy == "ayush" }
    return copy(
        areas = areas, cities = rows.map { it.city }.distinct().sorted(),
        categories = categories.map { it.copy(count = byCategory[it.id] ?: 0) },
        counts = PlaceCounts(rows.size, rows.size - visited, visited, ayush, rows.size - ayush,
            rows.size, rows.count { it.pinned }, rows.sumOf { it.photos.size }),
    )
}
