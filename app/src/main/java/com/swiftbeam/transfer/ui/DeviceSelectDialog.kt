package com.swiftbeam.transfer.ui

import android.app.Dialog
import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.swiftbeam.transfer.databinding.DialogSelectDeviceBinding
import com.swiftbeam.transfer.model.PeerDevice

class DeviceSelectDialog(
    context: Context,
    summaryText: String,
    onPeerSelected: (PeerDevice) -> Unit,
    onScanQrRequested: () -> Unit,
    onManualIpRequested: () -> Unit
) {

    private val binding = DialogSelectDeviceBinding.inflate(LayoutInflater.from(context))
    private val dialog = Dialog(context).apply {
        setContentView(binding.root)
        window?.setLayout(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT
        )
    }

    private val adapter = DeviceAdapter { peer ->
        dialog.dismiss()
        onPeerSelected(peer)
    }

    init {
        binding.tvDialogFileSummary.text = summaryText
        binding.rvDialogPeers.layoutManager = LinearLayoutManager(context)
        binding.rvDialogPeers.adapter = adapter

        binding.btnDialogScanQr.setOnClickListener {
            dialog.dismiss()
            onScanQrRequested()
        }
        binding.btnDialogManualIp.setOnClickListener {
            dialog.dismiss()
            onManualIpRequested()
        }
        binding.btnDialogCancel.setOnClickListener { dialog.dismiss() }
    }

    fun updatePeers(peers: List<PeerDevice>) {
        adapter.submitList(peers)
        binding.tvDialogNoPeers.visibility = if (peers.isEmpty()) View.VISIBLE else View.GONE
        binding.rvDialogPeers.visibility = if (peers.isEmpty()) View.GONE else View.VISIBLE
    }

    fun show() = dialog.show()

    fun isShowing(): Boolean = dialog.isShowing

    fun dismiss() {
        if (dialog.isShowing) dialog.dismiss()
    }
}
