package com.hyperairplay.engine

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.hyperairplay.discovery.AirPlayDevice
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

enum class EngineState {
    IDLE,
    CONNECTING,
    STREAMING,
    ERROR
}

data class EngineSnapshot(
    val state: EngineState = EngineState.IDLE,
    val device: AirPlayDevice? = null,
    val streamMode: String = "IDLE",
    val protocolLatencyMs: Long = 0L,
    val volumePercent: Int = 35,
    val message: String = "",
    val localPipeLatencyMs: Long = AirPlayMath.DEFAULT_LOCAL_PIPE_LATENCY_MS,
    val feedbackRttMs: Int = 0,
    val retransmitCount: Int = 0
)

class AirPlayNativeEngine(
    private val onSnapshotChanged: (EngineSnapshot) -> Unit,
    private val onLog: (String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val throttler = VolumeThrottler(50L)
    private val pendingVolume = AtomicInteger(-1)
    private val lastFlushMs = AtomicLong(0L)
    private val snapshotRef = AtomicReference(EngineSnapshot())
    private var currentDevice: AirPlayDevice? = null
    private var volumeFlushScheduled = false

    val snapshot: EngineSnapshot
        get() = snapshotRef.get()

    fun getNativeVersion(): String = runCatching { nativeGetVersion() }.getOrElse { "unloaded: ${it.message}" }

    fun startPipeSession(
        device: AirPlayDevice,
        pcmFd: Int,
        targetLatencyMs: Int = AirPlayMath.DEFAULT_REALTIME_TARGET_LATENCY_MS,
        initialVolumePercent: Int = 35
    ): Boolean {
        return startInternal(device, pcmFd, targetLatencyMs, initialVolumePercent)
    }

    fun startTestToneSession(
        device: AirPlayDevice,
        targetLatencyMs: Int = AirPlayMath.DEFAULT_REALTIME_TARGET_LATENCY_MS,
        initialVolumePercent: Int = 35
    ): Boolean {
        return startInternal(device, -1, targetLatencyMs, initialVolumePercent)
    }

    private fun startInternal(
        device: AirPlayDevice,
        pcmFd: Int,
        targetLatencyMs: Int,
        initialVolumePercent: Int
    ): Boolean {
        val vol = initialVolumePercent.coerceIn(0, 100)
        currentDevice = device
        throttler.reset()
        updateSnapshot(
            EngineSnapshot(
                state = EngineState.CONNECTING,
                device = device,
                streamMode = "REALTIME_96",
                protocolLatencyMs = targetLatencyMs.toLong(),
                volumePercent = vol,
                message = "Connecting to ${device.name}..."
            )
        )
        return nativeStartSession(
            device.host,
            device.port,
            device.name,
            device.id,
            pcmFd,
            true,
            targetLatencyMs,
            vol
        )
    }

    fun setVolume(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        val cur = snapshotRef.get()
        if (cur.volumePercent != clamped) {
            updateSnapshot(cur.copy(volumePercent = clamped))
        }
        if (throttler.shouldSendNow(clamped)) {
            pendingVolume.set(-1)
            nativeSetVolume(clamped)
        } else {
            pendingVolume.set(clamped)
            if (!volumeFlushScheduled) {
                volumeFlushScheduled = true
                mainHandler.postDelayed({
                    volumeFlushScheduled = false
                    val pending = pendingVolume.getAndSet(-1)
                    if (pending >= 0 && snapshotRef.get().state == EngineState.STREAMING) {
                        throttler.shouldSendNow(pending)
                        nativeSetVolume(pending)
                    }
                }, 55L)
            }
        }
    }

    fun flushStream(sendRtspFlush: Boolean = true) {
        if (snapshotRef.get().state != EngineState.STREAMING) return
        val nowMs = System.nanoTime() / 1_000_000L
        val prevMs = lastFlushMs.get()
        if (prevMs != 0L && (nowMs - prevMs) < FLUSH_DEBOUNCE_MS) return
        if (!lastFlushMs.compareAndSet(prevMs, nowMs)) return
        runCatching { nativeFlush(sendRtspFlush) }
    }

    fun stopSession() {
        pendingVolume.set(-1)
        lastFlushMs.set(0L)
        nativeStopSession()
        currentDevice = null
        updateSnapshot(EngineSnapshot(state = EngineState.IDLE, message = "Stopped"))
    }

    // Called from JNI thread
    @Suppress("unused")
    private fun onNativeStateChanged(
        stateInt: Int,
        streamMode: String,
        latencyMs: Int,
        errorCode: Int,
        message: String
    ) {
        val state = when (stateInt) {
            1 -> EngineState.CONNECTING
            2 -> EngineState.STREAMING
            3 -> EngineState.ERROR
            else -> EngineState.IDLE
        }
        val prev = snapshotRef.get()
        val dev = if (state == EngineState.IDLE || state == EngineState.ERROR) null else (currentDevice ?: prev.device)
        if (state == EngineState.IDLE || state == EngineState.ERROR) {
            currentDevice = null
        }
        val next = EngineSnapshot(
            state = state,
            device = dev,
            streamMode = if (state == EngineState.STREAMING || state == EngineState.CONNECTING) streamMode else "IDLE",
            protocolLatencyMs = if (state == EngineState.STREAMING) latencyMs.toLong() else 0L,
            volumePercent = prev.volumePercent,
            message = if (errorCode != 0) "$message (code=$errorCode)" else message,
            localPipeLatencyMs = if (state == EngineState.STREAMING) prev.localPipeLatencyMs else AirPlayMath.DEFAULT_LOCAL_PIPE_LATENCY_MS,
            feedbackRttMs = if (state == EngineState.STREAMING) prev.feedbackRttMs else 0,
            retransmitCount = if (state == EngineState.STREAMING) prev.retransmitCount else 0
        )
        updateSnapshot(next)
    }

    @Suppress("unused")
    private fun onNativeTelemetry(
        protocolLatencyMs: Int,
        localPipeLatencyMs: Int,
        feedbackRttMs: Int,
        retransmitCount: Int
    ) {
        val prev = snapshotRef.get()
        if (prev.state != EngineState.STREAMING) return
        val proto = if (protocolLatencyMs > 0) protocolLatencyMs.toLong() else prev.protocolLatencyMs
        val local = localPipeLatencyMs.coerceAtLeast(0).toLong()
        val rtt = feedbackRttMs.coerceAtLeast(0)
        val retx = retransmitCount.coerceAtLeast(0)
        if (prev.protocolLatencyMs == proto &&
            prev.localPipeLatencyMs == local &&
            prev.feedbackRttMs == rtt &&
            prev.retransmitCount == retx
        ) {
            return
        }
        updateSnapshot(
            prev.copy(
                protocolLatencyMs = proto,
                localPipeLatencyMs = local,
                feedbackRttMs = rtt,
                retransmitCount = retx
            )
        )
    }

    @Suppress("unused")
    private fun onNativeLog(line: String) {
        onLog(line)
    }

    private fun updateSnapshot(next: EngineSnapshot) {
        snapshotRef.set(next)
        onSnapshotChanged(next)
    }

    private external fun nativeGetVersion(): String
    private external fun nativeStartSession(
        host: String,
        port: Int,
        name: String,
        deviceId: String,
        pcmFd: Int,
        preferRealtime: Boolean,
        targetLatencyMs: Int,
        initialVolumePct: Int
    ): Boolean
    private external fun nativeSetVolume(percent: Int)
    private external fun nativeFlush(sendRtspFlush: Boolean)
    private external fun nativeStopSession()

    companion object {
        private const val TAG = "HyperAirPlayEngine"
        private const val FLUSH_DEBOUNCE_MS = 150L
        init {
            try {
                System.loadLibrary("hyperairplay")
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to load libhyperairplay.so", t)
            }
        }
    }
}
