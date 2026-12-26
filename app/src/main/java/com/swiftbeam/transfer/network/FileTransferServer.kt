package com.swiftbeam.transfer.network

import android.content.Context
import com.swiftbeam.transfer.model.TransferDirection
import com.swiftbeam.transfer.model.TransferProgress
import com.swiftbeam.transfer.model.TransferState
import com.swiftbeam.transfer.storage.FileStorageHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32

data class IncomingTransferRequest(
    val senderName: String,
    val fileCount: Int,
    val totalBytes: Long,
    val respond: (Boolean) -> Unit
)

data class IncomingTextBeam(
    val senderName: String,
    val text: String
)

class FileTransferServer(
    private val context: Context,
    private val isAutoAccept: () -> Boolean,
    private val onIncomingPrompt: (IncomingTransferRequest) -> Unit,
    private val onTextReceived: (IncomingTextBeam) -> Unit,
    private val onProgress: (TransferProgress) -> Unit,
    private val onFileReceived: (fileName: String, size: Long, mime: String, savedUri: String?, senderName: String, verified: Boolean) -> Unit
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverJob: Job? = null
    @Volatile
    private var serverSocket: ServerSocket? = null
    private val activeClients = Collections.synchronizedSet(mutableSetOf<Socket>())
    private val cancelCurrent = AtomicBoolean(false)

    fun start() {
        if (serverJob?.isActive == true) return
        serverJob = scope.launch {
            try {
                val ss = ServerSocket().apply {
                    reuseAddress = true
                    receiveBufferSize = TransferProtocol.SOCKET_BUFFER_SIZE
                    bind(InetSocketAddress(TransferProtocol.TRANSFER_PORT))
                }
                serverSocket = ss
                while (isActive && !ss.isClosed) {
                    val client = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    }
                    // Handle multiple parallel channels concurrently
                    scope.launch(Dispatchers.IO) {
                        handleClient(client)
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    fun cancelActiveTransfer() {
        cancelCurrent.set(true)
        synchronized(activeClients) {
            for (c in activeClients) {
                try {
                    c.close()
                } catch (_: Exception) {
                }
            }
            activeClients.clear()
        }
    }

    fun stop() {
        serverJob?.cancel()
        cancelActiveTransfer()
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
    }

    fun destroy() {
        stop()
        scope.cancel()
    }

    private fun handleClient(socket: Socket) {
        cancelCurrent.set(false)
        activeClients.add(socket)
        var senderName = "Device"

        try {
            socket.tcpNoDelay = true
            socket.receiveBufferSize = TransferProtocol.SOCKET_BUFFER_SIZE
            socket.sendBufferSize = TransferProtocol.SOCKET_BUFFER_SIZE
            socket.soTimeout = 45_000

            val bis = BufferedInputStream(socket.getInputStream(), TransferProtocol.STREAM_BUFFER_SIZE)
            val dis = DataInputStream(bis)
            val dos = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 16 * 1024))

            val magic = dis.readInt()
            val version = dis.readInt()
            if (magic != TransferProtocol.MAGIC || version != TransferProtocol.VERSION) {
                dos.writeInt(TransferProtocol.ACK_REJECT)
                dos.flush()
                return
            }

            val packetType = dis.readInt()
            senderName = dis.readUTF()

            if (packetType == TransferProtocol.PACKET_TYPE_TEXT) {
                val len = dis.readInt().coerceIn(0, 1024 * 1024)
                val data = ByteArray(len)
                dis.readFully(data)
                val text = String(data, Charsets.UTF_8)
                dos.writeInt(TransferProtocol.ACK_OK)
                dos.flush()
                onTextReceived(IncomingTextBeam(senderName, text))
                return
            }

            val fileCount = dis.readInt()
            val totalBytes = dis.readLong()

            val accepted = if (isAutoAccept()) {
                true
            } else {
                waitForUserApproval(senderName, fileCount, totalBytes)
            }

            if (!accepted) {
                dos.writeInt(TransferProtocol.ACK_REJECT)
                dos.flush()
                return
            }

            dos.writeInt(TransferProtocol.ACK_OK)
            dos.flush()

            val buffer = ByteArray(TransferProtocol.STREAM_BUFFER_SIZE)
            var receivedTotal = 0L
            val startTimeMs = System.currentTimeMillis()
            var lastUiUpdateMs = 0L
            var anyResumed = false

            for (i in 0 until fileCount) {
                if (cancelCurrent.get()) throw InterruptedException("Cancelled")

                val rawName = dis.readUTF()
                val relativePath = dis.readUTF()
                val mimeType = dis.readUTF()
                val fileSize = dis.readLong()

                val target = FileStorageHelper.createResumableTarget(
                    context = context,
                    rawFileName = rawName,
                    relativePath = relativePath,
                    mimeType = mimeType,
                    expectedSize = fileSize
                )

                val resumeOffset = target.existingOffset.coerceIn(0L, fileSize)
                if (resumeOffset > 0L) {
                    anyResumed = true
                    receivedTotal += resumeOffset
                }

                // Tell sender our exact existing offset for Auto-Resume
                dos.writeLong(resumeOffset)
                dos.flush()

                val crc = CRC32()
                try {
                    BufferedOutputStream(target.outputStream, TransferProtocol.STREAM_BUFFER_SIZE).use { fileOut ->
                        var remaining = fileSize - resumeOffset
                        while (remaining > 0L) {
                            if (cancelCurrent.get()) throw InterruptedException("Cancelled")
                            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                            val read = dis.read(buffer, 0, toRead)
                            if (read <= 0) throw IllegalStateException("Connection dropped (Auto-Resume ready)")
                            crc.update(buffer, 0, read)
                            fileOut.write(buffer, 0, read)
                            remaining -= read
                            receivedTotal += read

                            val now = System.currentTimeMillis()
                            if (now - lastUiUpdateMs >= 120L) {
                                lastUiUpdateMs = now
                                val elapsedSec = ((now - startTimeMs).coerceAtLeast(1L)) / 1000.0
                                val speed = (receivedTotal / elapsedSec).toLong()
                                onProgress(
                                    TransferProgress(
                                        state = TransferState.RUNNING,
                                        direction = TransferDirection.RECEIVING,
                                        peerName = senderName,
                                        currentFileName = target.displayName,
                                        currentFileIndex = i + 1,
                                        totalFiles = fileCount,
                                        bytesTransferred = receivedTotal,
                                        totalBytes = totalBytes,
                                        speedBytesPerSec = speed,
                                        statusBadge = if (anyResumed) "Auto-Resumed" else ""
                                    )
                                )
                            }
                        }
                        fileOut.flush()
                    }
                } catch (e: Exception) {
                    // Keep partial file intact so next retry auto-resumes!
                    target.onPauseForResume()
                    throw e
                }

                val senderCrc = dis.readLong()
                val verified = (crc.value == senderCrc)
                if (!verified) {
                    target.onCorruptAbort()
                    dos.writeInt(TransferProtocol.ACK_CRC_ERROR)
                    dos.flush()
                    throw IllegalStateException("Integrity check failed for ${target.displayName}")
                }

                target.onComplete()
                dos.writeInt(TransferProtocol.ACK_OK)
                dos.flush()
                onFileReceived(target.displayName, fileSize, mimeType, target.uriString, senderName, true)
            }

            val elapsedSec = ((System.currentTimeMillis() - startTimeMs).coerceAtLeast(1L)) / 1000.0
            val avgSpeed = (receivedTotal / elapsedSec).toLong()
            val badge = if (anyResumed) "CRC32 Verified • Resumed" else "CRC32 Verified"
            onProgress(
                TransferProgress(
                    state = TransferState.COMPLETED,
                    direction = TransferDirection.RECEIVING,
                    peerName = senderName,
                    currentFileName = "$fileCount file(s) saved to Downloads/SwiftBeam",
                    currentFileIndex = fileCount,
                    totalFiles = fileCount,
                    bytesTransferred = totalBytes,
                    totalBytes = totalBytes,
                    speedBytesPerSec = avgSpeed,
                    statusBadge = badge
                )
            )
        } catch (e: Exception) {
            if (cancelCurrent.get()) {
                onProgress(
                    TransferProgress(
                        state = TransferState.CANCELLED,
                        direction = TransferDirection.RECEIVING,
                        peerName = senderName
                    )
                )
            } else {
                onProgress(
                    TransferProgress(
                        state = TransferState.FAILED,
                        direction = TransferDirection.RECEIVING,
                        peerName = senderName,
                        errorMessage = e.message ?: "Receive interrupted (Auto-Resume ready)"
                    )
                )
            }
        } finally {
            activeClients.remove(socket)
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun waitForUserApproval(senderName: String, fileCount: Int, totalBytes: Long): Boolean {
        val latch = CountDownLatch(1)
        var decision = false
        onIncomingPrompt(
            IncomingTransferRequest(senderName, fileCount, totalBytes) { allow ->
                decision = allow
                latch.countDown()
            }
        )
        try {
            latch.await(25, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
        }
        return decision
    }
}
