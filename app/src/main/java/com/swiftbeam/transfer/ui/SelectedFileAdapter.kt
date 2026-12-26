package com.swiftbeam.transfer.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.swiftbeam.transfer.databinding.ItemSelectedFileBinding
import com.swiftbeam.transfer.model.TransferItem
import com.swiftbeam.transfer.network.NetworkUtils

class SelectedFileAdapter(
    private val onRemove: (TransferItem) -> Unit
) : RecyclerView.Adapter<SelectedFileAdapter.FileViewHolder>() {

    private var items: List<TransferItem> = emptyList()

    fun submitList(newList: List<TransferItem>) {
        items = newList
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FileViewHolder {
        val binding = ItemSelectedFileBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return FileViewHolder(binding)
    }

    override fun onBindViewHolder(holder: FileViewHolder, position: Int) = holder.bind(items[position])

    override fun getItemCount(): Int = items.size

    inner class FileViewHolder(private val binding: ItemSelectedFileBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(item: TransferItem) {
            val prefix = if (item.relativePath.isNotBlank()) "${item.relativePath}/" else ""
            binding.tvFileName.text = "$prefix${item.name}"
            binding.tvFileSize.text = NetworkUtils.formatBytes(item.sizeBytes)
            binding.btnRemoveFile.setOnClickListener { onRemove(item) }
        }
    }
}
