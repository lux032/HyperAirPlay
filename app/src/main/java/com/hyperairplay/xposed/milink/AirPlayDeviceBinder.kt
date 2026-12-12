package com.hyperairplay.xposed.milink

import android.os.Binder
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import android.util.Log
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList

class AirPlayMediaControllerBinder(
    private val targetClassLoader: ClassLoader
) : Binder() {

    private val localProxy: IInterface? by lazy {
        runCatching {
            val ifaceCls = targetClassLoader.loadClass(DESCRIPTOR)
            Proxy.newProxyInstance(targetClassLoader, arrayOf(ifaceCls)) { _, method, args ->
                when (method.name) {
                    "asBinder" -> this@AirPlayMediaControllerBinder
                    "getPosition", "getPlaybackActions" -> 0L
                    "getPlaybackState" -> 0
                    "getMediaMetaData" -> null
                    "toString" -> "AirPlayMediaControllerBinder"
                    "hashCode" -> System.identityHashCode(this@AirPlayMediaControllerBinder)
                    "equals" -> (args?.getOrNull(0) === this@AirPlayMediaControllerBinder)
                    else -> Unit
                }
            } as IInterface
        }.getOrNull()
    }

    fun asLocalInterface(): Any? = localProxy

    override fun queryLocalInterface(descriptor: String): IInterface? {
        if (descriptor == DESCRIPTOR) return localProxy
        return super.queryLocalInterface(descriptor)
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == INTERFACE_TRANSACTION) {
            reply?.writeString(DESCRIPTOR)
            return true
        }
        return when (code) {
            TX_PLAY, TX_PAUSE, TX_STOP, TX_NEXT, TX_PREVIOUS,
            TX_FAST_FORWARD, TX_REWIND, TX_GET_PLAY_RATE, TX_GET_PLAY_RATE_LIST -> {
                data.enforceInterface(DESCRIPTOR)
                true
            }
            TX_SEEK_TO -> {
                data.enforceInterface(DESCRIPTOR)
                data.readLong()
                true
            }
            TX_SET_PLAY_RATE -> {
                data.enforceInterface(DESCRIPTOR)
                data.readFloat()
                true
            }
            TX_REGISTER_MEDIA_LISTENER, TX_UNREGISTER_MEDIA_LISTENER -> {
                data.enforceInterface(DESCRIPTOR)
                data.readStrongBinder()
                true
            }
            TX_GET_POSITION, TX_GET_PLAYBACK_ACTIONS -> {
                data.enforceInterface(DESCRIPTOR)
                reply?.writeNoException()
                reply?.writeLong(0L)
                true
            }
            TX_GET_PLAYBACK_STATE -> {
                data.enforceInterface(DESCRIPTOR)
                reply?.writeNoException()
                reply?.writeInt(0)
                true
            }
            TX_GET_MEDIA_METADATA -> {
                data.enforceInterface(DESCRIPTOR)
                reply?.writeNoException()
                reply?.writeInt(0) // null Parcelable
                true
            }
            else -> super.onTransact(code, data, reply, flags)
        }
    }

    companion object {
        const val DESCRIPTOR = "com.miui.miplay.audio.IMediaController"
        private const val TX_PLAY = 1
        private const val TX_PAUSE = 2
        private const val TX_STOP = 3
        private const val TX_SEEK_TO = 4
        private const val TX_NEXT = 5
        private const val TX_PREVIOUS = 6
        private const val TX_GET_POSITION = 7
        private const val TX_GET_PLAYBACK_STATE = 8
        private const val TX_GET_MEDIA_METADATA = 9
        private const val TX_REGISTER_MEDIA_LISTENER = 10
        private const val TX_UNREGISTER_MEDIA_LISTENER = 11
        private const val TX_FAST_FORWARD = 12
        private const val TX_REWIND = 13
        private const val TX_SET_PLAY_RATE = 14
        private const val TX_GET_PLAY_RATE = 15
        private const val TX_GET_PLAY_RATE_LIST = 16
        private const val TX_GET_PLAYBACK_ACTIONS = 17
    }
}

class AirPlayDeviceBinder(
    val deviceId: String,
    private val targetClassLoader: ClassLoader,
    private val onSelect: (String) -> Int,
    private val onCancel: (String) -> Int,
    private val onSetVolume: (String, Int) -> Unit,
    private val twoArgStatusCallbacks: Boolean = true
) : Binder() {

    private val mediaControllerBinder = AirPlayMediaControllerBinder(targetClassLoader)

    @Volatile
    var selectStatus: Int = SELECT_UNSELECTED
        private set

    @Volatile
    var connectionState: Int = CONN_DISCONNECTED
        private set

    @Volatile
    var volume: Int = 35
        private set

    private val listeners = CopyOnWriteArrayList<IBinder>()

    private val localInterfaceProxy: IInterface? by lazy {
        runCatching {
            val ifaceCls = targetClassLoader.loadClass(DESCRIPTOR)
            Proxy.newProxyInstance(targetClassLoader, arrayOf(ifaceCls)) { _, method, args ->
                when (method.name) {
                    "asBinder" -> this@AirPlayDeviceBinder
                    "getMediaController" -> mediaControllerBinder.asLocalInterface()
                    "selectDevice" -> onSelect(deviceId)
                    "selectDeviceWithType" -> onSelect(deviceId)
                    "selectDeviceWithMetaData" -> onSelect(deviceId)
                    "cancelSelectDevice" -> onCancel(deviceId)
                    "getDeviceSelectStatus" -> selectStatus
                    "getDeviceSelectStatusV2" -> if ((args?.firstOrNull() as? Int ?: 0) == 0) selectStatus else 0
                    "getDeviceConnectionState" -> connectionState
                    "getDeviceConnectionStateV2" -> if ((args?.firstOrNull() as? Int ?: 0) == 0) connectionState else 0
                    "getVolume" -> volume
                    "getVolumeMax" -> 100
                    "getVolumeMin" -> 0
                    "setStreamVolume" -> {
                        val v = (args?.getOrNull(0) as? Int) ?: volume
                        volume = v.coerceIn(0, 100)
                        onSetVolume(deviceId, volume)
                        Unit
                    }
                    "registerDeviceChangeListener" -> {
                        val arg = args?.getOrNull(0) as? IInterface
                        arg?.asBinder()?.let { registerListener(it) }
                        Unit
                    }
                    "unregisterDeviceChangeListener" -> {
                        val arg = args?.getOrNull(0) as? IInterface
                        arg?.asBinder()?.let { unregisterListener(it) }
                        Unit
                    }
                    "toString" -> "AirPlayDeviceBinder($deviceId)"
                    "hashCode" -> System.identityHashCode(this@AirPlayDeviceBinder)
                    "equals" -> (args?.getOrNull(0) === this@AirPlayDeviceBinder)
                    else -> null
                }
            } as IInterface
        }.onFailure {
            Log.e(TAG, "Failed to create local IAudioDeviceController proxy", it)
        }.getOrNull()
    }

    fun asMiPlayController(): Any? = localInterfaceProxy

    override fun queryLocalInterface(descriptor: String): IInterface? {
        if (descriptor == DESCRIPTOR) return localInterfaceProxy
        return super.queryLocalInterface(descriptor)
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == INTERFACE_TRANSACTION) {
            reply?.writeString(DESCRIPTOR)
            return true
        }
        return when (code) {
            TX_GET_MEDIA_CONTROLLER -> {
                data.enforceInterface(DESCRIPTOR)
                reply?.writeNoException()
                reply?.writeStrongBinder(mediaControllerBinder)
                true
            }
            TX_SELECT_DEVICE -> {
                data.enforceInterface(DESCRIPTOR)
                val res = onSelect(deviceId)
                reply?.writeNoException()
                reply?.writeInt(res)
                true
            }
            TX_CANCEL_SELECT_DEVICE -> {
                data.enforceInterface(DESCRIPTOR)
                val res = onCancel(deviceId)
                reply?.writeNoException()
                reply?.writeInt(res)
                true
            }
            TX_GET_DEVICE_SELECT_STATUS -> {
                data.enforceInterface(DESCRIPTOR)
                reply?.writeNoException()
                reply?.writeInt(selectStatus)
                true
            }
            TX_GET_VOLUME -> {
                data.enforceInterface(DESCRIPTOR)
                reply?.writeNoException()
                reply?.writeInt(volume)
                true
            }
            TX_GET_VOLUME_MAX -> {
                data.enforceInterface(DESCRIPTOR)
                reply?.writeNoException()
                reply?.writeInt(100)
                true
            }
            TX_GET_VOLUME_MIN -> {
                data.enforceInterface(DESCRIPTOR)
                reply?.writeNoException()
                reply?.writeInt(0)
                true
            }
            TX_SET_STREAM_VOLUME -> {
                data.enforceInterface(DESCRIPTOR)
                val vol = data.readInt().coerceIn(0, 100)
                /* val volFlags = */ data.readInt()
                volume = vol
                onSetVolume(deviceId, vol)
                reply?.writeNoException()
                true
            }
            TX_GET_DEVICE_CONNECTION_STATE -> {
                data.enforceInterface(DESCRIPTOR)
                reply?.writeNoException()
                reply?.writeInt(connectionState)
                true
            }
            TX_REGISTER_LISTENER -> {
                data.enforceInterface(DESCRIPTOR)
                data.readStrongBinder()?.let { registerListener(it) }
                true
            }
            TX_UNREGISTER_LISTENER -> {
                data.enforceInterface(DESCRIPTOR)
                data.readStrongBinder()?.let { unregisterListener(it) }
                true
            }
            TX_SELECT_DEVICE_WITH_TYPE -> {
                data.enforceInterface(DESCRIPTOR)
                /* val type = */ data.readInt()
                val res = onSelect(deviceId)
                reply?.writeNoException()
                reply?.writeInt(res)
                true
            }
            TX_SELECT_DEVICE_WITH_METADATA -> {
                data.enforceInterface(DESCRIPTOR)
                /* val type = */ data.readInt()
                val res = onSelect(deviceId)
                reply?.writeNoException()
                reply?.writeInt(res)
                true
            }
            TX_GET_DEVICE_SELECT_STATUS_V2 -> {
                data.enforceInterface(DESCRIPTOR)
                val mediaType = data.readInt()
                reply?.writeNoException()
                reply?.writeInt(if (mediaType == 0) selectStatus else 0)
                true
            }
            TX_GET_DEVICE_CONNECTION_STATE_V2 -> {
                data.enforceInterface(DESCRIPTOR)
                val mediaType = data.readInt()
                reply?.writeNoException()
                reply?.writeInt(if (mediaType == 0) connectionState else 0)
                true
            }
            else -> super.onTransact(code, data, reply, flags)
        }
    }

    fun updateState(newSelectStatus: Int, newConnState: Int) {
        val selChanged = selectStatus != newSelectStatus
        val connChanged = connectionState != newConnState
        selectStatus = newSelectStatus
        connectionState = newConnState
        if (selChanged) {
            if (twoArgStatusCallbacks) {
                notifyListenersIntPair(LISTENER_TX_SELECT_STATUS, newSelectStatus, 0)
            } else {
                notifyListenersInt(LISTENER_TX_SELECT_STATUS, newSelectStatus)
            }
        }
        if (connChanged) {
            if (twoArgStatusCallbacks) {
                notifyListenersIntPair(LISTENER_TX_CONN_STATE, newConnState, 0)
            } else {
                notifyListenersInt(LISTENER_TX_CONN_STATE, newConnState)
            }
        }
    }

    fun updateVolume(newVolume: Int) {
        val clamped = newVolume.coerceIn(0, 100)
        if (volume != clamped) {
            volume = clamped
            notifyListenersIntPair(LISTENER_TX_VOLUME, clamped, 0)
        }
    }

    private fun registerListener(binder: IBinder) {
        if (!listeners.contains(binder)) {
            listeners.add(binder)
            runCatching {
                binder.linkToDeath({ listeners.remove(binder) }, 0)
            }
        }
    }

    private fun unregisterListener(binder: IBinder) {
        listeners.remove(binder)
    }

    private fun notifyListenersInt(txCode: Int, arg1: Int) {
        for (l in listeners) {
            if (!l.isBinderAlive) {
                listeners.remove(l)
                continue
            }
            val p = Parcel.obtain()
            try {
                p.writeInterfaceToken(LISTENER_DESCRIPTOR)
                p.writeInt(arg1)
                l.transact(txCode, p, null, FLAG_ONEWAY)
            } catch (_: Throwable) {
                listeners.remove(l)
            } finally {
                p.recycle()
            }
        }
    }

    private fun notifyListenersIntPair(txCode: Int, arg1: Int, arg2: Int) {
        for (l in listeners) {
            if (!l.isBinderAlive) {
                listeners.remove(l)
                continue
            }
            val p = Parcel.obtain()
            try {
                p.writeInterfaceToken(LISTENER_DESCRIPTOR)
                p.writeInt(arg1)
                p.writeInt(arg2)
                l.transact(txCode, p, null, FLAG_ONEWAY)
            } catch (_: Throwable) {
                listeners.remove(l)
            } finally {
                p.recycle()
            }
        }
    }

    companion object {
        private const val TAG = "HyperAirPlay-Binder"
        const val DESCRIPTOR = "com.miui.miplay.audio.IAudioDeviceController"
        private const val LISTENER_DESCRIPTOR = "com.miui.miplay.audio.IDeviceChangeListener"

        // Verified against MiLinkOS4Cn.apk IAudioDeviceController$Stub$Proxy
        private const val TX_GET_MEDIA_CONTROLLER = 1
        private const val TX_SELECT_DEVICE = 2
        private const val TX_CANCEL_SELECT_DEVICE = 3
        private const val TX_GET_DEVICE_SELECT_STATUS = 4
        private const val TX_GET_VOLUME = 5
        private const val TX_GET_VOLUME_MAX = 6
        private const val TX_GET_VOLUME_MIN = 7
        private const val TX_SET_STREAM_VOLUME = 8
        private const val TX_GET_DEVICE_CONNECTION_STATE = 9
        private const val TX_REGISTER_LISTENER = 10
        private const val TX_UNREGISTER_LISTENER = 11
        private const val TX_SELECT_DEVICE_WITH_TYPE = 12
        private const val TX_SELECT_DEVICE_WITH_METADATA = 13
        private const val TX_GET_DEVICE_SELECT_STATUS_V2 = 14
        private const val TX_GET_DEVICE_CONNECTION_STATE_V2 = 15

        // Verified against MiLinkOS4Cn.apk IDeviceChangeListener$Stub$Proxy
        private const val LISTENER_TX_CONN_STATE = 2
        private const val LISTENER_TX_SELECT_STATUS = 3
        private const val LISTENER_TX_VOLUME = 4

        // Verified against live MiPlayAudioService logs & MIUISystemUIPlugin.apk
        const val SELECT_UNSELECTED = 0
        const val SELECT_SELECTING = 1
        const val SELECT_SELECTED = 3
        const val CONN_CONNECTING = 0
        const val CONN_CONNECTED = 1
        const val CONN_DISCONNECTED = 2
    }
}
