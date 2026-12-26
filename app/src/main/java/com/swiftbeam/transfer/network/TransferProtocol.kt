package com.swiftbeam.transfer.network

object TransferProtocol {
    const val DISCOVERY_PORT = 48621
    const val TRANSFER_PORT = 48622
    const val WEB_SHARE_PORT = 8080

    const val MAGIC = 0x53425458 // "SBTX"
    const val VERSION = 2

    const val PACKET_TYPE_FILES = 1
    const val PACKET_TYPE_TEXT = 2

    const val STREAM_BUFFER_SIZE = 1024 * 1024     // 1 MB stream buffer
    const val SOCKET_BUFFER_SIZE = 2 * 1024 * 1024 // 2 MB TCP socket window
    const val PARALLEL_CHANNELS = 3                // Multi-channel batch workers

    const val ACK_OK = 1
    const val ACK_REJECT = 0
    const val ACK_CRC_ERROR = 2
}
