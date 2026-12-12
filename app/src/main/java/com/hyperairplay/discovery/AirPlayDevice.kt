package com.hyperairplay.discovery

enum class DeviceCompatibility {
    COMPATIBLE,
    UNSUPPORTED_AIRPLAY1,
    RESTRICTED_AUTH
}

data class AirPlayDevice(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val model: String = "",
    val manufacturer: String = "",
    val features: Long = 0L,
    val flags: Long = 0L,
    val acl: Int = -1,
    val pwRequired: Boolean = false,
    val srcvers: String = "",
    val protovers: String = "",
    val hasAirPlayService: Boolean = false,
    val hasRaopService: Boolean = false,
    val compatibility: DeviceCompatibility = DeviceCompatibility.UNSUPPORTED_AIRPLAY1,
    val incompatibilityReason: String? = null,
    val lastSeenMs: Long = 0L,
    val ttlMs: Long = DEFAULT_TTL_MS
) {
    val isCompatible: Boolean
        get() = compatibility == DeviceCompatibility.COMPATIBLE

    companion object {
        const val DEFAULT_TTL_MS = 120_000L
    }
}
