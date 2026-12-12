package com.hyperairplay.sync

import com.hyperairplay.engine.AirPlayMath

data class LatencySyncSnapshot(
    val active: Boolean = false,
    val streamMode: String = "IDLE",
    val protocolLatencyMs: Long = 0L,
    val localPipeLatencyMs: Long = AirPlayMath.DEFAULT_LOCAL_PIPE_LATENCY_MS,
    val realSubmixMs: Long = AirPlayMath.DEFAULT_REALTIME_SUBMIX_MS,
    val calibrationOffsetMs: Long = 0L
) {
    val timestampOffsetMs: Long
        get() = AirPlayMath.computeTimestampOffsetMs(
            isActive = active,
            protocolLatencyMs = protocolLatencyMs,
            postCaptureLocalMs = localPipeLatencyMs,
            calibrationOffsetMs = calibrationOffsetMs
        )

    val outputLatencyMs: Long
        get() = AirPlayMath.computeOutputLatencyMs(
            isActive = active,
            protocolLatencyMs = protocolLatencyMs,
            postCaptureLocalMs = localPipeLatencyMs,
            realSubmixMs = realSubmixMs,
            calibrationOffsetMs = calibrationOffsetMs
        )

    val effectiveLatencyMs: Long
        get() = timestampOffsetMs
}

object LatencySyncState {
    const val MIN_CALIBRATION_OFFSET_MS = -250L
    const val MAX_CALIBRATION_OFFSET_MS = 400L

    @Volatile
    private var current = LatencySyncSnapshot()

    fun get(): LatencySyncSnapshot = current

    fun updateSession(
        active: Boolean,
        streamMode: String,
        protocolLatencyMs: Long,
        localPipeLatencyMs: Long = current.localPipeLatencyMs
    ): LatencySyncSnapshot {
        val next = current.copy(
            active = active,
            streamMode = if (active) streamMode else "IDLE",
            protocolLatencyMs = if (active) protocolLatencyMs.coerceAtLeast(0L) else 0L,
            localPipeLatencyMs = if (active) {
                localPipeLatencyMs.coerceAtLeast(0L)
            } else {
                AirPlayMath.DEFAULT_LOCAL_PIPE_LATENCY_MS
            }
        )
        current = next
        return next
    }

    fun updateCalibrationOffsetMs(offsetMs: Long): LatencySyncSnapshot {
        val clamped = offsetMs.coerceIn(MIN_CALIBRATION_OFFSET_MS, MAX_CALIBRATION_OFFSET_MS)
        val next = current.copy(calibrationOffsetMs = clamped)
        current = next
        return next
    }

    fun resetSession(): LatencySyncSnapshot =
        updateSession(false, "IDLE", 0L, AirPlayMath.DEFAULT_LOCAL_PIPE_LATENCY_MS)
}
