package com.hyperairplay.xposed.avsync

import android.media.AudioAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AvSyncCompensationTest {

    @Test
    fun isMediaUsage_filtersCallsAlarmsAndNotifications() {
        assertTrue(AvSyncCompensation.isMediaUsage(AudioAttributes.USAGE_MEDIA))
        assertTrue(AvSyncCompensation.isMediaUsage(AudioAttributes.USAGE_GAME))
        assertTrue(AvSyncCompensation.isMediaUsage(AudioAttributes.USAGE_UNKNOWN))

        assertFalse(AvSyncCompensation.isMediaUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION))
        assertFalse(AvSyncCompensation.isMediaUsage(AudioAttributes.USAGE_ALARM))
        assertFalse(AvSyncCompensation.isMediaUsage(AudioAttributes.USAGE_NOTIFICATION))
        assertFalse(AvSyncCompensation.isMediaUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE))
    }

    @Test
    fun timestampAndLatencyOffsets_applyWhenPositiveOnly() {
        val baseNs = 5_000_000_000L
        assertEquals(baseNs, AvSyncCompensation.applyTimestampOffsetNs(baseNs, 0L))
        assertEquals(baseNs, AvSyncCompensation.applyTimestampOffsetNs(baseNs, -50L))
        assertEquals(baseNs + 274_000_000L, AvSyncCompensation.applyTimestampOffsetNs(baseNs, 274L))

        assertEquals(40, AvSyncCompensation.applyLatencyOffsetMs(40, 0L))
        assertEquals(314, AvSyncCompensation.applyLatencyOffsetMs(40, 274L))
    }

    @Test
    fun computeCompensatedTrackLatencyMs_replacesSubmixCapacityWithTrackBufferPlusOutput() {
        // 5040 frames @ 44100 Hz = 114ms track buffer + 327ms output latency = 441ms
        assertEquals(441, AvSyncCompensation.computeCompensatedTrackLatencyMs(5040, 44100, 327L))
        // 4800 frames @ 48000 Hz = 100ms track buffer + 300ms output latency = 400ms
        assertEquals(400, AvSyncCompensation.computeCompensatedTrackLatencyMs(4800, 48000, 300L))
        // Defensive bounds: zero/negative buffer or sample rate or negative output latency
        assertEquals(300, AvSyncCompensation.computeCompensatedTrackLatencyMs(0, 44100, 300L))
        assertEquals(300, AvSyncCompensation.computeCompensatedTrackLatencyMs(-100, 0, 300L))
        assertEquals(100, AvSyncCompensation.computeCompensatedTrackLatencyMs(4800, 48000, -50L))
    }
}
