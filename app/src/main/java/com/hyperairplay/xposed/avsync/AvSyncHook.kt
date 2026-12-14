package com.hyperairplay.xposed.avsync

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.hyperairplay.sync.LatencySyncProvider
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

object AvSyncHook {
    private const val TAG = "HyperAirPlay-AvSync"
    private const val COMPANION_PACKAGE = "com.hyperairplay"
    private const val MIN_PLAY_DURATION_FOR_FLUSH_MS = 500L
    private const val FLUSH_HINT_DEBOUNCE_MS = 400L

    @Volatile
    private var activeTimestampOffsetMs: Long = 0L

    @Volatile
    private var activeOutputLatencyMs: Long = 0L

    @Volatile
    private var currentMode: String = "IDLE"

    @Volatile
    private var appContext: Context? = null

    private val hooksInstalled = AtomicBoolean(false)
    private val observerRegistered = AtomicBoolean(false)
    private val nativeTimestampHooked = AtomicBoolean(false)
    private val loggedTsHit = AtomicBoolean(false)
    private val loggedTsMiss = AtomicBoolean(false)
    private val loggedLatHit = AtomicBoolean(false)
    private val loggedOutLatHit = AtomicBoolean(false)
    private val playingTracks = Collections.synchronizedMap(WeakHashMap<AudioTrack, Long>())
    private val lastFlushHintUptimeMs = AtomicLong(0L)
    private var syncThread: HandlerThread? = null
    private var syncHandler: Handler? = null
    private var currentPkg: String = ""

    fun init(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (!hooksInstalled.compareAndSet(false, true)) return
        val pkg = lpparam.packageName
        currentPkg = pkg
        exemptAudioHiddenApis()
        hookApplicationContext(lpparam)
        hookAudioTrack()
        hookAudioManager()
        Log.i(TAG, "AvSyncHook installed in $pkg")
        XposedBridge.log("$TAG: installed in $pkg")
    }

    private fun exemptAudioHiddenApis() {
        runCatching {
            val vmRuntimeCls = Class.forName("dalvik.system.VMRuntime")
            val runtime = vmRuntimeCls.getDeclaredMethod("getRuntime").invoke(null)
            vmRuntimeCls.getDeclaredMethod("setHiddenApiExemptions", Array<String>::class.java)
                .invoke(runtime, arrayOf("Landroid/media/AudioTrack;", "Landroid/media/AudioManager;"))
        }
    }

    private fun hookApplicationContext(lpparam: XC_LoadPackage.LoadPackageParam) {
        val attachHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val ctx = (param.thisObject as? Context)?.applicationContext
                    ?: (param.args.firstOrNull() as? Context)?.applicationContext
                    ?: (param.thisObject as? Context)
                    ?: return
                registerLatencySync(ctx)
            }
        }
        runCatching {
            XposedHelpers.findAndHookMethod(
                Application::class.java,
                "attach",
                Context::class.java,
                attachHook
            )
        }
        runCatching {
            XposedHelpers.findAndHookMethod(
                Application::class.java,
                "onCreate",
                attachHook
            )
        }.onFailure {
            Log.e(TAG, "Failed to hook Application.onCreate in ${lpparam.packageName}", it)
        }
    }

    private fun registerLatencySync(context: Context) {
        if (!observerRegistered.compareAndSet(false, true)) return
        val cachedCtx = context.applicationContext ?: context
        appContext = cachedCtx

        val thread = HandlerThread("HyperAirPlay-SyncObs").apply {
            isDaemon = true
            start()
        }
        syncThread = thread
        val handler = Handler(thread.looper)
        syncHandler = handler

        // 1. Dynamic BroadcastReceiver (zero package visibility restrictions on Android 17)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != LatencySyncProvider.ACTION_LATENCY_UPDATE) return
                val active = intent.getIntExtra(LatencySyncProvider.COL_ACTIVE, 0) != 0
                val tsMs = if (active) {
                    intent.getLongExtra(LatencySyncProvider.COL_LATENCY_MS, 0L).coerceAtLeast(0L)
                } else {
                    0L
                }
                val outMs = if (active) {
                    intent.getLongExtra(LatencySyncProvider.COL_OUTPUT_LATENCY_MS, tsMs).coerceAtLeast(0L)
                } else {
                    0L
                }
                val mode = intent.getStringExtra(LatencySyncProvider.COL_STREAM_MODE).orEmpty().ifEmpty { "IDLE" }
                applyLatencyUpdate(cachedCtx.packageName, tsMs, outMs, mode, "broadcast")
            }
        }
        runCatching {
            cachedCtx.registerReceiver(
                receiver,
                IntentFilter(LatencySyncProvider.ACTION_LATENCY_UPDATE),
                null,
                handler,
                Context.RECEIVER_EXPORTED
            )
        }.onFailure {
            Log.w(TAG, "Failed to register latency broadcast receiver: ${it.message}")
        }

        // 2. Settings.Global observers (both timestamp offset & output latency keys)
        val globalObserver = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                refreshFromSettingsGlobal(cachedCtx, allowProviderFallback = false)
            }
        }
        runCatching {
            val cr = cachedCtx.contentResolver
            cr.registerContentObserver(
                Settings.Global.getUriFor(LatencySyncProvider.GLOBAL_KEY_LATENCY_MS),
                false,
                globalObserver
            )
            cr.registerContentObserver(
                Settings.Global.getUriFor(LatencySyncProvider.GLOBAL_KEY_OUTPUT_LATENCY_MS),
                false,
                globalObserver
            )
            handler.post { refreshFromSettingsGlobal(cachedCtx, allowProviderFallback = true) }
        }.onFailure {
            Log.w(TAG, "Failed to register Settings.Global observer: ${it.message}")
            handler.post { refreshFromContentProvider(cachedCtx) }
        }

        Log.i(TAG, "Registered A/V sync listeners in ${cachedCtx.packageName}")
        XposedBridge.log("$TAG: registered listeners in ${cachedCtx.packageName}")
    }

    private fun refreshFromSettingsGlobal(context: Context, allowProviderFallback: Boolean) {
        runCatching {
            val cr = context.contentResolver
            val tsMs = Settings.Global.getLong(
                cr,
                LatencySyncProvider.GLOBAL_KEY_LATENCY_MS,
                0L
            ).coerceAtLeast(0L)
            val outMs = Settings.Global.getLong(
                cr,
                LatencySyncProvider.GLOBAL_KEY_OUTPUT_LATENCY_MS,
                tsMs
            ).coerceAtLeast(0L)
            if (tsMs == 0L && outMs == 0L && allowProviderFallback) {
                if (refreshFromContentProvider(context)) {
                    return
                }
            }
            val mode = if (tsMs > 0L || outMs > 0L) "ACTIVE" else "IDLE"
            applyLatencyUpdate(context.packageName, tsMs, outMs, mode, "settings_global")
        }.onFailure {
            if (allowProviderFallback) {
                refreshFromContentProvider(context)
            }
        }
    }

    private fun refreshFromContentProvider(context: Context): Boolean {
        return runCatching {
            context.contentResolver.query(
                LatencySyncProvider.CONTENT_URI,
                null,
                null,
                null,
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use false
                val activeIdx = cursor.getColumnIndex(LatencySyncProvider.COL_ACTIVE)
                val tsIdx = cursor.getColumnIndex(LatencySyncProvider.COL_LATENCY_MS)
                val outIdx = cursor.getColumnIndex(LatencySyncProvider.COL_OUTPUT_LATENCY_MS)
                val modeIdx = cursor.getColumnIndex(LatencySyncProvider.COL_STREAM_MODE)
                val active = activeIdx >= 0 && cursor.getInt(activeIdx) != 0
                val tsMs = if (active && tsIdx >= 0) cursor.getLong(tsIdx).coerceAtLeast(0L) else 0L
                val outMs = if (active && outIdx >= 0) cursor.getLong(outIdx).coerceAtLeast(0L) else tsMs
                val mode = if (modeIdx >= 0) cursor.getString(modeIdx).orEmpty().ifEmpty { "IDLE" } else "IDLE"
                applyLatencyUpdate(context.packageName, tsMs, outMs, mode, "content_provider")
                true
            } ?: false
        }.getOrDefault(false)
    }

    private fun applyLatencyUpdate(
        pkg: String,
        tsOffsetMs: Long,
        outputLatencyMs: Long,
        mode: String,
        source: String
    ) {
        val prevTs = activeTimestampOffsetMs
        val prevOut = activeOutputLatencyMs
        activeTimestampOffsetMs = tsOffsetMs
        activeOutputLatencyMs = outputLatencyMs
        currentMode = mode
        if (prevTs != tsOffsetMs || prevOut != outputLatencyMs) {
            Log.i(
                TAG,
                "[$pkg] latency updated ($source): ts=$prevTs->${tsOffsetMs}ms, out=$prevOut->${outputLatencyMs}ms (mode=$mode)"
            )
            XposedBridge.log(
                "$TAG [$pkg]: tsOffset=${tsOffsetMs}ms outLat=${outputLatencyMs}ms mode=$mode via $source"
            )
        }
    }

    private fun hookAudioTrack() {
        // 1. Prefer hooking native_get_timestamp(long[]) so both getTimestamp() and @hide
        //    getTimestampWithStatus() are covered in one place with zero risk of double-shifting.
        runCatching {
            XposedHelpers.findAndHookMethod(
                AudioTrack::class.java,
                "native_get_timestamp",
                LongArray::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val latency = activeTimestampOffsetMs
                        if (latency <= 0L) return
                        val track = param.thisObject as? AudioTrack ?: return
                        if (!isMediaTrack(track)) return
                        val status = (param.result as? Int) ?: return
                        if (status != AudioTrack.SUCCESS) {
                            if (loggedTsMiss.compareAndSet(false, true)) {
                                XposedBridge.log(
                                    "$TAG [$currentPkg]: AudioTrack.native_get_timestamp returned status=$status"
                                )
                            }
                            return
                        }
                        val longArray = param.args[0] as? LongArray ?: return
                        if (longArray.size < 2) return
                        longArray[1] = AvSyncCompensation.applyTimestampOffsetNs(longArray[1], latency)
                        if (loggedTsHit.compareAndSet(false, true)) {
                            XposedBridge.log(
                                "$TAG [$currentPkg]: AudioTrack.native_get_timestamp hooked (+${latency}ms)"
                            )
                        }
                    }
                }
            )
            nativeTimestampHooked.set(true)
        }.onFailure {
            Log.w(TAG, "AudioTrack.native_get_timestamp hook unavailable, falling back to getTimestamp: ${it.message}")
        }

        if (!nativeTimestampHooked.get()) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    AudioTrack::class.java,
                    "getTimestamp",
                    AudioTimestamp::class.java,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val latency = activeTimestampOffsetMs
                            if (latency <= 0L) return
                            val track = param.thisObject as? AudioTrack ?: return
                            if (!isMediaTrack(track)) return
                            if (param.result != true) {
                                if (loggedTsMiss.compareAndSet(false, true)) {
                                    XposedBridge.log("$TAG [$currentPkg]: AudioTrack.getTimestamp returned false")
                                }
                                return
                            }
                            val ts = param.args[0] as? AudioTimestamp ?: return
                            ts.nanoTime = AvSyncCompensation.applyTimestampOffsetNs(ts.nanoTime, latency)
                            if (loggedTsHit.compareAndSet(false, true)) {
                                XposedBridge.log("$TAG [$currentPkg]: AudioTrack.getTimestamp hooked (+${latency}ms)")
                            }
                        }
                    }
                )
            }.onFailure {
                Log.e(TAG, "Failed to hook AudioTrack.getTimestamp", it)
            }
        }

        // 2. AudioTrack.getLatency(): replace r_submix's phantom full-pipe capacity with
        //    trackBufferMs + activeOutputLatencyMs (aligning getLatency() with getTimestamp()).
        runCatching {
            XposedHelpers.findAndHookMethod(
                AudioTrack::class.java,
                "getLatency",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val outLat = activeOutputLatencyMs
                        val tsOffset = activeTimestampOffsetMs
                        if (outLat <= 0L && tsOffset <= 0L) return
                        val track = param.thisObject as? AudioTrack ?: return
                        if (!isMediaTrack(track)) return
                        val orig = (param.result as? Int) ?: return
                        val bufferFrames = runCatching { track.bufferSizeInFrames }.getOrDefault(0)
                        val sampleRate = runCatching { track.sampleRate }.getOrDefault(0)
                        val compensated = if (bufferFrames > 0 && sampleRate > 0 && outLat > 0L) {
                            AvSyncCompensation.computeCompensatedTrackLatencyMs(bufferFrames, sampleRate, outLat)
                        } else {
                            AvSyncCompensation.applyLatencyOffsetMs(orig, tsOffset)
                        }
                        param.result = compensated
                        if (loggedLatHit.compareAndSet(false, true)) {
                            XposedBridge.log(
                                "$TAG [$currentPkg]: AudioTrack.getLatency hooked ($orig -> ${compensated}ms, buf=${bufferFrames}f@${sampleRate}Hz, outLat=${outLat}ms)"
                            )
                        }
                    }
                }
            )
        }.onFailure {
            Log.w(TAG, "AudioTrack.getLatency hook skipped: ${it.message}")
            XposedBridge.log("$TAG [$currentPkg]: AudioTrack.getLatency hook failed: ${it.message}")
        }

        // 3. Video-switch / seek lifecycle hooks for fast local + AirPlay 2 FLUSH cutover
        hookAudioTrackLifecycle()
    }

    private fun hookAudioTrackLifecycle() {
        runCatching {
            XposedHelpers.findAndHookMethod(
                AudioTrack::class.java,
                "play",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val track = param.thisObject as? AudioTrack ?: return
                        if (!isMediaTrack(track)) return
                        playingTracks[track] = SystemClock.uptimeMillis()
                    }
                }
            )
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                AudioTrack::class.java,
                "pause",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val track = param.thisObject as? AudioTrack ?: return
                        maybeEmitFlushHint(track, reason = "pause", removeEntry = true)
                    }
                }
            )
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                AudioTrack::class.java,
                "flush",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val track = param.thisObject as? AudioTrack ?: return
                        maybeEmitFlushHint(track, reason = "flush", removeEntry = false)
                    }
                }
            )
        }

        val cleanupHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val track = param.thisObject as? AudioTrack ?: return
                playingTracks.remove(track)
            }
        }
        runCatching { XposedHelpers.findAndHookMethod(AudioTrack::class.java, "stop", cleanupHook) }
        runCatching { XposedHelpers.findAndHookMethod(AudioTrack::class.java, "release", cleanupHook) }
    }

    private fun maybeEmitFlushHint(track: AudioTrack, reason: String, removeEntry: Boolean) {
        if (activeTimestampOffsetMs <= 0L) {
            if (removeEntry) playingTracks.remove(track)
            return
        }
        if (!isMediaTrack(track)) return
        val startedAt: Long
        val hasOtherPlayingTrack: Boolean
        synchronized(playingTracks) {
            val s = if (removeEntry) playingTracks.remove(track) else playingTracks[track]
            if (s == null) return
            startedAt = s
            hasOtherPlayingTrack = if (removeEntry) playingTracks.isNotEmpty() else playingTracks.size > 1
        }
        // Do not emit FLUSH if another media track in the same app is still actively playing.
        if (hasOtherPlayingTrack) return

        val now = SystemClock.uptimeMillis()
        if (now - startedAt < MIN_PLAY_DURATION_FOR_FLUSH_MS) return
        if (!removeEntry) {
            synchronized(playingTracks) {
                playingTracks[track] = now
            }
        }

        val prevHint = lastFlushHintUptimeMs.get()
        if (now - prevHint < FLUSH_HINT_DEBOUNCE_MS) return
        if (!lastFlushHintUptimeMs.compareAndSet(prevHint, now)) return

        val ctx = appContext ?: return
        val intent = Intent(LatencySyncProvider.ACTION_AUDIO_FLUSH).apply {
            setPackage(COMPANION_PACKAGE)
            putExtra("pkg", currentPkg)
            putExtra("reason", reason)
        }
        val handler = syncHandler
        if (handler != null) {
            handler.post { runCatching { ctx.sendBroadcast(intent) } }
        } else {
            runCatching { ctx.sendBroadcast(intent) }
        }
    }

    private fun hookAudioManager() {
        runCatching {
            XposedHelpers.findAndHookMethod(
                AudioManager::class.java,
                "getOutputLatency",
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val outLat = activeOutputLatencyMs
                        if (outLat <= 0L) return
                        val streamType = (param.args[0] as? Int) ?: return
                        if (streamType != AudioManager.STREAM_MUSIC) return
                        val orig = (param.result as? Int) ?: return
                        val compensated = outLat.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                        param.result = compensated
                        if (loggedOutLatHit.compareAndSet(false, true)) {
                            XposedBridge.log(
                                "$TAG [$currentPkg]: AudioManager.getOutputLatency hooked ($orig -> ${compensated}ms)"
                            )
                        }
                    }
                }
            )
        }.onFailure {
            Log.w(TAG, "AudioManager.getOutputLatency hook skipped: ${it.message}")
        }
    }

    private fun isMediaTrack(track: AudioTrack): Boolean {
        return runCatching {
            val attrs: AudioAttributes = track.audioAttributes
            AvSyncCompensation.isMediaUsage(attrs.usage)
        }.getOrElse {
            true
        }
    }
}
