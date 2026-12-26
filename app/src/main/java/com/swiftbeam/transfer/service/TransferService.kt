package com.swiftbeam.transfer.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.swiftbeam.transfer.MainActivity
import com.swiftbeam.transfer.R
import com.swiftbeam.transfer.model.PeerDevice
import com.swiftbeam.transfer.model.TransferHistoryRecord
import com.swiftbeam.transfer.model.TransferItem
import com.swiftbeam.transfer.model.TransferProgress
import com.swiftbeam.transfer.model.TransferState
import com.swiftbeam.transfer.network.DiscoveryManager
import com.swiftbeam.transfer.network.FileTransferClient
import com.swiftbeam.transfer.network.FileTransferServer
import com.swiftbeam.transfer.network.IncomingTextBeam
import com.swiftbeam.transfer.network.IncomingTransferRequest
import com.swiftbeam.transfer.network.NetworkUtils
import com.swiftbeam.transfer.network.WebShareServer
import com.swiftbeam.transfer.storage.HistoryStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class ReceivedApkEvent(
    val fileName: String,
    val uriString: String,
    val senderName: String
)

class TransferService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): TransferService = this@TransferService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var discoveryManager: DiscoveryManager
        private set
    private lateinit var transferClient: FileTransferClient
    private lateinit var transferServer: FileTransferServer
    private lateinit var webShareServer: WebShareServer
    private lateinit var historyStore: HistoryStore

    private val _progress = MutableStateFlow(TransferProgress())
    val progress: StateFlow<TransferProgress> = _progress.asStateFlow()

    private val _history = MutableStateFlow<List<TransferHistoryRecord>>(emptyList())
    val history: StateFlow<List<TransferHistoryRecord>> = _history.asStateFlow()

    private val _webShareEnabled = MutableStateFlow(false)
    val webShareEnabled: StateFlow<Boolean> = _webShareEnabled.asStateFlow()

    private val _incomingRequest = MutableSharedFlow<IncomingTransferRequest>(extraBufferCapacity = 1)
    val incomingRequest: SharedFlow<IncomingTransferRequest> = _incomingRequest.asSharedFlow()

    private val _incomingText = MutableSharedFlow<IncomingTextBeam>(extraBufferCapacity = 4)
    val incomingText: SharedFlow<IncomingTextBeam> = _incomingText.asSharedFlow()

    private val _receivedApk = MutableSharedFlow<ReceivedApkEvent>(extraBufferCapacity = 2)
    val receivedApk: SharedFlow<ReceivedApkEvent> = _receivedApk.asSharedFlow()

    @Volatile
    var autoAccept: Boolean = true

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        historyStore = HistoryStore(this)
        _history.value = historyStore.loadAll()

        discoveryManager = DiscoveryManager(this)
        transferClient = FileTransferClient(this)
        transferServer = FileTransferServer(
            context = this,
            isAutoAccept = { autoAccept },
            onIncomingPrompt = { req -> _incomingRequest.tryEmit(req) },
            onTextReceived = { beam -> _incomingText.tryEmit(beam) },
            onProgress = { prog -> handleProgressUpdate(prog) },
            onFileReceived = { fileName, size, mime, savedUri, senderName, verified ->
                val record = TransferHistoryRecord(
                    fileName = fileName,
                    fileSize = size,
                    peerName = senderName,
                    isSent = false,
                    savedUriString = savedUri,
                    mimeType = mime,
                    verified = verified
                )
                historyStore.addRecord(record)
                _history.value = historyStore.loadAll()

                if (fileName.lowercase().endsWith(".apk") && !savedUri.isNullOrBlank()) {
                    _receivedApk.tryEmit(ReceivedApkEvent(fileName, savedUri, senderName))
                }
            }
        )

        webShareServer = WebShareServer(
            context = this,
            deviceName = discoveryManager.localDeviceName,
            getHistory = { _history.value },
            onTextFromWeb = { text -> _incomingText.tryEmit(IncomingTextBeam("Web Browser", text)) },
            onFileFromWeb = { fileName, size, mime, savedUri ->
                val record = TransferHistoryRecord(
                    fileName = fileName,
                    fileSize = size,
                    peerName = "Web Browser",
                    isSent = false,
                    savedUriString = savedUri,
                    mimeType = mime,
                    verified = true
                )
                historyStore.addRecord(record)
                _history.value = historyStore.loadAll()
                if (fileName.lowercase().endsWith(".apk") && !savedUri.isNullOrBlank()) {
                    _receivedApk.tryEmit(ReceivedApkEvent(fileName, savedUri, "Web Browser"))
                }
            }
        )

        discoveryManager.start()
        transferServer.start()
        startForegroundSafe("Ready on Wi-Fi (${NetworkUtils.getLocalIpv4Address() ?: "Offline"})")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        releaseHighPerfLocks()
        webShareServer.destroy()
        discoveryManager.destroy()
        transferServer.destroy()
        serviceScope.cancel()
        super.onDestroy()
    }

    fun toggleWebShare(): Boolean {
        if (webShareServer.isRunning) {
            webShareServer.stop()
            _webShareEnabled.value = false
        } else {
            webShareServer.start()
            _webShareEnabled.value = true
        }
        return _webShareEnabled.value
    }

    fun sendTextToPeer(peer: PeerDevice, text: String, onDone: (Boolean) -> Unit) {
        serviceScope.launch {
            val ok = transferClient.sendText(peer, discoveryManager.localDeviceName, text)
            onDone(ok)
        }
    }

    fun sendFilesToPeer(peer: PeerDevice, files: List<TransferItem>) {
        if (files.isEmpty()) return
        serviceScope.launch {
            acquireHighPerfLocks()
            try {
                transferClient.sendFilesParallel(
                    peer = peer,
                    senderName = discoveryManager.localDeviceName,
                    files = files,
                    onProgress = { prog -> handleProgressUpdate(prog) },
                    onFileSent = { item, verified ->
                        val record = TransferHistoryRecord(
                            fileName = item.name,
                            fileSize = item.sizeBytes,
                            peerName = peer.name,
                            isSent = true,
                            savedUriString = item.uri.toString(),
                            mimeType = item.mimeType,
                            verified = verified
                        )
                        historyStore.addRecord(record)
                        _history.value = historyStore.loadAll()
                    }
                )
            } finally {
                releaseHighPerfLocks()
            }
        }
    }

    fun cancelActiveTransfer() {
        transferClient.cancel()
        transferServer.cancelActiveTransfer()
    }

    private fun handleProgressUpdate(prog: TransferProgress) {
        _progress.value = prog
        when (prog.state) {
            TransferState.RUNNING -> {
                acquireHighPerfLocks()
                val speedText = NetworkUtils.formatSpeed(prog.speedBytesPerSec)
                updateNotification("${prog.currentFileName} • ${prog.percent}% ($speedText)")
            }
            TransferState.COMPLETED, TransferState.FAILED, TransferState.CANCELLED -> {
                releaseHighPerfLocks()
                updateNotification("Ready on Wi-Fi (${NetworkUtils.getLocalIpv4Address() ?: "Offline"})")
            }
            TransferState.IDLE -> Unit
        }
    }

    private fun acquireHighPerfLocks() {
        try {
            if (wakeLock?.isHeld != true) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SwiftBeam::UnlimitedTransferWakeLock")
                // Unlimited duration while transfer is actively running; released in finally/onDestroy
                wakeLock?.acquire()
            }
            if (wifiLock?.isHeld != true) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(mode, "SwiftBeam::HighPerfWifiLock")
                wifiLock?.acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseHighPerfLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "SwiftBeam Transfers",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingIntent = PendingIntent.getActivity(this, 0, openIntent, piFlags)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_bolt)
            .setContentTitle("SwiftBeam 2.0 Ultra-Speed")
            .setContentText(contentText)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .build()
    }

    private fun startForegroundSafe(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification(text))
    }

    companion object {
        private const val CHANNEL_ID = "swiftbeam_transfer_channel"
        private const val NOTIFICATION_ID = 4862
    }
}
