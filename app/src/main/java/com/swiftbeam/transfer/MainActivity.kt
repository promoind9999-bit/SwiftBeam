package com.swiftbeam.transfer

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.swiftbeam.transfer.databinding.ActivityMainBinding
import com.swiftbeam.transfer.databinding.DialogQrConnectBinding
import com.swiftbeam.transfer.model.PeerDevice
import com.swiftbeam.transfer.model.TransferDirection
import com.swiftbeam.transfer.model.TransferHistoryRecord
import com.swiftbeam.transfer.model.TransferItem
import com.swiftbeam.transfer.model.TransferProgress
import com.swiftbeam.transfer.model.TransferState
import com.swiftbeam.transfer.network.IncomingTextBeam
import com.swiftbeam.transfer.network.IncomingTransferRequest
import com.swiftbeam.transfer.network.NetworkUtils
import com.swiftbeam.transfer.network.TransferProtocol
import com.swiftbeam.transfer.service.ReceivedApkEvent
import com.swiftbeam.transfer.service.TransferService
import com.swiftbeam.transfer.storage.FileStorageHelper
import com.swiftbeam.transfer.ui.DeviceAdapter
import com.swiftbeam.transfer.ui.DeviceSelectDialog
import com.swiftbeam.transfer.ui.HistoryAdapter
import com.swiftbeam.transfer.ui.SelectedFileAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var peerAdapter: DeviceAdapter
    private lateinit var selectedFileAdapter: SelectedFileAdapter
    private lateinit var historyAdapter: HistoryAdapter

    private val selectedQueue = mutableListOf<TransferItem>()
    private var pendingTargetPeer: PeerDevice? = null
    private var pendingTextBeam: String? = null
    private var deviceSelectDialog: DeviceSelectDialog? = null
    private var latestPeers: List<PeerDevice> = emptyList()

    private var transferService: TransferService? = null
    private var isBound = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as TransferService.LocalBinder
            transferService = binder.getService()
            isBound = true
            observeService()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            isBound = false
            transferService = null
        }
    }

    private val systemFilePicker = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) handlePickedUris(uris)
    }

    private val systemFolderPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) handlePickedFolderTree(treeUri)
    }

    private val builtInFilePicker = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val folderPath = result.data?.getStringExtra(FilePickerActivity.EXTRA_SELECTED_FOLDER_PATH)
            if (!folderPath.isNullOrBlank()) {
                handleLocalFolder(File(folderPath))
                return@registerForActivityResult
            }
            val uriStrings = result.data?.getStringArrayListExtra(FilePickerActivity.EXTRA_SELECTED_URIS)
                ?: return@registerForActivityResult
            val uris = uriStrings.mapNotNull { runCatching { Uri.parse(it) }.getOrNull() }
            if (uris.isNotEmpty()) handlePickedUris(uris)
        }
    }

    private val qrScannerLauncher = registerForActivityResult(ScanContract()) { result ->
        val raw = result.contents ?: return@registerForActivityResult
        handleScannedQr(raw)
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        refreshNetworkBadge()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupUi()
        requestRuntimePermissions()
        startAndBindTransferService()
        handleIncomingShareIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingShareIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        refreshNetworkBadge()
    }

    override fun onDestroy() {
        deviceSelectDialog?.dismiss()
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
        super.onDestroy()
    }

    private fun setupUi() {
        val isTv = NetworkUtils.isAndroidTv(this)
        val deviceName = NetworkUtils.getFriendlyDeviceName(this)
        binding.tvDeviceSubtitle.text = "${if (isTv) "Android TV" else "Phone"} • $deviceName"

        peerAdapter = DeviceAdapter { peer ->
            if (selectedQueue.isNotEmpty()) {
                startSendingQueue(peer)
            } else {
                pendingTargetPeer = peer
                launchFileSelection()
            }
        }
        binding.rvPeers.layoutManager = LinearLayoutManager(this)
        binding.rvPeers.adapter = peerAdapter

        selectedFileAdapter = SelectedFileAdapter { item ->
            selectedQueue.remove(item)
            updateSelectedQueueUi()
        }
        binding.rvSelectedFiles.layoutManager = LinearLayoutManager(this)
        binding.rvSelectedFiles.adapter = selectedFileAdapter

        historyAdapter = HistoryAdapter { record -> openOrInstallFile(record) }
        binding.rvHistory.layoutManager = LinearLayoutManager(this)
        binding.rvHistory.adapter = historyAdapter

        binding.cardSendFiles.setOnClickListener {
            pendingTargetPeer = null
            pendingTextBeam = null
            launchFileSelection()
        }

        binding.cardReceiveToggle.setOnClickListener {
            val svc = transferService ?: return@setOnClickListener
            svc.autoAccept = !svc.autoAccept
            updateReceiveCardUi(svc.autoAccept)
            Toast.makeText(
                this,
                if (svc.autoAccept) "Auto-Accept enabled" else "App will ask before receiving",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.btnSendFolder.setOnClickListener {
            pendingTargetPeer = null
            pendingTextBeam = null
            if (NetworkUtils.isAndroidTv(this)) {
                builtInFilePicker.launch(Intent(this, FilePickerActivity::class.java))
            } else {
                try {
                    systemFolderPicker.launch(null)
                } catch (_: Exception) {
                    builtInFilePicker.launch(Intent(this, FilePickerActivity::class.java))
                }
            }
        }

        binding.btnBeamText.setOnClickListener { showBeamTextInputDialog() }

        binding.btnWebShare.setOnClickListener {
            val svc = transferService ?: return@setOnClickListener
            svc.toggleWebShare()
        }

        binding.btnQrConnect.setOnClickListener { showQrConnectDialog() }

        binding.pillWifiStatus.setOnClickListener {
            refreshNetworkBadge()
            showQrConnectDialog()
        }

        binding.btnClearQueue.setOnClickListener {
            selectedQueue.clear()
            updateSelectedQueueUi()
        }

        binding.btnChooseDeviceAndSend.setOnClickListener { showDeviceSelectionDialog() }

        binding.btnCancelTransfer.setOnClickListener {
            transferService?.cancelActiveTransfer()
        }

        if (isTv) binding.cardSendFiles.requestFocus()
    }

    private fun startAndBindTransferService() {
        val intent = Intent(this, TransferService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private fun observeService() {
        val svc = transferService ?: return
        updateReceiveCardUi(svc.autoAccept)

        lifecycleScope.launch {
            svc.discoveryManager.peers.collectLatest { peers ->
                latestPeers = peers
                peerAdapter.submitList(peers)
                binding.tvEmptyPeers.visibility = if (peers.isEmpty()) View.VISIBLE else View.GONE
                binding.rvPeers.visibility = if (peers.isEmpty()) View.GONE else View.VISIBLE
                binding.tvPeerCount.text = if (peers.isEmpty()) "Scanning…" else "${peers.size} online"
                if (deviceSelectDialog?.isShowing() == true) {
                    deviceSelectDialog?.updatePeers(peers)
                }
            }
        }

        lifecycleScope.launch {
            svc.progress.collectLatest { progress -> renderTransferProgress(progress) }
        }

        lifecycleScope.launch {
            svc.history.collectLatest { records ->
                historyAdapter.submitList(records)
                binding.tvEmptyHistory.visibility = if (records.isEmpty()) View.VISIBLE else View.GONE
                binding.rvHistory.visibility = if (records.isEmpty()) View.GONE else View.VISIBLE
            }
        }

        lifecycleScope.launch {
            svc.webShareEnabled.collectLatest { enabled ->
                binding.tvWebShareLabel.text = if (enabled) "Web Share: ON" else "Web Share: OFF"
                binding.cardWebShareBanner.visibility = if (enabled) View.VISIBLE else View.GONE
                val ip = NetworkUtils.getLocalIpv4Address() ?: "192.168.x.x"
                binding.tvWebShareUrl.text = "http://$ip:${TransferProtocol.WEB_SHARE_PORT}"
            }
        }

        lifecycleScope.launch {
            svc.incomingRequest.collectLatest { req -> showIncomingApprovalDialog(req) }
        }

        lifecycleScope.launch {
            svc.incomingText.collectLatest { beam -> showIncomingTextDialog(beam) }
        }

        lifecycleScope.launch {
            svc.receivedApk.collectLatest { apkEvent -> showInstallApkDialog(apkEvent) }
        }
    }

    private fun launchFileSelection() {
        if (NetworkUtils.isAndroidTv(this)) {
            builtInFilePicker.launch(Intent(this, FilePickerActivity::class.java))
            return
        }
        try {
            systemFilePicker.launch(arrayOf("*/*"))
        } catch (_: Exception) {
            builtInFilePicker.launch(Intent(this, FilePickerActivity::class.java))
        }
    }

    private fun handlePickedUris(uris: List<Uri>) {
        lifecycleScope.launch {
            val resolved = withContext(Dispatchers.IO) {
                uris.mapNotNull { FileStorageHelper.resolveTransferItem(this@MainActivity, it) }
            }
            if (resolved.isEmpty()) {
                Toast.makeText(this@MainActivity, "Could not read selected files", Toast.LENGTH_SHORT).show()
                return@launch
            }
            selectedQueue.addAll(resolved)
            updateSelectedQueueUi()
            proceedAfterQueueReady()
        }
    }

    private fun handlePickedFolderTree(treeUri: Uri) {
        Toast.makeText(this, "Scanning folder…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) {
                FileStorageHelper.collectTreeItems(this@MainActivity, treeUri)
            }
            if (items.isEmpty()) {
                Toast.makeText(this@MainActivity, "Selected folder is empty", Toast.LENGTH_SHORT).show()
                return@launch
            }
            selectedQueue.addAll(items)
            updateSelectedQueueUi()
            proceedAfterQueueReady()
        }
    }

    private fun handleLocalFolder(folder: File) {
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) {
                FileStorageHelper.collectLocalFolderItems(folder)
            }
            if (items.isEmpty()) {
                Toast.makeText(this@MainActivity, "Folder has no readable files", Toast.LENGTH_SHORT).show()
                return@launch
            }
            selectedQueue.addAll(items)
            updateSelectedQueueUi()
            proceedAfterQueueReady()
        }
    }

    private fun proceedAfterQueueReady() {
        val directPeer = pendingTargetPeer
        pendingTargetPeer = null
        if (directPeer != null) {
            startSendingQueue(directPeer)
        } else {
            showDeviceSelectionDialog()
        }
    }

    private fun showDeviceSelectionDialog() {
        val textToSend = pendingTextBeam
        val summary = if (textToSend != null) {
            "Beaming text/link (${textToSend.length} chars)"
        } else {
            if (selectedQueue.isEmpty()) return
            val totalBytes = selectedQueue.sumOf { it.sizeBytes }
            "Ready to send ${selectedQueue.size} file(s) • ${NetworkUtils.formatBytes(totalBytes)}"
        }

        deviceSelectDialog?.dismiss()
        val dialog = DeviceSelectDialog(
            context = this,
            summaryText = summary,
            onPeerSelected = { peer -> deliverPendingToPeer(peer) },
            onScanQrRequested = { launchQrScanner() },
            onManualIpRequested = { showManualIpDialog() }
        )
        dialog.updatePeers(latestPeers)
        deviceSelectDialog = dialog
        dialog.show()
    }

    private fun deliverPendingToPeer(peer: PeerDevice) {
        val text = pendingTextBeam
        if (text != null) {
            pendingTextBeam = null
            transferService?.sendTextToPeer(peer, text) { ok ->
                runOnUiThread {
                    Toast.makeText(
                        this,
                        if (ok) "Text beamed to ${peer.name}!" else "Failed to beam text",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            return
        }
        startSendingQueue(peer)
    }

    private fun showBeamTextInputDialog() {
        val input = EditText(this).apply {
            hint = "Paste link, password, or message…"
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_muted))
            setPadding(48, 32, 48, 32)
        }
        AlertDialog.Builder(this)
            .setTitle("Beam Text / Link to TV or Phone")
            .setView(input)
            .setPositiveButton("Choose Device") { _, _ ->
                val text = input.text.toString().trim()
                if (text.isNotEmpty()) {
                    pendingTextBeam = text
                    showDeviceSelectionDialog()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showQrConnectDialog() {
        val ip = NetworkUtils.getLocalIpv4Address() ?: "No Wi-Fi"
        val name = NetworkUtils.getFriendlyDeviceName(this)
        val type = if (NetworkUtils.isAndroidTv(this)) "TV" else "PHONE"
        val qrPayload = "swiftbeam://$ip:${TransferProtocol.TRANSFER_PORT}|$name|$type"

        val qrBinding = DialogQrConnectBinding.inflate(LayoutInflater.from(this))
        val dialog = Dialog(this).apply {
            setContentView(qrBinding.root)
            window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
        }

        qrBinding.tvQrIpLabel.text = "IP: $ip"
        qrBinding.ivQrBitmap.setImageBitmap(NetworkUtils.generateQrBitmap(qrPayload, 512))

        if (NetworkUtils.isAndroidTv(this)) {
            qrBinding.btnQrScanOther.visibility = View.GONE
        }

        qrBinding.btnQrScanOther.setOnClickListener {
            dialog.dismiss()
            launchQrScanner()
        }
        qrBinding.btnQrManualIp.setOnClickListener {
            dialog.dismiss()
            showManualIpDialog()
        }
        qrBinding.btnQrClose.setOnClickListener { dialog.dismiss() }
        dialog.show()
    }

    private fun launchQrScanner() {
        if (NetworkUtils.isAndroidTv(this)) {
            showManualIpDialog()
            return
        }
        val options = ScanOptions().apply {
            setPrompt("Scan SwiftBeam QR code on TV or Phone")
            setBeepEnabled(true)
            setOrientationLocked(false)
        }
        qrScannerLauncher.launch(options)
    }

    private fun handleScannedQr(raw: String) {
        if (!raw.startsWith("swiftbeam://")) {
            Toast.makeText(this, "Invalid SwiftBeam QR code", Toast.LENGTH_SHORT).show()
            return
        }
        val body = raw.removePrefix("swiftbeam://")
        val parts = body.split("|")
        val hostPort = parts.getOrNull(0).orEmpty()
        val ip = hostPort.substringBefore(":")
        val port = hostPort.substringAfter(":", TransferProtocol.TRANSFER_PORT.toString())
            .toIntOrNull() ?: TransferProtocol.TRANSFER_PORT
        val name = parts.getOrNull(1)?.ifBlank { ip } ?: ip
        val type = parts.getOrNull(2)?.ifBlank { "TV" } ?: "TV"

        val peer = PeerDevice("qr_$ip", name, type, ip, port)
        Toast.makeText(this, "Connected to $name ($ip)", Toast.LENGTH_SHORT).show()
        if (pendingTextBeam != null || selectedQueue.isNotEmpty()) {
            deliverPendingToPeer(peer)
        } else {
            pendingTargetPeer = peer
            launchFileSelection()
        }
    }

    private fun showManualIpDialog() {
        val input = EditText(this).apply {
            hint = "e.g. 192.168.1.105"
            inputType = InputType.TYPE_CLASS_PHONE
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_muted))
            setPadding(48, 32, 48, 32)
        }
        AlertDialog.Builder(this)
            .setTitle("Connect by Wi-Fi IP")
            .setMessage("Enter the IP address shown at the top of SwiftBeam on the target TV or Phone:")
            .setView(input)
            .setPositiveButton("Connect") { _, _ ->
                val ip = input.text.toString().trim()
                if (ip.isBlank()) return@setPositiveButton
                val manualPeer = PeerDevice("manual_$ip", ip, "TV", ip, TransferProtocol.TRANSFER_PORT)
                if (pendingTextBeam != null || selectedQueue.isNotEmpty()) {
                    deliverPendingToPeer(manualPeer)
                } else {
                    pendingTargetPeer = manualPeer
                    launchFileSelection()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startSendingQueue(peer: PeerDevice) {
        val svc = transferService
        if (svc == null) {
            Toast.makeText(this, "Service starting… try again", Toast.LENGTH_SHORT).show()
            return
        }
        val batch = selectedQueue.toList()
        if (batch.isEmpty()) return
        selectedQueue.clear()
        updateSelectedQueueUi()
        svc.sendFilesToPeer(peer, batch)
    }

    private fun updateSelectedQueueUi() {
        if (selectedQueue.isEmpty()) {
            binding.layoutSelectedQueue.visibility = View.GONE
            return
        }
        binding.layoutSelectedQueue.visibility = View.VISIBLE
        val total = selectedQueue.sumOf { it.sizeBytes }
        binding.tvQueueSummary.text = "${selectedQueue.size} file(s) ready • ${NetworkUtils.formatBytes(total)}"
        selectedFileAdapter.submitList(selectedQueue.toList())
    }

    private fun renderTransferProgress(p: TransferProgress) {
        when (p.state) {
            TransferState.IDLE -> binding.cardActiveTransfer.visibility = View.GONE
            TransferState.RUNNING -> {
                binding.cardActiveTransfer.visibility = View.VISIBLE
                binding.btnCancelTransfer.visibility = View.VISIBLE
                val verb = if (p.direction == TransferDirection.SENDING) "Sending to" else "Receiving from"
                val badge = if (p.statusBadge.isNotBlank()) " • ${p.statusBadge}" else ""
                binding.tvTransferDirection.text = "$verb ${p.peerName}$badge"
                binding.tvTransferSpeed.text = NetworkUtils.formatSpeed(p.speedBytesPerSec)
                binding.tvTransferFileName.text = "${p.currentFileName} (${p.currentFileIndex}/${p.totalFiles})"
                binding.progressTransfer.progress = p.percent
                binding.tvTransferMeta.text =
                    "${NetworkUtils.formatBytes(p.bytesTransferred)} / ${NetworkUtils.formatBytes(p.totalBytes)} • ETA ${NetworkUtils.formatEta(p.etaSeconds)}"
            }
            TransferState.COMPLETED -> {
                binding.cardActiveTransfer.visibility = View.VISIBLE
                binding.btnCancelTransfer.visibility = View.GONE
                val verb = if (p.direction == TransferDirection.SENDING) "Sent to" else "Received from"
                binding.tvTransferDirection.text = "Completed • $verb ${p.peerName}"
                binding.tvTransferSpeed.text = "Avg ${NetworkUtils.formatSpeed(p.speedBytesPerSec)}"
                binding.tvTransferFileName.text = p.currentFileName
                binding.progressTransfer.progress = 100
                val badge = if (p.statusBadge.isNotBlank()) " • ${p.statusBadge}" else ""
                binding.tvTransferMeta.text = "${p.totalFiles} file(s) • ${NetworkUtils.formatBytes(p.totalBytes)}$badge"
            }
            TransferState.FAILED -> {
                binding.cardActiveTransfer.visibility = View.VISIBLE
                binding.btnCancelTransfer.visibility = View.GONE
                binding.tvTransferDirection.text = "Transfer Interrupted"
                binding.tvTransferSpeed.text = ""
                binding.tvTransferFileName.text = p.errorMessage ?: "Connection interrupted"
                binding.tvTransferMeta.text = "Send the same file again to Auto-Resume from where it stopped"
            }
            TransferState.CANCELLED -> {
                binding.cardActiveTransfer.visibility = View.GONE
                Toast.makeText(this, "Transfer cancelled", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showIncomingApprovalDialog(req: IncomingTransferRequest) {
        AlertDialog.Builder(this)
            .setTitle("Incoming Files")
            .setMessage("${req.senderName} wants to send ${req.fileCount} file(s) (${NetworkUtils.formatBytes(req.totalBytes)}).")
            .setCancelable(false)
            .setPositiveButton("Accept") { _, _ -> req.respond(true) }
            .setNegativeButton("Decline") { _, _ -> req.respond(false) }
            .show()
    }

    private fun showIncomingTextDialog(beam: IncomingTextBeam) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("SwiftBeam", beam.text))
        val isUrl = beam.text.startsWith("http://", true) || beam.text.startsWith("https://", true)

        val builder = AlertDialog.Builder(this)
            .setTitle("Text from ${beam.senderName} (Copied!)")
            .setMessage(beam.text)
            .setPositiveButton("OK", null)

        if (isUrl) {
            builder.setNeutralButton("Open Link") { _, _ ->
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(beam.text))) }
            }
        }
        builder.show()
    }

    private fun showInstallApkDialog(event: ReceivedApkEvent) {
        AlertDialog.Builder(this)
            .setTitle("APK Received — Install Now?")
            .setMessage("${event.fileName} received from ${event.senderName}.")
            .setPositiveButton("Install Now") { _, _ ->
                launchApkInstall(event.uriString, event.fileName)
            }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun launchApkInstall(uriString: String, fileName: String) {
        try {
            val uri = Uri.parse(uriString)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(this, "Saved in Downloads/SwiftBeam/$fileName", Toast.LENGTH_LONG).show()
        }
    }

    private fun updateReceiveCardUi(autoAccept: Boolean) {
        binding.tvReceiveTitle.text = getString(R.string.receive_ready)
        binding.tvReceiveStatus.text = if (autoAccept) {
            getString(R.string.auto_accept_on)
        } else {
            getString(R.string.auto_accept_off)
        }
    }

    private fun refreshNetworkBadge() {
        binding.tvLocalIp.text = NetworkUtils.getLocalIpv4Address() ?: "Connect Wi-Fi"
    }

    private fun openOrInstallFile(record: TransferHistoryRecord) {
        val uriStr = record.savedUriString ?: return
        if (record.fileName.lowercase().endsWith(".apk")) {
            launchApkInstall(uriStr, record.fileName)
            return
        }
        try {
            val uri = Uri.parse(uriStr)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, record.mimeType.ifBlank { "*/*" })
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Open ${record.fileName}"))
        } catch (_: Exception) {
            Toast.makeText(this, "Saved in Downloads/SwiftBeam/${record.fileName}", Toast.LENGTH_LONG).show()
        }
    }

    private fun handleIncomingShareIntent(intent: Intent?) {
        if (intent == null) return
        val sharedUris = mutableListOf<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                if (uri != null) {
                    sharedUris.add(uri)
                } else {
                    val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
                    if (!sharedText.isNullOrBlank()) {
                        pendingTextBeam = sharedText
                        showDeviceSelectionDialog()
                    }
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                val uris = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                if (uris != null) sharedUris.addAll(uris)
            }
        }
        if (sharedUris.isNotEmpty()) handlePickedUris(sharedUris)
    }

    private fun requestRuntimePermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
            perms.add(Manifest.permission.READ_MEDIA_IMAGES)
            perms.add(Manifest.permission.READ_MEDIA_VIDEO)
            perms.add(Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            perms.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q) {
                perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray())
    }
}
