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

    @Test
    fun findFirstArrivalDelayMs_rejectsStrongLowFrequencyRoomRumble() {
        val sr = 44100
        val chirp = AcousticCalibratorMath.generateLogChirp(sampleRate = sr)
        val recorded = FloatArray(sr) // 1000ms
        // Strong 100Hz + 180Hz AC/bass rumble (2.5x stronger than chirp) that would crush
        // unfiltered local-energy normalization below MIN_NORM_CORR.
        for (i in recorded.indices) {
            val t = i.toDouble() / sr.toDouble()
            recorded[i] = (0.85 * kotlin.math.sin(2.0 * kotlin.math.PI * 100.0 * t) +
                0.65 * kotlin.math.sin(2.0 * kotlin.math.PI * 180.0 * t)).toFloat()
        }
        val trueDelayMs = 412.5
        val delaySamples = (trueDelayMs * sr / 1000.0).toInt()
        for (i in chirp.indices) {
            recorded[delaySamples + i] += chirp[i] * 0.35f
        }

        val detected = AcousticCalibratorMath.findFirstArrivalDelayMs(
            reference = chirp,
            recorded = recorded,
            sampleRate = sr,
            minDelayMs = 50,
            maxDelayMs = 950
        )
        assertNotNull("Bandpass should isolate chirp from strong low-frequency rumble", detected)
        assertEquals(trueDelayMs, detected!!, 1.0)
    }

    @Test
    fun aggregateDetections_filtersSingleOutlierAndRejectsWildScatter() {
        // 4 tight inliers + 1 wild outlier -> keep inliers, tight spread
        val good = AcousticCalibratorMath.aggregateDetections(listOf(422.0, 425.0, 120.0, 423.5, 424.0))
        assertNotNull(good)
        assertEquals(4, good!!.inlierCount)
        assertEquals(5, good.totalCount)
        assertEquals(423.75, good.medianMs, 0.01)
        assertTrue(good.spreadMs <= 3.1)

        // Two contradictory peaks -> must be rejected instead of averaging to bogus midpoint
        assertNull(AcousticCalibratorMath.aggregateDetections(listOf(120.0, 450.0)))
        // Scattered 3-way disagreement -> must be rejected
        assertNull(AcousticCalibratorMath.aggregateDetections(listOf(150.0, 380.0, 620.0)))
        // Two tightly agreeing peaks -> accepted
        val pair = AcousticCalibratorMath.aggregateDetections(listOf(418.0, 422.0))
        assertNotNull(pair)
        assertEquals(420.0, pair!!.medianMs, 0.01)
    }

    @Test
    fun monotonicTimestampHelpers_projectAndValidateProperly() {
        val sr = 44100
        val baseNs = 10_000_000_000L
        // Frame 44100 at baseNs + 1s -> intercept at frame 0 is baseNs
        val intercept = AcousticCalibratorMath.computeInterceptNs(44100L, baseNs + 1_000_000_000L, sr)
        assertEquals(baseNs, intercept)

        // Advance 22050 frames in 500ms -> sane advancing rate
        assertTrue(
            AcousticCalibratorMath.isAdvancingTimestamp(
                prevFrame = 44100L,
                prevNanoTime = baseNs + 1_000_000_000L,
                curFrame = 66150L,
                curNanoTime = baseNs + 1_500_000_000L,
                sampleRate = sr
            )
        )
        // Frozen timestamp -> rejected
        assertTrue(
            !AcousticCalibratorMath.isAdvancingTimestamp(
                prevFrame = 44100L,
                prevNanoTime = baseNs + 1_000_000_000L,
                curFrame = 44100L,
                curNanoTime = baseNs + 1_500_000_000L,
                sampleRate = sr
            )
        )

        // Record timestamp: read 42777 frames at nowNs = baseNs + 1000ms while HAL is at 44100 (30ms buffer) -> sane
        assertTrue(
            AcousticCalibratorMath.isSaneRecordTimestamp(
                anchorFrame = 44100L,
                anchorNanoTime = baseNs + 1_000_000_000L,
                readFrames = 42777L,
                readNowNanoTime = baseNs + 1_000_000_000L,
                sampleRate = sr
            )
        )
        // Wild bogus record timestamp (10 seconds off) -> rejected
        assertTrue(
            !AcousticCalibratorMath.isSaneRecordTimestamp(
                anchorFrame = 44100L,
                anchorNanoTime = baseNs + 11_000_000_000L,
                readFrames = 44100L,
                readNowNanoTime = baseNs + 1_000_000_000L,
                sampleRate = sr
            )
        )

        // Track timestamp: written 48510 frames (100ms ahead of 44100 playhead) at nowNs -> sane
        assertTrue(
            AcousticCalibratorMath.isSaneTrackTimestamp(
                anchorFrame = 44100L,
                anchorNanoTime = baseNs + 1_000_000_000L,
                writtenFrames = 48510L,
                writeNowNanoTime = baseNs + 1_000_000_000L,
                sampleRate = sr
            )
        )
    }
}
