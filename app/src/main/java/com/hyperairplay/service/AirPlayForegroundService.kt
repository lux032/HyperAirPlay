package com.hyperairplay.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.hyperairplay.ui.MainActivity

class AirPlayForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var silentKeepAliveTrack: AudioTrack? = null
    private var silentKeepAliveThread: Thread? = null
    @Volatile
    private var silentKeepAliveRunning: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                releaseLocks()
                HyperAirPlayCoordinator.getInstance(this).stopSession()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                releaseLocks()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                acquireLocks()
                val deviceName = intent?.getStringExtra(EXTRA_DEVICE_NAME).orEmpty().ifEmpty { "AirPlay 2" }
                val detail = intent?.getStringExtra(EXTRA_DETAIL).orEmpty()
                val notif = buildNotification(deviceName, detail)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NOTIF_ID,
                        notif,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                    )
                } else {
                    startForeground(NOTIF_ID, notif)
                }
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        releaseLocks()
        super.onDestroy()
    }

    private fun acquireLocks() {
        runCatching {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HyperAirPlay::StreamWakeLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire()
            }
        }
        runCatching {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "HyperAirPlay::StreamWifiLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        }
        startSilentKeepAliveTrack()
    }

    private fun releaseLocks() {
        stopSilentKeepAliveTrack()
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
    }

    /**
     * Keeps UID registered as an active non-muted audio-playing app in AudioFlinger so MIUI 14 /
     * HyperOS GreezeManager Launch Mode (LM FZ) never freezes com.hyperairplay for 3s during app
     * switches. Uses MODE_STREAM at normal 1.0f gain with all-zero PCM (~0.01% CPU, bit-exact 0
     * mixed into r_submix, never wakes speaker DAC while AudioPolicy Loopback is active).
     */
    private fun startSilentKeepAliveTrack() {
        if (silentKeepAliveRunning) return
        runCatching {
            val sr = 44100
            val minBuf = AudioTrack.getMinBufferSize(
                sr,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4410 * 2)
            val bufBytes = maxOf(minBuf, 8820 * 2) // >= 200ms buffer
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sr)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(bufBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            if (track.state != AudioTrack.STATE_INITIALIZED) {
                track.release()
                return
            }
            track.setVolume(1.0f)
            track.play()
            silentKeepAliveTrack = track
            silentKeepAliveRunning = true
            isSilentAudioActive = true
            silentKeepAliveThread = Thread({
                val zeros = ByteArray(4410 * 2) // 100ms of digital zeros
                try {
                    while (silentKeepAliveRunning) {
                        val written = track.write(zeros, 0, zeros.size, AudioTrack.WRITE_BLOCKING)
                        if (written < 0) break
                    }
                } catch (_: Throwable) {
                }
            }, "HyperAirPlay-KeepAliveAudio").apply {
                isDaemon = true
                start()
            }
            android.util.Log.i("HyperAirPlayFGS", "Silent keep-alive AudioTrack (MODE_STREAM) started")
        }.onFailure {
            android.util.Log.w("HyperAirPlayFGS", "Failed to start silent keep-alive AudioTrack: ${it.message}")
        }
    }

    private fun stopSilentKeepAliveTrack() {
        silentKeepAliveRunning = false
        isSilentAudioActive = false
        val track = silentKeepAliveTrack
        silentKeepAliveTrack = null
        val thread = silentKeepAliveThread
        silentKeepAliveThread = null
        runCatching { track?.pause() }
        runCatching { track?.flush() }
        runCatching { track?.stop() }
        runCatching { thread?.interrupt() }
        runCatching { track?.release() }
    }

    private fun buildNotification(deviceName: String, detail: String): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "AirPlay 2 音频流转",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "保持 AirPlay 2 后台音频流转稳定运行"
        }
        nm.createNotificationChannel(channel)

        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val disconnectIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AirPlayForegroundService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("正在投射到 $deviceName")
            .setContentText(detail.ifEmpty { "AirPlay 2 音频播放中" })
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "断开", disconnectIntent)
            .build()
    }

    companion object {
        @Volatile
        var isSilentAudioActive: Boolean = false
            private set

        private const val CHANNEL_ID = "hyperairplay_session"
        private const val NOTIF_ID = 1001
        const val ACTION_UPDATE = "com.hyperairplay.action.UPDATE_FGS"
        const val ACTION_DISCONNECT = "com.hyperairplay.action.DISCONNECT"
        const val ACTION_STOP = "com.hyperairplay.action.STOP_FGS"
        private const val EXTRA_DEVICE_NAME = "device_name"
        private const val EXTRA_DETAIL = "detail"

        fun startOrUpdate(context: Context, deviceName: String, detail: String) {
            val intent = Intent(context, AirPlayForegroundService::class.java).apply {
                action = ACTION_UPDATE
                putExtra(EXTRA_DEVICE_NAME, deviceName)
                putExtra(EXTRA_DETAIL, detail)
            }
            runCatching { context.startForegroundService(intent) }
        }

        fun stop(context: Context) {
            val intent = Intent(context, AirPlayForegroundService::class.java).setAction(ACTION_STOP)
            runCatching { context.stopService(intent) }
        }
    }
}
