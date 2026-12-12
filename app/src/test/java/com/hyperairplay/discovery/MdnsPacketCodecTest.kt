package com.hyperairplay.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

class MdnsPacketCodecTest {

    @Test
    fun buildPtrQuery_encodesServiceAndQuBit() {
        val pkt = MdnsPacketCodec.buildPtrQuery(MdnsPacketCodec.SERVICE_AIRPLAY, unicastResponse = true)
        assertTrue(pkt.size > 20)
        // QDCOUNT == 1
        assertEquals(0, pkt[4].toInt())
        assertEquals(1, pkt[5].toInt())
        // Trailing QTYPE=12 (PTR), QCLASS=0x8001 (QU + IN)
        val n = pkt.size
        assertEquals(0, pkt[n - 4].toInt() and 0xFF)
        assertEquals(12, pkt[n - 3].toInt() and 0xFF)
        assertEquals(0x80, pkt[n - 2].toInt() and 0xFF)
        assertEquals(0x01, pkt[n - 1].toInt() and 0xFF)
    }

    @Test
    fun parseResponse_andClassify_sonosFiveAndLegacyAppleTv32() {
        val sonosAirplay = buildResponsePacket(
            ptr = Triple("_airplay._tcp.local", 120, "Living Room._airplay._tcp.local"),
            srv = Triple("Living Room._airplay._tcp.local", "Sonos-AABBCCDDEE01.local", 7000),
            txt = Pair(
                "Living Room._airplay._tcp.local",
                listOf(
                    "acl=0",
                    "deviceid=AA:BB:CC:DD:EE:01",
                    "features=0x445F8A00,0x801C340",
                    "flags=0x4",
                    "model=Five",
                    "manufacturer=Sonos",
                    "protovers=1.1",
                    "srcvers=366.0"
                )
            ),
            a = Pair("Sonos-AABBCCDDEE01.local", byteArrayOf(192.toByte(), 0, 2, 10))
        )

        val sonosRaop = buildResponsePacket(
            ptr = Triple("_raop._tcp.local", 120, "AABBCCDDEE01@Living Room._raop._tcp.local"),
            srv = Triple("AABBCCDDEE01@Living Room._raop._tcp.local", "Sonos-AABBCCDDEE01.local", 7000),
            txt = Pair(
                "AABBCCDDEE01@Living Room._raop._tcp.local",
                listOf("cn=0,1", "et=0,4", "ft=0x445F8A00,0x801C340", "am=Five", "sf=0x4", "vs=366.0")
            ),
            a = Pair("Sonos-AABBCCDDEE01.local", byteArrayOf(192.toByte(), 0, 2, 10))
        )

        val displayAp1 = buildResponsePacket(
            ptr = Triple("_airplay._tcp.local", 120, "Legacy Display._airplay._tcp.local"),
            srv = Triple("Legacy Display._airplay._tcp.local", "legacy-aabbccddee02.local", 47000),
            txt = Pair(
                "Legacy Display._airplay._tcp.local",
                listOf(
                    "deviceid=aa:bb:cc:dd:ee:02",
                    "features=0x527FFFF7,0x1E",
                    "flags=0x4",
                    "pw=0",
                    "model=AppleTV3,2",
                    "srcvers=220.68"
                )
            ),
            a = Pair("legacy-aabbccddee02.local", byteArrayOf(192.toByte(), 0, 2, 11))
        )

        val registry = AirPlayDeviceRegistry { 1_000L }
        registry.ingestRecords(MdnsPacketCodec.parseResponse(sonosAirplay), 1_000L)
        registry.ingestRecords(MdnsPacketCodec.parseResponse(sonosRaop), 1_000L)
        registry.ingestRecords(MdnsPacketCodec.parseResponse(displayAp1), 1_000L)

        val all = registry.getAllDevices()
        val compat = registry.getCompatibleDevices()

        // Sonos _airplay._tcp + _raop._tcp merged into 1 device; total 2 devices
        assertEquals(2, all.size)
        assertEquals(1, compat.size)

        val sonos = compat.single()
        assertEquals("AA:BB:CC:DD:EE:01", sonos.id)
        assertEquals("Living Room", sonos.name)
        assertEquals("192.0.2.10", sonos.host)
        assertEquals(7000, sonos.port)
        assertEquals("Sonos", sonos.manufacturer)
        assertEquals("Five", sonos.model)
        assertTrue(sonos.hasAirPlayService)
        assertTrue(sonos.hasRaopService)
        assertEquals(DeviceCompatibility.COMPATIBLE, sonos.compatibility)

        val display = all.first { it.id == "AA:BB:CC:DD:EE:02" }
        assertEquals("Legacy Display", display.name)
        assertEquals(DeviceCompatibility.UNSUPPORTED_AIRPLAY1, display.compatibility)
        assertFalse(display.isCompatible)
    }

    @Test
    fun classify_marksPasswordOrRestrictedAclAsRestrictedAuth() {
        val (compatAcl, _) = AirPlayCapabilityClassifier.classify(
            features = MdnsPacketCodec.parseFeatures("0x445F8A00,0x801C340"),
            flags = 0x4L,
            acl = 2,
            pwRequired = false,
            srcvers = "366.0",
            protovers = "1.1",
            hasAirPlayService = true
        )
        assertEquals(DeviceCompatibility.RESTRICTED_AUTH, compatAcl)

        val (compatPw, _) = AirPlayCapabilityClassifier.classify(
            features = MdnsPacketCodec.parseFeatures("0x445F8A00,0x801C340"),
            flags = 0x4L,
            acl = 0,
            pwRequired = true,
            srcvers = "366.0",
            protovers = "1.1",
            hasAirPlayService = true
        )
        assertEquals(DeviceCompatibility.RESTRICTED_AUTH, compatPw)
    }

    private fun buildResponsePacket(
        ptr: Triple<String, Int, String>,
        srv: Triple<String, String, Int>,
        txt: Pair<String, List<String>>,
        a: Pair<String, ByteArray>
    ): ByteArray {
        val out = ByteArrayOutputStream()
        // Header: flags=0x8400, ancount=4
        writeU16(out, 0)
        writeU16(out, 0x8400)
        writeU16(out, 0)
        writeU16(out, 4)
        writeU16(out, 0)
        writeU16(out, 0)

        // PTR
        val ptrData = ByteArrayOutputStream().also { writeName(it, ptr.third) }.toByteArray()
        writeRr(out, ptr.first, 12, ptr.second, ptrData)

        // SRV
        val srvData = ByteArrayOutputStream().also {
            writeU16(it, 0)
            writeU16(it, 0)
            writeU16(it, srv.third)
            writeName(it, srv.second)
        }.toByteArray()
        writeRr(out, srv.first, 33, 120, srvData)

        // TXT
        val txtData = ByteArrayOutputStream().also {
            for (entry in txt.second) {
                val b = entry.toByteArray(StandardCharsets.UTF_8)
                it.write(b.size)
                it.write(b)
            }
        }.toByteArray()
        writeRr(out, txt.first, 16, 120, txtData)

        // A
        writeRr(out, a.first, 1, 120, a.second)
        return out.toByteArray()
    }

    private fun writeRr(out: ByteArrayOutputStream, name: String, type: Int, ttl: Int, rdata: ByteArray) {
        writeName(out, name)
        writeU16(out, type)
        writeU16(out, 1)
        writeU32(out, ttl.toLong())
        writeU16(out, rdata.size)
        out.write(rdata)
    }

    private fun writeName(out: ByteArrayOutputStream, name: String) {
        for (part in name.split(".")) {
            if (part.isEmpty()) continue
            val b = part.toByteArray(StandardCharsets.UTF_8)
            out.write(b.size)
            out.write(b)
        }
        out.write(0)
    }

    private fun writeU16(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun writeU32(out: ByteArrayOutputStream, v: Long) {
        out.write(((v ushr 24) and 0xFF).toInt())
        out.write(((v ushr 16) and 0xFF).toInt())
        out.write(((v ushr 8) and 0xFF).toInt())
        out.write((v and 0xFF).toInt())
    }
}
