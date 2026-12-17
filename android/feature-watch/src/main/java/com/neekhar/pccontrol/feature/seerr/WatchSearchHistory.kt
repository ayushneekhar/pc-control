package com.neekhar.pccontrol.feature.seerr

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * Pure MRU search history logic for Watch search.
 *
 * - Trims input and ignores queries shorter than [MIN_QUERY_LENGTH] characters.
 * - Case-insensitively deduplicates while preserving the latest casing at index 0.
 * - Caps the list at [MAX_ENTRIES] entries.
 */
object WatchSearchHistory {
    const val MAX_ENTRIES = 15
    const val MIN_QUERY_LENGTH = 2

    private val json = Json { ignoreUnknownKeys = true }
    private val listSerializer = ListSerializer(String.serializer())

    fun record(
        current: List<String>,
        rawQuery: String,
        maxEntries: Int = MAX_ENTRIES,
    ): List<String> {
        val trimmed = rawQuery.trim()
        if (trimmed.length < MIN_QUERY_LENGTH) return current
        val limit = maxEntries.coerceAtLeast(1)
        val result = ArrayList<String>(minOf(current.size + 1, limit))
        result.add(trimmed)
        for (entry in current) {
            if (result.size >= limit) break
            val clean = entry.trim()
            if (clean.length >= MIN_QUERY_LENGTH && !clean.equals(trimmed, ignoreCase = true)) {
                result.add(clean)
            }
        }
        return result
    }

    fun remove(current: List<String>, query: String): List<String> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return current
        return current.filterNot { it.equals(trimmed, ignoreCase = true) }
    }

    fun clear(): List<String> = emptyList()

    fun encode(entries: List<String>): String {
        if (entries.isEmpty()) return ""
        return json.encodeToString(listSerializer, entries)
    }

    fun decode(rawJson: String?, maxEntries: Int = MAX_ENTRIES): List<String> {
        if (rawJson.isNullOrBlank()) return emptyList()
        val parsed = runCatching {
            json.decodeFromString(listSerializer, rawJson)
        }.getOrNull() ?: return emptyList()
        val limit = maxEntries.coerceAtLeast(1)
        val seen = HashSet<String>(minOf(parsed.size, limit))
        val result = ArrayList<String>(minOf(parsed.size, limit))
        for (raw in parsed) {
            if (result.size >= limit) break
            val clean = raw.trim()
            if (clean.length < MIN_QUERY_LENGTH) continue
            val key = clean.lowercase()
            if (seen.add(key)) {
                result.add(clean)
            }
        }
        return result
    }
}
