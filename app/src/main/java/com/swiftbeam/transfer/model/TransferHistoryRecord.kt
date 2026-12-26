package com.swiftbeam.transfer.model

data class TransferHistoryRecord(
    val fileName: String,
    val fileSize: Long,
    val peerName: String,
    val isSent: Boolean,
    val savedUriString: String?,
    val mimeType: String,
    val verified: Boolean = true,
    val timestampMs: Long = System.currentTimeMillis()
)
