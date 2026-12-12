package com.hyperairplay.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

class AcousticCalibratorTest {

    @Test
    fun generateLogChirp_validLengthAndHannEnvelope() {
        val chirp = AcousticCalibratorMath.generateLogChirp(
            sampleRate = 44100,
            durationMs = 40,
            f0 = 800.0,
            f1 = 4000.0
        )
        assertEquals(1764, chirp.size)
        assertEquals(0.0f, chirp.first(), 1e-5f)
        assertEquals(0.0f, chirp.last(), 1e-5f)
        var maxAbs = 0.0f
        for (s in chirp) {
            if (abs(s) > maxAbs) maxAbs = abs(s)
        }
        assertTrue("Expected audible chirp peak, got $maxAbs", maxAbs in 0.8f..1.01f)
    }

    @Test
    fun findFirstArrivalDelayMs_detectsExactSyntheticDelayWithNoise() {
        val sr = 44100
        val chirp = AcousticCalibratorMath.generateLogChirp(sampleRate = sr)
        val recorded = FloatArray(sr) // 1000ms
        val rng = Random(42)
        for (i in recorded.indices) {
            recorded[i] = ((rng.nextFloat() * 2f) - 1f) * 0.05f
        }
        val trueDelayMs = 345.0
        val delaySamples = (trueDelayMs * sr / 1000.0).toInt()
        for (i in chirp.indices) {
            recorded[delaySamples + i] += chirp[i] * 0.7f
        }

        val detected = AcousticCalibratorMath.findFirstArrivalDelayMs(
            reference = chirp,
            recorded = recorded,
            sampleRate = sr,
            minDelayMs = 50,
            maxDelayMs = 900
        )
        assertNotNull(detected)
        assertEquals(trueDelayMs, detected!!, 1.5)
    }

    @Test
    fun findFirstArrivalDelayMs_rejectsLouderLaterRoomEcho() {
        val sr = 44100
        val chirp = AcousticCalibratorMath.generateLogChirp(sampleRate = sr)
        val recorded = FloatArray(sr) // 1000ms

        val directDelayMs = 310.0
        val echoDelayMs = 355.0
        val directStart = (directDelayMs * sr / 1000.0).toInt()
        val echoStart = (echoDelayMs * sr / 1000.0).toInt()

        // Direct path is 0.80 (>= 70% of max), louder room reflection is 1.00 45ms later
        for (i in chirp.indices) {
            recorded[directStart + i] += chirp[i] * 0.80f
            recorded[echoStart + i] += chirp[i] * 1.00f
        }

        val detected = AcousticCalibratorMath.findFirstArrivalDelayMs(
            reference = chirp,
            recorded = recorded,
            sampleRate = sr,
            minDelayMs = 50,
            maxDelayMs = 900
        )
        assertNotNull(detected)
        assertEquals(directDelayMs, detected!!, 1.5)
    }

    @Test
    fun findFirstArrivalDelayMs_rejectsPureNoiseAndSilence() {
        val sr = 44100
        val chirp = AcousticCalibratorMath.generateLogChirp(sampleRate = sr)

        val silence = FloatArray(sr)
        assertNull(AcousticCalibratorMath.findFirstArrivalDelayMs(chirp, silence, sr))

        val rng = Random(1234)
        val noise = FloatArray(sr) { ((rng.nextFloat() * 2f) - 1f) * 0.4f }
        assertNull(AcousticCalibratorMath.findFirstArrivalDelayMs(chirp, noise, sr))
    }

    @Test
    fun medianAndSuggestedOffset_behaveCorrectly() {
        assertNull(AcousticCalibratorMath.median(emptyList()))
        assertEquals(320.0, AcousticCalibratorMath.median(listOf(350.0, 310.0, 320.0))!!, 1e-6)
        assertEquals(315.0, AcousticCalibratorMath.median(listOf(300.0, 340.0, 310.0, 320.0))!!, 1e-6)

        assertEquals(60L, AcousticCalibratorMath.computeSuggestedOffsetMs(387L, 327L))
        assertEquals(-250L, AcousticCalibratorMath.computeSuggestedOffsetMs(50L, 400L))
        assertEquals(400L, AcousticCalibratorMath.computeSuggestedOffsetMs(900L, 300L))
    }
}
