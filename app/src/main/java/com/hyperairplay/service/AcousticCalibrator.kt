package com.hyperairplay.service

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Process
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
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
    const val DEFAULT_CHIRP_DURATION_MS = 40
    const val DEFAULT_F0_HZ = 800.0
    const val DEFAULT_F1_HZ = 4000.0
    const val DEFAULT_MIC_BASELINE_MS = 15L
    private const val FIRST_PEAK_RATIO = 0.70
    private const val MIN_NORM_CORR = 0.25
    private const val MIN_CALIBRATION_OFFSET_MS = -250L
    private const val MAX_CALIBRATION_OFFSET_MS = 400L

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
     * Detects the first-arrival acoustic propagation delay using FFT analytic cross-correlation
     * envelope. First validates peak normalized correlation (>= 0.25) to reject noise, then scans
     * forward from [minDelayMs] to [maxDelayMs] for the first peak >= 70% of the global maximum
     * envelope amplitude so later room echoes/reverb are ignored.
     */
    fun findFirstArrivalDelayMs(
        reference: FloatArray,
        recorded: FloatArray,
        sampleRate: Int = SAMPLE_RATE,
        minDelayMs: Int = 50,
        maxDelayMs: Int = 900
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

        // Prefix sum of recorded signal energy for O(1) local window normalization
        val prefixSq = DoubleArray(recLen + 1)
        var acc = 0.0
        for (i in 0 until recLen) {
            val s = recorded[i].toDouble()
            acc += s * s
            prefixSq[i + 1] = acc
        }

        val fftSize = nextPow2(recLen + refLen)
        val xRe = DoubleArray(fftSize)
        val xIm = DoubleArray(fftSize)
        val rRe = DoubleArray(fftSize)
        val rIm = DoubleArray(fftSize)

        for (i in 0 until recLen) xRe[i] = recorded[i].toDouble()
        for (i in 0 until refLen) rRe[i] = reference[i].toDouble()

        fft(xRe, xIm, inverse = false)
        fft(rRe, rIm, inverse = false)

        // Cross-correlation spectrum C[k] = X[k] * conj(R[k])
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

        val detectedLag = minLag + bestIdx
        return (detectedLag.toDouble() * 1000.0) / sampleRate.toDouble()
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

    fun computeSuggestedOffsetMs(
        measuredTotalMs: Long,
        baselineLocalPlusProtocolMs: Long
    ): Long {
        return (measuredTotalMs - baselineLocalPlusProtocolMs)
            .coerceIn(MIN_CALIBRATION_OFFSET_MS, MAX_CALIBRATION_OFFSET_MS)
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

    data class Result(
        val success: Boolean,
        val measuredTotalMs: Long,
        val suggestedOffsetMs: Long,
        val message: String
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
        baselineLocalPlusProtocolMs: Long,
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
                executeCalibration(baselineLocalPlusProtocolMs, onProgress)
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
        baselineLocalPlusProtocolMs: Long,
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
        val chirpPcm = ShortArray(chirp.size) { i ->
            (chirp[i] * CHIRP_AMPLITUDE * Short.MAX_VALUE).roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }

        val record = createAudioRecord(sampleRate)
            ?: return Result(false, 0L, 0L, "无法初始化麦克风录音（请确认录音权限且未被占用）")

        val track = createAudioTrack(sampleRate, chirpPcm.size)
        if (track == null) {
            runCatching { record.release() }
            return Result(false, 0L, 0L, "无法初始化测试音轨")
        }

        val totalCaptureSamples = ((TOTAL_CAPTURE_MS.toLong() * sampleRate) / 1000L).toInt()
        val recorded = FloatArray(totalCaptureSamples)
        val capturedCount = AtomicInteger(0)
        val recordStop = AtomicBoolean(false)

        val captureThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buf = ShortArray(512)
            var offset = 0
            while (!recordStop.get() && !cancelled.get() && offset < totalCaptureSamples) {
                val n = record.read(buf, 0, minOf(buf.size, totalCaptureSamples - offset))
                if (n > 0) {
                    val scale = 1.0f / 32768.0f
                    for (i in 0 until n) {
                        recorded[offset + i] = buf[i] * scale
                    }
                    offset += n
                    capturedCount.set(offset)
                } else if (n < 0) {
                    break
                }
            }
        }, "HyperAirPlay-CalibRec").apply {
            isDaemon = true
        }

        val emitSampleIndices = IntArray(CHIRP_COUNT) { -1 }
        try {
            onProgress("正在初始化麦克风与测试脉冲...")
            record.startRecording()
            captureThread.start()
            track.play()

            // Warm up AudioRecord & r_submix, then let AudioTrack drain empty so each chirp
            // starts immediately without AudioTrack client-buffer queuing bias.
            val leadIn = ShortArray((sampleRate * 80) / 1000)
            track.write(leadIn, 0, leadIn.size)
            sleepCancellable(250L)

            val windowSamples = ((WINDOW_MS.toLong() * sampleRate) / 1000L).toInt()
            val tailSilence = ShortArray((sampleRate * 40) / 1000)

            for (i in 0 until CHIRP_COUNT) {
                if (cancelled.get()) return Result(false, 0L, 0L, "校准已取消")
                onProgress("正在发送测试脉冲 ${i + 1}/$CHIRP_COUNT...")
                emitSampleIndices[i] = capturedCount.get()
                track.write(chirpPcm, 0, chirpPcm.size)
                track.write(tailSilence, 0, tailSilence.size)
                if (i < CHIRP_COUNT - 1) {
                    // 950ms spacing prevents aliasing across the full 50..900ms search window
                    // and lets AudioTrack drain empty before the next chirp.
                    sleepCancellable(WINDOW_MS.toLong())
                }
            }

            // Wait for the final chirp to arrive at the microphone
            val lastEmit = emitSampleIndices[CHIRP_COUNT - 1]
            val targetEnd = (lastEmit + windowSamples).coerceAtMost(totalCaptureSamples)
            val deadlineMs = System.currentTimeMillis() + WINDOW_MS + 400L
            while (!cancelled.get() && capturedCount.get() < targetEnd && System.currentTimeMillis() < deadlineMs) {
                sleepCancellable(20L)
            }
            if (cancelled.get()) return Result(false, 0L, 0L, "校准已取消")

            onProgress("正在分析声学延迟...")
            val finalCount = capturedCount.get()
            val detectedDelays = ArrayList<Double>(CHIRP_COUNT)
            for (i in 0 until CHIRP_COUNT) {
                val start = emitSampleIndices[i]
                if (start < 0 || start >= finalCount) continue
                val end = (start + windowSamples).coerceAtMost(finalCount)
                if (end - start <= chirp.size) continue
                val slice = recorded.copyOfRange(start, end)
                val delayMs = AcousticCalibratorMath.findFirstArrivalDelayMs(
                    reference = chirp,
                    recorded = slice,
                    sampleRate = sampleRate,
                    minDelayMs = MIN_DELAY_MS,
                    maxDelayMs = MAX_DELAY_MS
                )
                if (delayMs != null) {
                    detectedDelays.add(delayMs)
                }
            }

            if (detectedDelays.size < MIN_VALID_DETECTIONS) {
                return Result(
                    success = false,
                    measuredTotalMs = 0L,
                    suggestedOffsetMs = 0L,
                    message = "有效脉冲检测不足 (${detectedDelays.size}/$CHIRP_COUNT)，请保持环境安静并调高音箱音量后重试"
                )
            }

            val medianRawMs = AcousticCalibratorMath.median(detectedDelays)
                ?: return Result(false, 0L, 0L, "无法计算中位数延迟")
            val measuredTotalMs = (medianRawMs - AcousticCalibratorMath.DEFAULT_MIC_BASELINE_MS)
                .roundToLong()
                .coerceAtLeast(0L)
            val suggestedOffsetMs = AcousticCalibratorMath.computeSuggestedOffsetMs(
                measuredTotalMs = measuredTotalMs,
                baselineLocalPlusProtocolMs = baselineLocalPlusProtocolMs
            )
            return Result(
                success = true,
                measuredTotalMs = measuredTotalMs,
                suggestedOffsetMs = suggestedOffsetMs,
                message = "实测总声学延迟 ${measuredTotalMs}ms (${detectedDelays.size}/$CHIRP_COUNT 有效)，建议微调 ${formatSignedMs(suggestedOffsetMs)}"
            )
        } finally {
            recordStop.set(true)
            runCatching { record.stop() }
            runCatching { captureThread.join(500L) }
            runCatching { record.release() }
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

    private fun createAudioTrack(sampleRate: Int, chirpSamples: Int): AudioTrack? {
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return null
        val bufBytes = maxOf(minBuf, chirpSamples * 4)
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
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

    private fun sleepCancellable(ms: Long) {
        val end = System.currentTimeMillis() + ms
        while (!cancelled.get()) {
            val rem = end - System.currentTimeMillis()
            if (rem <= 0L) return
            Thread.sleep(minOf(rem, 25L))
        }
        throw InterruptedException("Cancelled")
    }

    private fun formatSignedMs(ms: Long): String = if (ms >= 0L) "+${ms}ms" else "${ms}ms"

    companion object {
        private const val CHIRP_COUNT = 5
        private const val CHIRP_AMPLITUDE = 0.65f
        private const val MIN_DELAY_MS = 50
        private const val MAX_DELAY_MS = 900
        private const val WINDOW_MS = 950
        private const val TOTAL_CAPTURE_MS = 250 + (CHIRP_COUNT * WINDOW_MS) + 600
        private const val MIN_VALID_DETECTIONS = 2
    }
}
