package com.hyperairplay.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AirPlayMathTest {

    @Test
    fun percentToAirPlayDb_boundariesAndRange() {
        assertEquals(-144.0, AirPlayMath.percentToAirPlayDb(0), 0.0001)
        assertEquals(-144.0, AirPlayMath.percentToAirPlayDb(-10), 0.0001)
        assertEquals(0.0, AirPlayMath.percentToAirPlayDb(100), 0.0001)
        assertEquals(0.0, AirPlayMath.percentToAirPlayDb(150), 0.0001)
        assertEquals(-15.0, AirPlayMath.percentToAirPlayDb(50), 0.0001)
        val vol1 = AirPlayMath.percentToAirPlayDb(1)
        assertTrue(vol1 in -30.0..0.0)
    }

    @Test
    fun computeEffectiveLatencyMs_clampsAtZeroAndClearsWhenInactive() {
        assertEquals(0L, AirPlayMath.computeEffectiveLatencyMs(isActive = false, protocolLatencyMs = 250L))
        assertEquals(274L, AirPlayMath.computeEffectiveLatencyMs(isActive = true, protocolLatencyMs = 250L, localPipeLatencyMs = 24L, calibrationOffsetMs = 0L))
        assertEquals(324L, AirPlayMath.computeEffectiveLatencyMs(isActive = true, protocolLatencyMs = 250L, localPipeLatencyMs = 24L, calibrationOffsetMs = 50L))
        assertEquals(0L, AirPlayMath.computeEffectiveLatencyMs(isActive = true, protocolLatencyMs = 100L, localPipeLatencyMs = 20L, calibrationOffsetMs = -200L))
    }

    @Test
    fun defaultsAndSplitLatencyFormulas_matchContract() {
        assertEquals(350, AirPlayMath.DEFAULT_REALTIME_TARGET_LATENCY_MS)
        assertEquals(280, AirPlayMath.LATENCY_PRESET_LOW_MS)
        assertEquals(350, AirPlayMath.LATENCY_PRESET_BALANCED_MS)
        assertEquals(500, AirPlayMath.LATENCY_PRESET_STABLE_MS)
        assertEquals(23L, AirPlayMath.DEFAULT_REALTIME_SUBMIX_MS)
        assertEquals(24L, AirPlayMath.DEFAULT_LOCAL_PIPE_LATENCY_MS)

        assertEquals(0L, AirPlayMath.computeTimestampOffsetMs(isActive = false, protocolLatencyMs = 280L))
        assertEquals(304L, AirPlayMath.computeTimestampOffsetMs(isActive = true, protocolLatencyMs = 280L))
        assertEquals(279L, AirPlayMath.computeTimestampOffsetMs(isActive = true, protocolLatencyMs = 280L, postCaptureLocalMs = 24L, calibrationOffsetMs = -25L))
        assertEquals(0L, AirPlayMath.computeTimestampOffsetMs(isActive = true, protocolLatencyMs = 100L, postCaptureLocalMs = 10L, calibrationOffsetMs = -250L))

        assertEquals(0L, AirPlayMath.computeOutputLatencyMs(isActive = false, protocolLatencyMs = 280L))
        assertEquals(327L, AirPlayMath.computeOutputLatencyMs(isActive = true, protocolLatencyMs = 280L))
        assertEquals(340L, AirPlayMath.computeOutputLatencyMs(isActive = true, protocolLatencyMs = 280L, postCaptureLocalMs = 20L, realSubmixMs = 30L, calibrationOffsetMs = 10L))
        assertEquals(0L, AirPlayMath.computeOutputLatencyMs(isActive = true, protocolLatencyMs = 100L, postCaptureLocalMs = 10L, realSubmixMs = 23L, calibrationOffsetMs = -250L))
    }

    @Test
    fun volumeThrottler_throttlesRapidUpdatesExceptEndpoints() {
        var now = 1_000L
        val throttler = VolumeThrottler(minIntervalMs = 50L) { now }
        assertTrue(throttler.shouldSendNow(40, now))
        assertFalse(throttler.shouldSendNow(40, now + 100L)) // duplicate
        assertFalse(throttler.shouldSendNow(45, now + 20L)) // within 50ms
        assertTrue(throttler.shouldSendNow(0, now + 25L)) // mute endpoint always passes
        assertTrue(throttler.shouldSendNow(50, now + 80L)) // past 50ms
    }
}
