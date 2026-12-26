package com.swiftbeam.transfer.model

enum class TransferDirection {
    SENDING, RECEIVING
}

enum class TransferState {
    IDLE, RUNNING, COMPLETED, FAILED, CANCELLED
}

data class TransferProgress(
    val state: TransferState = TransferState.IDLE,
    val direction: TransferDirection = TransferDirection.SENDING,
    val peerName: String = "",
    val currentFileName: String = "",
    val currentFileIndex: Int = 0,
    val totalFiles: Int = 0,
    val bytesTransferred: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val statusBadge: String = "",
    val errorMessage: String? = null
) {
    val percent: Int
        get() = if (totalBytes > 0L) ((bytesTransferred * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0

    val etaSeconds: Long
        get() {
            val remaining = (totalBytes - bytesTransferred).coerceAtLeast(0L)
            return if (speedBytesPerSec > 0L) remaining / speedBytesPerSec else -1L
        }
}
