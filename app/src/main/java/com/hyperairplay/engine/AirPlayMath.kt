package com.hyperairplay.engine

object AirPlayMath {
    const val MUTE_DB = -144.0
    const val MIN_AUDIBLE_DB = -30.0
    const val MAX_AUDIBLE_DB = 0.0
    const val DEFAULT_LOCAL_PIPE_LATENCY_MS = 24L
    const val DEFAULT_REALTIME_SUBMIX_MS = 23L
    const val LATENCY_PRESET_LOW_MS = 280
    const val LATENCY_PRESET_BALANCED_MS = 350
    const val LATENCY_PRESET_STABLE_MS = 500
    const val DEFAULT_REALTIME_TARGET_LATENCY_MS = LATENCY_PRESET_BALANCED_MS

    fun percentToAirPlayDb(percent: Int): Double {
        val clamped = percent.coerceIn(0, 100)
        if (clamped == 0) return MUTE_DB
        // Map 1..100 -> -30.0..0.0 dB
        return MIN_AUDIBLE_DB + (clamped / 100.0) * (MAX_AUDIBLE_DB - MIN_AUDIBLE_DB)
    }

    fun computeEffectiveLatencyMs(
        isActive: Boolean,
        protocolLatencyMs: Long,
        localPipeLatencyMs: Long = DEFAULT_LOCAL_PIPE_LATENCY_MS,
        calibrationOffsetMs: Long = 0L
    ): Long {
        if (!isActive) return 0L
        return (protocolLatencyMs + localPipeLatencyMs + calibrationOffsetMs).coerceAtLeast(0L)
    }

    fun computeTimestampOffsetMs(
        isActive: Boolean,
        protocolLatencyMs: Long,
        postCaptureLocalMs: Long = DEFAULT_LOCAL_PIPE_LATENCY_MS,
        calibrationOffsetMs: Long = 0L
    ): Long {
        if (!isActive) return 0L
        return (protocolLatencyMs + postCaptureLocalMs + calibrationOffsetMs).coerceAtLeast(0L)
    }

    fun computeOutputLatencyMs(
        isActive: Boolean,
        protocolLatencyMs: Long,
        postCaptureLocalMs: Long = DEFAULT_LOCAL_PIPE_LATENCY_MS,
        realSubmixMs: Long = DEFAULT_REALTIME_SUBMIX_MS,
        calibrationOffsetMs: Long = 0L
    ): Long {
        if (!isActive) return 0L
        return (realSubmixMs + protocolLatencyMs + postCaptureLocalMs + calibrationOffsetMs).coerceAtLeast(0L)
    }
}

class VolumeThrottler(
    private val minIntervalMs: Long = 50L,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private var lastSentMs: Long = -1L
    private var lastSentValue: Int = -1

    fun shouldSendNow(percent: Int, nowMs: Long = clockMs()): Boolean {
        val clamped = percent.coerceIn(0, 100)
        if (clamped == lastSentValue) return false
        if (lastSentMs < 0L || (nowMs - lastSentMs) >= minIntervalMs || clamped == 0 || clamped == 100) {
            lastSentMs = nowMs
            lastSentValue = clamped
            return true
        }
        return false
    }

    fun reset() {
        lastSentMs = -1L
        lastSentValue = -1
    }
}
