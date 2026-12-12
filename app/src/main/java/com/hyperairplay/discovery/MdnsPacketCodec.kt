package com.hyperairplay.discovery

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

sealed class DnsRecord(val name: String, val ttlSec: Int) {
    class Ptr(name: String, ttlSec: Int, val target: String) : DnsRecord(name, ttlSec)
    class Srv(name: String, ttlSec: Int, val host: String, val port: Int) : DnsRecord(name, ttlSec)
    class Txt(name: String, ttlSec: Int, val entries: Map<String, String>) : DnsRecord(name, ttlSec)
    class A(name: String, ttlSec: Int, val ipv4: String) : DnsRecord(name, ttlSec)
}

object MdnsPacketCodec {
    const val SERVICE_AIRPLAY = "_airplay._tcp.local"
    const val SERVICE_RAOP = "_raop._tcp.local"

    private const val TYPE_A = 1
    private const val TYPE_PTR = 12
    private const val TYPE_TXT = 16
    private const val TYPE_SRV = 33

    fun buildPtrQuery(service: String, unicastResponse: Boolean = true): ByteArray {
        val out = ByteArrayOutputStream()
        // Header: txnId=0, flags=0, qdcount=1, an=0, ns=0, ar=0
        writeU16(out, 0)
        writeU16(out, 0)
        writeU16(out, 1)
        writeU16(out, 0)
        writeU16(out, 0)
        writeU16(out, 0)
        writeName(out, service)
        writeU16(out, TYPE_PTR)
        writeU16(out, if (unicastResponse) 0x8001 else 0x0001)
        return out.toByteArray()
    }

    fun parseResponse(data: ByteArray, length: Int = data.size): List<DnsRecord> {
        if (length < 12) return emptyList()
        val qdCount = readU16(data, 4)
        val anCount = readU16(data, 6)
        val nsCount = readU16(data, 8)
        val arCount = readU16(data, 10)
        var off = 12

        repeat(qdCount) {
            val (_, next) = readName(data, off, length) ?: return emptyList()
            off = next + 4
            if (off > length) return emptyList()
        }

        val records = mutableListOf<DnsRecord>()
        val total = anCount + nsCount + arCount
        repeat(total) {
            if (off >= length) return records
            val (name, afterName) = readName(data, off, length) ?: return records
            if (afterName + 10 > length) return records
            val rtype = readU16(data, afterName)
            val ttl = readU32(data, afterName + 4).toInt().coerceAtLeast(0)
            val rdlen = readU16(data, afterName + 8)
            val rdataOff = afterName + 10
            val nextOff = rdataOff + rdlen
            if (nextOff > length) return records

            when (rtype) {
                TYPE_PTR -> {
                    val (target, _) = readName(data, rdataOff, length) ?: Pair("", nextOff)
                    if (target.isNotEmpty()) {
                        records.add(DnsRecord.Ptr(name, ttl, target))
                    }
                }
                TYPE_SRV -> {
                    if (rdlen >= 6) {
                        val port = readU16(data, rdataOff + 4)
                        val (host, _) = readName(data, rdataOff + 6, length) ?: Pair("", nextOff)
                        if (host.isNotEmpty() && port > 0) {
                            records.add(DnsRecord.Srv(name, ttl, host, port))
                        }
                    }
                }
                TYPE_TXT -> {
                    val map = LinkedHashMap<String, String>()
                    var p = rdataOff
                    while (p < nextOff) {
                        val tl = data[p].toInt() and 0xFF
                        p++
                        if (p + tl > nextOff) break
                        if (tl > 0) {
                            val entry = String(data, p, tl, StandardCharsets.UTF_8)
                            val eq = entry.indexOf('=')
                            if (eq > 0) {
                                map[entry.substring(0, eq).lowercase()] = entry.substring(eq + 1)
                            } else if (eq < 0) {
                                map[entry.lowercase()] = ""
                            }
                        }
                        p += tl
                    }
                    records.add(DnsRecord.Txt(name, ttl, map))
                }
                TYPE_A -> {
                    if (rdlen == 4) {
                        val ip = "${data[rdataOff].toInt() and 0xFF}." +
                            "${data[rdataOff + 1].toInt() and 0xFF}." +
                            "${data[rdataOff + 2].toInt() and 0xFF}." +
                            "${data[rdataOff + 3].toInt() and 0xFF}"
                        records.add(DnsRecord.A(name, ttl, ip))
                    }
                }
            }
            off = nextOff
        }
        return records
    }

    fun parseFeatures(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        val parts = raw.split(",")
        val low = parseHexU32(parts[0])
        val high = if (parts.size > 1) parseHexU32(parts[1]) else 0L
        return (high shl 32) or (low and 0xFFFFFFFFL)
    }

    fun parseHexU32(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        val clean = raw.trim().removePrefix("0x").removePrefix("0X")
        return clean.toLongOrNull(16) ?: 0L
    }

    fun normalizeMacId(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val hex = raw.trim().replace(":", "").replace("-", "").uppercase()
        if (hex.length == 12 && hex.all { it in '0'..'9' || it in 'A'..'F' }) {
            return hex.chunked(2).joinToString(":")
        }
        return raw.trim().uppercase()
    }

    private fun writeName(out: ByteArrayOutputStream, name: String) {
        for (part in name.split(".")) {
            if (part.isEmpty()) continue
            val bytes = part.toByteArray(StandardCharsets.UTF_8)
            out.write(bytes.size and 0xFF)
            out.write(bytes)
        }
        out.write(0)
    }

    private fun writeU16(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun readU16(data: ByteArray, off: Int): Int {
        return ((data[off].toInt() and 0xFF) shl 8) or (data[off + 1].toInt() and 0xFF)
    }

    private fun readU32(data: ByteArray, off: Int): Long {
        return ((data[off].toLong() and 0xFF) shl 24) or
            ((data[off + 1].toLong() and 0xFF) shl 16) or
            ((data[off + 2].toLong() and 0xFF) shl 8) or
            (data[off + 3].toLong() and 0xFF)
    }

    private fun readName(data: ByteArray, startOff: Int, limit: Int): Pair<String, Int>? {
        val labels = mutableListOf<String>()
        var off = startOff
        var jumped = false
        var returnOff = startOff
        var guard = 0
        while (off < limit && guard++ < 64) {
            val len = data[off].toInt() and 0xFF
            if (len == 0) {
                off++
                break
            }
            if ((len and 0xC0) == 0xC0) {
                if (off + 1 >= limit) return null
                if (!jumped) returnOff = off + 2
                off = ((len and 0x3F) shl 8) or (data[off + 1].toInt() and 0xFF)
                jumped = true
            } else {
                off++
                if (off + len > limit) return null
                labels.add(String(data, off, len, StandardCharsets.UTF_8))
                off += len
            }
        }
        return Pair(labels.joinToString("."), if (jumped) returnOff else off)
    }
}

object AirPlayCapabilityClassifier {
    private const val BIT_COREUTILS_PAIRING = 38
    private const val BIT_BUFFERED_AUDIO = 40
    private const val BIT_PTP = 41
    private const val BIT_TRANSIENT_PAIRING = 48

    private const val FLAG_PIN_REQUIRED = 0x8L
    private const val FLAG_PASSWORD_REQUIRED = 0x80L
    private const val FLAG_HK_ACCESS_CONTROL = 0x200L

    fun classify(
        features: Long,
        flags: Long,
        acl: Int,
        pwRequired: Boolean,
        srcvers: String,
        protovers: String,
        hasAirPlayService: Boolean
    ): Pair<DeviceCompatibility, String?> {
        val hasAp2Bit = hasBit(features, BIT_COREUTILS_PAIRING) ||
            hasBit(features, BIT_BUFFERED_AUDIO) ||
            hasBit(features, BIT_PTP) ||
            hasBit(features, BIT_TRANSIENT_PAIRING)
        val majorSrc = srcvers.substringBefore('.').toIntOrNull() ?: 0
        val isAp2 = hasAirPlayService && (hasAp2Bit || majorSrc >= 360 || protovers.startsWith("1.1"))

        if (!isAp2) {
            return DeviceCompatibility.UNSUPPORTED_AIRPLAY1 to
                "仅支持旧版 AirPlay 1 (srcvers=${srcvers.ifEmpty { "unknown" }})"
        }

        val hasTransient = hasBit(features, BIT_TRANSIENT_PAIRING)
        val pinOrPassFlag = (flags and (FLAG_PIN_REQUIRED or FLAG_PASSWORD_REQUIRED)) != 0L
        val restrictedHomeKit = (acl > 0) || ((flags and FLAG_HK_ACCESS_CONTROL) != 0L && !hasTransient)

        if (pwRequired || pinOrPassFlag || restrictedHomeKit) {
            return DeviceCompatibility.RESTRICTED_AUTH to
                "设备要求密码/PIN 或家庭受限访问 (acl=$acl, flags=0x${flags.toString(16)})"
        }

        return DeviceCompatibility.COMPATIBLE to null
    }

    private fun hasBit(mask: Long, bit: Int): Boolean = ((mask ushr bit) and 1L) == 1L
}
