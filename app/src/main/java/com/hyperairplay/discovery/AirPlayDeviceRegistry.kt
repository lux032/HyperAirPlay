package com.hyperairplay.discovery

import java.util.concurrent.CopyOnWriteArrayList

class AirPlayDeviceRegistry(
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    interface Listener {
        fun onDevicesChanged(allDevices: List<AirPlayDevice>, compatibleDevices: List<AirPlayDevice>)
    }

    private data class ServiceAccumulator(
        var instanceName: String = "",
        var hostName: String = "",
        var ipv4: String = "",
        var port: Int = 0,
        var hasAirPlay: Boolean = false,
        var hasRaop: Boolean = false,
        val txt: MutableMap<String, String> = LinkedHashMap(),
        var lastSeenMs: Long = 0L,
        var ttlMs: Long = AirPlayDevice.DEFAULT_TTL_MS
    )

    private val lock = Any()
    private val hostToIp = HashMap<String, String>()
    private val serviceByInstance = HashMap<String, ServiceAccumulator>()
    private val devicesById = LinkedHashMap<String, AirPlayDevice>()
    private val listeners = CopyOnWriteArrayList<Listener>()

    @Volatile
    private var pinnedDeviceId: String? = null

    fun setPinnedDeviceId(deviceId: String?) {
        pinnedDeviceId = deviceId
    }

    fun addListener(listener: Listener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun getAllDevices(): List<AirPlayDevice> = synchronized(lock) {
        devicesById.values.toList()
    }

    fun getCompatibleDevices(): List<AirPlayDevice> = synchronized(lock) {
        devicesById.values.filter { it.isCompatible }
    }

    fun ingestRecords(records: List<DnsRecord>, nowMs: Long = clockMs()): Boolean {
        if (records.isEmpty()) return false
        var snapshotAll: List<AirPlayDevice>? = null
        var snapshotCompat: List<AirPlayDevice>? = null

        synchronized(lock) {
            val prevSnapshot = devicesById.values.map { it.copy(lastSeenMs = 0L) }

            for (r in records) {
                if (r is DnsRecord.A) {
                    hostToIp[r.name.lowercase()] = r.ipv4
                }
            }

            for (r in records) {
                when (r) {
                    is DnsRecord.Ptr -> {
                        val lower = r.name.lowercase()
                        if (lower == MdnsPacketCodec.SERVICE_AIRPLAY || lower == MdnsPacketCodec.SERVICE_RAOP) {
                            if (r.ttlSec == 0) {
                                removeInstanceLocked(r.target)
                            } else {
                                val acc = getOrCreateAccLocked(r.target, nowMs, r.ttlSec)
                                if (lower == MdnsPacketCodec.SERVICE_AIRPLAY) acc.hasAirPlay = true
                                if (lower == MdnsPacketCodec.SERVICE_RAOP) acc.hasRaop = true
                            }
                        }
                    }
                    is DnsRecord.Srv -> {
                        val lower = r.name.lowercase()
                        if (lower.endsWith("." + MdnsPacketCodec.SERVICE_AIRPLAY) ||
                            lower.endsWith("." + MdnsPacketCodec.SERVICE_RAOP)
                        ) {
                            if (r.ttlSec == 0) {
                                removeInstanceLocked(r.name)
                            } else {
                                val acc = getOrCreateAccLocked(r.name, nowMs, r.ttlSec)
                                acc.hostName = r.host.lowercase()
                                acc.port = r.port
                                hostToIp[acc.hostName]?.let { acc.ipv4 = it }
                            }
                        }
                    }
                    is DnsRecord.Txt -> {
                        val lower = r.name.lowercase()
                        if (lower.endsWith("." + MdnsPacketCodec.SERVICE_AIRPLAY) ||
                            lower.endsWith("." + MdnsPacketCodec.SERVICE_RAOP)
                        ) {
                            val acc = getOrCreateAccLocked(r.name, nowMs, r.ttlSec)
                            acc.txt.putAll(r.entries)
                        }
                    }
                    is DnsRecord.A -> Unit
                }
            }

            // Backfill any newly resolved IPv4 addresses
            for (acc in serviceByInstance.values) {
                if (acc.hostName.isNotEmpty()) {
                    hostToIp[acc.hostName]?.let { acc.ipv4 = it }
                }
            }

            rebuildDevicesLocked()
            val nextSnapshot = devicesById.values.map { it.copy(lastSeenMs = 0L) }
            if (nextSnapshot != prevSnapshot) {
                snapshotAll = devicesById.values.toList()
                snapshotCompat = snapshotAll!!.filter { it.isCompatible }
            }
        }

        if (snapshotAll != null) {
            notifyListeners(snapshotAll!!, snapshotCompat!!)
            return true
        }
        return false
    }

    fun pruneExpired(nowMs: Long = clockMs()): Boolean {
        var snapshotAll: List<AirPlayDevice>? = null
        var snapshotCompat: List<AirPlayDevice>? = null

        synchronized(lock) {
            val prevSnapshot = devicesById.values.map { it.copy(lastSeenMs = 0L) }
            val it = serviceByInstance.entries.iterator()
            var removedAny = false
            while (it.hasNext()) {
                val acc = it.next().value
                val canonicalId = if (acc.ipv4.isNotEmpty() && acc.port > 0) deriveCanonicalId(acc) else null
                if (canonicalId != null && canonicalId == pinnedDeviceId) {
                    continue
                }
                if (nowMs - acc.lastSeenMs > acc.ttlMs) {
                    it.remove()
                    removedAny = true
                }
            }
            if (removedAny) {
                rebuildDevicesLocked()
                val nextSnapshot = devicesById.values.toList()
                if (nextSnapshot != prevSnapshot) {
                    snapshotAll = nextSnapshot
                    snapshotCompat = nextSnapshot.filter { it.isCompatible }
                }
            }
        }

        if (snapshotAll != null) {
            notifyListeners(snapshotAll!!, snapshotCompat!!)
            return true
        }
        return false
    }

    fun clearAll(): Boolean {
        var changed = false
        synchronized(lock) {
            changed = devicesById.isNotEmpty() || serviceByInstance.isNotEmpty()
            hostToIp.clear()
            serviceByInstance.clear()
            devicesById.clear()
        }
        if (changed) {
            notifyListeners(emptyList(), emptyList())
        }
        return changed
    }

    private fun getOrCreateAccLocked(fqdn: String, nowMs: Long, ttlSec: Int): ServiceAccumulator {
        val key = fqdn.lowercase()
        val acc = serviceByInstance.getOrPut(key) {
            ServiceAccumulator(instanceName = fqdn)
        }
        val lower = key
        if (lower.endsWith("." + MdnsPacketCodec.SERVICE_AIRPLAY)) acc.hasAirPlay = true
        if (lower.endsWith("." + MdnsPacketCodec.SERVICE_RAOP)) acc.hasRaop = true
        acc.lastSeenMs = nowMs
        if (ttlSec > 0) {
            acc.ttlMs = (ttlSec.toLong() * 1000L).coerceIn(30_000L, 600_000L)
        }
        return acc
    }

    private fun removeInstanceLocked(fqdn: String) {
        serviceByInstance.remove(fqdn.lowercase())
    }

    private fun rebuildDevicesLocked() {
        val grouped = LinkedHashMap<String, MutableList<ServiceAccumulator>>()
        for (acc in serviceByInstance.values) {
            if (acc.ipv4.isEmpty() || acc.port <= 0) continue
            val id = deriveCanonicalId(acc)
            grouped.getOrPut(id) { mutableListOf() }.add(acc)
        }

        devicesById.clear()
        for ((id, list) in grouped) {
            val airplayAcc = list.firstOrNull { it.hasAirPlay }
            val raopAcc = list.firstOrNull { it.hasRaop }
            val primary = airplayAcc ?: list.first()

            val mergedTxt = LinkedHashMap<String, String>()
            raopAcc?.txt?.let { mergedTxt.putAll(it) }
            airplayAcc?.txt?.let { mergedTxt.putAll(it) }

            val name = extractDisplayName(primary.instanceName)
            val featuresRaw = mergedTxt["features"] ?: mergedTxt["ft"]
            val features = MdnsPacketCodec.parseFeatures(featuresRaw)
            val flagsRaw = mergedTxt["flags"] ?: mergedTxt["sf"]
            val flags = MdnsPacketCodec.parseHexU32(flagsRaw)
            val acl = mergedTxt["acl"]?.toIntOrNull() ?: -1
            val pwRaw = mergedTxt["pw"]?.lowercase()
            val pwRequired = pwRaw == "true" || pwRaw == "1"
            val srcvers = mergedTxt["srcvers"] ?: mergedTxt["vs"] ?: ""
            val protovers = mergedTxt["protovers"] ?: ""
            val model = mergedTxt["model"] ?: mergedTxt["am"] ?: ""
            val manufacturer = mergedTxt["manufacturer"] ?: ""
            val hasAirPlay = list.any { it.hasAirPlay }
            val hasRaop = list.any { it.hasRaop }

            val (compat, reason) = AirPlayCapabilityClassifier.classify(
                features = features,
                flags = flags,
                acl = acl,
                pwRequired = pwRequired,
                srcvers = srcvers,
                protovers = protovers,
                hasAirPlayService = hasAirPlay
            )

            val lastSeen = list.maxOf { it.lastSeenMs }
            val ttl = list.maxOf { it.ttlMs }

            devicesById[id] = AirPlayDevice(
                id = id,
                name = name,
                host = primary.ipv4,
                port = primary.port,
                model = model,
                manufacturer = manufacturer,
                features = features,
                flags = flags,
                acl = acl,
                pwRequired = pwRequired,
                srcvers = srcvers,
                protovers = protovers,
                hasAirPlayService = hasAirPlay,
                hasRaopService = hasRaop,
                compatibility = compat,
                incompatibilityReason = reason,
                lastSeenMs = lastSeen,
                ttlMs = ttl
            )
        }
    }

    private fun deriveCanonicalId(acc: ServiceAccumulator): String {
        val fromTxt = MdnsPacketCodec.normalizeMacId(acc.txt["deviceid"])
        if (fromTxt.isNotEmpty()) return fromTxt
        // RAOP instance format: "AABBCCDDEE01@Living Room._raop._tcp.local"
        val atIdx = acc.instanceName.indexOf('@')
        if (atIdx > 0) {
            val fromPrefix = MdnsPacketCodec.normalizeMacId(acc.instanceName.substring(0, atIdx))
            if (fromPrefix.isNotEmpty()) return fromPrefix
        }
        return "${acc.ipv4}:${acc.port}"
    }

    private fun extractDisplayName(fqdn: String): String {
        val stripped = fqdn
            .removeSuffix("." + MdnsPacketCodec.SERVICE_AIRPLAY)
            .removeSuffix("." + MdnsPacketCodec.SERVICE_RAOP)
        val atIdx = stripped.indexOf('@')
        return if (atIdx in 1 until stripped.length - 1) {
            stripped.substring(atIdx + 1)
        } else {
            stripped
        }
    }

    private fun notifyListeners(all: List<AirPlayDevice>, compat: List<AirPlayDevice>) {
        for (l in listeners) {
            runCatching { l.onDevicesChanged(all, compat) }
        }
    }
}
