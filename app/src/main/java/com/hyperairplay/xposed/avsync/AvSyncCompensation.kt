package com.hyperairplay.xposed.avsync

import android.media.AudioAttributes

object AvSyncCompensation {
    private val MEDIA_USAGES = setOf(
        AudioAttributes.USAGE_UNKNOWN,
        AudioAttributes.USAGE_MEDIA,
        AudioAttributes.USAGE_GAME
    )

    fun isMediaUsage(usage: Int): Boolean = usage in MEDIA_USAGES

    fun applyTimestampOffsetNs(originalNanoTime: Long, activeLatencyMs: Long): Long {
        if (activeLatencyMs <= 0L) return originalNanoTime
        return originalNanoTime + activeLatencyMs * 1_000_000L
    }

    fun applyLatencyOffsetMs(originalLatencyMs: Int, activeLatencyMs: Long): Int {
        if (activeLatencyMs <= 0L) return originalLatencyMs
        return (originalLatencyMs.toLong() + activeLatencyMs).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    fun computeCompensatedTrackLatencyMs(
        bufferSizeFrames: Int,
        sampleRate: Int,
        outputLatencyMs: Long
    ): Int {
        val safeFrames = bufferSizeFrames.coerceAtLeast(0).toLong()
        val safeRate = sampleRate.coerceAtLeast(1)
        val trackBufferMs = (safeFrames * 1000L) / safeRate
        return (trackBufferMs + outputLatencyMs.coerceAtLeast(0L))
            .coerceIn(0L, Int.MAX_VALUE.toLong())
            .toInt()
    }
}
