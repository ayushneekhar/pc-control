package com.neekhar.pccontrol.feature.watch.syncplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncPlayTimeSyncTest {

    @Test
    fun `parseServerIsoToEpochMs parses 7-digit Jellyfin fractional UTC timestamps`() {
        val parsed = SyncPlayTimeSyncEstimator.parseServerIsoToEpochMs("2026-12-01T15:56:47.9967851Z")
        assertNotNull(parsed)
        assertEquals(1_796_140_607_996L, parsed)

        val wholeSec = SyncPlayTimeSyncEstimator.parseServerIsoToEpochMs("2026-12-01T15:56:47Z")
        assertEquals(1_796_140_607_000L, wholeSec)

        assertNull(SyncPlayTimeSyncEstimator.parseServerIsoToEpochMs(""))
        assertNull(SyncPlayTimeSyncEstimator.parseServerIsoToEpochMs("not-a-date"))
    }

    @Test
    fun `formatEpochMsToServerIso round trips cleanly`() {
        val epoch = 1_796_140_607_996L
        val iso = SyncPlayTimeSyncEstimator.formatEpochMsToServerIso(epoch)
        assertTrue(iso.endsWith("Z"))
        assertEquals(epoch, SyncPlayTimeSyncEstimator.parseServerIsoToEpochMs(iso))
    }

    @Test
    fun `TimeSyncSample computes exact NTP round trip delay, ping, and offset`() {
        // Client mono: t0 = 1000, t3 = 1050 (total 50ms)
        // Server UTC:  t1 = 10_020, t2 = 10_030 (server processing 10ms)
        // Expected RTT = (1050 - 1000) - (10030 - 10020) = 40ms, ping = 20ms
        // Expected offset = ((10020 - 1000) + (10030 - 1050)) / 2 = (9020 + 8980) / 2 = 9000ms
        val sample = TimeSyncSample(
            t0MonoMs = 1_000L,
            t1ServerMs = 10_020L,
            t2ServerMs = 10_030L,
            t3MonoMs = 1_050L,
        )
        assertEquals(40L, sample.roundTripMs)
        assertEquals(20L, sample.pingMs)
        assertEquals(9_000L, sample.offsetMs)
    }

    @Test
    fun `estimator rejects high-RTT outlier spikes using lowest-RTT clock filter`() {
        var monoNow = 5_000L
        val estimator = SyncPlayTimeSyncEstimator(
            maxSamples = 8,
            monoClockMs = { monoNow },
            wallClockMs = { 0L },
        )
        assertFalse(estimator.hasSync)

        // 3 clean low-RTT samples with true offset = 1_000_000ms (RTT ~20ms)
        estimator.recordSample(TimeSyncSample(1_000L, 1_001_010L, 1_001_012L, 1_022L)) // rtt=20, offset=1_000_000
        estimator.recordSample(TimeSyncSample(2_000L, 1_002_010L, 1_002_012L, 2_022L)) // rtt=20, offset=1_000_000
        estimator.recordSample(TimeSyncSample(3_000L, 1_003_008L, 1_003_010L, 3_018L)) // rtt=16, offset=1_000_000

        // 3 asymmetric Tailscale jitter spikes (high RTT = 500ms, skewed offset +200ms)
        estimator.recordSample(TimeSyncSample(4_000L, 1_004_450L, 1_004_452L, 4_502L)) // rtt=500, offset=1_000_200
        estimator.recordSample(TimeSyncSample(5_000L, 1_005_450L, 1_005_452L, 5_502L)) // rtt=500, offset=1_000_200
        estimator.recordSample(TimeSyncSample(6_000L, 1_006_450L, 1_006_452L, 6_502L)) // rtt=500, offset=1_000_200

        assertTrue(estimator.hasSync)
        assertEquals(6, estimator.sampleCount)
        // Best half (3 samples) are the 3 clean low-RTT samples -> offset stays exact 1_000_000ms!
        assertEquals(1_000_000L, estimator.offsetMs)
        assertTrue(estimator.roundTripMs <= 20L)
        assertTrue(estimator.pingMs <= 10L)

        // Delay calculation uses monotonic clock + offset, ignoring wall clock completely
        monoNow = 7_500L
        assertEquals(1_007_500L, estimator.nowServerEpochMs())
        assertEquals(1_000L, estimator.delayUntilServerMs(1_008_500L))
        assertEquals(-250L, estimator.delayUntilServerMs(1_007_250L))
    }

    @Test
    fun `sliding window evicts stale samples beyond maxSamples`() {
        val estimator = SyncPlayTimeSyncEstimator(maxSamples = 2, monoClockMs = { 0L })
        estimator.recordSample(TimeSyncSample(0L, 1_000L, 1_000L, 10L)) // offset 995
        estimator.recordSample(TimeSyncSample(0L, 2_000L, 2_000L, 10L)) // offset 1995
        estimator.recordSample(TimeSyncSample(0L, 3_000L, 3_000L, 10L)) // offset 2995
        assertEquals(2, estimator.sampleCount)
        assertTrue(estimator.offsetMs >= 1_995L)

        estimator.reset()
        assertFalse(estimator.hasSync)
        assertEquals(0, estimator.sampleCount)
    }

    @Test
    fun `recordMeasurement integrates real ISO timestamps from GetUtcTime`() {
        val estimator = SyncPlayTimeSyncEstimator(monoClockMs = { 10_000L })
        val sample = estimator.recordMeasurement(
            t0MonoMs = 10_000L,
            requestReceptionIso = "2026-12-01T15:53:30.200048Z",
            responseTransmissionIso = "2026-12-01T15:53:30.202048Z",
            t3MonoMs = 10_042L,
        )
        assertNotNull(sample)
        assertEquals(40L, sample!!.roundTripMs)
        assertEquals(20L, estimator.pingMs)
        assertTrue(estimator.hasSync)
    }
}
