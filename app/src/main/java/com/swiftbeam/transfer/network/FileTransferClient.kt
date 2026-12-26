package com.swiftbeam.transfer.network

import android.content.Context
import com.swiftbeam.transfer.model.PeerDevice
import com.swiftbeam.transfer.model.TransferDirection
import com.swiftbeam.transfer.model.TransferItem
import com.swiftbeam.transfer.model.TransferProgress
import com.swiftbeam.transfer.model.TransferState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32

class FileTransferClient(private val context: Context) {

    private val cancelled = AtomicBoolean(false)
    private val activeSockets = Collections.synchronizedSet(mutableSetOf<Socket>())

    fun cancel() {
        cancelled.set(true)
        synchronized(activeSockets) {
            for (s in activeSockets) {
                try {
                    s.close()
                } catch (_: Exception) {
                }
            }
            activeSockets.clear()
        }
    }

    fun sendText(peer: PeerDevice, senderName: String, textContent: String): Boolean {
        val socket = Socket()
        try {
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(peer.ipAddress, peer.port), 6000)
            socket.soTimeout = 15_000

            val dos = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 16 * 1024))
            val dis = DataInputStream(BufferedInputStream(socket.getInputStream(), 4096))

            dos.writeInt(TransferProtocol.MAGIC)
            dos.writeInt(TransferProtocol.VERSION)
            dos.writeInt(TransferProtocol.PACKET_TYPE_TEXT)
            dos.writeUTF(senderName)
            val bytes = textContent.toByteArray(Charsets.UTF_8)
            dos.writeInt(bytes.size)
            dos.write(bytes)
            dos.flush()

            return dis.readInt() == TransferProtocol.ACK_OK
        } catch (_: Exception) {
            return false
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    suspend fun sendFilesParallel(
        peer: PeerDevice,
        senderName: String,
        files: List<TransferItem>,
        onProgress: (TransferProgress) -> Unit,
        onFileSent: (TransferItem, Boolean) -> Unit
    ) = coroutineScope {
        cancelled.set(false)
        val totalBytes = files.sumOf { it.sizeBytes.coerceAtLeast(0L) }
        val transferredTotal = AtomicLong(0L)
        val completedCount = AtomicInteger(0)
        val startTimeMs = System.currentTimeMillis()
        val lastUiUpdateMs = AtomicLong(0L)
        val resumedAny = AtomicBoolean(false)

        val channelCount = if (files.size >= 3) TransferProtocol.PARALLEL_CHANNELS else 1
        val buckets = List(channelCount) { mutableListOf<TransferItem>() }
        files.forEachIndexed { idx, item ->
            buckets[idx % channelCount].add(item)
        }

        try {
            val jobs = buckets.filter { it.isNotEmpty() }.map { bucket ->
                async(Dispatchers.IO) {
                    sendBucket(
                        peer = peer,
                        senderName = senderName,
                        bucket = bucket,
                        totalFiles = files.size,
                        totalBytes = totalBytes,
                        transferredTotal = transferredTotal,
                        completedCount = completedCount,
                        startTimeMs = startTimeMs,
                        lastUiUpdateMs = lastUiUpdateMs,
                        resumedAny = resumedAny,
                        channelCount = channelCount,
                        onProgress = onProgress,
                        onFileSent = onFileSent
                    )
                }
            }
            jobs.awaitAll()

            val elapsedSec = ((System.currentTimeMillis() - startTimeMs).coerceAtLeast(1L)) / 1000.0
            val avgSpeed = (transferredTotal.get() / elapsedSec).toLong()
            val badge = buildString {
                append("CRC32 Verified")
                if (channelCount > 1) append(" • ${channelCount}x Turbo")
                if (resumedAny.get()) append(" • Resumed")
            }
            onProgress(
                TransferProgress(
                    state = TransferState.COMPLETED,
                    direction = TransferDirection.SENDING,
                    peerName = peer.name,
                    currentFileName = files.lastOrNull()?.name.orEmpty(),
                    currentFileIndex = files.size,
                    totalFiles = files.size,
                    bytesTransferred = totalBytes,
                    totalBytes = totalBytes,
                    speedBytesPerSec = avgSpeed,
                    statusBadge = badge
                )
            )
        } catch (e: Exception) {
            if (cancelled.get()) {
                onProgress(
                    TransferProgress(
                        state = TransferState.CANCELLED,
                        direction = TransferDirection.SENDING,
                        peerName = peer.name
                    )
                )
            } else {
                onProgress(
                    TransferProgress(
                        state = TransferState.FAILED,
                        direction = TransferDirection.SENDING,
                        peerName = peer.name,
                        errorMessage = e.message ?: "Connection interrupted (Retry to Auto-Resume)"
                    )
                )
            }
        }
    }

    private fun sendBucket(
        peer: PeerDevice,
        senderName: String,
        bucket: List<TransferItem>,
        totalFiles: Int,
        totalBytes: Long,
        transferredTotal: AtomicLong,
        completedCount: AtomicInteger,
        startTimeMs: Long,
        lastUiUpdateMs: AtomicLong,
        resumedAny: AtomicBoolean,
        channelCount: Int,
        onProgress: (TransferProgress) -> Unit,
        onFileSent: (TransferItem, Boolean) -> Unit
    ) {
        val socket = Socket()
        activeSockets.add(socket)
        try {
            socket.tcpNoDelay = true
            socket.sendBufferSize = TransferProtocol.SOCKET_BUFFER_SIZE
            socket.receiveBufferSize = TransferProtocol.SOCKET_BUFFER_SIZE
            socket.setPerformancePreferences(0, 1, 2)
            socket.connect(InetSocketAddress(peer.ipAddress, peer.port), 10_000)
            socket.soTimeout = 45_000

            val bos = BufferedOutputStream(socket.getOutputStream(), TransferProtocol.STREAM_BUFFER_SIZE)
            val dos = DataOutputStream(bos)
            val bis = BufferedInputStream(socket.getInputStream(), 16 * 1024)
            val dis = DataInputStream(bis)

            dos.writeInt(TransferProtocol.MAGIC)
            dos.writeInt(TransferProtocol.VERSION)
            dos.writeInt(TransferProtocol.PACKET_TYPE_FILES)
            dos.writeUTF(senderName)
            dos.writeInt(bucket.size)
            dos.writeLong(bucket.sumOf { it.sizeBytes.coerceAtLeast(0L) })
            dos.flush()

            val ack = dis.readInt()
            if (ack != TransferProtocol.ACK_OK) {
                throw IllegalStateException("${peer.name} declined the transfer.")
            }

            val buffer = ByteArray(TransferProtocol.STREAM_BUFFER_SIZE)

            for (item in bucket) {
                if (cancelled.get()) throw InterruptedException("Cancelled")

                dos.writeUTF(item.name)
                dos.writeUTF(item.relativePath)
                dos.writeUTF(item.mimeType)
                dos.writeLong(item.sizeBytes)
                dos.flush()

                // Auto-Resume: receiver tells us how many bytes it already has
                val resumeOffset = dis.readLong().coerceIn(0L, item.sizeBytes)
                if (resumeOffset > 0L) {
                    resumedAny.set(true)
                    transferredTotal.addAndGet(resumeOffset)
                }

                val crc = CRC32()
                if (resumeOffset < item.sizeBytes) {
                    val inputStream = context.contentResolver.openInputStream(item.uri)
                        ?: throw IllegalStateException("Cannot read ${item.name}")

                    BufferedInputStream(inputStream, TransferProtocol.STREAM_BUFFER_SIZE).use { fileIn ->
                        if (resumeOffset > 0L) {
                            skipFully(fileIn, resumeOffset)
                        }
                        var remaining = item.sizeBytes - resumeOffset
                        while (remaining > 0L) {
                            if (cancelled.get()) throw InterruptedException("Cancelled")
                            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                            val read = fileIn.read(buffer, 0, toRead)
                            if (read <= 0) break
                            crc.update(buffer, 0, read)
                            dos.write(buffer, 0, read)
                            remaining -= read
                            val doneBytes = transferredTotal.addAndGet(read.toLong())

                            val now = System.currentTimeMillis()
                            val prev = lastUiUpdateMs.get()
                            if (now - prev >= 120L && lastUiUpdateMs.compareAndSet(prev, now)) {
                                val elapsedSec = ((now - startTimeMs).coerceAtLeast(1L)) / 1000.0
                                val speed = (doneBytes / elapsedSec).toLong()
                                val badge = buildString {
                                    if (channelCount > 1) append("${channelCount}x Turbo")
                                    if (resumedAny.get()) {
                                        if (isNotEmpty()) append(" • ")
                                        append("Auto-Resumed")
                                    }
                                }
                                onProgress(
                                    TransferProgress(
                                        state = TransferState.RUNNING,
                                        direction = TransferDirection.SENDING,
                                        peerName = peer.name,
                                        currentFileName = item.name,
                                        currentFileIndex = (completedCount.get() + 1).coerceAtMost(totalFiles),
                                        totalFiles = totalFiles,
                                        bytesTransferred = doneBytes,
                                        totalBytes = totalBytes,
                                        speedBytesPerSec = speed,
                                        statusBadge = badge
                                    )
                                )
                            }
                        }
                    }
                }

                // Send streaming CRC32 checksum for integrity verification
                dos.writeLong(crc.value)
                dos.flush()

                val fileAck = dis.readInt()
                if (fileAck == TransferProtocol.ACK_CRC_ERROR) {
                    throw IllegalStateException("Checksum mismatch on ${item.name}")
                } else if (fileAck != TransferProtocol.ACK_OK) {
                    throw IllegalStateException("Receiver interrupted on ${item.name}")
                }
                completedCount.incrementAndGet()
                onFileSent(item, true)
            }
        } finally {
            activeSockets.remove(socket)
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun skipFully(input: InputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        val scratch = ByteArray(64 * 1024)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val read = input.read(scratch, 0, minOf(scratch.size.toLong(), remaining).toInt())
                if (read <= 0) break
                remaining -= read
            }
        }
    }
}
