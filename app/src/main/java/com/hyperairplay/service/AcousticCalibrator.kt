package com.hyperairplay.service

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Process
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

object AcousticCalibratorMath {
    const val SAMPLE_RATE = 44100
    const val DEFAULT_CHIRP_DURATION_MS = 50
    const val DEFAULT_F0_HZ = 800.0
    const val DEFAULT_F1_HZ = 4500.0
    const val DEFAULT_MIC_TIMESTAMP_RESIDUAL_MS = 5L
    const val DEFAULT_MIC_BASELINE_MS = 25L

    private const val BANDPASS_LOW_HZ = 650.0
    private const val BANDPASS_HIGH_HZ = 5200.0
    private const val BANDPASS_TAPER_HZ = 120.0
    private const val FIRST_PEAK_RATIO = 0.50
    private const val MIN_NORM_CORR = 0.25
    private const val MIN_PEAK_TO_MEDIAN_SNR = 4.0
    private const val INLIER_TOLERANCE_MS = 25.0
    private const val MAX_INLIER_SPREAD_MS = 25.0
    private const val MAX_TWO_SAMPLE_SPREAD_MS = 15.0
    private const val MIN_CALIBRATION_OFFSET_MS = -250L
    private const val MAX_CALIBRATION_OFFSET_MS = 400L

    data class AggregatedDelay(
        val medianMs: Double,
        val inlierCount: Int,
        val totalCount: Int,
        val spreadMs: Double
    )

    fun generateLogChirp(
        sampleRate: Int = SAMPLE_RATE,
        durationMs: Int = DEFAULT_CHIRP_DURATION_MS,
        f0: Double = DEFAULT_F0_HZ,
        f1: Double = DEFAULT_F1_HZ
    ): FloatArray {
        require(sampleRate > 0) { "sampleRate must be positive" }
        require(durationMs > 0) { "durationMs must be positive" }
        require(f0 > 0.0 && f1 > f0) { "Invalid chirp frequency bounds: f0=$f0 f1=$f1" }

        val n = ((sampleRate.toLong() * durationMs.toLong()) / 1000L).toInt().coerceAtLeast(2)
        val out = FloatArray(n)
        val totalSec = n.toDouble() / sampleRate.toDouble()
        val k = ln(f1 / f0) / totalSec
        val invNMinus1 = 1.0 / (n - 1).toDouble()

        for (i in 0 until n) {
            val t = i.toDouble() / sampleRate.toDouble()
            val phase = 2.0 * PI * f0 * (exp(k * t) - 1.0) / k
            val hann = 0.5 * (1.0 - cos(2.0 * PI * i.toDouble() * invNMinus1))
            out[i] = (sin(phase) * hann).toFloat()
        }
        return out
    }

    /**
     * Detects the first-arrival acoustic propagation delay using zero-phase FFT bandpass filtering
     * followed by analytic Hilbert-envelope cross-correlation with local energy normalization,
     * peak-to-median SNR validation, and parabolic sub-sample interpolation.
     */
    fun findFirstArrivalDelayMs(
        reference: FloatArray,
        recorded: FloatArray,
        sampleRate: Int = SAMPLE_RATE,
        minDelayMs: Int = 50,
        maxDelayMs: Int = 950
    ): Double? {
        if (sampleRate <= 0 || reference.isEmpty() || recorded.size < reference.size) return null
        val refLen = reference.size
        val recLen = recorded.size
        val minLag = ((minDelayMs.toLong() * sampleRate.toLong()) / 1000L).toInt().coerceAtLeast(0)
        val maxLag = ((maxDelayMs.toLong() * sampleRate.toLong()) / 1000L).toInt()
            .coerceAtMost(recLen - refLen)
        if (minLag > maxLag) return null

        var refEnergy = 0.0
        for (v in reference) {
            refEnergy += v.toDouble() * v.toDouble()
        }
        if (refEnergy <= 1e-12) return null

        val fftSize = nextPow2(recLen + refLen)
        val xRe = DoubleArray(fftSize)
        val xIm = DoubleArray(fftSize)
        val rRe = DoubleArray(fftSize)
        val rIm = DoubleArray(fftSize)

        for (i in 0 until recLen) xRe[i] = recorded[i].toDouble()
        for (i in 0 until refLen) rRe[i] = reference[i].toDouble()

        fft(xRe, xIm, inverse = false)
        fft(rRe, rIm, inverse = false)

        // Zero-phase bandpass in frequency domain (650..5200 Hz with smooth cosine taper)
        // removes low-frequency room rumble/AC hum and ultrasonic noise before both
        // cross-correlation and local-window energy normalization.
        applyBandpassSpectrum(xRe, xIm, sampleRate)

        val bpRe = xRe.copyOf()
        val bpIm = xIm.copyOf()
        fft(bpRe, bpIm, inverse = true)

        // Prefix sum of bandpassed recorded signal energy for O(1) local window normalization
        val prefixSq = DoubleArray(recLen + 1)
        var acc = 0.0
        for (i in 0 until recLen) {
            val s = bpRe[i]
            acc += s * s
            prefixSq[i + 1] = acc
        }

        // Cross-correlation spectrum C[k] = X_bp[k] * conj(R[k])
        val cRe = DoubleArray(fftSize)
        val cIm = DoubleArray(fftSize)
        for (k in 0 until fftSize) {
            cRe[k] = xRe[k] * rRe[k] + xIm[k] * rIm[k]
            cIm[k] = xIm[k] * rRe[k] - xRe[k] * rIm[k]
        }

        // Convert to analytic signal in frequency domain to obtain smooth Hilbert envelope
        val half = fftSize / 2
        for (k in 1 until half) {
            cRe[k] *= 2.0
            cIm[k] *= 2.0
        }
        for (k in (half + 1) until fftSize) {
            cRe[k] = 0.0
            cIm[k] = 0.0
        }

        fft(cRe, cIm, inverse = true)

        val span = maxLag - minLag + 1
        val rawEnv = DoubleArray(span)
        val normEnv = DoubleArray(span)
        var maxRaw = 0.0
        var maxNorm = 0.0

        for (idx in 0 until span) {
            val lag = minLag + idx
            val env = hypot(cRe[lag], cIm[lag])
            rawEnv[idx] = env
            if (env > maxRaw) maxRaw = env

            val localEnergy = (prefixSq[lag + refLen] - prefixSq[lag]).coerceAtLeast(0.0)
            val norm = if (localEnergy > 1e-12) env / sqrt(refEnergy * localEnergy) else 0.0
            normEnv[idx] = norm
            if (norm > maxNorm) maxNorm = norm
        }

        if (maxRaw <= 1e-6 || maxNorm < MIN_NORM_CORR) return null

        // Validate peak stands clearly above the background envelope floor in this window
        val envFloor = approximateMedian(rawEnv)
        if (envFloor > 0.0 && (maxRaw / envFloor) < MIN_PEAK_TO_MEDIAN_SNR) return null

        val threshold = maxRaw * FIRST_PEAK_RATIO
        val clusterWindow = ((sampleRate * 4L) / 1000L).toInt().coerceAtLeast(4) // 4ms peak cluster

        var firstAbove = -1
        for (idx in 0 until span) {
            if (rawEnv[idx] >= threshold && normEnv[idx] >= MIN_NORM_CORR) {
                firstAbove = idx
                break
            }
        }
        if (firstAbove < 0) return null

        // Walk forward within the first arrival peak cluster to land on its exact apex
        var bestIdx = firstAbove
        var bestVal = rawEnv[firstAbove]
        val endCluster = (firstAbove + clusterWindow).coerceAtMost(span - 1)
        for (idx in (firstAbove + 1)..endCluster) {
            if (rawEnv[idx] > bestVal) {
                bestVal = rawEnv[idx]
                bestIdx = idx
            } else if (rawEnv[idx] < threshold * 0.85) {
                break
            }
        }

        // Parabolic sub-sample refinement around the envelope apex
        var subSampleDelta = 0.0
        if (bestIdx in 1 until (span - 1)) {
            val yM = rawEnv[bestIdx - 1]
            val y0 = rawEnv[bestIdx]
            val yP = rawEnv[bestIdx + 1]
            val denom = yM - 2.0 * y0 + yP
            if (denom < -1e-12) {
                subSampleDelta = (0.5 * (yM - yP) / denom).coerceIn(-0.5, 0.5)
            }
        }

        val detectedLag = minLag.toDouble() + bestIdx.toDouble() + subSampleDelta
        return (detectedLag * 1000.0) / sampleRate.toDouble()
    }

    /**
     * Aggregates per-chirp delay measurements using median-centered inlier filtering and spread
     * consistency validation so scattered false detections never produce bogus calibrations.
     */
    fun aggregateDetections(values: List<Double>): AggregatedDelay? {
        if (values.size < 2) return null
        val initialMedian = median(values) ?: return null
        val inliers = values.filter { abs(it - initialMedian) <= INLIER_TOLERANCE_MS }
        if (values.size == 2) {
            if (inliers.size < 2) return null
            val spread = abs(values[1] - values[0])
            if (spread > MAX_TWO_SAMPLE_SPREAD_MS) return null
            return AggregatedDelay(
                medianMs = initialMedian,
                inlierCount = 2,
                totalCount = 2,
                spreadMs = spread
            )
        }
        if (inliers.size < 2 || inliers.size * 2 < values.size) return null
        val finalMedian = median(inliers) ?: return null
        val spread = (inliers.maxOrNull() ?: finalMedian) - (inliers.minOrNull() ?: finalMedian)
        if (spread > MAX_INLIER_SPREAD_MS) return null
        return AggregatedDelay(
            medianMs = finalMedian,
            inlierCount = inliers.size,
            totalCount = values.size,
            spreadMs = spread
        )
    }

    fun median(values: List<Double>): Double? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) {
            sorted[mid]
        } else {
            0.5 * (sorted[mid - 1] + sorted[mid])
        }
    }

    fun medianLong(values: List<Long>): Long? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) {
            sorted[mid]
        } else {
            sorted[mid - 1] + (sorted[mid] - sorted[mid - 1]) / 2L
        }
    }

    fun projectTimestampNs(
        anchorFrame: Long,
        anchorNanoTime: Long,
        targetFrame: Long,
        sampleRate: Int
    ): Long {
        if (sampleRate <= 0) return anchorNanoTime
        val deltaFrames = targetFrame - anchorFrame
        val deltaNs = ((deltaFrames.toDouble() * 1_000_000_000.0) / sampleRate.toDouble()).roundToLong()
        return anchorNanoTime + deltaNs
    }

    fun computeInterceptNs(
        framePosition: Long,
        nanoTime: Long,
        sampleRate: Int
    ): Long {
        return projectTimestampNs(framePosition, nanoTime, 0L, sampleRate)
    }

    fun isSaneRecordTimestamp(
        anchorFrame: Long,
        anchorNanoTime: Long,
        readFrames: Long,
        readNowNanoTime: Long,
        sampleRate: Int
    ): Boolean {
        if (anchorFrame <= 0L || anchorNanoTime <= 0L || sampleRate <= 0) return false
        val readCapturedNs = projectTimestampNs(anchorFrame, anchorNanoTime, readFrames, sampleRate)
        val impliedBufferMs = (readNowNanoTime - readCapturedNs) / 1_000_000.0
        return impliedBufferMs in -15.0..250.0
    }

    fun isSaneTrackTimestamp(
        anchorFrame: Long,
        anchorNanoTime: Long,
        writtenFrames: Long,
        writeNowNanoTime: Long,
        sampleRate: Int
    ): Boolean {
        if (anchorFrame <= 0L || anchorNanoTime <= 0L || sampleRate <= 0) return false
        val writtenPlayNs = projectTimestampNs(anchorFrame, anchorNanoTime, writtenFrames, sampleRate)
        val leadMs = (writtenPlayNs - writeNowNanoTime) / 1_000_000.0
        return leadMs in -60.0..400.0
    }

    fun isAdvancingTimestamp(
        prevFrame: Long,
        prevNanoTime: Long,
        curFrame: Long,
        curNanoTime: Long,
        sampleRate: Int
    ): Boolean {
        if (sampleRate <= 0 || curFrame <= prevFrame || curNanoTime <= prevNanoTime) return false
        val dtSec = (curNanoTime - prevNanoTime).toDouble() / 1_000_000_000.0
        if (dtSec < 0.015) return false
        val impliedRate = (curFrame - prevFrame).toDouble() / dtSec
        return impliedRate in (sampleRate * 0.85)..(sampleRate * 1.15)
    }

    fun computeSuggestedOffsetMs(
        measuredTotalMs: Long,
        baselineLocalPlusProtocolMs: Long
    ): Long {
        return (measuredTotalMs - baselineLocalPlusProtocolMs)
            .coerceIn(MIN_CALIBRATION_OFFSET_MS, MAX_CALIBRATION_OFFSET_MS)
    }

    private fun applyBandpassSpectrum(re: DoubleArray, im: DoubleArray, sampleRate: Int) {
        val n = re.size
        val half = n / 2
        val binHz = sampleRate.toDouble() / n.toDouble()
        val lowStop = (BANDPASS_LOW_HZ - BANDPASS_TAPER_HZ).coerceAtLeast(0.0)
        val highStop = (BANDPASS_HIGH_HZ + BANDPASS_TAPER_HZ).coerceAtMost(sampleRate * 0.5)

        re[0] = 0.0
        im[0] = 0.0
        re[half] = 0.0
        im[half] = 0.0

        for (k in 1 until half) {
            val f = k * binHz
            val gain = when {
                f <= lowStop || f >= highStop -> 0.0
                f < BANDPASS_LOW_HZ -> {
                    val u = (f - lowStop) / (BANDPASS_LOW_HZ - lowStop)
                    0.5 * (1.0 - cos(PI * u))
                }
                f > BANDPASS_HIGH_HZ -> {
                    val u = (f - BANDPASS_HIGH_HZ) / (highStop - BANDPASS_HIGH_HZ)
                    0.5 * (1.0 + cos(PI * u))
                }
                else -> 1.0
            }
            if (gain != 1.0) {
                re[k] *= gain
                im[k] *= gain
                val mirror = n - k
                re[mirror] *= gain
                im[mirror] *= gain
            }
        }
    }

    private fun approximateMedian(values: DoubleArray): Double {
        if (values.isEmpty()) return 0.0
        val step = (values.size / 1024).coerceAtLeast(1)
        val count = (values.size + step - 1) / step
        val sample = DoubleArray(count)
        var dst = 0
        var i = 0
        while (i < values.size && dst < count) {
            sample[dst++] = values[i]
            i += step
        }
        sample.sort(0, dst)
        val mid = dst / 2
        return if (dst % 2 == 1) sample[mid] else 0.5 * (sample[mid - 1] + sample[mid])
    }

    private fun nextPow2(n: Int): Int {
        var v = 1
        while (v < n) v = v shl 1
        return v
    }

    private fun fft(re: DoubleArray, im: DoubleArray, inverse: Boolean) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }

        var len = 2
        val sign = if (inverse) 1.0 else -1.0
        while (len <= n) {
            val ang = sign * 2.0 * PI / len.toDouble()
            val wLenRe = cos(ang)
            val wLenIm = sin(ang)
            var i = 0
            while (i < n) {
                var wRe = 1.0
                var wIm = 0.0
                val halfLen = len shr 1
                for (k in 0 until halfLen) {
                    val uRe = re[i + k]
                    val uIm = im[i + k]
                    val vRe = re[i + k + halfLen] * wRe - im[i + k + halfLen] * wIm
                    val vIm = re[i + k + halfLen] * wIm + im[i + k + halfLen] * wRe
                    re[i + k] = uRe + vRe
                    im[i + k] = uIm + vIm
                    re[i + k + halfLen] = uRe - vRe
                    im[i + k + halfLen] = uIm - vIm
                    val nextWRe = wRe * wLenRe - wIm * wLenIm
                    wIm = wRe * wLenIm + wIm * wLenRe
                    wRe = nextWRe
                }
                i += len
            }
            len = len shl 1
        }

        if (inverse) {
            val invN = 1.0 / n.toDouble()
            for (i in 0 until n) {
                re[i] *= invN
                im[i] *= invN
            }
        }
    }
}

class AcousticCalibrator {

    data class BaselineSnapshot(
        val protocolLatencyMs: Long,
        val localPipeLatencyMs: Long,
        val realSubmixMs: Long
    ) {
        val timestampBaselineMs: Long
            get() = (protocolLatencyMs + localPipeLatencyMs).coerceAtLeast(0L)

        val outputBaselineMs: Long
            get() = (realSubmixMs + protocolLatencyMs + localPipeLatencyMs).coerceAtLeast(0L)
    }

    data class Result(
        val success: Boolean,
        val measuredTotalMs: Long,
        val suggestedOffsetMs: Long,
        val message: String,
        val measuredSubmixDeltaMs: Long? = null,
        val timingMode: String = "",
        val inlierCount: Int = 0,
        val totalChirps: Int = CHIRP_COUNT,
        val spreadMs: Double = 0.0
    )

    private val running = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)

    @Volatile
    private var workerThread: Thread? = null

    fun isRunning(): Boolean = running.get()

    fun cancel() {
        cancelled.set(true)
        workerThread?.interrupt()
    }

    fun run(
        baselineProvider: () -> BaselineSnapshot,
        onProgress: (String) -> Unit,
        onResult: (Result) -> Unit
    ) {
        if (!running.compareAndSet(false, true)) {
            onResult(Result(false, 0L, 0L, "校准正在进行中"))
            return
        }
        cancelled.set(false)
        val thread = Thread({
            val result = try {
                executeCalibration(baselineProvider, onProgress)
            } catch (_: InterruptedException) {
                Result(false, 0L, 0L, "校准已取消")
            } catch (se: SecurityException) {
                Result(false, 0L, 0L, "缺少麦克风录音权限: ${se.message}")
            } catch (t: Throwable) {
                Result(false, 0L, 0L, "校准失败: ${t.message}")
            } finally {
                running.set(false)
                workerThread = null
            }
            onResult(result)
        }, "HyperAirPlay-Calib").apply {
            isDaemon = true
        }
        workerThread = thread
        thread.start()
    }

    private fun executeCalibration(
        baselineProvider: () -> BaselineSnapshot,
        onProgress: (String) -> Unit
    ): Result {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val sampleRate = AcousticCalibratorMath.SAMPLE_RATE
        val chirp = AcousticCalibratorMath.generateLogChirp(
            sampleRate = sampleRate,
            durationMs = AcousticCalibratorMath.DEFAULT_CHIRP_DURATION_MS,
            f0 = AcousticCalibratorMath.DEFAULT_F0_HZ,
            f1 = AcousticCalibratorMath.DEFAULT_F1_HZ
        )
        val chirpStereoPcm = ShortArray(chirp.size * 2)
        for (i in chirp.indices) {
            val s = (chirp[i] * CHIRP_AMPLITUDE * Short.MAX_VALUE).roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
            chirpStereoPcm[i * 2] = s
            chirpStereoPcm[i * 2 + 1] = s
        }
        // Ultra-quiet ±12 LSB (-68 dBFS) stereo background is inaudible yet survives AudioFlinger
        // float32 multi-track mixing & resampling, keeping RaopSender in true video-playback steady state.
        val ditherChunk = ShortArray(STREAM_CHUNK_FRAMES * 2)
        for (f in 0 until STREAM_CHUNK_FRAMES) {
            val v: Short = when (f and 3) {
                0 -> 12
                2 -> -12
                else -> 0
            }
            ditherChunk[f * 2] = v
            ditherChunk[f * 2 + 1] = v
        }

        val record = createAudioRecord(sampleRate)
            ?: return Result(false, 0L, 0L, "无法初始化麦克风录音（请确认录音权限且未被占用）")

        val track = createAudioTrack(sampleRate)
        if (track == null) {
            runCatching { record.release() }
            return Result(false, 0L, 0L, "无法初始化测试音轨")
        }

        val totalCaptureSamples = ((TOTAL_CAPTURE_MS.toLong() * sampleRate) / 1000L).toInt()
        val recorded = FloatArray(totalCaptureSamples)
        val capturedCount = AtomicInteger(0)
        val recordStop = AtomicBoolean(false)

        val recTsIntercepts = ArrayList<Long>(64)
        val recFallbackIntercepts = ArrayList<Long>(128)
        val recClockLock = Any()

        val captureThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buf = ShortArray(REC_READ_SAMPLES)
            val recTs = AudioTimestamp()
            var offset = 0
            var readTicks = 0
            var prevValidFrame = -1L
            var prevValidNano = -1L
            val warmupSamples = (sampleRate * 200) / 1000

            while (!recordStop.get() && !cancelled.get() && offset < totalCaptureSamples) {
                val n = record.read(buf, 0, minOf(buf.size, totalCaptureSamples - offset))
                if (n > 0) {
                    val readNowNs = System.nanoTime()
                    val scale = 1.0f / 32768.0f
                    for (i in 0 until n) {
                        recorded[offset + i] = buf[i] * scale
                    }
                    offset += n
                    capturedCount.set(offset)
                    readTicks++

                    if (offset >= warmupSamples && (readTicks % 6 == 0)) {
                        val fallbackIntercept = AcousticCalibratorMath.computeInterceptNs(
                            offset.toLong(),
                            readNowNs,
                            sampleRate
                        )
                        val tsOk = runCatching {
                            record.getTimestamp(recTs, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS
                        }.getOrDefault(false)

                        synchronized(recClockLock) {
                            recFallbackIntercepts.add(fallbackIntercept)
                            if (tsOk && AcousticCalibratorMath.isSaneRecordTimestamp(
                                    recTs.framePosition,
                                    recTs.nanoTime,
                                    offset.toLong(),
                                    readNowNs,
                                    sampleRate
                                )
                            ) {
                                if (prevValidFrame > 0L && AcousticCalibratorMath.isAdvancingTimestamp(
                                        prevValidFrame,
                                        prevValidNano,
                                        recTs.framePosition,
                                        recTs.nanoTime,
                                        sampleRate
                                    )
                                ) {
                                    recTsIntercepts.add(
                                        AcousticCalibratorMath.computeInterceptNs(
                                            recTs.framePosition,
                                            recTs.nanoTime,
                                            sampleRate
                                        )
                                    )
                                }
                                prevValidFrame = recTs.framePosition
                                prevValidNano = recTs.nanoTime
                            }
                        }
                    }
                } else if (n < 0) {
                    break
                }
            }
        }, "HyperAirPlay-CalibRec").apply {
            isDaemon = true
        }

        val chirpStartFrames = LongArray(CHIRP_COUNT) { -1L }
        val playTsIntercepts = ArrayList<Long>(64)
        val playHeadIntercepts = ArrayList<Long>(128)
        val submixDeltaSamples = ArrayList<Double>(64)
        val liveTimestampBaselines = ArrayList<Double>(CHIRP_COUNT * 2)
        val liveOutputBaselines = ArrayList<Double>(CHIRP_COUNT * 2)

        try {
            onProgress("正在预热音频时钟与麦克风...")
            record.startRecording()
            captureThread.start()
            track.play()

            val playTs = AudioTimestamp()
            var totalWrittenFrames = 0L
            var prevTrackTsFrame = -1L
            var prevTrackTsNano = -1L
            var chunkTick = 0

            fun samplePlayClock() {
                if (totalWrittenFrames < (sampleRate * 200L) / 1000L) return
                val nowNs = System.nanoTime()
                val headPos = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                if (headPos > 0L && headPos <= totalWrittenFrames + sampleRate) {
                    // playbackHeadPosition steps once per ~23.22ms HAL period while nowNs runs
                    // continuously, biasing raw (nowNs - headPos/sr) +11.6ms late on average.
                    val unbiasedHeadIntercept = AcousticCalibratorMath.computeInterceptNs(
                        headPos,
                        nowNs,
                        sampleRate
                    ) - HEAD_POS_HALF_PERIOD_NS
                    playHeadIntercepts.add(unbiasedHeadIntercept)
                }
                val gotTs = runCatching { track.getTimestamp(playTs) }.getOrDefault(false)
                if (gotTs && AcousticCalibratorMath.isSaneTrackTimestamp(
                        playTs.framePosition,
                        playTs.nanoTime,
                        totalWrittenFrames,
                        nowNs,
                        sampleRate
                    )
                ) {
                    if (prevTrackTsFrame > 0L && AcousticCalibratorMath.isAdvancingTimestamp(
                            prevTrackTsFrame,
                            prevTrackTsNano,
                            playTs.framePosition,
                            playTs.nanoTime,
                            sampleRate
                        )
                    ) {
                        val tsIntercept = AcousticCalibratorMath.computeInterceptNs(
                            playTs.framePosition,
                            playTs.nanoTime,
                            sampleRate
                        )
                        playTsIntercepts.add(tsIntercept)
                        if (headPos > 0L && headPos <= totalWrittenFrames + sampleRate) {
                            val unbiasedHeadIntercept = AcousticCalibratorMath.computeInterceptNs(
                                headPos,
                                nowNs,
                                sampleRate
                            ) - HEAD_POS_HALF_PERIOD_NS
                            val deltaMs = (tsIntercept - unbiasedHeadIntercept) / 1_000_000.0
                            if (deltaMs in -40.0..120.0) {
                                submixDeltaSamples.add(deltaMs)
                            }
                        }
                    }
                    prevTrackTsFrame = playTs.framePosition
                    prevTrackTsNano = playTs.nanoTime
                }
            }

            fun writeBlockingPcm(stereoPcm: ShortArray): Boolean {
                var off = 0
                while (off < stereoPcm.size) {
                    if (cancelled.get()) return false
                    val written = track.write(stereoPcm, off, stereoPcm.size - off, AudioTrack.WRITE_BLOCKING)
                    if (written <= 0) return false
                    off += written
                    totalWrittenFrames += written / 2
                }
                return true
            }

            fun streamDitherMs(durationMs: Int): Boolean {
                val chunks = (durationMs + STREAM_CHUNK_MS - 1) / STREAM_CHUNK_MS
                for (c in 0 until chunks) {
                    if (!writeBlockingPcm(ditherChunk)) return false
                    chunkTick++
                    if (chunkTick % 5 == 0) {
                        samplePlayClock()
                    }
                }
                return true
            }

            // 1. Warm up AudioTrack, r_submix, RaopSender ring, and AudioRecord timestamps
            if (!streamDitherMs(WARMUP_MS)) {
                return Result(false, 0L, 0L, "校准已取消")
            }

            // 2. Emit CHIRP_COUNT chirps inside the continuous stream
            val gapAfterChirpMs = CHIRP_INTERVAL_MS - AcousticCalibratorMath.DEFAULT_CHIRP_DURATION_MS
            for (i in 0 until CHIRP_COUNT) {
                if (cancelled.get()) return Result(false, 0L, 0L, "校准已取消")
                onProgress("正在发送测试脉冲 ${i + 1}/$CHIRP_COUNT...")
                val snap = baselineProvider()
                liveTimestampBaselines.add(snap.timestampBaselineMs.toDouble())
                liveOutputBaselines.add(snap.outputBaselineMs.toDouble())

                chirpStartFrames[i] = totalWrittenFrames
                if (!writeBlockingPcm(chirpStereoPcm)) {
                    return Result(false, 0L, 0L, "校准已取消")
                }
                samplePlayClock()

                val waitMs = if (i < CHIRP_COUNT - 1) gapAfterChirpMs else TAIL_STREAM_MS
                if (!streamDitherMs(waitMs)) {
                    return Result(false, 0L, 0L, "校准已取消")
                }
            }

            onProgress("正在分析带通声学延迟...")

            val recTsCopy: List<Long>
            val recFbCopy: List<Long>
            synchronized(recClockLock) {
                recTsCopy = recTsIntercepts.toList()
                recFbCopy = recFallbackIntercepts.toList()
            }

            val useTrackTimestamp = playTsIntercepts.size >= MIN_CLOCK_ANCHORS
            val playInterceptNs = if (useTrackTimestamp) {
                AcousticCalibratorMath.medianLong(playTsIntercepts)
            } else {
                AcousticCalibratorMath.medianLong(playHeadIntercepts)
            } ?: return Result(false, 0L, 0L, "无法获取稳定的播放时钟锚点，请重试")

            val useRecordTimestamp = recTsCopy.size >= MIN_CLOCK_ANCHORS
            val recInterceptNs = if (useRecordTimestamp) {
                AcousticCalibratorMath.medianLong(recTsCopy)
            } else {
                AcousticCalibratorMath.medianLong(recFbCopy)
            } ?: return Result(false, 0L, 0L, "无法获取稳定的麦克风时钟锚点，请重试")

            val micResidualMs = if (useRecordTimestamp) {
                AcousticCalibratorMath.DEFAULT_MIC_TIMESTAMP_RESIDUAL_MS
            } else {
                AcousticCalibratorMath.DEFAULT_MIC_BASELINE_MS
            }

            val finalCount = capturedCount.get()
            val windowSamples = ((WINDOW_MS.toLong() * sampleRate) / 1000L).toInt()
            val detectedDelays = ArrayList<Double>(CHIRP_COUNT)

            for (i in 0 until CHIRP_COUNT) {
                val chirpFrame = chirpStartFrames[i]
                if (chirpFrame < 0L) continue
                val playRefNs = AcousticCalibratorMath.projectTimestampNs(
                    anchorFrame = 0L,
                    anchorNanoTime = playInterceptNs,
                    targetFrame = chirpFrame,
                    sampleRate = sampleRate
                )
                val nominalStartSample = (((playRefNs - recInterceptNs).toDouble() * sampleRate.toDouble()) /
                    1_000_000_000.0).roundToInt()
                val actualStart = nominalStartSample.coerceAtLeast(0)
                if (actualStart >= finalCount) continue
                val actualEnd = (actualStart + windowSamples).coerceAtMost(finalCount)
                if (actualEnd - actualStart <= chirp.size) continue

                val shiftMs = (((actualStart - nominalStartSample).toLong() * 1000L) / sampleRate.toLong()).toInt()
                val sliceMinDelayMs = (MIN_DELAY_MS - shiftMs).coerceAtLeast(0)
                val sliceMaxDelayMs = (MAX_DELAY_MS - shiftMs).coerceAtLeast(sliceMinDelayMs)
                val slice = recorded.copyOfRange(actualStart, actualEnd)
                val lagInSliceMs = AcousticCalibratorMath.findFirstArrivalDelayMs(
                    reference = chirp,
                    recorded = slice,
                    sampleRate = sampleRate,
                    minDelayMs = sliceMinDelayMs,
                    maxDelayMs = sliceMaxDelayMs
                ) ?: continue

                val detectedSample = actualStart.toDouble() + (lagInSliceMs * sampleRate.toDouble() / 1000.0)
                val micArrivalNs = recInterceptNs +
                    ((detectedSample * 1_000_000_000.0) / sampleRate.toDouble()).roundToLong()
                val netDelayMs = ((micArrivalNs - playRefNs).toDouble() / 1_000_000.0) - micResidualMs.toDouble()
                if (netDelayMs in 20.0..MAX_DELAY_MS.toDouble()) {
                    detectedDelays.add(netDelayMs)
                }
            }

            val timingMode = "${if (useTrackTimestamp) "TrackTS" else "HeadPos"}+" +
                if (useRecordTimestamp) "MicTS" else "MicFB"

            val aggregated = AcousticCalibratorMath.aggregateDetections(detectedDelays)
            if (aggregated == null) {
                val samplesSummary = if (detectedDelays.isEmpty()) {
                    "无有效回波"
                } else {
                    detectedDelays.joinToString("/") { "${it.roundToInt()}ms" }
                }
                return Result(
                    success = false,
                    measuredTotalMs = 0L,
                    suggestedOffsetMs = 0L,
                    timingMode = timingMode,
                    message = "有效脉冲不足或结果离散 (${detectedDelays.size}/$CHIRP_COUNT: $samplesSummary)，请保持安静并调高音箱音量后重试"
                )
            }

            val measuredTotalMs = aggregated.medianMs.roundToLong().coerceAtLeast(0L)
            val measuredSubmixDeltaMs = if (useTrackTimestamp && submixDeltaSamples.size >= MIN_CLOCK_ANCHORS) {
                AcousticCalibratorMath.median(submixDeltaSamples)
                    ?.roundToLong()
                    ?.coerceIn(0L, 80L)
            } else {
                null
            }

            val liveBaselineMs = if (useTrackTimestamp) {
                AcousticCalibratorMath.median(liveTimestampBaselines)?.roundToLong()
                    ?: baselineProvider().timestampBaselineMs
            } else {
                AcousticCalibratorMath.median(liveOutputBaselines)?.roundToLong()
                    ?: baselineProvider().outputBaselineMs
            }

            val suggestedOffsetMs = AcousticCalibratorMath.computeSuggestedOffsetMs(
                measuredTotalMs = measuredTotalMs,
                baselineLocalPlusProtocolMs = liveBaselineMs
            )

            val spreadRounded = aggregated.spreadMs.roundToInt()
            val submixNote = measuredSubmixDeltaMs?.let { ", submixΔ=${it}ms" }.orEmpty()
            return Result(
                success = true,
                measuredTotalMs = measuredTotalMs,
                suggestedOffsetMs = suggestedOffsetMs,
                measuredSubmixDeltaMs = measuredSubmixDeltaMs,
                timingMode = timingMode,
                inlierCount = aggregated.inlierCount,
                totalChirps = CHIRP_COUNT,
                spreadMs = aggregated.spreadMs,
                message = "实测延迟 ${measuredTotalMs}ms (${aggregated.inlierCount}/$CHIRP_COUNT 一致, 离散 ${spreadRounded}ms, $timingMode$submixNote)，基线 ${liveBaselineMs}ms -> 微调 ${formatSignedMs(suggestedOffsetMs)}"
            )
        } finally {
            recordStop.set(true)
            runCatching { record.stop() }
            runCatching { captureThread.join(500L) }
            runCatching { record.release() }
            runCatching { track.pause() }
            runCatching { track.flush() }
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    @Suppress("MissingPermission")
    private fun createAudioRecord(sampleRate: Int): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return null
        val bufBytes = maxOf(minBuf * 2, 4096)
        val sources = intArrayOf(
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        for (source in sources) {
            val rec = runCatching {
                AudioRecord(
                    source,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufBytes
                )
            }.getOrNull()
            if (rec != null) {
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    return rec
                }
                runCatching { rec.release() }
            }
        }
        return null
    }

    private fun createAudioTrack(sampleRate: Int): AudioTrack? {
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return null
        val targetBytes = (sampleRate / 10) * 4 // ~100ms steady stereo stream buffer
        val bufBytes = maxOf(minBuf, targetBytes)
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull() ?: return null

        return if (track.state == AudioTrack.STATE_INITIALIZED) {
            track
        } else {
            runCatching { track.release() }
            null
        }
    }

    private fun formatSignedMs(ms: Long): String = if (ms >= 0L) "+${ms}ms" else "${ms}ms"

    companion object {
        private const val CHIRP_COUNT = 5
        private const val CHIRP_AMPLITUDE = 0.70f
        private const val STREAM_CHUNK_MS = 10
        private const val STREAM_CHUNK_FRAMES = (AcousticCalibratorMath.SAMPLE_RATE * STREAM_CHUNK_MS) / 1000 // 441
        private const val REC_READ_SAMPLES = 256
        private const val WARMUP_MS = 550
        private const val CHIRP_INTERVAL_MS = 1100
        private const val TAIL_STREAM_MS = 1450
        private const val WINDOW_MS = 1050
        private const val MIN_DELAY_MS = 50
        private const val MAX_DELAY_MS = 950
        private const val MIN_CLOCK_ANCHORS = 3
        private const val HEAD_POS_HALF_PERIOD_NS = 11_610_000L // ~0.5 * 1024 / 44100s
        private const val TOTAL_CAPTURE_MS = WARMUP_MS + (CHIRP_COUNT * CHIRP_INTERVAL_MS) + 1200
    }
}
