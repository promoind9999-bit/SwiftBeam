package com.swiftbeam.transfer.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.swiftbeam.transfer.R
import com.swiftbeam.transfer.databinding.ItemPeerDeviceBinding
import com.swiftbeam.transfer.model.PeerDevice

class DeviceAdapter(
    private val onPeerClicked: (PeerDevice) -> Unit
) : RecyclerView.Adapter<DeviceAdapter.PeerViewHolder>() {

    private var items: List<PeerDevice> = emptyList()

    fun submitList(newList: List<PeerDevice>) {
        items = newList
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PeerViewHolder {
        val binding = ItemPeerDeviceBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return PeerViewHolder(binding)
    }

    override fun onBindViewHolder(holder: PeerViewHolder, position: Int) = holder.bind(items[position])

    override fun getItemCount(): Int = items.size

    inner class PeerViewHolder(private val binding: ItemPeerDeviceBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(peer: PeerDevice) {
            binding.tvPeerName.text = peer.name
            val label = if (peer.isTv) "Android TV" else "Phone"
            binding.tvPeerIp.text = "$label • ${peer.ipAddress}"
            binding.ivPeerIcon.setImageResource(
                if (peer.isTv) R.drawable.ic_tv else R.drawable.ic_phone
            )
            binding.root.setOnClickListener { onPeerClicked(peer) }
        }
    }
}
