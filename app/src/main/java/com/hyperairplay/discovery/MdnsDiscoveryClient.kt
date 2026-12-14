package com.hyperairplay.discovery

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.SystemClock
import android.util.Log
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class MdnsDiscoveryClient(
    private val context: Context,
    val registry: AirPlayDeviceRegistry,
    private val logCallback: ((String) -> Unit)? = null
) {
    private val running = AtomicBoolean(false)
    private val activeScan = AtomicBoolean(false)
    private val streamingMode = AtomicBoolean(false)
    private val scheduleLock = Any()
    private val executor = Executors.newScheduledThreadPool(2)
    private var multicastLock: WifiManager.MulticastLock? = null
    private var rxThread: Thread? = null
    private var socket: MulticastSocket? = null
    private var periodicFuture: ScheduledFuture<*>? = null
    private var currentIntervalMs: Long = -1L
    @Volatile
    private var lastQueryUptimeMs: Long = 0L
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        log("Starting mDNS discovery client")
        acquireMulticastLock()
        registerWifiCallback()
        startSocketLoop()
        triggerActiveScan()
    }

    fun triggerActiveScan() {
        activeScan.set(true)
        if (!running.get()) {
            start()
            return
        }
        // Burst queries at 0ms, 800ms, 2200ms to wake sleeping speakers quickly
        executor.execute { sendQueries() }
        executor.schedule({ if (running.get()) sendQueries() }, 800, TimeUnit.MILLISECONDS)
        executor.schedule({ if (running.get()) sendQueries() }, 2200, TimeUnit.MILLISECONDS)
        reschedulePeriodicLocked()
    }

    fun stopActiveScan() {
        activeScan.set(false)
        reschedulePeriodicLocked()
    }

    /**
     * Slows periodic mDNS multicast polling while audio is actively streaming
     * (25s, safely below the 30s min device TTL so non-pinned devices never vanish).
     */
    fun setStreamingMode(streaming: Boolean) {
        val prev = streamingMode.getAndSet(streaming)
        if (prev == streaming) return
        reschedulePeriodicLocked()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        activeScan.set(false)
        streamingMode.set(false)
        synchronized(scheduleLock) {
            periodicFuture?.cancel(true)
            periodicFuture = null
            currentIntervalMs = -1L
        }
        unregisterWifiCallback()
        runCatching { socket?.close() }
        socket = null
        rxThread?.interrupt()
        rxThread = null
        releaseMulticastLock()
        log("Stopped mDNS discovery client")
    }

    private fun reschedulePeriodicLocked() {
        synchronized(scheduleLock) {
            if (!running.get()) return
            val intervalMs = when {
                streamingMode.get() -> STREAMING_POLL_MS
                activeScan.get() -> 10_000L
                else -> 15_000L
            }
            if (periodicFuture != null && currentIntervalMs == intervalMs) {
                return
            }
            val now = SystemClock.uptimeMillis()
            val last = lastQueryUptimeMs
            val initialDelayMs = if (last > 0L) {
                val elapsed = (now - last).coerceAtLeast(0L)
                (intervalMs - elapsed).coerceIn(1_000L, intervalMs)
            } else {
                intervalMs
            }
            periodicFuture?.cancel(false)
            currentIntervalMs = intervalMs
            periodicFuture = executor.scheduleWithFixedDelay({
                if (!running.get()) return@scheduleWithFixedDelay
                registry.pruneExpired()
                sendQueries()
            }, initialDelayMs, intervalMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun startSocketLoop() {
        rxThread = Thread({
            val buf = ByteArray(8192)
            while (running.get()) {
                try {
                    val iface = findWifiInterface()
                    if (iface == null) {
                        Thread.sleep(2000)
                        continue
                    }
                    val ipv4 = iface.inetAddresses.toList().filterIsInstance<Inet4Address>().firstOrNull()
                    if (ipv4 == null) {
                        Thread.sleep(2000)
                        continue
                    }

                    val s = MulticastSocket(null).apply {
                        reuseAddress = true
                        bind(InetSocketAddress(ipv4, 0))
                        networkInterface = iface
                        soTimeout = 1000
                    }
                    socket = s
                    log("mDNS bound to ${iface.name} (${ipv4.hostAddress})")
                    sendQueriesOn(s)

                    while (running.get() && !s.isClosed) {
                        try {
                            val pkt = DatagramPacket(buf, buf.size)
                            s.receive(pkt)
                            val recs = MdnsPacketCodec.parseResponse(pkt.data, pkt.length)
                            if (recs.isNotEmpty()) {
                                registry.ingestRecords(recs)
                            }
                        } catch (_: SocketTimeoutException) {
                            registry.pruneExpired()
                        }
                    }
                } catch (e: Exception) {
                    if (running.get()) {
                        log("mDNS socket error: ${e.message}")
                        runCatching { Thread.sleep(1500) }
                    }
                }
            }
        }, "HyperAirPlay-mDNS").apply {
            isDaemon = true
            start()
        }
    }

    private fun sendQueries() {
        val s = socket ?: return
        if (!s.isClosed) {
            sendQueriesOn(s)
        }
    }

    private fun sendQueriesOn(s: MulticastSocket) {
        runCatching {
            val group = InetAddress.getByName(MDNS_GROUP)
            for (svc in listOf(MdnsPacketCodec.SERVICE_AIRPLAY, MdnsPacketCodec.SERVICE_RAOP)) {
                val query = MdnsPacketCodec.buildPtrQuery(svc, unicastResponse = true)
                s.send(DatagramPacket(query, query.size, group, MDNS_PORT))
            }
            lastQueryUptimeMs = SystemClock.uptimeMillis()
        }.onFailure {
            log("mDNS query send failed: ${it.message}")
        }
    }

    private fun findWifiInterface(): NetworkInterface? {
        val ifaces = runCatching { NetworkInterface.getNetworkInterfaces().toList() }.getOrDefault(emptyList())
        return ifaces.firstOrNull { iface ->
            iface.isUp && !iface.isLoopback && iface.supportsMulticast() &&
                iface.name.startsWith("wlan") &&
                iface.inetAddresses.toList().any { it is Inet4Address && !it.isLoopbackAddress }
        } ?: ifaces.firstOrNull { iface ->
            iface.isUp && !iface.isLoopback && iface.supportsMulticast() &&
                iface.inetAddresses.toList().any { it is Inet4Address && !it.isLoopbackAddress }
        }
    }

    private fun registerWifiCallback() {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                log("Wi-Fi available, refreshing mDNS")
                runCatching { socket?.close() }
                executor.schedule({ if (running.get()) sendQueries() }, 500, TimeUnit.MILLISECONDS)
            }

            override fun onLost(network: Network) {
                log("Wi-Fi lost, clearing AirPlay device registry")
                registry.clearAll()
                runCatching { socket?.close() }
            }
        }
        networkCallback = cb
        runCatching { cm.registerNetworkCallback(req, cb) }
    }

    private fun unregisterWifiCallback() {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        networkCallback?.let { cb -> runCatching { cm.unregisterNetworkCallback(cb) } }
        networkCallback = null
    }

    private fun acquireMulticastLock() {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        multicastLock = wm.createMulticastLock("HyperAirPlay-mDNS").apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }
    }

    private fun releaseMulticastLock() {
        runCatching { multicastLock?.takeIf { it.isHeld }?.release() }
        multicastLock = null
    }

    private fun log(msg: String) {
        Log.i(TAG, msg)
        logCallback?.invoke("[mDNS] $msg")
    }

    companion object {
        private const val TAG = "HyperAirPlay-mDNS"
        private const val MDNS_GROUP = "224.0.0.251"
        private const val MDNS_PORT = 5353
        private const val STREAMING_POLL_MS = 25_000L
    }
}
