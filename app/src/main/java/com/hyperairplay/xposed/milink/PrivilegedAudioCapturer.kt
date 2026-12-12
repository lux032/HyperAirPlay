package com.hyperairplay.xposed.milink

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import com.hyperairplay.sync.LatencySyncProvider
import de.robv.android.xposed.XposedBridge
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

class PrivilegedAudioCapturer {
    private val running = AtomicBoolean(false)
    private val lock = Any()
    private var appContext: Context? = null
    private var audioManager: AudioManager? = null
    private var audioPolicy: Any? = null
    private var audioRecord: AudioRecord? = null
    private var writePfd: ParcelFileDescriptor? = null
    private var captureThread: Thread? = null

    fun start(
        context: Context,
        pipeWriteEnd: ParcelFileDescriptor,
        onPipeBroken: (String) -> Unit
    ): Boolean {
        stop()
        return synchronized(lock) {
            try {
                exemptHiddenApis()
                appContext = context.applicationContext ?: context
                val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                audioManager = am

                // AudioMixingRule matching USAGE_MEDIA, USAGE_GAME, USAGE_UNKNOWN
                val ruleBuilderCls = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
                val ruleBuilder = ruleBuilderCls.getConstructor().newInstance()
                val addRule = ruleBuilderCls.getMethod("addRule", AudioAttributes::class.java, Int::class.javaPrimitiveType)
                val ruleMatchUsage = 1 // AudioMixingRule.RULE_MATCH_ATTRIBUTE_USAGE

                for (usage in intArrayOf(
                    AudioAttributes.USAGE_MEDIA,
                    AudioAttributes.USAGE_GAME,
                    AudioAttributes.USAGE_UNKNOWN
                )) {
                    val attrs = AudioAttributes.Builder().setUsage(usage).build()
                    addRule.invoke(ruleBuilder, attrs, ruleMatchUsage)
                }
                // Allow capturing media playback from all apps (e.g. Spotify / YouTube / TikTok)
                // using com.milink.service's privileged CAPTURE_AUDIO_OUTPUT permission.
                runCatching {
                    ruleBuilderCls.getMethod(
                        "allowPrivilegedMediaPlaybackCapture",
                        Boolean::class.javaPrimitiveType
                    ).invoke(ruleBuilder, true)
                    log("Enabled allowPrivilegedMediaPlaybackCapture(true)")
                }.onFailure {
                    log("allowPrivilegedMediaPlaybackCapture unavailable: ${it.message}")
                }
                val mixingRule = ruleBuilderCls.getMethod("build").invoke(ruleBuilder)

                val audioFormat = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()

                val mixBuilderCls = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
                val mixBuilder = mixBuilderCls
                    .getConstructor(Class.forName("android.media.audiopolicy.AudioMixingRule"))
                    .newInstance(mixingRule)
                mixBuilderCls.getMethod("setFormat", AudioFormat::class.java).invoke(mixBuilder, audioFormat)
                // ROUTE_FLAG_LOOP_BACK = 2 (no ROUTE_FLAG_RENDER -> mutes local phone speaker!)
                mixBuilderCls.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(mixBuilder, 2)
                val audioMix = mixBuilderCls.getMethod("build").invoke(mixBuilder)

                val policyBuilderCls = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
                val policyBuilder = policyBuilderCls.getConstructor(Context::class.java).newInstance(context)
                policyBuilderCls.getMethod("addMix", Class.forName("android.media.audiopolicy.AudioMix"))
                    .invoke(policyBuilder, audioMix)
                val policy = policyBuilderCls.getMethod("build").invoke(policyBuilder)

                val registerMethod = AudioManager::class.java.getMethod(
                    "registerAudioPolicy",
                    Class.forName("android.media.audiopolicy.AudioPolicy")
                )
                val regResult = registerMethod.invoke(am, policy) as Int
                if (regResult != 0) {
                    log("registerAudioPolicy failed: code=$regResult")
                    runCatching { pipeWriteEnd.close() }
                    return@synchronized false
                }
                audioPolicy = policy

                val createSink = policy.javaClass.getMethod(
                    "createAudioRecordSink",
                    Class.forName("android.media.audiopolicy.AudioMix")
                )
                val record = createSink.invoke(policy, audioMix) as? AudioRecord
                if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
                    log("createAudioRecordSink failed or uninitialized")
                    unregisterPolicyLocked()
                    runCatching { pipeWriteEnd.close() }
                    return@synchronized false
                }
                audioRecord = record
                writePfd = pipeWriteEnd
                running.set(true)

                record.startRecording()
                log(
                    "AudioPolicy Loopback capture started (44.1kHz stereo 16-bit, 352f chunks, " +
                        "recordBufFrames=${record.bufferSizeInFrames}, sr=${record.sampleRate})"
                )

                captureThread = Thread({
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                    // 352 frames * 2 channels * 2 bytes = 1408 bytes (~8ms per chunk)
                    val chunk = ByteArray(CHUNK_BYTES)
                    var chunksSent = 0L
                    var peakAbs = 0
                    var lastLogMs = System.currentTimeMillis()
                    try {
                        FileOutputStream(pipeWriteEnd.fileDescriptor).use { out ->
                            while (running.get()) {
                                val read = record.read(chunk, 0, chunk.size, AudioRecord.READ_BLOCKING)
                                if (read > 0) {
                                    out.write(chunk, 0, read)
                                    chunksSent++
                                    var i = 0
                                    while (i + 1 < read) {
                                        val s = (chunk[i].toInt() and 0xFF) or (chunk[i + 1].toInt() shl 8)
                                        val abs = if (s < 0) -s else s
                                        if (abs > peakAbs) peakAbs = abs
                                        i += 16
                                    }
                                    val now = System.currentTimeMillis()
                                    if (now - lastLogMs >= 10_000L) {
                                        log("Capture stats: chunks=$chunksSent peak=$peakAbs")
                                        peakAbs = 0
                                        lastLogMs = now
                                    }
                                } else if (read < 0) {
                                    if (running.get()) {
                                        log("AudioRecord.read error: $read")
                                        onPipeBroken("AudioRecord error $read")
                                    }
                                    break
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        if (running.get()) {
                            log("PCM pipe write failed: ${t.message}")
                            onPipeBroken("Pipe write error: ${t.message}")
                        }
                    } finally {
                        stop()
                    }
                }, "HyperAirPlay-Capture").apply {
                    isDaemon = true
                    start()
                }
                true
            } catch (t: Throwable) {
                log("PrivilegedAudioCapturer.start exception: $t")
                unregisterPolicyLocked()
                runCatching { pipeWriteEnd.close() }
                false
            }
        }
    }

    fun stop() {
        val wasRunning = running.getAndSet(false)
        synchronized(lock) {
            runCatching { audioRecord?.stop() }
            runCatching { audioRecord?.release() }
            audioRecord = null
            runCatching { writePfd?.close() }
            writePfd = null
            unregisterPolicyLocked()
            captureThread = null
        }
        if (wasRunning) {
            appContext?.let { ctx ->
                runCatching { LatencySyncProvider.clearGlobalSyncSettings(ctx) }
            }
            log("AudioPolicy Loopback capture stopped and route restored")
        }
    }

    private fun unregisterPolicyLocked() {
        val policy = audioPolicy ?: return
        val am = audioManager
        audioPolicy = null
        if (am != null) {
            runCatching {
                val m = AudioManager::class.java.getMethod(
                    "unregisterAudioPolicyAsync",
                    Class.forName("android.media.audiopolicy.AudioPolicy")
                )
                m.invoke(am, policy)
            }.onFailure {
                runCatching {
                    val m = AudioManager::class.java.getMethod(
                        "unregisterAudioPolicy",
                        Class.forName("android.media.audiopolicy.AudioPolicy")
                    )
                    m.invoke(am, policy)
                }
            }
        }
    }

    private fun exemptHiddenApis() {
        runCatching {
            val vmRuntimeCls = Class.forName("dalvik.system.VMRuntime")
            val getRuntime = vmRuntimeCls.getDeclaredMethod("getRuntime")
            val runtime = getRuntime.invoke(null)
            val setExemptions = vmRuntimeCls.getDeclaredMethod("setHiddenApiExemptions", Array<String>::class.java)
            setExemptions.invoke(runtime, arrayOf("Landroid/media/audiopolicy/", "Landroid/media/AudioManager;"))
        }
    }

    private fun log(msg: String) {
        Log.i(TAG, msg)
        XposedBridge.log("$TAG: $msg")
    }

    companion object {
        private const val TAG = "HyperAirPlay-Capture"
        private const val SAMPLE_RATE = 44100
        private const val CHUNK_FRAMES = 352
        private const val CHUNK_BYTES = CHUNK_FRAMES * 2 * 2 // 1408 bytes (~8ms)
    }
}
