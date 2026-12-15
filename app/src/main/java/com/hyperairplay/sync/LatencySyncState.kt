package com.hyperairplay.sync

import com.hyperairplay.engine.AirPlayMath
import java.util.concurrent.atomic.AtomicReference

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
    const val MIN_REAL_SUBMIX_MS = 0L
    const val MAX_REAL_SUBMIX_MS = 80L

    private val currentRef = AtomicReference(LatencySyncSnapshot())

    fun get(): LatencySyncSnapshot = currentRef.get()

    fun updateSession(
        active: Boolean,
        streamMode: String,
        protocolLatencyMs: Long,
        localPipeLatencyMs: Long? = null
    ): LatencySyncSnapshot {
        return currentRef.updateAndGet { cur ->
            val resolvedLocal = when {
                !active -> AirPlayMath.DEFAULT_LOCAL_PIPE_LATENCY_MS
                localPipeLatencyMs != null -> localPipeLatencyMs.coerceAtLeast(0L)
                else -> cur.localPipeLatencyMs
            }
            cur.copy(
                active = active,
                streamMode = if (active) streamMode else "IDLE",
                protocolLatencyMs = if (active) protocolLatencyMs.coerceAtLeast(0L) else 0L,
                localPipeLatencyMs = resolvedLocal
            )
        }
    }

    fun updateCalibrationOffsetMs(offsetMs: Long): LatencySyncSnapshot {
        val clamped = offsetMs.coerceIn(MIN_CALIBRATION_OFFSET_MS, MAX_CALIBRATION_OFFSET_MS)
        return currentRef.updateAndGet { cur ->
            cur.copy(calibrationOffsetMs = clamped)
        }
    }

    fun updateRealSubmixMs(submixMs: Long): LatencySyncSnapshot {
        val clamped = submixMs.coerceIn(MIN_REAL_SUBMIX_MS, MAX_REAL_SUBMIX_MS)
        return currentRef.updateAndGet { cur ->
            cur.copy(realSubmixMs = clamped)
        }
    }

    /**
     * Atomically updates calibration offset and optional measured realSubmixMs so 1Hz telemetry
     * cannot overwrite calibration or emit split intermediate states.
     */
    fun updateCalibration(
        offsetMs: Long,
        realSubmixMs: Long? = null
    ): LatencySyncSnapshot {
        val clampedOffset = offsetMs.coerceIn(MIN_CALIBRATION_OFFSET_MS, MAX_CALIBRATION_OFFSET_MS)
        val clampedSubmix = realSubmixMs?.coerceIn(MIN_REAL_SUBMIX_MS, MAX_REAL_SUBMIX_MS)
        return currentRef.updateAndGet { cur ->
            cur.copy(
                calibrationOffsetMs = clampedOffset,
                realSubmixMs = clampedSubmix ?: cur.realSubmixMs
            )
        }
    }

    fun resetSession(): LatencySyncSnapshot =
        updateSession(false, "IDLE", 0L, AirPlayMath.DEFAULT_LOCAL_PIPE_LATENCY_MS)
}
