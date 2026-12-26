package com.swiftbeam.transfer.model

data class PeerDevice(
    val id: String,
    val name: String,
    val deviceType: String, // "TV" or "PHONE"
    val ipAddress: String,
    val port: Int,
    val lastSeenMs: Long = System.currentTimeMillis()
) {
    val isTv: Boolean get() = deviceType.equals("TV", ignoreCase = true)
}
