package com.swiftbeam.transfer.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.swiftbeam.transfer.R
import com.swiftbeam.transfer.databinding.ItemFileBrowserBinding
import com.swiftbeam.transfer.network.NetworkUtils
import java.io.File

class FileBrowserAdapter(
    private val isSelected: (File) -> Boolean,
    private val onItemClick: (File) -> Unit
) : RecyclerView.Adapter<FileBrowserAdapter.BrowserViewHolder>() {

    private var entries: List<File> = emptyList()

    fun submitList(newEntries: List<File>) {
        entries = newEntries
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): BrowserViewHolder {
        val binding = ItemFileBrowserBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return BrowserViewHolder(binding)
    }

    override fun onBindViewHolder(holder: BrowserViewHolder, position: Int) = holder.bind(entries[position])

    override fun getItemCount(): Int = entries.size

    inner class BrowserViewHolder(private val binding: ItemFileBrowserBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(file: File) {
            binding.tvBrowserName.text = file.name
            if (file.isDirectory) {
                binding.ivBrowserIcon.setImageResource(R.drawable.ic_folder)
                val count = file.listFiles()?.size ?: 0
                binding.tvBrowserMeta.text = "Folder • $count items"
                binding.ivBrowserCheck.visibility = View.INVISIBLE
            } else {
                binding.ivBrowserIcon.setImageResource(R.drawable.ic_file)
                binding.tvBrowserMeta.text = NetworkUtils.formatBytes(file.length())
                binding.ivBrowserCheck.visibility = if (isSelected(file)) View.VISIBLE else View.INVISIBLE
            }
            binding.root.setOnClickListener { onItemClick(file) }
        }
    }
}
