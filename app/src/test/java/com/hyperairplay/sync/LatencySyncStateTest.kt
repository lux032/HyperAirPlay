package com.hyperairplay.sync

import com.hyperairplay.engine.AirPlayMath
import org.junit.Assert.assertEquals
import org.junit.Test

class LatencySyncStateTest {

    @Test
    fun stateTransitions_activeCalibrationSplitOffsetsAndResetToZero() {
        LatencySyncState.resetSession()
        LatencySyncState.updateCalibrationOffsetMs(0L)
        val idle = LatencySyncState.get()
        assertEquals(0L, idle.effectiveLatencyMs)
        assertEquals(0L, idle.timestampOffsetMs)
        assertEquals(0L, idle.outputLatencyMs)

        // Active with default localPipeLatencyMs (24) & realSubmixMs (23)
        val active = LatencySyncState.updateSession(
            active = true,
            streamMode = "REALTIME_96",
            protocolLatencyMs = 280L
        )
        assertEquals(304L, active.timestampOffsetMs)
        assertEquals(304L, active.effectiveLatencyMs)
        assertEquals(327L, active.outputLatencyMs)

        // Dynamic localPipeLatencyMs update
        val dyn = LatencySyncState.updateSession(
            active = true,
            streamMode = "REALTIME_96",
            protocolLatencyMs = 280L,
            localPipeLatencyMs = 36L
        )
        assertEquals(316L, dyn.timestampOffsetMs)
        assertEquals(339L, dyn.outputLatencyMs)

        // Positive calibration offset
        val calibrated = LatencySyncState.updateCalibrationOffsetMs(60L)
        assertEquals(376L, calibrated.timestampOffsetMs)
        assertEquals(399L, calibrated.outputLatencyMs)

        // Clamping range: -250..400ms
        assertEquals(-250L, LatencySyncState.updateCalibrationOffsetMs(-500L).calibrationOffsetMs)
        assertEquals(400L, LatencySyncState.updateCalibrationOffsetMs(900L).calibrationOffsetMs)

        // Negative offset clamps effective offsets at 0ms when larger than total
        LatencySyncState.updateSession(
            active = true,
            streamMode = "REALTIME_96",
            protocolLatencyMs = 80L,
            localPipeLatencyMs = 20L
        )
        val clamped = LatencySyncState.updateCalibrationOffsetMs(-250L)
        assertEquals(0L, clamped.timestampOffsetMs)
        assertEquals(0L, clamped.outputLatencyMs)

        // Reset clears active delay back to 0 and restores default localPipeLatencyMs
        LatencySyncState.updateCalibrationOffsetMs(100L)
        val reset = LatencySyncState.resetSession()
        assertEquals(0L, reset.effectiveLatencyMs)
        assertEquals(0L, reset.timestampOffsetMs)
        assertEquals(0L, reset.outputLatencyMs)
        assertEquals(AirPlayMath.DEFAULT_LOCAL_PIPE_LATENCY_MS, reset.localPipeLatencyMs)
        assertEquals("IDLE", reset.streamMode)

        // Dynamic realSubmixMs update (clamped 0..80ms) aligns outputLatencyMs without shifting timestampOffsetMs
        LatencySyncState.updateCalibrationOffsetMs(20L)
        LatencySyncState.updateSession(active = true, streamMode = "REALTIME_96", protocolLatencyMs = 350L, localPipeLatencyMs = 40L)
        val zeroSubmix = LatencySyncState.updateRealSubmixMs(-10L)
        assertEquals(0L, zeroSubmix.realSubmixMs)
        assertEquals(410L, zeroSubmix.timestampOffsetMs)
        assertEquals(410L, zeroSubmix.outputLatencyMs)

        val clampedSubmix = LatencySyncState.updateRealSubmixMs(150L)
        assertEquals(80L, clampedSubmix.realSubmixMs)
        assertEquals(410L, clampedSubmix.timestampOffsetMs)
        assertEquals(490L, clampedSubmix.outputLatencyMs)

        // Atomic updateCalibration updates both offset and realSubmixMs together
        val atomicCal = LatencySyncState.updateCalibration(offsetMs = 35L, realSubmixMs = 18L)
        assertEquals(35L, atomicCal.calibrationOffsetMs)
        assertEquals(18L, atomicCal.realSubmixMs)
        assertEquals(425L, atomicCal.timestampOffsetMs)
        assertEquals(443L, atomicCal.outputLatencyMs)

        // Restore default for subsequent tests
        LatencySyncState.updateRealSubmixMs(AirPlayMath.DEFAULT_REALTIME_SUBMIX_MS)
        LatencySyncState.updateCalibrationOffsetMs(0L)
        LatencySyncState.resetSession()
    }
}
