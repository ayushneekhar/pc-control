package com.neekhar.pccontrol.feature.watch.syncplay

import kotlin.math.abs

/**
 * Reference playback timeline anchor from the most recent Jellyfin `Unpause` / `PlayQueue` command.
 * When [isPlaying] is true, the group's expected playback position at `nowServerEpochMs` is:
 * `positionMs + (nowServerEpochMs - serverEpochMs)`.
 */
data class SyncPlayAnchor(
    val serverEpochMs: Long,
    val positionMs: Long,
    val isPlaying: Boolean,
)

/**
 * Drift correction action to apply to the local ExoPlayer instance.
 * [driftMs] is `expectedPositionMs - actualPositionMs`:
 * - Positive means local player is behind the group (speed up or seek forward).
 * - Negative means local player is ahead of the group (slow down or seek backward).
 */
sealed interface SyncPlayDriftAction {
    val driftMs: Long

    data class InSync(
        override val driftMs: Long,
        val speed: Float = 1.0f,
    ) : SyncPlayDriftAction

    data class AdjustSpeed(
        override val driftMs: Long,
        val speed: Float,
    ) : SyncPlayDriftAction

    data class HardSeek(
        override val driftMs: Long,
        val targetPositionMs: Long,
    ) : SyncPlayDriftAction
}

/**
 * Pure drift-correction state machine matching jellyfin-web's SpeedToSync + SkipToSync strategy:
 * - Deadband (`|drift| < 120ms`, hysteresis exit `<= 60ms`): normal 1.0x speed.
 * - Small drift (`120ms <= |drift| < 1500ms`): proportional playback-speed nudge clamped to
 *   `[0.92x, 1.08x]` (ExoPlayer preserves audio pitch automatically).
 * - Large drift (`|drift| >= 1500ms`): immediate local catch-up seek with cooldown protection.
 */
class SyncPlayDriftController(
    private val speedSyncEnterMs: Long = SPEED_SYNC_ENTER_MS,
    private val speedSyncExitMs: Long = SPEED_SYNC_EXIT_MS,
    private val seekThresholdMs: Long = SEEK_THRESHOLD_MS,
    private val minSpeed: Float = MIN_SPEED,
    private val maxSpeed: Float = MAX_SPEED,
    private val minNudgeDelta: Float = MIN_NUDGE_DELTA,
    private val proportionalGainDivisorMs: Float = PROPORTIONAL_DIVISOR_MS,
    private val hardSeekCooldownMs: Long = HARD_SEEK_COOLDOWN_MS,
) {
    private var currentlyNudging: Boolean = false
    private var lastHardSeekMonoMs: Long = Long.MIN_VALUE

    fun reset() {
        currentlyNudging = false
        lastHardSeekMonoMs = Long.MIN_VALUE
    }

    fun expectedPositionMs(
        anchor: SyncPlayAnchor,
        nowServerEpochMs: Long,
    ): Long {
        if (!anchor.isPlaying) return anchor.positionMs.coerceAtLeast(0L)
        val elapsed = (nowServerEpochMs - anchor.serverEpochMs).coerceAtLeast(0L)
        return (anchor.positionMs + elapsed).coerceAtLeast(0L)
    }

    fun evaluate(
        anchor: SyncPlayAnchor?,
        nowServerEpochMs: Long,
        actualPositionMs: Long,
        nowMonoMs: Long,
        durationMs: Long = 0L,
    ): SyncPlayDriftAction {
        if (anchor == null || !anchor.isPlaying) {
            currentlyNudging = false
            return SyncPlayDriftAction.InSync(driftMs = 0L, speed = 1.0f)
        }
        // Do not drift-correct before the scheduled Unpause timestamp arrives
        if (nowServerEpochMs < anchor.serverEpochMs) {
            currentlyNudging = false
            return SyncPlayDriftAction.InSync(driftMs = 0L, speed = 1.0f)
        }

        val rawExpected = expectedPositionMs(anchor, nowServerEpochMs)
        val expected = if (durationMs > 0L) rawExpected.coerceIn(0L, durationMs) else rawExpected
        val driftMs = expected - actualPositionMs.coerceAtLeast(0L)
        val absDrift = abs(driftMs)

        if (absDrift >= seekThresholdMs) {
            val cooldownElapsed = lastHardSeekMonoMs == Long.MIN_VALUE ||
                (nowMonoMs - lastHardSeekMonoMs) >= hardSeekCooldownMs
            if (cooldownElapsed) {
                lastHardSeekMonoMs = nowMonoMs
                currentlyNudging = false
                return SyncPlayDriftAction.HardSeek(
                    driftMs = driftMs,
                    targetPositionMs = expected,
                )
            }
            // Within cooldown: hold max corrective speed while waiting
            currentlyNudging = true
            val speed = if (driftMs > 0L) maxSpeed else minSpeed
            return SyncPlayDriftAction.AdjustSpeed(driftMs = driftMs, speed = speed)
        }

        val shouldNudge = absDrift >= speedSyncEnterMs ||
            (currentlyNudging && absDrift > speedSyncExitMs)
        if (shouldNudge) {
            currentlyNudging = true
            val maxDelta = (maxSpeed - 1.0f).coerceAtMost(1.0f - minSpeed).coerceAtLeast(minNudgeDelta)
            val mag = (absDrift.toFloat() / proportionalGainDivisorMs)
                .coerceIn(minNudgeDelta, maxDelta)
            val signedDelta = if (driftMs > 0L) mag else -mag
            val speed = (1.0f + signedDelta).coerceIn(minSpeed, maxSpeed)
            return SyncPlayDriftAction.AdjustSpeed(driftMs = driftMs, speed = speed)
        }

        currentlyNudging = false
        return SyncPlayDriftAction.InSync(driftMs = driftMs, speed = 1.0f)
    }

    companion object {
        const val SPEED_SYNC_ENTER_MS = 120L
        const val SPEED_SYNC_EXIT_MS = 60L
        const val SEEK_THRESHOLD_MS = 1_500L
        const val MIN_SPEED = 0.92f
        const val MAX_SPEED = 1.08f
        const val MIN_NUDGE_DELTA = 0.03f
        const val PROPORTIONAL_DIVISOR_MS = 4_000f
        const val HARD_SEEK_COOLDOWN_MS = 3_000L
    }
}
