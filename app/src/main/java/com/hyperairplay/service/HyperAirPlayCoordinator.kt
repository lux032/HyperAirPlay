package com.hyperairplay.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.RemoteCallbackList
import android.os.SystemClock
import android.util.Log
import com.hyperairplay.discovery.AirPlayDevice
import com.hyperairplay.discovery.AirPlayDeviceRegistry
import com.hyperairplay.discovery.MdnsDiscoveryClient
import com.hyperairplay.engine.AirPlayMath
import com.hyperairplay.engine.AirPlayNativeEngine
import com.hyperairplay.engine.EngineSnapshot
import com.hyperairplay.engine.EngineState
import com.hyperairplay.ipc.AirPlayDeviceParcel
import com.hyperairplay.ipc.IAirPlayBridgeCallback
import com.hyperairplay.sync.LatencySyncProvider
import com.hyperairplay.sync.LatencySyncState
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

class HyperAirPlayCoordinator private constructor(private val appContext: Context) {

    interface UiListener {
        fun onUiStateChanged()
    }

    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    val registry = AirPlayDeviceRegistry()
    val discovery = MdnsDiscoveryClient(appContext, registry) { log(it) }
    val bridgeCallbacks = RemoteCallbackList<IAirPlayBridgeCallback>()
    private val bridgeBroadcastLock = Any()
    private val sessionEventExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "HyperAirPlay-CoordEvents").apply { isDaemon = true }
    }
    private val uiListeners = CopyOnWriteArrayList<UiListener>()
    private val acousticCalibrator = AcousticCalibrator()

    @Volatile
    private var volumeReceiverRegistered = false

    @Volatile
    private var playbackCallbackRegistered = false

    @Volatile
    private var suppressStreamBroadcastUntilMs = 0L

    @Volatile
    private var lastBroadcastStateKey: String = ""

    private var lastActiveDeviceId: String = ""
    private var lastLoadedCalDeviceId: String? = null
    private var lastProcessedSnapshotSeq: Long = 0L

    @Volatile
    private var lastPublishedSyncKey: String = ""

    @Volatile
    private var lastFlushTriggerMs: Long = 0L

    @Volatile
    private var activeMediaCount: Int = 0

    @Volatile
    private var activeMediaSinceMs: Long = 0L

    private val emaLock = Any()
    private var emaInitialized: Boolean = false
    private var emaLocalPipeMs: Double = AirPlayMath.DEFAULT_LOCAL_PIPE_LATENCY_MS.toDouble()
    private var publishedLocalPipeMs: Long = AirPlayMath.DEFAULT_LOCAL_PIPE_LATENCY_MS

    private val hardwareVolumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_VOLUME_CHANGED) return
            if (engine.snapshot.state != EngineState.STREAMING) return
            val streamType = intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, -1)
            if (streamType != AudioManager.STREAM_MUSIC) return
            if (SystemClock.uptimeMillis() < suppressStreamBroadcastUntilMs) return
            val newVal = intent.getIntExtra(EXTRA_VOLUME_STREAM_VALUE, -1)
            val prevVal = intent.getIntExtra(EXTRA_PREV_VOLUME_STREAM_VALUE, -1)
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (newVal < 0 || newVal == prevVal || maxVol <= 0) return
            val pct = ((newVal * 100.0) / maxVol).roundToInt().coerceIn(0, 100)
            log("[VolumeKey] STREAM_MUSIC $prevVal -> $newVal/$maxVol => AirPlay ${pct}%")
            setVolume(pct, syncSystemStream = false)
        }
    }

    private val audioFlushReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != LatencySyncProvider.ACTION_AUDIO_FLUSH) return
            triggerFlushIfStreaming("AvSyncHook")
        }
    }

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            val rawCount = configs?.count { cfg ->
                val usage = cfg.audioAttributes.usage
                usage == AudioAttributes.USAGE_MEDIA ||
                    usage == AudioAttributes.USAGE_GAME ||
                    usage == AudioAttributes.USAGE_UNKNOWN
            } ?: 0
            // Exclude our own zero-PCM keepalive AudioTrack in AirPlayForegroundService.
            val selfTrackOffset = if (AirPlayForegroundService.isSilentAudioActive) 1 else 0
            val count = (rawCount - selfTrackOffset).coerceAtLeast(0)
            val now = SystemClock.uptimeMillis()
            val prevCount = activeMediaCount
            activeMediaCount = count
            if (prevCount == 0 && count > 0) {
                activeMediaSinceMs = now
            } else if (prevCount > 0 && count == 0) {
                // All media stopped: let natural digital silence + drainSilentRing_()
                // preserve tail fade-out without eating the AvSyncHook FLUSH debounce window.
                activeMediaSinceMs = 0L
            }
        }
    }

    @Volatile
    var miLinkHookActive: Boolean = false
        private set

    @Volatile
    var miLinkHookDetail: String = "未检测到 com.milink.service 桥接连接"
        private set

    val engine: AirPlayNativeEngine = AirPlayNativeEngine(
        onSnapshotChanged = { snap -> handleEngineSnapshot(snap) },
        onLog = { line -> log(line) },
        onNativeFlushHint = { triggerFlushIfStreaming("ZygiskNative") }
    )

    init {
        val savedSubmixMs = prefs.getLong(KEY_REAL_SUBMIX_MS, AirPlayMath.DEFAULT_REALTIME_SUBMIX_MS)
        LatencySyncState.updateRealSubmixMs(savedSubmixMs)
        loadCalibrationForDevice(null)
        registerAudioFlushReceiver()
        engine.startNativeFlushListener()

        registry.addListener(object : AirPlayDeviceRegistry.Listener {
            override fun onDevicesChanged(
                allDevices: List<AirPlayDevice>,
                compatibleDevices: List<AirPlayDevice>
            ) {
                log("[Registry] devices updated: total=${allDevices.size}, compatible=${compatibleDevices.size}")
                broadcastDevicesToBridge(compatibleDevices)
                notifyUi()
            }
        })
        discovery.start()
    }

    fun addUiListener(listener: UiListener) {
        uiListeners.addIfAbsent(listener)
    }

    fun removeUiListener(listener: UiListener) {
        uiListeners.remove(listener)
    }

    fun triggerScan() {
        log("[Coordinator] trigger active mDNS scan")
        discovery.triggerActiveScan()
    }

    fun stopScan() {
        discovery.stopActiveScan()
    }

    fun getAllDevices(): List<AirPlayDevice> = registry.getAllDevices()

    fun getCompatibleDevices(): List<AirPlayDevice> = registry.getCompatibleDevices()

    fun isRtspFlushEnabled(): Boolean = prefs.getBoolean(KEY_RTSP_FLUSH_ENABLED, true)

    fun setRtspFlushEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_RTSP_FLUSH_ENABLED, enabled).apply()
        log("[Flush] RTSP FLUSH on video switch = $enabled")
        notifyUi()
    }

    fun getTargetLatencyMs(): Int {
        return prefs.getInt(KEY_TARGET_LATENCY_MS, AirPlayMath.DEFAULT_REALTIME_TARGET_LATENCY_MS)
            .coerceIn(200, 800)
    }

    fun setTargetLatencyMs(latencyMs: Int) {
        val clamped = latencyMs.coerceIn(200, 800)
        prefs.edit().putInt(KEY_TARGET_LATENCY_MS, clamped).apply()
        log("[Latency] Target buffer latency set to ${clamped}ms (takes effect on next connection)")
        notifyUi()
    }

    fun getCalibrationDeviceLabel(): String {
        return engine.snapshot.device?.name?.takeIf { it.isNotBlank() } ?: "默认"
    }

    fun setCalibrationOffsetMs(offsetMs: Long) {
        val snap = LatencySyncState.updateCalibrationOffsetMs(offsetMs)
        val deviceId = engine.snapshot.device?.id
        val key = calibrationPrefKey(deviceId)
        prefs.edit().putLong(key, snap.calibrationOffsetMs).apply()
        publishLatencySyncIfChanged()
        log(
            "[AvSync] calibration(${getCalibrationDeviceLabel()})=${snap.calibrationOffsetMs}ms " +
                "-> ts=${snap.timestampOffsetMs}ms out=${snap.outputLatencyMs}ms"
        )
        notifyUi()
    }

    fun setRealSubmixMs(submixMs: Long) {
        val snap = LatencySyncState.updateRealSubmixMs(submixMs)
        prefs.edit().putLong(KEY_REAL_SUBMIX_MS, snap.realSubmixMs).apply()
        publishLatencySyncIfChanged()
        log(
            "[AvSync] realSubmixMs=${snap.realSubmixMs}ms -> " +
                "ts=${snap.timestampOffsetMs}ms out=${snap.outputLatencyMs}ms"
        )
        notifyUi()
    }

    fun applyCalibrationResult(offsetMs: Long, realSubmixMs: Long?) {
        val snap = LatencySyncState.updateCalibration(offsetMs = offsetMs, realSubmixMs = realSubmixMs)
        val deviceId = engine.snapshot.device?.id
        val editor = prefs.edit().putLong(calibrationPrefKey(deviceId), snap.calibrationOffsetMs)
        if (realSubmixMs != null) {
            editor.putLong(KEY_REAL_SUBMIX_MS, snap.realSubmixMs)
        }
        editor.apply()
        publishLatencySyncIfChanged()
        log(
            "[AvSync] calibration(${getCalibrationDeviceLabel()})=${snap.calibrationOffsetMs}ms, " +
                "realSubmix=${snap.realSubmixMs}ms -> ts=${snap.timestampOffsetMs}ms out=${snap.outputLatencyMs}ms"
        )
        notifyUi()
    }

    fun runAcousticCalibration(
        onProgress: (String) -> Unit,
        onResult: (AcousticCalibrator.Result) -> Unit
    ) {
        if (engine.snapshot.state != EngineState.STREAMING) {
            onResult(AcousticCalibrator.Result(false, 0L, 0L, "请先连接并开始投射至 AirPlay 2 音箱后再校准"))
            return
        }
        val syncSnap = LatencySyncState.get()
        log(
            "[Calib] Starting acoustic calibration for ${getCalibrationDeviceLabel()} " +
                "(proto=${syncSnap.protocolLatencyMs}ms, local=${syncSnap.localPipeLatencyMs}ms, " +
                "submix=${syncSnap.realSubmixMs}ms, curCal=${syncSnap.calibrationOffsetMs}ms)"
        )
        acousticCalibrator.run(
            baselineProvider = {
                val live = LatencySyncState.get()
                val eng = engine.snapshot
                val rawLocalMs = if (eng.hasReceivedTelemetry) eng.localPipeLatencyMs else live.localPipeLatencyMs
                AcousticCalibrator.BaselineSnapshot(
                    protocolLatencyMs = live.protocolLatencyMs,
                    localPipeLatencyMs = rawLocalMs,
                    realSubmixMs = live.realSubmixMs
                )
            },
            onProgress = { msg ->
                mainHandler.post { onProgress(msg) }
            },
            onResult = { res ->
                if (res.success) {
                    applyCalibrationResult(res.suggestedOffsetMs, res.measuredSubmixDeltaMs)
                    log("[Calib] Auto-applied calibration: ${res.message}")
                } else {
                    log("[Calib] Calibration ended without update: ${res.message}")
                }
                mainHandler.post { onResult(res) }
            }
        )
    }

    fun cancelAcousticCalibration() {
        acousticCalibrator.cancel()
    }

    fun reportMiLinkHookActive(active: Boolean, detail: String) {
        miLinkHookActive = active
        miLinkHookDetail = detail
        log("[HookStatus] com.milink.service active=$active ($detail)")
        notifyUi()
    }

    fun startTestTone(
        device: AirPlayDevice,
        targetLatencyMs: Int = getTargetLatencyMs()
    ): Boolean {
        log("[Coordinator] start 440Hz test tone -> ${device.name} (${device.host}:${device.port}), latency=${targetLatencyMs}ms")
        return engine.startTestToneSession(
            device = device,
            targetLatencyMs = targetLatencyMs,
            initialVolumePercent = engine.snapshot.volumePercent.coerceIn(10, 100)
        )
    }

    fun startPipeSession(deviceId: String, initialVolume: Int): ParcelFileDescriptor? {
        val device = registry.getCompatibleDevices().firstOrNull { it.id == deviceId }
        if (device == null) {
            log("[Coordinator] startPipeSession failed: deviceId=$deviceId not found")
            return null
        }
        val pipe = ParcelFileDescriptor.createPipe()
        val readEnd = pipe[0]
        val writeEnd = pipe[1]
        val targetLatencyMs = getTargetLatencyMs()
        log("[Coordinator] startPipeSession -> ${device.name} (${device.host}:${device.port}), vol=$initialVolume, latency=${targetLatencyMs}ms")
        val started = try {
            engine.startPipeSession(
                device = device,
                pcmFd = readEnd.fd,
                targetLatencyMs = targetLatencyMs,
                initialVolumePercent = initialVolume
            )
        } finally {
            // Native engine dup()'d readEnd.fd; safe to close Java wrapper immediately.
            runCatching { readEnd.close() }
        }
        if (!started) {
            runCatching { writeEnd.close() }
            return null
        }
        return writeEnd
    }

    fun setVolume(percent: Int, syncSystemStream: Boolean = true) {
        val clamped = percent.coerceIn(0, 100)
        engine.setVolume(clamped)
        if (syncSystemStream && engine.snapshot.state == EngineState.STREAMING) {
            syncSystemMusicVolumeSilently(clamped)
        }
        val devId = engine.snapshot.device?.id ?: return
        broadcastVolumeToBridge(devId, clamped)
        notifyUi()
    }

    private fun registerAudioFlushReceiver() {
        runCatching {
            appContext.registerReceiver(
                audioFlushReceiver,
                IntentFilter(LatencySyncProvider.ACTION_AUDIO_FLUSH),
                Context.RECEIVER_EXPORTED
            )
        }.onFailure {
            log("[Flush] Failed to register ACTION_AUDIO_FLUSH receiver: ${it.message}")
        }
    }

    private fun registerPlaybackObserver() {
        if (playbackCallbackRegistered) return
        runCatching {
            activeMediaCount = 0
            activeMediaSinceMs = 0L
            audioManager.registerAudioPlaybackCallback(playbackCallback, mainHandler)
            playbackCallbackRegistered = true
        }.onFailure {
            log("[Flush] Failed to register AudioPlaybackCallback: ${it.message}")
        }
    }

    private fun unregisterPlaybackObserver() {
        if (!playbackCallbackRegistered) return
        runCatching { audioManager.unregisterAudioPlaybackCallback(playbackCallback) }
        playbackCallbackRegistered = false
        activeMediaCount = 0
        activeMediaSinceMs = 0L
    }

    private fun triggerFlushIfStreaming(source: String, allowRtspFlush: Boolean = true) {
        if (engine.snapshot.state != EngineState.STREAMING) return
        if (acousticCalibrator.isRunning()) return
        val now = SystemClock.uptimeMillis()
        if (now - lastFlushTriggerMs < FLUSH_DEBOUNCE_MS) return
        lastFlushTriggerMs = now
        val rtsp = allowRtspFlush && isRtspFlushEnabled()
        log("[Flush] Triggering flush via $source (rtspFlush=$rtsp)")
        engine.flushStream(sendRtspFlush = rtsp)
    }

    private fun registerHardwareVolumeObserver(initialVolumePct: Int) {
        if (!volumeReceiverRegistered) {
            runCatching {
                appContext.registerReceiver(
                    hardwareVolumeReceiver,
                    IntentFilter(ACTION_VOLUME_CHANGED),
                    Context.RECEIVER_EXPORTED
                )
                volumeReceiverRegistered = true
                log("[VolumeKey] Hardware STREAM_MUSIC volume sync active")
            }.onFailure {
                log("[VolumeKey] Failed to register volume receiver: ${it.message}")
            }
        }
        syncSystemMusicVolumeSilently(initialVolumePct)
    }

    private fun unregisterHardwareVolumeObserver() {
        if (volumeReceiverRegistered) {
            runCatching { appContext.unregisterReceiver(hardwareVolumeReceiver) }
            volumeReceiverRegistered = false
        }
    }

    private fun syncSystemMusicVolumeSilently(percent: Int) {
        runCatching {
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (maxVol <= 0) return
            val targetIdx = ((percent.coerceIn(0, 100) * maxVol) / 100.0).roundToInt().coerceIn(0, maxVol)
            val curIdx = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (curIdx != targetIdx) {
                suppressStreamBroadcastUntilMs = SystemClock.uptimeMillis() + 350L
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetIdx, 0)
            }
        }
    }

    fun stopSession() {
        val prevDevId = engine.snapshot.device?.id.orEmpty()
        log("[Coordinator] stopSession (prevDevice=$prevDevId)")
        cancelAcousticCalibration()
        engine.stopSession()
    }

    fun stopPipeSessionIfActive(deviceId: String) {
        if (engine.stopPipeSessionIfActive(deviceId)) {
            log("[Coordinator] stopPipeSessionIfActive stopped pipe session for $deviceId")
            cancelAcousticCalibration()
        } else {
            log("[Coordinator] stopPipeSessionIfActive ignored stale pipe break for $deviceId")
        }
    }

    private fun handleEngineSnapshot(snap: EngineSnapshot) {
        // Dispatch all coordinator side-effects onto a single serial executor so
        // JNI callbackThread never blocks on Coordinator/Binder work and session
        // transitions + sessionId/snapshotSeq checks execute strictly in order.
        sessionEventExecutor.execute {
            processEngineSnapshot(snap)
        }
    }

    private fun processEngineSnapshot(snap: EngineSnapshot) {
        // Drop any stale event from a superseded session OR out-of-order snapshot
        // within the same session (e.g. setVolume racing with terminal ERROR).
        if (snap.sessionId != 0L && !engine.isCurrentSession(snap.sessionId)) {
            return
        }
        if (snap.snapshotSeq > 0L) {
            if (snap.snapshotSeq <= lastProcessedSnapshotSeq) {
                return
            }
            lastProcessedSnapshotSeq = snap.snapshotSeq
        }

        val isActive = snap.state == EngineState.STREAMING
        val localPipeMs = if (isActive) {
            if (snap.hasReceivedTelemetry) {
                updateLocalPipeEma(snap.localPipeLatencyMs)
            } else if (snap.isPipeSession) {
                INITIAL_PIPE_LOCAL_LATENCY_MS
            } else {
                AirPlayMath.DEFAULT_LOCAL_PIPE_LATENCY_MS
            }
        } else {
            resetLocalPipeEma()
            AirPlayMath.DEFAULT_LOCAL_PIPE_LATENCY_MS
        }

        val targetCalDeviceId = when (snap.state) {
            EngineState.CONNECTING, EngineState.STREAMING -> snap.device?.id
            EngineState.IDLE, EngineState.ERROR -> null
        }
        if (targetCalDeviceId != lastLoadedCalDeviceId) {
            lastLoadedCalDeviceId = targetCalDeviceId
            loadCalibrationForDevice(targetCalDeviceId)
        }

        val syncSnap = LatencySyncState.updateSession(
            active = isActive,
            streamMode = snap.streamMode,
            protocolLatencyMs = snap.protocolLatencyMs,
            localPipeLatencyMs = localPipeMs
        )
        publishLatencySyncIfChanged()

        val stateKey = "${snap.sessionId}|${snap.state}|${snap.device?.id.orEmpty()}|${snap.streamMode}|${snap.protocolLatencyMs}|${snap.message}"
        val stateChanged = stateKey != lastBroadcastStateKey
        if (stateChanged) {
            lastBroadcastStateKey = stateKey
            discovery.setStreamingMode(isActive)
            val broadcastDevId: String
            when (snap.state) {
                EngineState.CONNECTING -> {
                    val dev = snap.device
                    broadcastDevId = dev?.id.orEmpty()
                    if (dev != null) {
                        lastActiveDeviceId = dev.id
                        registry.setPinnedDeviceId(dev.id)
                        AirPlayForegroundService.startOrUpdate(appContext, dev.name, "连接中...")
                    }
                }
                EngineState.STREAMING -> {
                    val dev = snap.device
                    broadcastDevId = dev?.id.orEmpty()
                    if (dev != null) {
                        lastActiveDeviceId = dev.id
                        registry.setPinnedDeviceId(dev.id)
                    }
                    registerHardwareVolumeObserver(snap.volumePercent)
                    registerPlaybackObserver()
                    dev?.let {
                        AirPlayForegroundService.startOrUpdate(
                            appContext,
                            it.name,
                            "${snap.streamMode} · 协议延迟 ${snap.protocolLatencyMs}ms"
                        )
                    }
                }
                EngineState.IDLE, EngineState.ERROR -> {
                    broadcastDevId = snap.device?.id?.takeIf { it.isNotEmpty() } ?: lastActiveDeviceId
                    lastActiveDeviceId = ""
                    cancelAcousticCalibration()
                    unregisterHardwareVolumeObserver()
                    unregisterPlaybackObserver()
                    registry.setPinnedDeviceId(null)
                    AirPlayForegroundService.stop(appContext)
                }
            }

            val stateCode = when (snap.state) {
                EngineState.IDLE -> 0
                EngineState.CONNECTING -> 1
                EngineState.STREAMING -> 2
                EngineState.ERROR -> 3
            }
            if (broadcastDevId.isNotEmpty() || stateCode != 0) {
                broadcastSessionStateToBridge(
                    broadcastDevId,
                    stateCode,
                    snap.streamMode,
                    syncSnap.effectiveLatencyMs.toInt(),
                    snap.message
                )
            }
        }
        notifyUi()
    }

    private fun updateLocalPipeEma(rawLocalPipeMs: Long): Long = synchronized(emaLock) {
        val clamped = rawLocalPipeMs.coerceIn(0L, 500L)
        if (!emaInitialized) {
            emaLocalPipeMs = clamped.toDouble()
            publishedLocalPipeMs = clamped
            emaInitialized = true
        } else {
            emaLocalPipeMs = (LOCAL_PIPE_EMA_ALPHA * clamped.toDouble()) +
                ((1.0 - LOCAL_PIPE_EMA_ALPHA) * emaLocalPipeMs)
            val candidate = emaLocalPipeMs.roundToLong()
            if (abs(candidate - publishedLocalPipeMs) >= LOCAL_PIPE_HYSTERESIS_MS) {
                publishedLocalPipeMs = candidate
            }
        }
        publishedLocalPipeMs
    }

    private fun resetLocalPipeEma() = synchronized(emaLock) {
        emaInitialized = false
        emaLocalPipeMs = AirPlayMath.DEFAULT_LOCAL_PIPE_LATENCY_MS.toDouble()
        publishedLocalPipeMs = AirPlayMath.DEFAULT_LOCAL_PIPE_LATENCY_MS
    }

    private fun calibrationPrefKey(deviceId: String?): String {
        return if (deviceId.isNullOrBlank()) {
            KEY_CALIBRATION_OFFSET_MS
        } else {
            "$KEY_CALIBRATION_DEVICE_PREFIX$deviceId"
        }
    }

    private fun loadCalibrationForDevice(deviceId: String?) {
        val fallback = prefs.getLong(KEY_CALIBRATION_OFFSET_MS, 0L)
        val saved = if (deviceId.isNullOrBlank()) {
            fallback
        } else {
            val key = calibrationPrefKey(deviceId)
            if (prefs.contains(key)) prefs.getLong(key, fallback) else fallback
        }
        LatencySyncState.updateCalibrationOffsetMs(saved)
        publishLatencySyncIfChanged()
    }

    private fun publishLatencySyncIfChanged() {
        val snap = LatencySyncState.get()
        val key = "${snap.active}|${snap.timestampOffsetMs}|${snap.outputLatencyMs}|${snap.streamMode}"
        if (key != lastPublishedSyncKey) {
            lastPublishedSyncKey = key
            LatencySyncProvider.notifyUpdated(appContext)
            broadcastLatencySyncToBridge(snap.active, snap.timestampOffsetMs, snap.outputLatencyMs, snap.streamMode)
            engine.publishSyncStateToNative(snap.active, snap.timestampOffsetMs, snap.outputLatencyMs)
        }
    }

    private fun broadcastLatencySyncToBridge(
        active: Boolean,
        timestampOffsetMs: Long,
        outputLatencyMs: Long,
        streamMode: String
    ) {
        synchronized(bridgeBroadcastLock) {
            runCatching {
                val count = bridgeCallbacks.beginBroadcast()
                try {
                    for (i in 0 until count) {
                        runCatching {
                            bridgeCallbacks.getBroadcastItem(i).onLatencySyncChanged(
                                active,
                                timestampOffsetMs,
                                outputLatencyMs,
                                streamMode
                            )
                        }
                    }
                } finally {
                    bridgeCallbacks.finishBroadcast()
                }
            }.onFailure {
                log("[Bridge] broadcastLatencySync failed: ${it.message}")
            }
        }
    }

    private fun broadcastDevicesToBridge(compatible: List<AirPlayDevice>) {
        val parcels = compatible.map { AirPlayDeviceParcel.from(it) }
        synchronized(bridgeBroadcastLock) {
            runCatching {
                val count = bridgeCallbacks.beginBroadcast()
                try {
                    for (i in 0 until count) {
                        runCatching { bridgeCallbacks.getBroadcastItem(i).onDevicesChanged(parcels) }
                    }
                } finally {
                    bridgeCallbacks.finishBroadcast()
                }
            }.onFailure {
                log("[Bridge] broadcastDevices failed: ${it.message}")
            }
        }
    }

    private fun broadcastSessionStateToBridge(
        deviceId: String,
        state: Int,
        streamMode: String,
        latencyMs: Int,
        message: String
    ) {
        synchronized(bridgeBroadcastLock) {
            runCatching {
                val count = bridgeCallbacks.beginBroadcast()
                try {
                    for (i in 0 until count) {
                        runCatching {
                            bridgeCallbacks.getBroadcastItem(i)
                                .onSessionStateChanged(deviceId, state, streamMode, latencyMs, message)
                        }
                    }
                } finally {
                    bridgeCallbacks.finishBroadcast()
                }
            }.onFailure {
                log("[Bridge] broadcastSessionState failed: ${it.message}")
            }
        }
    }

    private fun broadcastVolumeToBridge(deviceId: String, volumePercent: Int) {
        synchronized(bridgeBroadcastLock) {
            runCatching {
                val count = bridgeCallbacks.beginBroadcast()
                try {
                    for (i in 0 until count) {
                        runCatching { bridgeCallbacks.getBroadcastItem(i).onVolumeChanged(deviceId, volumePercent) }
                    }
                } finally {
                    bridgeCallbacks.finishBroadcast()
                }
            }.onFailure {
                log("[Bridge] broadcastVolume failed: ${it.message}")
            }
        }
    }

    private fun notifyUi() {
        for (l in uiListeners) {
            runCatching { l.onUiStateChanged() }
        }
    }

    fun log(msg: String) {
        Log.i(TAG, msg)
        DiagnosticLogBuffer.append(msg)
    }

    companion object {
        private const val TAG = "HyperAirPlayCoord"
        private const val PREFS_NAME = "hyper_airplay_prefs"
        private const val KEY_CALIBRATION_OFFSET_MS = "av_sync_calibration_offset_ms"
        private const val KEY_CALIBRATION_DEVICE_PREFIX = "av_sync_cal_"
        private const val KEY_REAL_SUBMIX_MS = "av_sync_real_submix_ms"
        private const val KEY_RTSP_FLUSH_ENABLED = "rtsp_flush_enabled"
        private const val KEY_TARGET_LATENCY_MS = "target_latency_ms"
        private const val LOCAL_PIPE_EMA_ALPHA = 0.50
        private const val LOCAL_PIPE_HYSTERESIS_MS = 3L
        private const val INITIAL_PIPE_LOCAL_LATENCY_MS = 36L
        private const val FLUSH_DEBOUNCE_MS = 400L
        private const val MIN_PLAY_DURATION_FOR_FLUSH_MS = 500L
        private const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        private const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        private const val EXTRA_VOLUME_STREAM_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"
        private const val EXTRA_PREV_VOLUME_STREAM_VALUE = "android.media.EXTRA_PREV_VOLUME_STREAM_VALUE"

        @Volatile
        private var instance: HyperAirPlayCoordinator? = null

        fun getInstance(context: Context): HyperAirPlayCoordinator {
            return instance ?: synchronized(this) {
                instance ?: HyperAirPlayCoordinator(context.applicationContext).also { instance = it }
            }
        }
    }
}
