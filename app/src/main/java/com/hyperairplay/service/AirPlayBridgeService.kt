package com.hyperairplay.service

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import com.hyperairplay.engine.EngineState
import com.hyperairplay.ipc.AirPlayDeviceParcel
import com.hyperairplay.ipc.BridgeCallerAuthenticator
import com.hyperairplay.ipc.IAirPlayBridgeCallback
import com.hyperairplay.ipc.IAirPlayBridgeService

class AirPlayBridgeService : Service() {

    private lateinit var coordinator: HyperAirPlayCoordinator
    private var milinkUid: Int = -1

    override fun onCreate() {
        super.onCreate()
        coordinator = HyperAirPlayCoordinator.getInstance(this)
        milinkUid = resolveMilinkUid()
        coordinator.log("[BridgeService] created (selfUid=${Process.myUid()}, milinkUid=$milinkUid)")
    }

    override fun onBind(intent: Intent?): IBinder = binder

    private fun resolveMilinkUid(): Int {
        return runCatching {
            packageManager.getPackageUid("com.milink.service", 0)
        }.getOrElse {
            Log.w(TAG, "Unable to resolve com.milink.service UID: ${it.message}")
            -1
        }
    }

    private fun checkCaller() {
        val callingUid = Binder.getCallingUid()
        if (milinkUid < 0) {
            milinkUid = resolveMilinkUid()
        }
        try {
            BridgeCallerAuthenticator.requireAuthorizedUid(callingUid, Process.myUid(), milinkUid)
        } catch (se: SecurityException) {
            coordinator.log("[BridgeService] SECURITY REJECT: ${se.message}")
            throw se
        }
    }

    private val binder = object : IAirPlayBridgeService.Stub() {
        override fun registerCallback(callback: IAirPlayBridgeCallback?) {
            checkCaller()
            if (callback != null) {
                coordinator.bridgeCallbacks.register(callback)
                // Immediately push current compatible list and live A/V sync state
                val list = coordinator.getCompatibleDevices().map { AirPlayDeviceParcel.from(it) }
                runCatching { callback.onDevicesChanged(list) }
                val syncSnap = com.hyperairplay.sync.LatencySyncState.get()
                runCatching {
                    callback.onLatencySyncChanged(
                        syncSnap.active,
                        syncSnap.timestampOffsetMs,
                        syncSnap.outputLatencyMs,
                        syncSnap.streamMode
                    )
                }
            }
        }

        override fun unregisterCallback(callback: IAirPlayBridgeCallback?) {
            checkCaller()
            if (callback != null) {
                coordinator.bridgeCallbacks.unregister(callback)
            }
        }

        override fun getCompatibleDevices(): MutableList<AirPlayDeviceParcel> {
            checkCaller()
            return coordinator.getCompatibleDevices().map { AirPlayDeviceParcel.from(it) }.toMutableList()
        }

        override fun triggerScan() {
            checkCaller()
            coordinator.triggerScan()
        }

        override fun stopScan() {
            checkCaller()
            coordinator.stopScan()
        }

        override fun startPipeSession(deviceId: String, initialVolume: Int): ParcelFileDescriptor? {
            checkCaller()
            return coordinator.startPipeSession(deviceId, initialVolume)
        }

        override fun setVolume(deviceId: String, volumePercent: Int) {
            checkCaller()
            coordinator.setVolume(volumePercent)
        }

        override fun stopSession() {
            checkCaller()
            coordinator.stopSession()
        }

        override fun getActiveSessionState(deviceId: String): Int {
            checkCaller()
            val snap = coordinator.engine.snapshot
            if (snap.device?.id != deviceId) return 0
            return when (snap.state) {
                EngineState.IDLE -> 0
                EngineState.CONNECTING -> 1
                EngineState.STREAMING -> 2
                EngineState.ERROR -> 3
            }
        }

        override fun getVolume(deviceId: String): Int {
            checkCaller()
            return coordinator.engine.snapshot.volumePercent
        }

        override fun getActiveDeviceId(): String {
            checkCaller()
            return coordinator.engine.snapshot.device?.id.orEmpty()
        }

        override fun reportMiLinkHookActive(active: Boolean, detail: String?) {
            checkCaller()
            coordinator.reportMiLinkHookActive(active, detail.orEmpty())
        }

        override fun stopPipeSessionIfActive(deviceId: String?) {
            checkCaller()
            if (!deviceId.isNullOrEmpty()) {
                coordinator.stopPipeSessionIfActive(deviceId)
            }
        }
    }

    companion object {
        private const val TAG = "HyperAirPlayBridge"
    }
}
