package com.hyperairplay.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.view.Choreographer
import android.view.View
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.hyperairplay.databinding.ActivityMainBinding
import com.hyperairplay.discovery.AirPlayDevice
import com.hyperairplay.discovery.DeviceCompatibility
import com.hyperairplay.engine.AirPlayMath
import com.hyperairplay.engine.EngineState
import com.hyperairplay.service.AcousticCalibrator
import com.hyperairplay.service.AcousticCalibratorMath
import com.hyperairplay.service.DiagnosticLogBuffer
import com.hyperairplay.service.HyperAirPlayCoordinator
import com.hyperairplay.sync.LatencySyncState
import com.hyperairplay.xposed.ModuleStatus
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

class MainActivity : AppCompatActivity(), HyperAirPlayCoordinator.UiListener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var coordinator: HyperAirPlayCoordinator
    private val logListener = { runOnUiThread { refreshLogs() } }

    private var isTrackingAvSync = false
    private var isUpdatingSwitch = false
    private var isAutoCalibrating = false
    private var lastRenderedDevicesKey: String = ""

    // Built-in visual-audio clap/flash sync tester (zero permissions)
    private val clapRunning = AtomicBoolean(false)
    private val lastClickPlayheadNs = AtomicLong(0L)
    private val lastClickUsingTimestamp = AtomicBoolean(false)
    private var clapAudioThread: Thread? = null
    private var clapAudioTrack: AudioTrack? = null
    private val clapFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!clapRunning.get()) return
            renderClapFlash(frameTimeNanos)
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        coordinator = HyperAirPlayCoordinator.getInstance(this)
        requestNotificationPermissionIfNeeded()
        setupControls()
        handleIntentCommand(intent)
        refreshUi()
        refreshLogs()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntentCommand(intent)
    }

    override fun onStart() {
        super.onStart()
        coordinator.addUiListener(this)
        DiagnosticLogBuffer.addListener(logListener)
        coordinator.triggerScan()
        refreshUi()
        refreshLogs()
    }

    override fun onStop() {
        super.onStop()
        stopClapTest()
        coordinator.removeUiListener(this)
        DiagnosticLogBuffer.removeListener(logListener)
    }

    override fun onDestroy() {
        stopClapTest()
        if (isAutoCalibrating) {
            coordinator.cancelAcousticCalibration()
            isAutoCalibrating = false
        }
        super.onDestroy()
    }

    override fun onUiStateChanged() {
        runOnUiThread { refreshUi() }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_RECORD_AUDIO) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startAcousticCalibrationFlow()
            } else {
                Toast.makeText(this, "需要麦克风权限才能进行一键自动校准", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun setupControls() {
        binding.btnBatteryExempt.setOnClickListener {
            requestBatteryExemption()
        }

        binding.btnRescan.setOnClickListener {
            coordinator.triggerScan()
            Toast.makeText(this, "已触发局域网 AirPlay 扫描", Toast.LENGTH_SHORT).show()
        }

        binding.btnDisconnect.setOnClickListener {
            stopClapTest()
            if (isAutoCalibrating) {
                coordinator.cancelAcousticCalibration()
                isAutoCalibrating = false
            }
            coordinator.stopSession()
        }

        binding.seekVolume.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                binding.tvVolumeLabel.text = "音箱音量: $progress%"
                if (fromUser) {
                    coordinator.setVolume(progress)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        // Range: -250ms .. +400ms in 5ms steps (0..130 -> progress * 5 - 250)
        binding.seekAvSync.max = AV_SYNC_SEEK_MAX
        binding.seekAvSync.progress = offsetMsToProgress(LatencySyncState.get().calibrationOffsetMs)
        binding.seekAvSync.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val offsetMs = progressToOffsetMs(progress)
                    coordinator.setCalibrationOffsetMs(offsetMs)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isTrackingAvSync = true
            }
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isTrackingAvSync = false
                refreshUi()
            }
        })

        binding.btnSyncMinus5.setOnClickListener {
            val next = (LatencySyncState.get().calibrationOffsetMs - 5L)
                .coerceIn(LatencySyncState.MIN_CALIBRATION_OFFSET_MS, LatencySyncState.MAX_CALIBRATION_OFFSET_MS)
            coordinator.setCalibrationOffsetMs(next)
        }
        binding.btnSyncReset.setOnClickListener {
            coordinator.setCalibrationOffsetMs(0L)
        }
        binding.btnSyncPlus5.setOnClickListener {
            val next = (LatencySyncState.get().calibrationOffsetMs + 5L)
                .coerceIn(LatencySyncState.MIN_CALIBRATION_OFFSET_MS, LatencySyncState.MAX_CALIBRATION_OFFSET_MS)
            coordinator.setCalibrationOffsetMs(next)
        }

        binding.switchRtspFlush.isChecked = coordinator.isRtspFlushEnabled()
        binding.switchRtspFlush.setOnCheckedChangeListener { _, isChecked ->
            if (!isUpdatingSwitch) {
                coordinator.setRtspFlushEnabled(isChecked)
            }
        }

        binding.btnLatencyLow.setOnClickListener {
            coordinator.setTargetLatencyMs(AirPlayMath.LATENCY_PRESET_LOW_MS)
            Toast.makeText(this, "已设为低延迟 280ms（下次连接生效）", Toast.LENGTH_SHORT).show()
        }
        binding.btnLatencyBalanced.setOnClickListener {
            coordinator.setTargetLatencyMs(AirPlayMath.LATENCY_PRESET_BALANCED_MS)
            Toast.makeText(this, "已设为均衡 350ms（推荐，下次连接生效）", Toast.LENGTH_SHORT).show()
        }
        binding.btnLatencyStable.setOnClickListener {
            coordinator.setTargetLatencyMs(AirPlayMath.LATENCY_PRESET_STABLE_MS)
            Toast.makeText(this, "已设为稳流 500ms（抗弱网，下次连接生效）", Toast.LENGTH_SHORT).show()
        }

        binding.btnClapTest.setOnClickListener {
            if (clapRunning.get()) {
                stopClapTest()
            } else {
                startClapTest()
            }
        }

        binding.btnAutoCalibrate.setOnClickListener {
            if (isAutoCalibrating) {
                coordinator.cancelAcousticCalibration()
                isAutoCalibrating = false
                binding.btnAutoCalibrate.text = "一键麦克风自动校准"
                binding.tvAutoCalStatus.visibility = View.VISIBLE
                binding.tvAutoCalStatus.text = "自动校准已取消"
            } else {
                requestAndStartAcousticCalibration()
            }
        }

        binding.btnCopyLog.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("HyperAirPlayLogs", DiagnosticLogBuffer.snapshotText()))
            Toast.makeText(this, "日志已复制", Toast.LENGTH_SHORT).show()
        }

        binding.btnClearLog.setOnClickListener {
            DiagnosticLogBuffer.clear()
        }
    }

    private fun requestAndStartAcousticCalibration() {
        if (coordinator.engine.snapshot.state != EngineState.STREAMING) {
            Toast.makeText(this, "请先通过妙播连接 AirPlay 音箱进入播放状态后再自动校准", Toast.LENGTH_SHORT).show()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_RECORD_AUDIO)
            return
        }
        startAcousticCalibrationFlow()
    }

    private fun startAcousticCalibrationFlow() {
        stopClapTest()
        isAutoCalibrating = true
        binding.btnAutoCalibrate.text = "取消自动校准"
        binding.tvAutoCalStatus.visibility = View.VISIBLE
        binding.tvAutoCalStatus.text = "准备麦克风校准，请保持环境安静并将手机置于听音位..."

        coordinator.runAcousticCalibration(
            onProgress = { status ->
                runOnUiThread {
                    if (isAutoCalibrating) {
                        binding.tvAutoCalStatus.visibility = View.VISIBLE
                        binding.tvAutoCalStatus.text = status
                    }
                }
            },
            onResult = { result: AcousticCalibrator.Result ->
                runOnUiThread {
                    isAutoCalibrating = false
                    binding.btnAutoCalibrate.text = "一键麦克风自动校准"
                    binding.tvAutoCalStatus.visibility = View.VISIBLE
                    if (result.success) {
                        binding.tvAutoCalStatus.text = "校准成功：${result.message}"
                    } else {
                        binding.tvAutoCalStatus.text = "校准未完成：${result.message}"
                    }
                    refreshUi()
                }
            }
        )
    }

    private fun startClapTest() {
        if (!clapRunning.compareAndSet(false, true)) return
        lastClickPlayheadNs.set(0L)
        lastClickUsingTimestamp.set(false)
        binding.btnClapTest.text = "停止打板测试"
        binding.clapTestContainer.visibility = View.VISIBLE
        binding.viewClapFlash.setBackgroundColor(CLAP_COLOR_IDLE)
        binding.tvClapStatus.text = "打板测试启动中：请观察绿光闪烁与音箱滴声是否同步..."

        Choreographer.getInstance().postFrameCallback(clapFrameCallback)

        clapAudioThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val sampleRate = CLAP_SAMPLE_RATE
            val chunkFrames = CLAP_CHUNK_FRAMES // 882 frames = 20ms
            val minBufBytes = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(chunkFrames * 2 * 4)

            val track = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build()
                    )
                    .setBufferSizeInBytes(minBufBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            }.getOrNull()

            if (track == null || track.state != AudioTrack.STATE_INITIALIZED) {
                runCatching { track?.release() }
                runOnUiThread {
                    stopClapTest()
                    Toast.makeText(this, "打板测试 AudioTrack 初始化失败", Toast.LENGTH_SHORT).show()
                }
                return@Thread
            }

            clapAudioTrack = track
            val clickChunk = buildClickPcmChunk(sampleRate, chunkFrames)
            // ±12 LSB (-68 dBFS) background keeps RaopSender in active steady-state buffering
            // identical to continuous video playback instead of silence-trimmed idle ring.
            val ditherChunk = ShortArray(chunkFrames) { idx ->
                when (idx and 3) {
                    0 -> 12
                    2 -> -12
                    else -> 0
                }
            }
            val playTs = AudioTimestamp()
            var prevTsFrame = -1L
            var prevTsNano = -1L
            var hasAdvancingTs = false
            var writtenFrames = 0L
            var chunkIndex = 0L

            try {
                track.play()
                while (clapRunning.get()) {
                    val isClickBeat = (chunkIndex % CLAP_CHUNKS_PER_BEAT) == 0L
                    if (isClickBeat) {
                        val nowNs = System.nanoTime()
                        val gotTs = runCatching { track.getTimestamp(playTs) }.getOrDefault(false)
                        if (gotTs && AcousticCalibratorMath.isSaneTrackTimestamp(
                                playTs.framePosition,
                                playTs.nanoTime,
                                writtenFrames,
                                nowNs,
                                sampleRate
                            )
                        ) {
                            if (prevTsFrame > 0L && AcousticCalibratorMath.isAdvancingTimestamp(
                                    prevTsFrame,
                                    prevTsNano,
                                    playTs.framePosition,
                                    playTs.nanoTime,
                                    sampleRate
                                )
                            ) {
                                hasAdvancingTs = true
                            }
                            prevTsFrame = playTs.framePosition
                            prevTsNano = playTs.nanoTime
                        }
                        if (hasAdvancingTs && prevTsFrame > 0L) {
                            val tsExitNs = AcousticCalibratorMath.projectTimestampNs(
                                anchorFrame = prevTsFrame,
                                anchorNanoTime = prevTsNano,
                                targetFrame = writtenFrames,
                                sampleRate = sampleRate
                            )
                            lastClickUsingTimestamp.set(true)
                            lastClickPlayheadNs.set(tsExitNs)
                        } else {
                            val headPos = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                            val queuedFrames = (writtenFrames - headPos).coerceAtLeast(0L)
                            val playheadExitNs = nowNs + (queuedFrames * 1_000_000_000L) / sampleRate
                            lastClickUsingTimestamp.set(false)
                            lastClickPlayheadNs.set(playheadExitNs)
                        }
                    }
                    val buf = if (isClickBeat) clickChunk else ditherChunk
                    val written = track.write(buf, 0, buf.size, AudioTrack.WRITE_BLOCKING)
                    if (written <= 0) break
                    writtenFrames += written
                    chunkIndex++
                }
            } catch (_: Throwable) {
                // Stopped or released
            } finally {
                runCatching { track.pause() }
                runCatching { track.flush() }
                runCatching { track.release() }
                if (clapAudioTrack === track) {
                    clapAudioTrack = null
                }
            }
        }, "HyperAirPlay-ClapTest").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopClapTest() {
        if (!clapRunning.getAndSet(false)) return
        Choreographer.getInstance().removeFrameCallback(clapFrameCallback)
        runCatching { clapAudioTrack?.pause() }
        runCatching { clapAudioTrack?.flush() }
        clapAudioThread?.interrupt()
        clapAudioThread = null
        binding.btnClapTest.text = "内置音画打板测试"
        binding.clapTestContainer.visibility = View.GONE
        binding.viewClapFlash.setBackgroundColor(CLAP_COLOR_IDLE)
    }

    private fun renderClapFlash(frameTimeNanos: Long) {
        val playheadNs = lastClickPlayheadNs.get()
        if (playheadNs <= 0L) return
        val syncSnap = LatencySyncState.get()
        val usingTs = lastClickUsingTimestamp.get()
        val visualDelayMs = if (!syncSnap.active) {
            0L
        } else if (usingTs) {
            syncSnap.timestampOffsetMs
        } else {
            syncSnap.outputLatencyMs
        }
        val targetNs = playheadNs + visualDelayMs * 1_000_000L
        val deltaMs = (frameTimeNanos - targetNs) / 1_000_000.0

        val color = when {
            deltaMs in 0.0..120.0 -> {
                val intensity = (1.0 - (deltaMs / 120.0)).coerceIn(0.0, 1.0)
                val alpha = (60 + (195 * intensity)).roundToInt().coerceIn(0, 255)
                Color.argb(alpha, 0, 230, 118)
            }
            deltaMs in -150.0..0.0 -> {
                val approach = (1.0 + (deltaMs / 150.0)).coerceIn(0.0, 1.0)
                val alpha = (25 + (65 * approach)).roundToInt().coerceIn(0, 255)
                Color.argb(alpha, 255, 193, 7)
            }
            else -> CLAP_COLOR_IDLE
        }
        binding.viewClapFlash.setBackgroundColor(color)
        val clockLabel = if (usingTs) "getTimestamp" else "playbackHead"
        binding.tvClapStatus.text =
            "打板中 (1Hz, $clockLabel)：画面延迟 ${visualDelayMs}ms；若绿闪比滴声早点 +5ms，反之点 -5ms"
    }

    private fun buildClickPcmChunk(sampleRate: Int, chunkFrames: Int): ShortArray {
        val pcm = ShortArray(chunkFrames)
        val clickFrames = ((sampleRate * 15) / 1000).coerceAtMost(chunkFrames) // 15ms crisp 1kHz click
        for (i in 0 until clickFrames) {
            val env = 0.5 * (1.0 - cos((2.0 * PI * i) / (clickFrames - 1).coerceAtLeast(1)))
            val wave = sin(2.0 * PI * 1000.0 * i / sampleRate)
            pcm[i] = (wave * env * 18000.0).roundToInt().toShort()
        }
        return pcm
    }

    private fun handleIntentCommand(intent: Intent?) {
        val action = intent?.getStringExtra("action") ?: return
        when (action) {
            "test_tone" -> {
                val host = intent.getStringExtra("host") ?: return
                val port = intent.getIntExtra("port", 7000)
                val name = intent.getStringExtra("name") ?: host
                val dev = AirPlayDevice(
                    id = "MANUAL-$host:$port",
                    name = name,
                    host = host,
                    port = port,
                    hasAirPlayService = true,
                    compatibility = DeviceCompatibility.COMPATIBLE
                )
                val vol = intent.getIntExtra("volume", 35)
                val latencyMs = intent.getIntExtra(
                    "latency_ms",
                    coordinator.getTargetLatencyMs()
                )
                coordinator.engine.setVolume(vol)
                coordinator.startTestTone(dev, latencyMs)
            }
            "volume" -> {
                val vol = intent.getIntExtra("volume", 40)
                coordinator.setVolume(vol)
            }
            "calibration" -> {
                val offset = intent.getLongExtra("offset_ms", 0L)
                coordinator.setCalibrationOffsetMs(offset)
            }
            "stop" -> coordinator.stopSession()
        }
    }

    private fun refreshUi() {
        val selfActive = ModuleStatus.isModuleActive()
        val milinkActive = coordinator.miLinkHookActive
        val statusText = buildString {
            append(if (milinkActive) "已激活：com.milink.service 妙播注入在线" else "等待连接 com.milink.service 注入钩子")
            append(" | Vector自检: ")
            append(if (selfActive) "OK" else "未激活")
            append("\n引擎: ")
            append(coordinator.engine.getNativeVersion())
        }
        binding.tvModuleStatus.text = statusText
        binding.tvScopeHint.text = if (milinkActive) {
            "${coordinator.miLinkHookDetail}\n视频音画同步推荐勾选: YouTube / TikTok / 抖音 / B站 / Chrome"
        } else {
            "请在 Vector 勾选 com.milink.service（必选）及 YouTube/TikTok/抖音/B站（音画同步），并重启 com.milink.service"
        }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val ignoringBattery = pm.isIgnoringBatteryOptimizations(packageName)
        binding.tvBatteryStatus.text = if (ignoringBattery) {
            "后台保活: 已加入电池无限制白名单（防澎湃OS墓碑冻结）"
        } else {
            "⚠ 未豁免省电限制：澎湃OS切后台 3 秒后将冻结本应用导致断流！"
        }
        binding.tvBatteryStatus.setTextColor(
            if (ignoringBattery) Color.parseColor("#2E7D32") else Color.parseColor("#C62828")
        )
        binding.btnBatteryExempt.visibility = if (ignoringBattery) View.GONE else View.VISIBLE

        val snap = coordinator.engine.snapshot
        val syncSnap = LatencySyncState.get()
        binding.tvSessionStatus.text = when (snap.state) {
            EngineState.IDLE -> "当前会话: 空闲"
            EngineState.CONNECTING -> "正在连接: ${snap.device?.name.orEmpty()}..."
            EngineState.STREAMING -> "正在播放: ${snap.device?.name.orEmpty()} (${snap.streamMode})"
            EngineState.ERROR -> "连接异常: ${snap.message}"
        }
        binding.btnDisconnect.isEnabled = snap.state == EngineState.CONNECTING || snap.state == EngineState.STREAMING

        if (binding.seekVolume.progress != snap.volumePercent) {
            binding.seekVolume.progress = snap.volumePercent
        }
        binding.tvVolumeLabel.text = "音箱音量: ${snap.volumePercent}%"

        val deviceLabel = coordinator.getCalibrationDeviceLabel()
        val sign = if (syncSnap.calibrationOffsetMs > 0) "+" else ""
        binding.tvAvSyncLabel.text =
            "A/V Sync [$deviceLabel]: ${sign}${syncSnap.calibrationOffsetMs} ms | 时间戳补偿 ${syncSnap.timestampOffsetMs} ms / 播放输出 ${syncSnap.outputLatencyMs} ms"

        val protoMs = syncSnap.protocolLatencyMs
        val pipeMs = syncSnap.localPipeLatencyMs
        binding.tvTelemetryLabel.text =
            "协议 ${protoMs}ms + 本地 ~${pipeMs}ms + 微调 ${sign}${syncSnap.calibrationOffsetMs}ms | RTT ${snap.feedbackRttMs}ms | 重传 ${snap.retransmitCount} | 欠载 ${snap.underrunCount} 裁剪 ${snap.overrunTrimCount}"

        val targetAvProgress = offsetMsToProgress(syncSnap.calibrationOffsetMs)
        if (!isTrackingAvSync && binding.seekAvSync.progress != targetAvProgress) {
            binding.seekAvSync.progress = targetAvProgress
        }

        val flushEnabled = coordinator.isRtspFlushEnabled()
        if (binding.switchRtspFlush.isChecked != flushEnabled) {
            isUpdatingSwitch = true
            binding.switchRtspFlush.isChecked = flushEnabled
            isUpdatingSwitch = false
        }

        val targetLatMs = coordinator.getTargetLatencyMs()
        val presetName = when (targetLatMs) {
            AirPlayMath.LATENCY_PRESET_LOW_MS -> "低延迟 ${targetLatMs}ms"
            AirPlayMath.LATENCY_PRESET_STABLE_MS -> "稳流 ${targetLatMs}ms"
            else -> "均衡 ${targetLatMs}ms"
        }
        binding.tvLatencyPresetLabel.text = "缓冲策略 (重连生效): $presetName"
        binding.btnLatencyLow.alpha = if (targetLatMs == AirPlayMath.LATENCY_PRESET_LOW_MS) 1.0f else 0.55f
        binding.btnLatencyBalanced.alpha = if (targetLatMs == AirPlayMath.LATENCY_PRESET_BALANCED_MS) 1.0f else 0.55f
        binding.btnLatencyStable.alpha = if (targetLatMs == AirPlayMath.LATENCY_PRESET_STABLE_MS) 1.0f else 0.55f

        val allDevices = coordinator.getAllDevices()
        val devicesKey = "${snap.device?.id.orEmpty()}|" + allDevices.joinToString(";") {
            "${it.id}:${it.name}:${it.host}:${it.port}:${it.manufacturer}:${it.model}:${it.compatibility.name}:${it.isCompatible}:${it.incompatibilityReason.orEmpty()}"
        }
        if (devicesKey != lastRenderedDevicesKey) {
            lastRenderedDevicesKey = devicesKey
            renderDevices(allDevices, snap.device?.id)
        }
    }

    private fun renderDevices(devices: List<AirPlayDevice>, activeDeviceId: String?) {
        val container = binding.deviceListContainer
        container.removeAllViews()
        if (devices.isEmpty()) {
            container.addView(TextView(this).apply {
                text = "暂未发现局域网 AirPlay 设备，请确认手机与音箱在同一 Wi-Fi 并点击「重新扫描」。"
                alpha = 0.7f
                setPadding(8, 16, 8, 16)
            })
            return
        }

        for (dev in devices) {
            val card = MaterialCardView(this).apply {
                radius = 32f
                cardElevation = 2f
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = 16 }
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(32, 24, 32, 24)
            }
            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val title = TextView(this).apply {
                val activeTag = if (dev.id == activeDeviceId) " [播放中]" else ""
                text = "${dev.name}$activeTag"
                textSize = 16f
                setTypeface(null, android.graphics.Typeface.BOLD)
                alpha = if (dev.isCompatible) 1f else 0.5f
            }
            val meta = TextView(this).apply {
                val modelInfo = listOf(dev.manufacturer, dev.model).filter { it.isNotBlank() }.joinToString(" ")
                text = buildString {
                    append("${dev.host}:${dev.port}")
                    if (modelInfo.isNotBlank()) append(" · $modelInfo")
                    if (!dev.isCompatible) {
                        append("\n不可用: ${dev.incompatibilityReason ?: dev.compatibility.name}")
                    } else {
                        append("\nAirPlay 2 兼容 (已注入小米妙播)")
                    }
                }
                textSize = 12f
                alpha = if (dev.isCompatible) 0.75f else 0.45f
            }
            infoCol.addView(title)
            infoCol.addView(meta)
            row.addView(infoCol)

            if (dev.isCompatible) {
                val btn = MaterialButton(this).apply {
                    text = if (dev.id == activeDeviceId) "停止" else "测试播放"
                    setOnClickListener {
                        if (dev.id == activeDeviceId) {
                            coordinator.stopSession()
                        } else {
                            coordinator.startTestTone(dev)
                        }
                    }
                }
                row.addView(btn)
            }

            card.addView(row)
            container.addView(card)
        }
    }

    private fun refreshLogs() {
        val text = DiagnosticLogBuffer.snapshotText()
        binding.tvLogs.text = if (text.isBlank()) "(暂无日志)" else text
    }

    private fun requestBatteryExemption() {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        runCatching { startActivity(intent) }.onFailure {
            runCatching {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
            }
        }
    }

    companion object {
        private const val REQ_NOTIFICATIONS = 100
        private const val REQ_RECORD_AUDIO = 101
        private const val AV_SYNC_SEEK_MIN_MS = -250L
        private const val AV_SYNC_SEEK_STEP_MS = 5L
        private const val AV_SYNC_SEEK_MAX = 130 // (-250..+400ms in 5ms steps)
        private const val CLAP_SAMPLE_RATE = 44100
        private const val CLAP_CHUNK_FRAMES = 882 // 20ms
        private const val CLAP_CHUNKS_PER_BEAT = 50L // 1000ms
        private const val CLAP_COLOR_IDLE = 0x22888888

        private fun offsetMsToProgress(offsetMs: Long): Int {
            return ((offsetMs - AV_SYNC_SEEK_MIN_MS) / AV_SYNC_SEEK_STEP_MS)
                .toInt()
                .coerceIn(0, AV_SYNC_SEEK_MAX)
        }

        private fun progressToOffsetMs(progress: Int): Long {
            return AV_SYNC_SEEK_MIN_MS + progress.coerceIn(0, AV_SYNC_SEEK_MAX) * AV_SYNC_SEEK_STEP_MS
        }
    }
}
