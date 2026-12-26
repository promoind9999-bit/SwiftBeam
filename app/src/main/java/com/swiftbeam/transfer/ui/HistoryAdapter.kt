package com.swiftbeam.transfer.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.swiftbeam.transfer.R
import com.swiftbeam.transfer.databinding.ItemHistoryBinding
import com.swiftbeam.transfer.model.TransferHistoryRecord
import com.swiftbeam.transfer.network.NetworkUtils

class HistoryAdapter(
    private val onOpenClicked: (TransferHistoryRecord) -> Unit
) : RecyclerView.Adapter<HistoryAdapter.HistoryViewHolder>() {

    private var items: List<TransferHistoryRecord> = emptyList()

    fun submitList(newList: List<TransferHistoryRecord>) {
        items = newList
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): HistoryViewHolder {
        val binding = ItemHistoryBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return HistoryViewHolder(binding)
    }

    override fun onBindViewHolder(holder: HistoryViewHolder, position: Int) = holder.bind(items[position])

    override fun getItemCount(): Int = items.size

    inner class HistoryViewHolder(private val binding: ItemHistoryBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(record: TransferHistoryRecord) {
            binding.tvHistoryName.text = record.fileName
            val dir = if (record.isSent) "Sent to ${record.peerName}" else "From ${record.peerName}"
            val check = if (record.verified) " • ✓" else ""
            binding.tvHistoryMeta.text = "$dir • ${NetworkUtils.formatBytes(record.fileSize)}$check"
            binding.ivHistoryType.setImageResource(
                if (record.isSent) R.drawable.ic_send else R.drawable.ic_receive
            )
            binding.tvHistoryAction.text = if (record.fileName.lowercase().endsWith(".apk")) "Install" else "Open"
            binding.root.setOnClickListener { onOpenClicked(record) }
        }
    }
}
