package com.swiftbeam.transfer

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.swiftbeam.transfer.databinding.ActivityFilePickerBinding
import com.swiftbeam.transfer.ui.FileBrowserAdapter
import java.io.File

class FilePickerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityFilePickerBinding
    private lateinit var adapter: FileBrowserAdapter
    private val selectedFiles = linkedSetOf<File>()
    private var currentDir: File = Environment.getExternalStorageDirectory()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityFilePickerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = FileBrowserAdapter(
            isSelected = { file -> selectedFiles.contains(file) },
            onItemClick = { file ->
                if (file.isDirectory) {
                    loadDirectory(file)
                } else {
                    if (!selectedFiles.remove(file)) {
                        selectedFiles.add(file)
                    }
                    updateSelectionUi()
                    adapter.notifyDataSetChanged()
                }
            }
        )

        binding.rvFileBrowser.layoutManager = LinearLayoutManager(this)
        binding.rvFileBrowser.adapter = adapter

        binding.btnPickerUp.setOnClickListener {
            val parent = currentDir.parentFile
            if (parent != null && parent.canRead()) {
                loadDirectory(parent)
            } else {
                finish()
            }
        }

        binding.btnSelectCurrentFolder.setOnClickListener {
            val result = Intent().putExtra(EXTRA_SELECTED_FOLDER_PATH, currentDir.absolutePath)
            setResult(Activity.RESULT_OK, result)
            finish()
        }

        binding.btnPickerConfirm.setOnClickListener {
            if (selectedFiles.isEmpty()) {
                Toast.makeText(this, "Select at least one file or tap + Folder", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val uriStrings = ArrayList(selectedFiles.map { Uri.fromFile(it).toString() })
            val result = Intent().putStringArrayListExtra(EXTRA_SELECTED_URIS, uriStrings)
            setResult(Activity.RESULT_OK, result)
            finish()
        }

        val startDir = Environment.getExternalStorageDirectory()
        if (startDir != null && startDir.exists() && startDir.canRead()) {
            loadDirectory(startDir)
        } else {
            loadDirectory(getExternalFilesDir(null) ?: filesDir)
        }
        updateSelectionUi()
    }

    private fun loadDirectory(dir: File) {
        currentDir = dir
        binding.tvCurrentPath.text = dir.absolutePath
        val children = dir.listFiles()
            ?.filter { !it.name.startsWith(".") && it.canRead() }
            ?.sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() })
            ?: emptyList()
        adapter.submitList(children)
    }

    private fun updateSelectionUi() {
        binding.tvPickerSelectedCount.text = "${selectedFiles.size} file(s) selected"
    }

    companion object {
        const val EXTRA_SELECTED_URIS = "extra_selected_uris"
        const val EXTRA_SELECTED_FOLDER_PATH = "extra_selected_folder_path"
    }
}
