package com.swiftbeam.transfer.model

import android.net.Uri

data class TransferItem(
    val uri: Uri,
    val name: String,
    val sizeBytes: Long,
    val mimeType: String,
    val relativePath: String = "" // Optional subfolder path for Folder Transfer (e.g. "MyTrip/Day1")
)
