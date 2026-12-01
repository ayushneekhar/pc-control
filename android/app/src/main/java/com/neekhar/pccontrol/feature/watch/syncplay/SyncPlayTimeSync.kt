package com.neekhar.pccontrol.feature.watch.syncplay

import java.time.Instant
import java.time.OffsetDateTime
import kotlin.math.ceil

/**
 * Single NTP-style server time measurement from Jellyfin's `GET /GetUtcTime`.
 *
 * All client timestamps use a strictly monotonic clock ([t0MonoMs], [t3MonoMs]) so Android
 * wall-clock adjustments never corrupt scheduled SyncPlay execution times.
 */
data class TimeSyncSample(
    val t0MonoMs: Long,
    val t1ServerMs: Long,
    val t2ServerMs: Long,
    val t3MonoMs: Long,
) {
    /** Round-trip network delay excluding server processing time, clamped to >= 0 ms. */
    val roundTripMs: Long
        get() = ((t3MonoMs - t0MonoMs) - (t2ServerMs - t1ServerMs)).coerceAtLeast(0L)

    /** One-way latency estimate in ms (matches jellyfin-web's `ping = delay / 2`). */
    val pingMs: Long
        get() = roundTripMs / 2L

    /**
     * Offset mapping client monotonic time to server UTC epoch ms:
     * `estimatedServerEpochMs = clientMonoMs + offsetMs`.
     */
    val offsetMs: Long
        get() = ((t1ServerMs - t0MonoMs) + (t2ServerMs - t3MonoMs)) / 2L
}

/**
 * Estimates Jellyfin server UTC time from monotonic local time using a sliding window of
 * NTP-style `/GetUtcTime` samples with lowest-RTT outlier filtering.
 */
class SyncPlayTimeSyncEstimator(
    private val maxSamples: Int = DEFAULT_MAX_SAMPLES,
    private val monoClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val wallClockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private val samples = ArrayDeque<TimeSyncSample>(maxSamples.coerceAtLeast(1))

    @Volatile
    private var cachedOffsetMs: Long = 0L

    @Volatile
    private var cachedPingMs: Long = 0L

    @Volatile
    private var cachedRoundTripMs: Long = 0L

    @Volatile
    private var synced: Boolean = false

    val hasSync: Boolean
        get() = synced

    val offsetMs: Long
        get() = cachedOffsetMs

    val pingMs: Long
        get() = cachedPingMs

    val roundTripMs: Long
        get() = cachedRoundTripMs

    val sampleCount: Int
        get() = synchronized(lock) { samples.size }

    fun recordMeasurement(
        t0MonoMs: Long,
        requestReceptionIso: String,
        responseTransmissionIso: String,
        t3MonoMs: Long,
    ): TimeSyncSample? {
        val t1 = parseServerIsoToEpochMs(requestReceptionIso) ?: return null
        val t2 = parseServerIsoToEpochMs(responseTransmissionIso) ?: return null
        return recordSample(
            TimeSyncSample(
                t0MonoMs = t0MonoMs,
                t1ServerMs = t1,
                t2ServerMs = t2,
                t3MonoMs = t3MonoMs.coerceAtLeast(t0MonoMs),
            ),
        )
    }

    fun recordSample(sample: TimeSyncSample): TimeSyncSample {
        synchronized(lock) {
            val cap = maxSamples.coerceAtLeast(1)
            while (samples.size >= cap) {
                samples.removeFirst()
            }
            samples.addLast(sample)
            recomputeLocked()
        }
        return sample
    }

    private fun recomputeLocked() {
        if (samples.isEmpty()) {
            synced = false
            cachedOffsetMs = 0L
            cachedPingMs = 0L
            cachedRoundTripMs = 0L
            return
        }
        // Keep the lowest-RTT half of samples (standard NTP clock filter) to reject tail-latency spikes
        val sortedByRtt = samples.sortedBy { it.roundTripMs }
        val keepCount = ceil(sortedByRtt.size / 2.0).toInt().coerceAtLeast(1)
        val best = sortedByRtt.take(keepCount)

        // Average relative to the first sample to prevent Long overflow when summing epoch-scale offsets
        val baseOffset = best[0].offsetMs
        var deltaSum = 0L
        var rttSum = 0L
        for (s in best) {
            deltaSum += (s.offsetMs - baseOffset)
            rttSum += s.roundTripMs
        }
        cachedOffsetMs = baseOffset + (deltaSum / best.size)
        cachedRoundTripMs = (rttSum / best.size).coerceAtLeast(0L)
        cachedPingMs = cachedRoundTripMs / 2L
        synced = true
    }

    /** Current estimated Jellyfin server UTC epoch time in milliseconds. */
    fun nowServerEpochMs(): Long {
        return if (synced) {
            monoClockMs() + cachedOffsetMs
        } else {
            wallClockMs()
        }
    }

    /** Current estimated Jellyfin server UTC time formatted as ISO-8601. */
    fun nowServerIso(): String = formatEpochMsToServerIso(nowServerEpochMs())

    /**
     * Milliseconds from now until [targetServerEpochMs].
     * Positive means target is in the future; negative means target is in the past.
     */
    fun delayUntilServerMs(targetServerEpochMs: Long): Long =
        targetServerEpochMs - nowServerEpochMs()

    /**
     * Milliseconds from now until server UTC ISO timestamp [targetServerIso], or null if unparseable.
     */
    fun delayUntilServerIso(targetServerIso: String): Long? {
        val targetMs = parseServerIsoToEpochMs(targetServerIso) ?: return null
        return delayUntilServerMs(targetMs)
    }

    fun reset() {
        synchronized(lock) {
            samples.clear()
            recomputeLocked()
        }
    }

    companion object {
        const val DEFAULT_MAX_SAMPLES = 8

        /**
         * Parses Jellyfin's ISO-8601 UTC timestamps (including 7-digit .NET ticks fractional seconds
         * such as `"2026-12-01T15:56:47.9967851Z"`) into epoch milliseconds.
         */
        fun parseServerIsoToEpochMs(raw: String?): Long? {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            runCatching { Instant.parse(trimmed).toEpochMilli() }.getOrNull()?.let { return it }
            runCatching { OffsetDateTime.parse(trimmed).toInstant().toEpochMilli() }.getOrNull()?.let { return it }
            if (!trimmed.endsWith("Z", ignoreCase = true) && !trimmed.contains("+")) {
                runCatching { Instant.parse("${trimmed}Z").toEpochMilli() }.getOrNull()?.let { return it }
            }
            return null
        }

        fun formatEpochMsToServerIso(epochMs: Long): String =
            Instant.ofEpochMilli(epochMs).toString()
    }
}
