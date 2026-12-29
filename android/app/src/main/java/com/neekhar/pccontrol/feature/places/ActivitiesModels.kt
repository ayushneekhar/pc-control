package com.neekhar.pccontrol.feature.places

import androidx.compose.runtime.Immutable
import com.neekhar.pccontrol.core.platform.ShareIntentParser
import com.neekhar.pccontrol.core.platform.SharedTarget
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.random.Random

internal const val ACTIVITIES_PATH = "/pc/api/activities"

// The classes say Adventure, the page's own name for them, because Activity already means something on Android.

@Serializable
enum class AdventureStatus(val wire: String, val label: String) {
    @SerialName("idea") Idea("idea", "Ideas"),
    @SerialName("done") Done("done", "Done"),
}

/** One of the small closed lists that describe an activity. [wire] is its name in the API. */
interface Facet {
    val wire: String
    val label: String
}

@Serializable
enum class AdventureKind(override val wire: String, override val label: String) : Facet {
    @SerialName("out") Out("out", "Out"),
    @SerialName("home") Home("home", "At home"),
    @SerialName("class") Class("class", "Class"),
    @SerialName("trip") Trip("trip", "Trip"),
}

/** Declared from least to most effort: the cards draw one more dot for each. */
@Serializable
enum class Effort(override val wire: String, override val label: String) : Facet {
    @SerialName("easy") Easy("easy", "Easy"),
    @SerialName("planning") Planning("planning", "Some planning"),
    @SerialName("big") Big("big", "Big one"),
}

@Serializable
enum class TimeNeeded(override val wire: String, override val label: String) : Facet {
    @SerialName("short") Short("short", "Under 2h"),
    @SerialName("half_day") HalfDay("half_day", "Half day"),
    @SerialName("full_day") FullDay("full_day", "Full day"),
}

@Serializable
enum class Setting(override val wire: String, override val label: String) : Facet {
    @SerialName("indoor") Indoor("indoor", "Indoor"),
    @SerialName("outdoor") Outdoor("outdoor", "Outdoor"),
    @SerialName("either") Either("either", "Either"),
}

@Serializable
enum class Budget(override val wire: String, override val label: String) : Facet {
    @SerialName("free") Free("free", "Free"),
    @SerialName("low") Low("low", "₹"),
    @SerialName("mid") Mid("mid", "₹₹"),
    @SerialName("high") High("high", "₹₹₹"),
}

internal fun List<Facet>.choices() = map { it.wire to it.label }

@Serializable
@Immutable
data class Adventure(
    override val id: Long,
    val title: String,
    val status: AdventureStatus,
    val kind: AdventureKind,
    val effort: Effort,
    val duration: TimeNeeded? = null,
    val setting: Setting = Setting.Either,
    val budget: Budget? = null,
    val venue: String? = null,
    val area: String? = null,
    @SerialName("maps_url") val mapsUrl: String? = null,
    @SerialName("link_url") val linkUrl: String? = null,
    val notes: String? = null,
    @SerialName("done_at") val doneAt: String? = null,
    @SerialName("rating_ayush") val ratingAyush: Int? = null,
    @SerialName("rating_amrita") val ratingAmrita: Int? = null,
    @SerialName("rating_avg") val ratingAvg: Double? = null,
    @SerialName("do_again") val doAgain: Boolean? = null,
    override val pinned: Boolean = false,
    @SerialName("board_x") override val boardX: Float? = null,
    @SerialName("board_y") override val boardY: Float? = null,
    @SerialName("added_by") val addedBy: String,
    @SerialName("added_by_name") val addedByName: String,
    @SerialName("created_at") val createdAt: Long,
    @SerialName("updated_at") val updatedAt: Long,
    val photos: List<PlacePhoto> = emptyList(),
    val comments: List<Comment> = emptyList(),
) : BoardCard {
    override val lattice get() = when {
        status == AdventureStatus.Idea -> Lattice.Postcard
        cover != null -> Lattice.Snapshot
        else -> Lattice.Postmarked
    }

    val cover get() = photos.firstOrNull { it.isCover } ?: photos.firstOrNull()

    val whereabouts get() = listOfNotNull(venue, area).filter { it.isNotBlank() }.joinToString(", ")

    /** "Half day · Outdoor · ₹₹", without whatever is unknown or makes no difference. */
    val facts get() = listOfNotNull(duration, setting.takeUnless { it == Setting.Either }, budget)
        .joinToString(" · ") { it.label }

    fun rating(amrita: Boolean) = if (amrita) ratingAmrita else ratingAyush

    fun withRating(amrita: Boolean, hearts: Int?): Adventure {
        val other = rating(!amrita)
        val average = if (hearts != null && other != null) (hearts + other) / 2.0 else null
        return if (amrita) copy(ratingAmrita = hearts, ratingAvg = average)
        else copy(ratingAyush = hearts, ratingAvg = average)
    }

    /** The saved Maps link, or a search when there is an address to look for. */
    fun mapsLink(): String? = mapsUrl?.takeIf { it.isNotBlank() }
        ?: whereabouts.takeIf { it.isNotEmpty() && kind != AdventureKind.Home }?.let {
            val place = if (venue.isNullOrBlank()) "$title, $it" else it
            "https://www.google.com/maps/search/?api=1&query=${encode(place)}"
        }
}

@Serializable
@Immutable
data class ActivitiesResponse(val activities: List<Adventure>)

@Serializable
@Immutable
data class ActivityResponse(val activity: Adventure)

@Serializable
@Immutable
data class DeleteActivityResponse(val deleted: Long)

// Create, partial update and resolver suggestion share one shape. Null fields are omitted by PcApiClient; an empty
// string clears a text, the duration or the budget.
@Serializable
@Immutable
data class ActivityRequest(
    val title: String? = null,
    val status: AdventureStatus? = null,
    val kind: String? = null,
    val effort: String? = null,
    val duration: String? = null,
    val setting: String? = null,
    val budget: String? = null,
    val venue: String? = null,
    val area: String? = null,
    @SerialName("maps_url") val mapsUrl: String? = null,
    @SerialName("link_url") val linkUrl: String? = null,
    val notes: String? = null,
    @SerialName("done_at") val doneAt: String? = null,
    val rating: Int? = null,
    val pinned: Boolean? = null,
)

@Serializable
@Immutable
data class ResolveActivityResponse(
    val suggestion: ActivityRequest,
    val warnings: List<String> = emptyList(),
)

@Immutable
data class ActivitiesFilters(
    val status: AdventureStatus? = AdventureStatus.Idea, // null shows both
    val addedBy: String? = null,
    val kind: String? = null,
    val effort: String? = null,
    val duration: String? = null,
    val setting: String? = null,
    val budget: String? = null,
    val query: String = "",
    val sort: String = if (status == AdventureStatus.Done) "done" else "recent",
)

// Everything except the status tab, so the counts and both shuffles can use the same filters.
internal fun Adventure.matches(filters: ActivitiesFilters): Boolean {
    if (filters.addedBy != null && addedBy != filters.addedBy) return false
    if (filters.kind != null && kind.wire != filters.kind) return false
    if (filters.effort != null && effort.wire != filters.effort) return false
    if (filters.duration != null && duration?.wire != filters.duration) return false
    // Something that works either way fits an indoor day as well as an outdoor one.
    if (filters.setting != null && setting != Setting.Either && setting.wire != filters.setting) return false
    if (filters.budget != null && budget?.wire != filters.budget) return false
    val query = filters.query.trim().take(120)
    if (query.isEmpty()) return true
    val fields = listOf(title, venue.orEmpty(), area.orEmpty(), notes.orEmpty(), kind.label) +
        comments.map { it.body } + photos.map { it.caption.orEmpty() }
    return fields.joinToString(" ").contains(query, ignoreCase = true)
}

/** The two shuffles. Tonight stays home or stays short; the weekend gets out without a big production. */
enum class Shuffle(val label: String, val banner: String) {
    Tonight("Tonight", "TONIGHT, LET’S…") {
        override fun suits(idea: Adventure) = idea.kind == AdventureKind.Home ||
            (idea.effort == Effort.Easy && idea.duration == TimeNeeded.Short)
    },
    Weekend("This weekend", "THIS WEEKEND, LET’S…") {
        override fun suits(idea: Adventure) = idea.kind != AdventureKind.Home && idea.effort != Effort.Big
    };

    abstract fun suits(idea: Adventure): Boolean
}

internal fun List<Adventure>.pool(shuffle: Shuffle, filters: ActivitiesFilters) =
    filter { it.status == AdventureStatus.Idea && shuffle.suits(it) && it.matches(filters) }

/** A random idea from the pool, different from the last one whenever there is a choice. */
internal fun List<Adventure>.deal(
    shuffle: Shuffle,
    filters: ActivitiesFilters,
    last: Long?,
    random: Random = Random.Default,
): Adventure? {
    val pool = pool(shuffle, filters)
    return pool.filter { it.id != last }.ifEmpty { pool }.randomOrNull(random)
}

private val blankIdea = ActivityRequest(
    status = AdventureStatus.Idea, kind = AdventureKind.Out.wire, effort = Effort.Easy.wire, setting = Setting.Either.wire,
)

@Immutable
data class ActivityEditor(
    val original: Adventure? = null,
    val input: String = "",
    val fields: ActivityRequest = blankIdea,
    val resolving: Boolean = false,
    val hasLink: Boolean = false,
    val hint: String? = null,
) {
    /** The state right after typing or pasting [text]. */
    fun typed(text: String): ActivityEditor {
        val link = (ShareIntentParser.parseSharedText(text) as? SharedTarget.WebUrl)?.url != null
        // Correcting a typed title keeps the details entered by hand. What another link filled in is dropped.
        val keep = if (hasLink) blankIdea.copy(status = fields.status, effort = fields.effort, duration = fields.duration,
            budget = fields.budget, doneAt = fields.doneAt) else fields
        return copy(input = text, hasLink = link, resolving = link, hint = null, fields = keep.copy(title = text.takeUnless { link }))
    }

    /** Fill in a resolver answer without undoing what was already entered by hand. */
    fun resolved(response: ResolveActivityResponse): ActivityEditor {
        val s = response.suggestion
        return copy(
            resolving = false, hint = response.warnings.firstOrNull(),
            fields = fields.copy(
                title = s.title ?: fields.title, kind = s.kind ?: fields.kind, setting = s.setting ?: fields.setting,
                venue = fields.venue ?: s.venue, area = fields.area ?: s.area, notes = fields.notes ?: s.notes,
                mapsUrl = s.mapsUrl ?: fields.mapsUrl, linkUrl = s.linkUrl ?: fields.linkUrl,
            ),
        )
    }

    // Do not overwrite a partner's concurrent changes to fields we didn't touch.
    fun request(): ActivityRequest {
        val f = fields.copy(title = fields.title?.trim())
        val done = f.status == AdventureStatus.Done
        val old = original ?: return f.copy(doneAt = f.doneAt.takeIf { done })
        return ActivityRequest(
            title = changed(f.title, old.title),
            status = f.status.takeUnless { it == old.status },
            kind = changed(f.kind, old.kind.wire),
            effort = changed(f.effort, old.effort.wire),
            duration = changed(f.duration.orEmpty(), old.duration?.wire.orEmpty()),
            setting = changed(f.setting, old.setting.wire),
            budget = changed(f.budget.orEmpty(), old.budget?.wire.orEmpty()),
            venue = changed(f.venue, old.venue),
            area = changed(f.area, old.area),
            mapsUrl = changed(f.mapsUrl, old.mapsUrl),
            linkUrl = changed(f.linkUrl, old.linkUrl),
            notes = changed(f.notes, old.notes),
            doneAt = changed(f.doneAt, old.doneAt).takeIf { done },
        )
    }

    companion object {
        fun of(idea: Adventure) = ActivityEditor(original = idea, fields = ActivityRequest(
            title = idea.title, status = idea.status, kind = idea.kind.wire, effort = idea.effort.wire,
            duration = idea.duration?.wire, setting = idea.setting.wire, budget = idea.budget?.wire, venue = idea.venue,
            area = idea.area, mapsUrl = idea.mapsUrl, linkUrl = idea.linkUrl, notes = idea.notes, doneAt = idea.doneAt,
        ))
    }
}

internal fun adventureOrder(sort: String): Comparator<Adventure> {
    val pinned = compareByDescending<Adventure> { it.pinned }
    return when (sort) {
        "title" -> pinned.thenBy { it.title.lowercase() }
        "rating" -> pinned.thenByDescending { ratingScore(it.ratingAyush, it.ratingAmrita) }
        "done" -> pinned.thenByDescending { it.doneAt.orEmpty() }
        else -> pinned
    }.thenByDescending { it.createdAt }.thenByDescending { it.id }
}
