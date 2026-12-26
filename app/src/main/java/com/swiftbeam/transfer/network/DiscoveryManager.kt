package com.swiftbeam.transfer.network

import android.content.Context
import android.net.wifi.WifiManager
import com.swiftbeam.transfer.model.PeerDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class DiscoveryManager(private val context: Context) {

    val localDeviceId: String = UUID.randomUUID().toString()
    val localDeviceName: String = NetworkUtils.getFriendlyDeviceName(context)
    val localDeviceType: String = if (NetworkUtils.isAndroidTv(context)) "TV" else "PHONE"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val peerMap = ConcurrentHashMap<String, PeerDevice>()
    private val _peers = MutableStateFlow<List<PeerDevice>>(emptyList())
    val peers: StateFlow<List<PeerDevice>> = _peers.asStateFlow()

    private var broadcastJob: Job? = null
    private var listenJob: Job? = null
    private var pruneJob: Job? = null
    private var listenSocket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    fun start() {
        if (listenJob?.isActive == true) return
        acquireMulticastLock()
        startListener()
        startBroadcaster()
        startPruner()
    }

    fun stop() {
        broadcastJob?.cancel()
        listenJob?.cancel()
        pruneJob?.cancel()
        try {
            listenSocket?.close()
        } catch (_: Exception) {
        }
        listenSocket = null
        releaseMulticastLock()
    }

    fun destroy() {
        stop()
        scope.cancel()
    }

    private fun acquireMulticastLock() {
        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wm?.createMulticastLock("SwiftBeamDiscoveryLock")?.apply {
                setReferenceCounted(true)
                acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseMulticastLock() {
        try {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        } catch (_: Exception) {
        }
        multicastLock = null
    }

    private fun startBroadcaster() {
        broadcastJob = scope.launch {
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket().apply { broadcast = true }
                while (isActive) {
                    val payload = JSONObject().apply {
                        put("app", "SwiftBeam")
                        put("id", localDeviceId)
                        put("name", localDeviceName)
                        put("type", localDeviceType)
                        put("port", TransferProtocol.TRANSFER_PORT)
                    }.toString().toByteArray(Charsets.UTF_8)

                    for (addr in NetworkUtils.getBroadcastAddresses()) {
                        try {
                            socket.send(
                                DatagramPacket(payload, payload.size, addr, TransferProtocol.DISCOVERY_PORT)
                            )
                        } catch (_: Exception) {
                        }
                    }
                    delay(1500L)
                }
            } catch (_: Exception) {
            } finally {
                try {
                    socket?.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun startListener() {
        listenJob = scope.launch {
            try {
                val socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(TransferProtocol.DISCOVERY_PORT))
                }
                listenSocket = socket
                val buffer = ByteArray(2048)

                while (isActive && !socket.isClosed) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                        val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                        val json = JSONObject(text)
                        if (json.optString("app") != "SwiftBeam") continue
                        val id = json.optString("id")
                        if (id.isBlank() || id == localDeviceId) continue

                        val ip = packet.address.hostAddress ?: continue
                        peerMap[id] = PeerDevice(
                            id = id,
                            name = json.optString("name", "SwiftBeam Device"),
                            deviceType = json.optString("type", "PHONE"),
                            ipAddress = ip,
                            port = json.optInt("port", TransferProtocol.TRANSFER_PORT),
                            lastSeenMs = System.currentTimeMillis()
                        )
                        publishPeers()
                    } catch (_: Exception) {
                        if (!isActive || socket.isClosed) break
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun startPruner() {
        pruneJob = scope.launch {
            while (isActive) {
                delay(2500L)
                val now = System.currentTimeMillis()
                var changed = false
                val it = peerMap.entries.iterator()
                while (it.hasNext()) {
                    if (now - it.next().value.lastSeenMs > 6500L) {
                        it.remove()
                        changed = true
                    }
                }
                if (changed) publishPeers()
            }
        }
    }

    private fun publishPeers() {
        _peers.value = peerMap.values.sortedWith(
            compareByDescending<PeerDevice> { it.isTv }.thenBy { it.name }
        )
    }
}
