package com.neekhar.pccontrol.feature.places

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.random.Random

enum class BoardTab(val label: String, val status: PlaceStatus?) {
    Wanted("Want to go", PlaceStatus.Wanted),
    Visited("Visited", PlaceStatus.Visited),
    All("All", null),
    Again("Order Again", null),
}

internal fun tilt(seed: Long, reduced: Boolean): Float =
    if (reduced) 0f else Random(seed).nextFloat() * 4f - 2f

private val stampFormat = DateTimeFormatter.ofPattern("dd MMM", Locale.ENGLISH)

internal fun stampDate(date: String?): String? = date?.let {
    runCatching { LocalDate.parse(it).format(stampFormat).uppercase(Locale.ENGLISH) }.getOrDefault(it)
}

internal fun nextVerdict(current: Verdict?): Verdict? = Verdict.entries.getOrNull((current?.ordinal ?: -1) + 1)

// Retain the server's pin/sort order within neighbourhoods.
internal fun <T> List<T>.sections(grouped: Boolean, area: (T) -> String?): List<Pair<String?, List<T>>> {
    if (!grouped) return listOf(null to this)
    return groupBy { area(it)?.trim().orEmpty().lowercase() }.entries
        .sortedByDescending { if (it.key.isBlank()) 0 else it.value.size }
        .map { (key, rows) ->
            (if (key.isBlank()) "Somewhere else" else area(rows.first())?.trim()) to rows
        }
}

internal fun List<OrderAgainItem>.menu(filters: PlacesFilters, order: List<String>): List<OrderAgainItem> {
    val query = filters.query.trim()
    val visible = filter { dish ->
        (filters.addedBy == null || dish.lovedBy == filters.addedBy) &&
            (query.isEmpty() || listOfNotNull(dish.name, dish.note, dish.placeName, dish.area, dish.city,
                dish.categoryLabel).any { it.contains(query, ignoreCase = true) })
    }
    if (order.isEmpty()) return visible
    val rank = order.withIndex().associate { it.value to it.index }
    return visible.sortedBy { rank[it.key] ?: Int.MAX_VALUE }
}

internal fun List<OrderAgainItem>.shuffleKeys(): List<String> {
    val keys = map { it.key }.shuffled().toMutableList()
    if (size > 1 && keys.first() == first().key) keys.add(keys.removeAt(0))
    return keys
}
