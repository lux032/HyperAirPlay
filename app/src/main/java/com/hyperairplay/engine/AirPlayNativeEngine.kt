package com.hyperairplay.engine

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.hyperairplay.discovery.AirPlayDevice
import java.util.concurrent.Executors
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
    val sessionId: Long = 0L,
    val snapshotSeq: Long = 0L,
    val isPipeSession: Boolean = false,
    val state: EngineState = EngineState.IDLE,
    val device: AirPlayDevice? = null,
    val streamMode: String = "IDLE",
    val protocolLatencyMs: Long = 0L,
    val volumePercent: Int = 35,
    val message: String = "",
    val localPipeLatencyMs: Long = AirPlayMath.DEFAULT_LOCAL_PIPE_LATENCY_MS,
    val hasReceivedTelemetry: Boolean = false,
    val feedbackRttMs: Int = 0,
    val retransmitCount: Int = 0,
    val underrunCount: Int = 0,
    val overrunTrimCount: Int = 0
)

class AirPlayNativeEngine(
    private val onSnapshotChanged: (EngineSnapshot) -> Unit,
    private val onLog: (String) -> Unit,
    private val onNativeFlushHint: () -> Unit = {}
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val throttler = VolumeThrottler(50L)
    private val pendingVolume = AtomicInteger(-1)
    private val lastFlushMs = AtomicLong(0L)
    private val nextSessionId = AtomicLong(0L)
    private val lifecycleLock = Any()
    private val stateLock = Any()
    private val snapshotRef = AtomicReference(EngineSnapshot())
    private val reclaimExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "HyperAirPlay-Reclaim").apply { isDaemon = true }
    }
    @Volatile
    private var activeSessionId: Long = 0L
    private var nextSnapshotSeq: Long = 0L
    private var currentDevice: AirPlayDevice? = null
    private var currentIsPipeSession: Boolean = false
    private var volumeFlushScheduled = false

    val snapshot: EngineSnapshot
        get() = snapshotRef.get()

    fun isCurrentSession(sessionId: Long): Boolean = sessionId == activeSessionId

    fun getNativeVersion(): String = runCatching { nativeGetVersion() }.getOrElse { "unloaded: ${it.message}" }

    fun publishSyncStateToNative(active: Boolean, timestampOffsetMs: Long, outputLatencyMs: Long): Boolean {
        return runCatching {
            nativePublishSyncState(active, timestampOffsetMs, outputLatencyMs)
        }.getOrDefault(false)
    }

    fun startNativeFlushListener() {
        runCatching { nativeStartFlushListener() }
    }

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
    ): Boolean = synchronized(lifecycleLock) {
        val vol = initialVolumePercent.coerceIn(0, 100)
        val sid = nextSessionId.incrementAndGet()
        val isPipe = pcmFd >= 0
        throttler.reset()
        val connectingSnap = synchronized(stateLock) {
            activeSessionId = sid
            currentDevice = device
            currentIsPipeSession = isPipe
            val seq = ++nextSnapshotSeq
            EngineSnapshot(
                sessionId = sid,
                snapshotSeq = seq,
                isPipeSession = isPipe,
                state = EngineState.CONNECTING,
                device = device,
                streamMode = "REALTIME_96",
                protocolLatencyMs = targetLatencyMs.toLong(),
                volumePercent = vol,
                message = "Connecting to ${device.name}..."
            ).also { snapshotRef.set(it) }
        }
        onSnapshotChanged(connectingSnap)

        val started = nativeStartSession(
            sid,
            device.host,
            device.port,
            device.name,
            device.id,
            pcmFd,
            true,
            targetLatencyMs,
            vol
        )
        if (!started) {
            val failedSnap = synchronized(stateLock) {
                if (activeSessionId != sid) return@synchronized null
                currentDevice = null
                currentIsPipeSession = false
                val seq = ++nextSnapshotSeq
                EngineSnapshot(
                    sessionId = sid,
                    snapshotSeq = seq,
                    isPipeSession = false,
                    state = EngineState.ERROR,
                    device = null,
                    streamMode = "IDLE",
                    protocolLatencyMs = 0L,
                    volumePercent = vol,
                    message = "Failed to start native AirPlay session"
                ).also { snapshotRef.set(it) }
            }
            if (failedSnap != null) {
                onSnapshotChanged(failedSnap)
            }
        }
        started
    }

    fun setVolume(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        val updated = synchronized(stateLock) {
            val cur = snapshotRef.get()
            if (cur.volumePercent == clamped) return@synchronized null
            val seq = ++nextSnapshotSeq
            cur.copy(snapshotSeq = seq, volumePercent = clamped).also { snapshotRef.set(it) }
        }
        if (updated != null) {
            onSnapshotChanged(updated)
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

    fun stopSession() = synchronized(lifecycleLock) {
        stopSessionInternalLocked()
    }

    /**
     * Conditional stop for MiLink pipe write failures: only tears down if the
     * currently active session is still a MiLink PCM pipe session for [deviceId],
     * preventing a stale broken pipe from killing a newly started Companion TestTone
     * or another device session.
     */
    fun stopPipeSessionIfActive(deviceId: String): Boolean = synchronized(lifecycleLock) {
        val matches = synchronized(stateLock) {
            val cur = snapshotRef.get()
            cur.isPipeSession &&
                cur.device?.id == deviceId &&
                (cur.state == EngineState.CONNECTING || cur.state == EngineState.STREAMING)
        }
        if (!matches) return@synchronized false
        stopSessionInternalLocked()
        true
    }

    private fun stopSessionInternalLocked() {
        pendingVolume.set(-1)
        lastFlushMs.set(0L)
        val stopSid = nextSessionId.incrementAndGet()
        synchronized(stateLock) {
            activeSessionId = stopSid
            currentDevice = null
            currentIsPipeSession = false
        }
        nativeStopSession()
        val idleSnap = synchronized(stateLock) {
            val seq = ++nextSnapshotSeq
            EngineSnapshot(sessionId = stopSid, snapshotSeq = seq, isPipeSession = false, state = EngineState.IDLE, message = "Stopped")
                .also { snapshotRef.set(it) }
        }
        onSnapshotChanged(idleSnap)
    }

    // Called from JNI callbackThread
    @Suppress("unused")
    private fun onNativeStateChanged(
        sessionId: Long,
        stateInt: Int,
        streamMode: String,
        latencyMs: Int,
        errorCode: Int,
        message: String
    ) {
        val next = synchronized(stateLock) {
            if (sessionId != activeSessionId) return@synchronized null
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
                currentIsPipeSession = false
            }
            val seq = ++nextSnapshotSeq
            EngineSnapshot(
                sessionId = sessionId,
                snapshotSeq = seq,
                isPipeSession = if (state == EngineState.IDLE || state == EngineState.ERROR) false else currentIsPipeSession,
                state = state,
                device = dev,
                streamMode = if (state == EngineState.STREAMING || state == EngineState.CONNECTING) streamMode else "IDLE",
                protocolLatencyMs = if (state == EngineState.STREAMING) latencyMs.toLong() else 0L,
                volumePercent = prev.volumePercent,
                message = if (errorCode != 0) "$message (code=$errorCode)" else message,
                localPipeLatencyMs = if (state == EngineState.STREAMING) prev.localPipeLatencyMs else AirPlayMath.DEFAULT_LOCAL_PIPE_LATENCY_MS,
                hasReceivedTelemetry = if (state == EngineState.STREAMING) prev.hasReceivedTelemetry else false,
                feedbackRttMs = if (state == EngineState.STREAMING) prev.feedbackRttMs else 0,
                retransmitCount = if (state == EngineState.STREAMING) prev.retransmitCount else 0,
                underrunCount = if (state == EngineState.STREAMING) prev.underrunCount else 0,
                overrunTrimCount = if (state == EngineState.STREAMING) prev.overrunTrimCount else 0
            ).also { snapshotRef.set(it) }
        }
        if (next != null) {
            onSnapshotChanged(next)
            if (next.state == EngineState.ERROR || next.state == EngineState.IDLE) {
                // Reclaim native threads, pipe FD and JNI global ref asynchronously
                // when a session terminates naturally without waiting for explicit stop.
                reclaimExecutor.execute {
                    runCatching { nativeReclaimEndedSession(sessionId) }
                }
            }
        }
    }

    @Suppress("unused")
    private fun onNativeTelemetry(
        sessionId: Long,
        protocolLatencyMs: Int,
        localPipeLatencyMs: Int,
        feedbackRttMs: Int,
        retransmitCount: Int,
        underrunCount: Int,
        overrunTrimCount: Int
    ) {
        val next = synchronized(stateLock) {
            if (sessionId != activeSessionId) return@synchronized null
            val prev = snapshotRef.get()
            if (prev.state != EngineState.STREAMING) return@synchronized null
            val proto = if (protocolLatencyMs > 0) protocolLatencyMs.toLong() else prev.protocolLatencyMs
            val local = localPipeLatencyMs.coerceAtLeast(0).toLong()
            val rtt = feedbackRttMs.coerceAtLeast(0)
            val retx = retransmitCount.coerceAtLeast(0)
            val under = underrunCount.coerceAtLeast(0)
            val trim = overrunTrimCount.coerceAtLeast(0)
            if (prev.hasReceivedTelemetry &&
                prev.protocolLatencyMs == proto &&
                prev.localPipeLatencyMs == local &&
                prev.feedbackRttMs == rtt &&
                prev.retransmitCount == retx &&
                prev.underrunCount == under &&
                prev.overrunTrimCount == trim
            ) {
                return@synchronized null
            }
            val seq = ++nextSnapshotSeq
            prev.copy(
                snapshotSeq = seq,
                protocolLatencyMs = proto,
                localPipeLatencyMs = local,
                hasReceivedTelemetry = true,
                feedbackRttMs = rtt,
                retransmitCount = retx,
                underrunCount = under,
                overrunTrimCount = trim
            ).also { snapshotRef.set(it) }
        }
        if (next != null) {
            onSnapshotChanged(next)
        }
    }

    @Suppress("unused")
    private fun onNativeLog(line: String) {
        onLog(line)
    }

    @Suppress("unused")
    private fun onNativeFlushRequested() {
        onNativeFlushHint()
    }

    private external fun nativeGetVersion(): String
    private external fun nativePublishSyncState(active: Boolean, timestampOffsetMs: Long, outputLatencyMs: Long): Boolean
    private external fun nativeStartFlushListener()
    private external fun nativeStartSession(
        sessionId: Long,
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
    private external fun nativeReclaimEndedSession(sessionId: Long)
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
