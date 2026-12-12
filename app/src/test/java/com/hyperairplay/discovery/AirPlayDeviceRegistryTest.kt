package com.hyperairplay.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AirPlayDeviceRegistryTest {

    @Test
    fun registry_deduplicatesExpiresAndClearsOnWifiLoss() {
        var now = 10_000L
        val registry = AirPlayDeviceRegistry { now }
        val events = mutableListOf<Int>()
        registry.addListener(object : AirPlayDeviceRegistry.Listener {
            override fun onDevicesChanged(
                allDevices: List<AirPlayDevice>,
                compatibleDevices: List<AirPlayDevice>
            ) {
                events.add(compatibleDevices.size)
            }
        })

        val records = listOf(
            DnsRecord.Ptr("_airplay._tcp.local", 30, "HomePod._airplay._tcp.local"),
            DnsRecord.Srv("HomePod._airplay._tcp.local", 30, "homepod.local", 7000),
            DnsRecord.Txt(
                "HomePod._airplay._tcp.local",
                30,
                mapOf(
                    "deviceid" to "AA:BB:CC:DD:EE:FF",
                    "features" to "0x445F8A00,0x801C340",
                    "flags" to "0x4",
                    "acl" to "0",
                    "srcvers" to "700.0"
                )
            ),
            DnsRecord.A("homepod.local", 30, "192.0.2.20")
        )

        assertTrue(registry.ingestRecords(records, now))
        assertEquals(1, registry.getCompatibleDevices().size)
        assertEquals(listOf(1), events)

        // Duplicate ingest with same data should not emit spurious change when fields identical
        // (lastSeenMs changes, so test dedup count stays 1)
        registry.ingestRecords(records, now)
        assertEquals(1, registry.getAllDevices().size)

        // Advance past 30s TTL -> pruned
        now += 35_000L
        assertTrue(registry.pruneExpired(now))
        assertTrue(registry.getAllDevices().isEmpty())
        assertEquals(0, events.last())

        // Re-add, pin active streaming device -> must survive pruneExpired past TTL
        assertTrue(registry.ingestRecords(records, now))
        registry.setPinnedDeviceId("AA:BB:CC:DD:EE:FF")
        now += 60_000L
        assertFalse(registry.pruneExpired(now))
        assertEquals(1, registry.getCompatibleDevices().size)
        registry.setPinnedDeviceId(null)

        // clearAll (Wi-Fi lost)
        assertTrue(registry.clearAll())
        assertTrue(registry.getAllDevices().isEmpty())
        assertFalse(registry.clearAll())
    }
}
