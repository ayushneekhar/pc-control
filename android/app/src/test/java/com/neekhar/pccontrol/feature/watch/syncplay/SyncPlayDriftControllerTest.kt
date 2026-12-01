package com.neekhar.pccontrol.feature.watch.syncplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncPlayDriftControllerTest {

    @Test
    fun `returns InSync when paused, missing anchor, or before scheduled start time`() {
        val ctrl = SyncPlayDriftController()

        val noAnchor = ctrl.evaluate(null, nowServerEpochMs = 10_000L, actualPositionMs = 5_000L, nowMonoMs = 1_000L)
        assertTrue(noAnchor is SyncPlayDriftAction.InSync)

        val paused = SyncPlayAnchor(serverEpochMs = 10_000L, positionMs = 5_000L, isPlaying = false)
        val pausedRes = ctrl.evaluate(paused, nowServerEpochMs = 20_000L, actualPositionMs = 5_000L, nowMonoMs = 2_000L)
        assertTrue(pausedRes is SyncPlayDriftAction.InSync)

        val future = SyncPlayAnchor(serverEpochMs = 12_000L, positionMs = 5_000L, isPlaying = true)
        val futureRes = ctrl.evaluate(future, nowServerEpochMs = 11_000L, actualPositionMs = 5_000L, nowMonoMs = 2_000L)
        assertTrue(futureRes is SyncPlayDriftAction.InSync)
    }

    @Test
    fun `small drift within deadband stays at 1x and hysteresis avoids oscillation`() {
        val ctrl = SyncPlayDriftController()
        val anchor = SyncPlayAnchor(serverEpochMs = 10_000L, positionMs = 30_000L, isPlaying = true)

        // Expected at t=15_000 is 35_000ms. Actual 34_920 -> +80ms drift (< 120ms enter threshold)
        val inBand = ctrl.evaluate(anchor, nowServerEpochMs = 15_000L, actualPositionMs = 34_920L, nowMonoMs = 1_000L)
        assertTrue(inBand is SyncPlayDriftAction.InSync)
        assertEquals(80L, inBand.driftMs)

        // Drift grows to +160ms (>= 120ms enter) -> speed up slightly (> 1.0x)
        val nudgeStart = ctrl.evaluate(anchor, nowServerEpochMs = 16_000L, actualPositionMs = 35_840L, nowMonoMs = 2_000L)
        assertTrue(nudgeStart is SyncPlayDriftAction.AdjustSpeed)
        assertTrue((nudgeStart as SyncPlayDriftAction.AdjustSpeed).speed > 1.0f)

        // Drift improves to +90ms (still > 60ms exit hysteresis) -> continues nudging
        val hysteresisHold = ctrl.evaluate(anchor, nowServerEpochMs = 17_000L, actualPositionMs = 36_910L, nowMonoMs = 3_000L)
        assertTrue(hysteresisHold is SyncPlayDriftAction.AdjustSpeed)

        // Drift reaches +40ms (<= 60ms exit hysteresis) -> settles back to 1.0x
        val settled = ctrl.evaluate(anchor, nowServerEpochMs = 18_000L, actualPositionMs = 37_960L, nowMonoMs = 4_000L)
        assertTrue(settled is SyncPlayDriftAction.InSync)
        assertEquals(1.0f, (settled as SyncPlayDriftAction.InSync).speed, 0.0001f)
    }

    @Test
    fun `negative drift slows playback down and clamps speed within safe bounds`() {
        val ctrl = SyncPlayDriftController()
        val anchor = SyncPlayAnchor(serverEpochMs = 10_000L, positionMs = 10_000L, isPlaying = true)

        // Expected at t=20_000 is 20_000ms. Actual 20_600ms -> -600ms (ahead of group)
        val ahead = ctrl.evaluate(anchor, nowServerEpochMs = 20_000L, actualPositionMs = 20_600L, nowMonoMs = 1_000L)
        assertTrue(ahead is SyncPlayDriftAction.AdjustSpeed)
        val speed = (ahead as SyncPlayDriftAction.AdjustSpeed).speed
        assertTrue("Expected speed < 1.0f, got $speed", speed < 1.0f)
        assertTrue("Expected speed >= 0.92f, got $speed", speed >= SyncPlayDriftController.MIN_SPEED)

        // Behind by 1200ms -> speed up clamped to <= 1.08f
        val behind = ctrl.evaluate(anchor, nowServerEpochMs = 21_000L, actualPositionMs = 19_800L, nowMonoMs = 2_000L)
        assertTrue(behind is SyncPlayDriftAction.AdjustSpeed)
        val fastSpeed = (behind as SyncPlayDriftAction.AdjustSpeed).speed
        assertTrue("Expected speed > 1.0f, got $fastSpeed", fastSpeed > 1.0f)
        assertTrue("Expected speed <= 1.08f, got $fastSpeed", fastSpeed <= SyncPlayDriftController.MAX_SPEED)
    }

    @Test
    fun `large drift triggers HardSeek and respects cooldown`() {
        val ctrl = SyncPlayDriftController()
        val anchor = SyncPlayAnchor(serverEpochMs = 10_000L, positionMs = 50_000L, isPlaying = true)

        // Expected at t=20_000 is 60_000ms. Actual 57_000ms -> +3000ms (>= 1500ms threshold)
        val first = ctrl.evaluate(anchor, nowServerEpochMs = 20_000L, actualPositionMs = 57_000L, nowMonoMs = 10_000L)
        assertTrue(first is SyncPlayDriftAction.HardSeek)
        assertEquals(60_000L, (first as SyncPlayDriftAction.HardSeek).targetPositionMs)

        // 1 second later (within 3s cooldown): falls back to max corrective speed instead of thrashing seeks
        val duringCooldown = ctrl.evaluate(anchor, nowServerEpochMs = 21_000L, actualPositionMs = 58_000L, nowMonoMs = 11_000L)
        assertTrue(duringCooldown is SyncPlayDriftAction.AdjustSpeed)
        assertEquals(SyncPlayDriftController.MAX_SPEED, (duringCooldown as SyncPlayDriftAction.AdjustSpeed).speed, 0.0001f)

        // After 3s cooldown elapses: allows HardSeek again
        val afterCooldown = ctrl.evaluate(anchor, nowServerEpochMs = 24_000L, actualPositionMs = 60_000L, nowMonoMs = 14_000L)
        assertTrue(afterCooldown is SyncPlayDriftAction.HardSeek)
        assertEquals(64_000L, (afterCooldown as SyncPlayDriftAction.HardSeek).targetPositionMs)
    }

    @Test
    fun `expected position clamps to media duration when duration is known`() {
        val ctrl = SyncPlayDriftController()
        val anchor = SyncPlayAnchor(serverEpochMs = 0L, positionMs = 95_000L, isPlaying = true)
        val action = ctrl.evaluate(
            anchor = anchor,
            nowServerEpochMs = 20_000L,
            actualPositionMs = 95_000L,
            nowMonoMs = 20_000L,
            durationMs = 100_000L,
        )
        assertTrue(action is SyncPlayDriftAction.HardSeek)
        assertEquals(100_000L, (action as SyncPlayDriftAction.HardSeek).targetPositionMs)
    }
}
