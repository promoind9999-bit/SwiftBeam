package com.swiftbeam.transfer.network

import android.content.Context
import android.net.Uri
import com.swiftbeam.transfer.model.TransferHistoryRecord
import com.swiftbeam.transfer.storage.FileStorageHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder

class WebShareServer(
    private val context: Context,
    private val deviceName: String,
    private val getHistory: () -> List<TransferHistoryRecord>,
    private val onTextFromWeb: (String) -> Unit,
    private val onFileFromWeb: (fileName: String, size: Long, mime: String, savedUri: String?) -> Unit
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverJob: Job? = null
    @Volatile
    private var serverSocket: ServerSocket? = null

    val isRunning: Boolean
        get() = serverJob?.isActive == true && serverSocket?.isClosed == false

    fun start() {
        if (isRunning) return
        serverJob = scope.launch {
            try {
                val ss = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(TransferProtocol.WEB_SHARE_PORT))
                }
                serverSocket = ss
                while (isActive && !ss.isClosed) {
                    val client = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    }
                    scope.launch(Dispatchers.IO) { handleHttp(client) }
                }
            } catch (_: Exception) {
            }
        }
    }

    fun stop() {
        serverJob?.cancel()
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
    }

    fun destroy() {
        stop()
        scope.cancel()
    }

    private fun handleHttp(socket: Socket) {
        try {
            socket.soTimeout = 60_000
            val input = BufferedInputStream(socket.getInputStream(), 256 * 1024)
            val output = BufferedOutputStream(socket.getOutputStream(), 256 * 1024)

            val requestLine = readLineAscii(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val fullPath = parts[1]

            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readLineAscii(input) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
            }

            when {
                method == "GET" && (fullPath == "/" || fullPath.startsWith("/?")) -> {
                    sendHtml(output, buildHomePageHtml())
                }
                method == "GET" && fullPath.startsWith("/download?") -> {
                    val idxParam = fullPath.substringAfter("idx=").substringBefore("&").toIntOrNull()
                    handleDownload(output, idxParam)
                }
                method == "POST" && fullPath.startsWith("/upload") -> {
                    val rawName = fullPath.substringAfter("name=", "web_file_${System.currentTimeMillis()}")
                        .substringBefore("&")
                    val decodedName = runCatching { URLDecoder.decode(rawName, "UTF-8") }.getOrDefault(rawName)
                    val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L
                    handleUpload(input, output, decodedName, contentLength)
                }
                method == "POST" && fullPath == "/text" -> {
                    val len = (headers["content-length"]?.toIntOrNull() ?: 0).coerceIn(0, 256 * 1024)
                    val buf = ByteArray(len)
                    readFully(input, buf, len)
                    val text = String(buf, Charsets.UTF_8).trim()
                    if (text.isNotEmpty()) onTextFromWeb(text)
                    sendPlain(output, "200 OK", "Beamed")
                }
                else -> {
                    sendPlain(output, "404 Not Found", "Not Found")
                }
            }
            output.flush()
        } catch (_: Exception) {
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun handleUpload(input: InputStream, output: OutputStream, fileName: String, contentLength: Long) {
        if (contentLength <= 0L) {
            sendPlain(output, "400 Bad Request", "Empty upload")
            return
        }
        val mime = FileStorageHelper.guessMimeType(fileName)
        val target = FileStorageHelper.createResumableTarget(
            context = context,
            rawFileName = fileName,
            relativePath = "",
            mimeType = mime,
            expectedSize = contentLength,
            forceNew = true
        )
        try {
            val buffer = ByteArray(256 * 1024)
            var remaining = contentLength
            BufferedOutputStream(target.outputStream, 256 * 1024).use { fileOut ->
                while (remaining > 0L) {
                    val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (read <= 0) break
                    fileOut.write(buffer, 0, read)
                    remaining -= read
                }
                fileOut.flush()
            }
            target.onComplete()
            onFileFromWeb(target.displayName, contentLength, mime, target.uriString)
            sendPlain(output, "200 OK", "Uploaded ${target.displayName}")
        } catch (e: Exception) {
            target.onCorruptAbort()
            sendPlain(output, "500 Internal Server Error", e.message ?: "Upload failed")
        }
    }

    private fun handleDownload(output: OutputStream, index: Int?) {
        val list = getHistory()
        if (index == null || index !in list.indices) {
            sendPlain(output, "404 Not Found", "File not found")
            return
        }
        val record = list[index]
        val uriStr = record.savedUriString
        if (uriStr.isNullOrBlank()) {
            sendPlain(output, "404 Not Found", "File unavailable")
            return
        }
        try {
            val uri = Uri.parse(uriStr)
            val stream = context.contentResolver.openInputStream(uri)
            if (stream == null) {
                sendPlain(output, "404 Not Found", "Cannot open file")
                return
            }
            val safeFileName = record.fileName.replace("\"", "_")
            val encodedName = URLEncoder.encode(record.fileName, "UTF-8").replace("+", "%20")
            val header = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: application/octet-stream\r\n")
                append("Content-Disposition: attachment; filename=\"$safeFileName\"; filename*=UTF-8''$encodedName\r\n")
                if (record.fileSize > 0L) append("Content-Length: ${record.fileSize}\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(header.toByteArray(Charsets.US_ASCII))
            stream.use { input ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val r = input.read(buf)
                    if (r <= 0) break
                    output.write(buf, 0, r)
                }
            }
        } catch (_: Exception) {
            sendPlain(output, "500 Internal Server Error", "Download error")
        }
    }

    private fun buildHomePageHtml(): String {
        val records = getHistory().take(20)
        val rows = if (records.isEmpty()) {
            "<p style='color:#94a3b8'>No files shared yet.</p>"
        } else {
            records.mapIndexed { idx, rec ->
                "<div class='item'><div><b>${escapeHtml(rec.fileName)}</b><br><small>${NetworkUtils.formatBytes(rec.fileSize)}</small></div><a class='btn' href='/download?idx=$idx'>Download</a></div>"
            }.joinToString("")
        }
        return """<!DOCTYPE html>
<html><head><meta name="viewport" content="width=device-width,initial-scale=1">
<title>SwiftBeam Web — ${escapeHtml(deviceName)}</title>
<style>
body{margin:0;padding:20px;font-family:system-ui,-apple-system,sans-serif;background:#0b1120;color:#f8fafc}
.wrap{max-width:620px;margin:auto}
.card{background:#131c31;border:1px solid #233354;border-radius:16px;padding:18px;margin-bottom:16px}
h1{margin:0 0 4px;font-size:22px;color:#60a5fa}
h2{margin:0 0 12px;font-size:16px}
.btn{display:inline-block;background:#3b82f6;color:#fff;border:0;border-radius:10px;padding:10px 16px;font-weight:700;text-decoration:none;cursor:pointer}
input[type=file],textarea{width:100%;box-sizing:border-box;background:#0f172a;color:#fff;border:1px solid #263b5e;border-radius:10px;padding:10px;margin-bottom:10px}
.item{display:flex;justify-content:space-between;align-items:center;padding:10px 0;border-bottom:1px solid #1e2d4a}
#status{margin-top:10px;color:#10b981;font-weight:600}
</style></head><body><div class="wrap">
<div class="card"><h1>⚡ SwiftBeam Web</h1><small style="color:#94a3b8">Connected to ${escapeHtml(deviceName)} (Local Wi-Fi • 0 Data)</small></div>
<div class="card"><h2>Send Files to ${escapeHtml(deviceName)}</h2>
<input type="file" id="files" multiple>
<button class="btn" onclick="uploadFiles()">Upload Now</button>
<div id="status"></div></div>
<div class="card"><h2>Beam Text / Link to Clipboard</h2>
<textarea id="txt" rows="2" placeholder="Paste link or text..."></textarea>
<button class="btn" onclick="sendText()">Beam Text</button></div>
<div class="card"><h2>Recent Files on ${escapeHtml(deviceName)}</h2>$rows</div>
</div>
<script>
async function uploadFiles(){
  const input=document.getElementById('files');
  const st=document.getElementById('status');
  if(!input.files.length){st.innerText='Select at least one file';return;}
  for(let i=0;i<input.files.length;i++){
    const f=input.files[i];
    st.innerText='Uploading ('+(i+1)+'/'+input.files.length+'): '+f.name+'...';
    await fetch('/upload?name='+encodeURIComponent(f.name),{method:'POST',body:f});
  }
  st.innerText='Done! All files saved to Downloads/SwiftBeam.';
  setTimeout(()=>location.reload(),900);
}
async function sendText(){
  const t=document.getElementById('txt').value.trim();
  if(!t)return;
  await fetch('/text',{method:'POST',body:t});
  document.getElementById('txt').value='';
  alert('Text beamed to ${escapeHtml(deviceName)}!');
}
</script></body></html>"""
    }

    private fun escapeHtml(s: String): String =
        s.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")

    private fun sendHtml(output: OutputStream, html: String) {
        val bytes = html.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(bytes)
    }

    private fun sendPlain(output: OutputStream, status: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $status\r\n" +
            "Content-Type: text/plain; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(bytes)
    }

    private fun readLineAscii(input: InputStream): String? {
        val baos = ByteArrayOutputStream()
        var b = input.read()
        if (b == -1) return null
        while (b != -1 && b != '\n'.code) {
            if (b != '\r'.code) baos.write(b)
            b = input.read()
        }
        return baos.toString("US-ASCII")
    }

    private fun readFully(input: InputStream, buf: ByteArray, len: Int) {
        var offset = 0
        while (offset < len) {
            val r = input.read(buf, offset, len - offset)
            if (r <= 0) break
            offset += r
        }
    }
}
