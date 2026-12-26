package com.swiftbeam.transfer.storage

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import com.swiftbeam.transfer.model.TransferItem
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

data class ResumableOutputTarget(
    val displayName: String,
    val outputStream: OutputStream,
    val existingOffset: Long,
    val uriString: String?,
    val onComplete: () -> Unit,
    val onPauseForResume: () -> Unit,
    val onCorruptAbort: () -> Unit
)

object FileStorageHelper {

    private const val RESUME_PREFS = "swiftbeam_resume_store"

    fun sanitizeFileName(rawName: String): String {
        val base = rawName.substringAfterLast('/').substringAfterLast('\\').trim()
        val cleaned = base.replace(Regex("[^a-zA-Z0-9._ ()-]"), "_")
        return cleaned.ifBlank { "file_${System.currentTimeMillis()}" }
    }

    fun sanitizeRelativePath(rawPath: String): String {
        if (rawPath.isBlank()) return ""
        return rawPath.split('/', '\\')
            .map { sanitizeFileName(it) }
            .filter { it.isNotBlank() && it != "." && it != ".." }
            .joinToString("/")
    }

    fun collectTreeItems(context: Context, treeUri: Uri): List<TransferItem> {
        val root = DocumentFile.fromTreeUri(context, treeUri) ?: return emptyList()
        val rootName = sanitizeFileName(root.name ?: "Folder")
        val results = mutableListOf<TransferItem>()
        walkDocumentTree(context, root, rootName, results)
        return results
    }

    private fun walkDocumentTree(
        context: Context,
        dir: DocumentFile,
        relPath: String,
        out: MutableList<TransferItem>
    ) {
        for (child in dir.listFiles()) {
            if (child.isDirectory) {
                val sub = sanitizeFileName(child.name ?: "Subfolder")
                walkDocumentTree(context, child, "$relPath/$sub", out)
            } else if (child.isFile) {
                val name = child.name ?: "file"
                val size = child.length()
                val mime = child.type ?: guessMimeType(name)
                out.add(TransferItem(child.uri, name, size, mime, relPath))
            }
        }
    }

    fun collectLocalFolderItems(folder: File, basePrefix: String = folder.name): List<TransferItem> {
        val results = mutableListOf<TransferItem>()
        walkLocalFolder(folder, sanitizeRelativePath(basePrefix), results)
        return results
    }

    private fun walkLocalFolder(dir: File, relPath: String, out: MutableList<TransferItem>) {
        val list = dir.listFiles() ?: return
        for (child in list) {
            if (child.name.startsWith(".")) continue
            if (child.isDirectory) {
                walkLocalFolder(child, "$relPath/${sanitizeFileName(child.name)}", out)
            } else if (child.isFile && child.canRead()) {
                out.add(
                    TransferItem(
                        uri = Uri.fromFile(child),
                        name = child.name,
                        sizeBytes = child.length(),
                        mimeType = guessMimeType(child.name),
                        relativePath = relPath
                    )
                )
            }
        }
    }

    fun resolveTransferItem(context: Context, uri: Uri, relativePath: String = ""): TransferItem? {
        if (uri.scheme == "file") {
            val file = File(uri.path ?: return null)
            if (!file.exists() || !file.isFile) return null
            return TransferItem(uri, file.name, file.length(), guessMimeType(file.name), relativePath)
        }

        var name = "file_${System.currentTimeMillis()}"
        var size = 0L
        var cursor: Cursor? = null
        try {
            cursor = context.contentResolver.query(uri, null, null, null, null)
            if (cursor != null && cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0) {
                    val n = cursor.getString(nameIdx)
                    if (!n.isNullOrBlank()) name = n
                }
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                    size = cursor.getLong(sizeIdx)
                }
            }
        } catch (_: Exception) {
        } finally {
            cursor?.close()
        }

        if (size <= 0L) {
            try {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length > 0L) size = afd.length
                }
            } catch (_: Exception) {
            }
        }

        val mime = context.contentResolver.getType(uri) ?: guessMimeType(name)
        return TransferItem(uri, name, size, mime, relativePath)
    }

    fun guessMimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        if (ext == "apk") return "application/vnd.android.package-archive"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    fun createResumableTarget(
        context: Context,
        rawFileName: String,
        relativePath: String,
        mimeType: String,
        expectedSize: Long,
        forceNew: Boolean = false
    ): ResumableOutputTarget {
        val safeName = sanitizeFileName(rawFileName)
        val safeSub = sanitizeRelativePath(relativePath)
        val resumeKey = "$safeSub/$safeName|$expectedSize"
        val prefs = context.getSharedPreferences(RESUME_PREFS, Context.MODE_PRIVATE)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver

            // Try Zero-Copy Resume on existing pending MediaStore URI
            if (!forceNew) {
                val savedUriStr = prefs.getString(resumeKey, null)
                if (!savedUriStr.isNullOrBlank()) {
                    try {
                        val existingUri = Uri.parse(savedUriStr)
                        val pfd: ParcelFileDescriptor? = resolver.openFileDescriptor(existingUri, "rw")
                        if (pfd != null) {
                            val currentLen = pfd.statSize.coerceAtLeast(0L)
                            if (currentLen in 1L until expectedSize) {
                                val fos = FileOutputStream(pfd.fileDescriptor)
                                fos.channel.position(currentLen)
                                return ResumableOutputTarget(
                                    displayName = safeName,
                                    outputStream = PfdClosingOutputStream(fos, pfd),
                                    existingOffset = currentLen,
                                    uriString = existingUri.toString(),
                                    onComplete = {
                                        prefs.edit().remove(resumeKey).apply()
                                        val doneValues = ContentValues().apply {
                                            put(MediaStore.Downloads.IS_PENDING, 0)
                                        }
                                        resolver.update(existingUri, doneValues, null, null)
                                    },
                                    onPauseForResume = {
                                        // Keep IS_PENDING=1 and resumeKey so next attempt resumes!
                                    },
                                    onCorruptAbort = {
                                        prefs.edit().remove(resumeKey).apply()
                                        try {
                                            resolver.delete(existingUri, null, null)
                                        } catch (_: Exception) {
                                        }
                                    }
                                )
                            } else {
                                pfd.close()
                            }
                        }
                    } catch (_: Exception) {
                        prefs.edit().remove(resumeKey).apply()
                    }
                }
            }

            val relDir = if (safeSub.isBlank()) {
                Environment.DIRECTORY_DOWNLOADS + "/SwiftBeam"
            } else {
                Environment.DIRECTORY_DOWNLOADS + "/SwiftBeam/$safeSub"
            }
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType.ifBlank { "application/octet-stream" })
                put(MediaStore.Downloads.RELATIVE_PATH, relDir)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val insertedUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Unable to create file in $relDir")
            val os = resolver.openOutputStream(insertedUri)
                ?: throw IllegalStateException("Unable to open output stream for $safeName")

            prefs.edit().putString(resumeKey, insertedUri.toString()).apply()

            return ResumableOutputTarget(
                displayName = safeName,
                outputStream = os,
                existingOffset = 0L,
                uriString = insertedUri.toString(),
                onComplete = {
                    prefs.edit().remove(resumeKey).apply()
                    val doneValues = ContentValues().apply {
                        put(MediaStore.Downloads.IS_PENDING, 0)
                    }
                    resolver.update(insertedUri, doneValues, null, null)
                },
                onPauseForResume = {
                    // Keep pending file + resumeKey for Auto-Resume
                },
                onCorruptAbort = {
                    prefs.edit().remove(resumeKey).apply()
                    try {
                        resolver.delete(insertedUri, null, null)
                    } catch (_: Exception) {
                    }
                }
            )
        } else {
            @Suppress("DEPRECATION")
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val baseDir = if (safeSub.isBlank()) {
                File(downloadsDir, "SwiftBeam")
            } else {
                File(downloadsDir, "SwiftBeam/$safeSub")
            }.apply { if (!exists()) mkdirs() }

            val partFile = File(baseDir, "$safeName.$expectedSize.part")
            val existingOffset = if (!forceNew && partFile.exists() && partFile.length() < expectedSize) {
                partFile.length()
            } else {
                if (partFile.exists()) partFile.delete()
                0L
            }

            val os = FileOutputStream(partFile, existingOffset > 0L)
            val finalFile = resolveUniqueFile(baseDir, safeName)
            val contentUri = try {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", finalFile).toString()
            } catch (_: Exception) {
                Uri.fromFile(finalFile).toString()
            }

            return ResumableOutputTarget(
                displayName = finalFile.name,
                outputStream = os,
                existingOffset = existingOffset,
                uriString = contentUri,
                onComplete = {
                    if (partFile.exists()) {
                        partFile.renameTo(finalFile)
                    }
                },
                onPauseForResume = {
                    // Keep .part file intact for Auto-Resume
                },
                onCorruptAbort = {
                    try {
                        if (partFile.exists()) partFile.delete()
                    } catch (_: Exception) {
                    }
                }
            )
        }
    }

    private fun resolveUniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var counter = 1
        while (candidate.exists()) {
            candidate = File(dir, "$stem ($counter)$ext")
            counter++
        }
        return candidate
    }

    private class PfdClosingOutputStream(
        private val delegate: FileOutputStream,
        private val pfd: ParcelFileDescriptor
    ) : OutputStream() {
        override fun write(b: Int) = delegate.write(b)
        override fun write(b: ByteArray) = delegate.write(b)
        override fun write(b: ByteArray, off: Int, len: Int) = delegate.write(b, off, len)
        override fun flush() = delegate.flush()
        override fun close() {
            try {
                delegate.close()
            } finally {
                try {
                    pfd.close()
                } catch (_: Exception) {
                }
            }
        }
    }
}
