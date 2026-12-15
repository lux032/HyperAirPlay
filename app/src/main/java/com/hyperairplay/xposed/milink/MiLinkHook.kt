package com.hyperairplay.xposed.milink

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import com.hyperairplay.ipc.AirPlayDeviceParcel
import com.hyperairplay.ipc.IAirPlayBridgeCallback
import com.hyperairplay.ipc.IAirPlayBridgeService
import com.hyperairplay.sync.LatencySyncProvider
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

object MiLinkHook {
    private const val TAG = "HyperAirPlay-MiLink"
    private const val CLS_MIPLAY_SERVICE = "com.miui.miplay.audio.service.MiPlayAudioService"
    private const val CLS_DEVICE_INFO = "com.miui.miplay.audio.data.DeviceInfo"
    private const val CLS_TOKEN_V2 = "com.miui.miplay.audio.AudioDeviceTokenV2"
    private const val CLS_TOKEN_V1 = "com.miui.miplay.audio.AudioDeviceToken"
    private const val CLS_CONTROLLER_STUB_HYPEROS = "com.miui.miplay.audio.device.DeviceRecord\$AudioDeviceControllerStub"
    private const val CLS_CONTROLLER_STUB_MIUI14 = "com.miui.miplay.audio.service.device.DeviceRecord\$AudioDeviceControllerStub"
    private const val CLS_IAUDIO_CONTROLLER = "com.miui.miplay.audio.IAudioDeviceController"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val capturer = PrivilegedAudioCapturer()

    private val devices = CopyOnWriteArrayList<AirPlayDeviceParcel>()
    private val binders = ConcurrentHashMap<String, AirPlayDeviceBinder>()
    private val captureGeneration = AtomicLong(0L)

    @Volatile
    private var targetClassLoader: ClassLoader? = null

    @Volatile
    private var serviceInstance: Any? = null

    @Volatile
    private var serviceContext: Context? = null

    @Volatile
    private var bridgeService: IAirPlayBridgeService? = null

    @Volatile
    private var activeDeviceId: String? = null

    @Volatile
    private var isStreaming: Boolean = false

    private val bridgeDeathRecipient = IBinder.DeathRecipient {
        log("Companion AirPlayBridgeService died! Cleaning up AudioPolicy immediately.")
        bridgeService = null
        cleanupActiveSession("Companion process died")
        scheduleRebind(2000L)
    }

    private val bridgeCallback = object : IAirPlayBridgeCallback.Stub() {
        override fun onDevicesChanged(compatibleDevices: MutableList<AirPlayDeviceParcel>?) {
            val list = compatibleDevices ?: emptyList()
            val curActiveId = activeDeviceId
            val activeExisting = if (curActiveId != null) {
                devices.firstOrNull { it.id == curActiveId }
            } else null

            devices.clear()
            devices.addAll(list)
            if (curActiveId != null && activeExisting != null && list.none { it.id == curActiveId }) {
                // Keep actively streaming device visible even if mDNS flickers; RTSP layer owns disconnect.
                devices.add(activeExisting)
            }
            val ids = devices.map { it.id }.toSet()
            binders.keys.removeIf { it !in ids }
            log("Received ${list.size} compatible AirPlay 2 device(s) from companion (effective=${devices.size})")
            triggerMiPlayDeviceRefresh()
        }

        override fun onSessionStateChanged(
            deviceId: String?,
            state: Int,
            streamMode: String?,
            latencyMs: Int,
            message: String?
        ) {
            val id = deviceId.orEmpty()
            log("Bridge session state: id=$id state=$state mode=$streamMode latency=${latencyMs}ms msg=$message")
            when (state) {
                1 -> { // CONNECTING
                    activeDeviceId = id
                    isStreaming = false
                    binders[id]?.updateState(
                        AirPlayDeviceBinder.SELECT_SELECTING,
                        AirPlayDeviceBinder.CONN_CONNECTING
                    )
                }
                2 -> { // STREAMING
                    activeDeviceId = id
                    isStreaming = true
                    binders[id]?.updateState(
                        AirPlayDeviceBinder.SELECT_SELECTED,
                        AirPlayDeviceBinder.CONN_CONNECTED
                    )
                    triggerMiPlayDeviceRefresh()
                }
                0, 3 -> { // IDLE or ERROR
                    if (id.isEmpty() || id == activeDeviceId) {
                        cleanupActiveSession(message ?: "Session ended")
                    } else {
                        binders[id]?.updateState(
                            AirPlayDeviceBinder.SELECT_UNSELECTED,
                            AirPlayDeviceBinder.CONN_DISCONNECTED
                        )
                    }
                }
            }
        }

        override fun onVolumeChanged(deviceId: String?, volumePercent: Int) {
            val id = deviceId ?: return
            binders[id]?.updateVolume(volumePercent)
        }

        override fun onLatencySyncChanged(
            active: Boolean,
            timestampOffsetMs: Long,
            outputLatencyMs: Long,
            streamMode: String?
        ) {
            val ctx = serviceContext ?: return
            val ok = LatencySyncProvider.writeGlobalSyncSettings(
                context = ctx,
                active = active,
                timestampOffsetMs = timestampOffsetMs,
                outputLatencyMs = outputLatencyMs
            )
            log(
                "Synced Settings.Global (ok=$ok): active=$active ts=${timestampOffsetMs}ms " +
                    "out=${outputLatencyMs}ms mode=${streamMode.orEmpty()}"
            )
        }
    }

    private val bridgeConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service == null) return
            val proxy = IAirPlayBridgeService.Stub.asInterface(service)
            bridgeService = proxy
            runCatching { service.linkToDeath(bridgeDeathRecipient, 0) }
            worker.execute {
                runCatching {
                    proxy.registerCallback(bridgeCallback)
                    proxy.reportMiLinkHookActive(true, "Hooked MiPlayAudioService in ${serviceContext?.packageName}")
                    val initial = proxy.compatibleDevices ?: emptyList()
                    devices.clear()
                    devices.addAll(initial)
                    log("Bound to AirPlayBridgeService; initial devices=${initial.size}")
                    triggerMiPlayDeviceRefresh()
                }.onFailure {
                    log("Bridge handshake failed: ${it.message}")
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            log("AirPlayBridgeService disconnected")
            bridgeService = null
            cleanupActiveSession("Bridge disconnected")
            scheduleRebind(2000L)
        }
    }

    fun init(lpparam: XC_LoadPackage.LoadPackageParam) {
        val cl = lpparam.classLoader
        val svcClass = runCatching { XposedHelpers.findClass(CLS_MIPLAY_SERVICE, cl) }.getOrNull()
        if (svcClass == null) {
            log("MiPlayAudioService not present in process=${lpparam.processName}, skipping")
            return
        }
        targetClassLoader = cl
        log("Installing MiPlayAudioService hooks in proc=${lpparam.processName}")

        // 1. MiPlayAudioService.<init>(Context)
        runCatching {
            XposedHelpers.findAndHookConstructor(
                svcClass,
                Context::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        serviceInstance = param.thisObject
                        val ctx = (param.args[0] as? Context)?.applicationContext ?: (param.args[0] as? Context)
                        serviceContext = ctx
                        log("Captured MiPlayAudioService instance; binding companion bridge")
                        bindBridge()
                    }
                }
            )
        }.onFailure { log("Hook <init> failed: $it") }

        // 2. MiPlayAudioService.queryDeviceList (HyperOS 4.0: (boolean, int); MIUI 14: (boolean) & ())
        val queryListHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                @Suppress("UNCHECKED_CAST")
                val origList = param.result as? List<Any> ?: return
                if (devices.isEmpty()) return
                // Avoid double-injection if queryDeviceList() delegates to queryDeviceList(boolean)
                if (origList.any { isInjectedAirPlayToken(it) }) return
                val augmented = ArrayList<Any>(origList.size + devices.size)
                val airPlayActive = activeDeviceId != null

                for (token in origList) {
                    if (airPlayActive && isLocalSpeakerToken(token)) {
                        // Clear local speaker selected highlight while AirPlay 2 is active
                        runCatching {
                            XposedHelpers.setIntField(token, "mDeviceSelectStatus", 0)
                        }
                    }
                    augmented.add(token)
                }

                for (dev in devices) {
                    buildAudioDeviceToken(cl, dev)?.let { augmented.add(it) }
                }
                param.result = augmented
            }
        }
        val hookedV2Query = runCatching {
            XposedHelpers.findAndHookMethod(
                svcClass,
                "queryDeviceList",
                Boolean::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                queryListHook
            )
            true
        }.getOrDefault(false)
        if (!hookedV2Query) {
            val hookedBoolQuery = runCatching {
                XposedHelpers.findAndHookMethod(
                    svcClass,
                    "queryDeviceList",
                    Boolean::class.javaPrimitiveType,
                    queryListHook
                )
                true
            }.getOrDefault(false)
            val hookedNoArgQuery = runCatching {
                XposedHelpers.findAndHookMethod(
                    svcClass,
                    "queryDeviceList",
                    queryListHook
                )
                true
            }.getOrDefault(false)
            if (!hookedBoolQuery && !hookedNoArgQuery) {
                log("Hook queryDeviceList failed for all known signatures")
            } else {
                log("Hooked MIUI 14 queryDeviceList (bool=$hookedBoolQuery, noArg=$hookedNoArgQuery)")
            }
        }

        // 3. scanDevice / scanDeviceV2 / stopScanDevice
        for (methodName in listOf("scanDevice", "stopScanDevice")) {
            runCatching {
                XposedHelpers.findAndHookMethod(svcClass, methodName, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        worker.execute {
                            runCatching {
                                val b = bridgeService ?: run { bindBridge(); return@runCatching }
                                if (methodName == "scanDevice") b.triggerScan() else b.stopScan()
                            }
                        }
                    }
                })
            }
        }
        runCatching {
            XposedHelpers.findAndHookMethod(
                svcClass,
                "scanDeviceV2",
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        worker.execute {
                            runCatching {
                                val b = bridgeService ?: run { bindBridge(); return@runCatching }
                                b.triggerScan()
                            }
                        }
                    }
                }
            )
        }

        // 4. getCastState() -> CAST_CASTING (1) when streaming
        runCatching {
            XposedHelpers.findAndHookMethod(svcClass, "getCastState", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (isStreaming && activeDeviceId != null) {
                        param.result = 1 // MiPlayAudioService.CAST_CASTING
                    }
                }
            })
        }.onFailure { log("Hook getCastState failed: $it") }

        // 5. Mutual exclusion: intercept native device selection to stop AirPlay 2 cleanly
        val stubClass = runCatching { XposedHelpers.findClass(CLS_CONTROLLER_STUB_HYPEROS, cl) }.getOrNull()
            ?: runCatching { XposedHelpers.findClass(CLS_CONTROLLER_STUB_MIUI14, cl) }.getOrNull()
        if (stubClass != null) {
            val stopBeforeNativeSelect = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (activeDeviceId != null) {
                        log("Native MiPlay device selected -> stopping active AirPlay 2 session")
                        stopActiveAirPlaySession(notifyBridge = true)
                    }
                }
            }
            runCatching {
                XposedHelpers.findAndHookMethod(stubClass, "selectDevice", stopBeforeNativeSelect)
            }
            runCatching {
                XposedHelpers.findAndHookMethod(
                    stubClass,
                    "selectDeviceWithType",
                    Int::class.javaPrimitiveType,
                    stopBeforeNativeSelect
                )
            }
            runCatching {
                val metaClass = XposedHelpers.findClass("com.miui.miplay.audio.data.MediaMetaData", cl)
                XposedHelpers.findAndHookMethod(
                    stubClass,
                    "selectDeviceWithMetaData",
                    Int::class.javaPrimitiveType,
                    metaClass,
                    stopBeforeNativeSelect
                )
            }
        } else {
            log("Hook DeviceRecord\$AudioDeviceControllerStub skipped: class not found")
        }

        log("All 5 MiPlayAudioService hook groups installed successfully")
    }

    private fun bindBridge() {
        val ctx = serviceContext ?: return
        if (bridgeService != null) return
        val intent = Intent("com.hyperairplay.ACTION_BRIDGE").apply {
            setClassName("com.hyperairplay", "com.hyperairplay.service.AirPlayBridgeService")
        }
        val ok = runCatching {
            ctx.bindService(intent, bridgeConnection, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
        }.getOrElse {
            log("bindService exception: ${it.message}")
            false
        }
        if (!ok) {
            scheduleRebind(3000L)
        }
    }

    private fun scheduleRebind(delayMs: Long) {
        mainHandler.postDelayed({ bindBridge() }, delayMs)
    }

    private fun handleSelectAirPlayDevice(deviceId: String): Int {
        log("User selected AirPlay 2 device: $deviceId")
        val prevId = activeDeviceId
        if (prevId != null && prevId != deviceId) {
            stopActiveAirPlaySession(notifyBridge = true)
        }

        val binder = binders[deviceId] ?: return -1
        activeDeviceId = deviceId
        isStreaming = false
        binder.updateState(AirPlayDeviceBinder.SELECT_SELECTING, AirPlayDeviceBinder.CONN_CONNECTING)
        triggerMiPlayDeviceRefresh()

        val myGen = captureGeneration.incrementAndGet()
        worker.execute {
            val ctx = serviceContext
            val bridge = bridgeService
            if (ctx == null || bridge == null) {
                log("Cannot start AirPlay 2: ctx=$ctx bridge=$bridge")
                cleanupActiveSession("Companion bridge not connected")
                bindBridge()
                return@execute
            }
            val writePfd = runCatching {
                bridge.startPipeSession(deviceId, binder.volume)
            }.getOrNull()
            if (writePfd == null) {
                cleanupActiveSession("Companion failed to open PCM pipe")
                return@execute
            }
            val capOk = capturer.start(ctx, writePfd) { reason ->
                if (captureGeneration.get() != myGen) {
                    log("Ignoring stale pipe break for $deviceId ($reason)")
                    return@start
                }
                log("Audio capture broken ($reason), stopping pipe session for $deviceId")
                stopActiveAirPlaySession(notifyBridge = true, onlyIfPipeDeviceId = deviceId)
            }
            if (!capOk) {
                stopActiveAirPlaySession(notifyBridge = true, onlyIfPipeDeviceId = deviceId)
            }
        }
        return 0
    }

    private fun handleCancelAirPlayDevice(deviceId: String): Int {
        log("User cancelled AirPlay 2 device: $deviceId")
        if (activeDeviceId == deviceId) {
            stopActiveAirPlaySession(notifyBridge = true)
        } else {
            binders[deviceId]?.updateState(
                AirPlayDeviceBinder.SELECT_UNSELECTED,
                AirPlayDeviceBinder.CONN_DISCONNECTED
            )
        }
        return 0
    }

    private fun handleSetVolume(deviceId: String, volume: Int) {
        worker.execute {
            runCatching { bridgeService?.setVolume(deviceId, volume) }
        }
    }

    private fun stopActiveAirPlaySession(notifyBridge: Boolean, onlyIfPipeDeviceId: String? = null) {
        captureGeneration.incrementAndGet()
        val prevId = activeDeviceId
        activeDeviceId = null
        isStreaming = false
        capturer.stop()
        serviceContext?.let { ctx ->
            runCatching { LatencySyncProvider.clearGlobalSyncSettings(ctx) }
        }
        if (prevId != null) {
            binders[prevId]?.updateState(
                AirPlayDeviceBinder.SELECT_UNSELECTED,
                AirPlayDeviceBinder.CONN_DISCONNECTED
            )
        }
        if (notifyBridge) {
            worker.execute {
                runCatching {
                    if (onlyIfPipeDeviceId != null) {
                        bridgeService?.stopPipeSessionIfActive(onlyIfPipeDeviceId)
                    } else {
                        bridgeService?.stopSession()
                    }
                }
            }
        }
        triggerMiPlayDeviceRefresh()
    }

    private fun cleanupActiveSession(reason: String) {
        captureGeneration.incrementAndGet()
        val prevId = activeDeviceId
        activeDeviceId = null
        isStreaming = false
        capturer.stop()
        serviceContext?.let { ctx ->
            runCatching { LatencySyncProvider.clearGlobalSyncSettings(ctx) }
        }
        if (prevId != null) {
            binders[prevId]?.updateState(
                AirPlayDeviceBinder.SELECT_UNSELECTED,
                AirPlayDeviceBinder.CONN_DISCONNECTED
            )
        }
        for (b in binders.values) {
            b.updateState(AirPlayDeviceBinder.SELECT_UNSELECTED, AirPlayDeviceBinder.CONN_DISCONNECTED)
        }
        log("Session cleaned up ($reason)")
        triggerMiPlayDeviceRefresh()
    }

    private fun triggerMiPlayDeviceRefresh() {
        val svc = serviceInstance ?: return
        mainHandler.post {
            runCatching {
                XposedHelpers.callMethod(svc, "onDeviceChange")
            }.onFailure {
                log("onDeviceChange call failed: ${it.message}")
            }
        }
    }

    private fun isLocalSpeakerToken(token: Any): Boolean {
        return runCatching {
            val info = XposedHelpers.callMethod(token, "getDeviceInfo") ?: return false
            XposedHelpers.callMethod(info, "isLocalSpeaker") as? Boolean ?: false
        }.getOrDefault(false)
    }

    private fun isInjectedAirPlayToken(token: Any): Boolean {
        return runCatching {
            val id = XposedHelpers.callMethod(token, "getDeviceId") as? String
            id != null && id.startsWith("airplay2_")
        }.getOrDefault(false)
    }

    private fun buildAudioDeviceToken(cl: ClassLoader, dev: AirPlayDeviceParcel): Any? {
        return runCatching {
            val tokenV2Cls = runCatching { XposedHelpers.findClass(CLS_TOKEN_V2, cl) }.getOrNull()
            val isV2 = tokenV2Cls != null
            val binder = binders.computeIfAbsent(dev.id) {
                AirPlayDeviceBinder(
                    deviceId = dev.id,
                    targetClassLoader = cl,
                    onSelect = { id -> handleSelectAirPlayDevice(id) },
                    onCancel = { id -> handleCancelAirPlayDevice(id) },
                    onSetVolume = { id, vol -> handleSetVolume(id, vol) },
                    twoArgStatusCallbacks = isV2
                )
            }
            val controllerProxy = binder.asMiPlayController() ?: return null

            val extra = Bundle().apply {
                putInt("miPlayDeviceType", 4) // ic_miplay_speaker
                putString("supportMpAbility", "audio")
                putBoolean("supportAbsoluteVolume", true)
                putBoolean("is_deselectable", true)
                putString("ip", dev.host)
                putString("roomName", "AirPlay 2")
            }

            val deviceInfoCls = XposedHelpers.findClass(CLS_DEVICE_INFO, cl)
            val deviceInfo = XposedHelpers.newInstance(
                deviceInfoCls,
                arrayOf(String::class.java, Bitmap::class.java, Int::class.javaPrimitiveType, Bundle::class.java),
                dev.name,
                null,
                1, // mType = 1 -> MiPlayExtentionsKt.isMiPlayDevice() == true
                extra
            )

            val controllerIfaceCls = XposedHelpers.findClass(CLS_IAUDIO_CONTROLLER, cl)
            if (tokenV2Cls != null) {
                XposedHelpers.newInstance(
                    tokenV2Cls,
                    arrayOf(
                        String::class.java,
                        deviceInfoCls,
                        controllerIfaceCls,
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType
                    ),
                    "airplay2_${dev.id}",
                    deviceInfo,
                    controllerProxy,
                    binder.selectStatus,
                    0 // videoSelectStatus = unselected
                )
            } else {
                val tokenV1Cls = XposedHelpers.findClass(CLS_TOKEN_V1, cl)
                XposedHelpers.newInstance(
                    tokenV1Cls,
                    arrayOf(
                        String::class.java,
                        deviceInfoCls,
                        controllerIfaceCls,
                        Int::class.javaPrimitiveType
                    ),
                    "airplay2_${dev.id}",
                    deviceInfo,
                    controllerProxy,
                    binder.selectStatus
                )
            }
        }.onFailure {
            log("buildAudioDeviceToken failed for ${dev.name}: $it")
        }.getOrNull()
    }

    private fun log(msg: String) {
        Log.i(TAG, msg)
        XposedBridge.log("$TAG: $msg")
    }
}
