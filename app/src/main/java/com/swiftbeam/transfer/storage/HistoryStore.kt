package com.swiftbeam.transfer.storage

import android.content.Context
import com.swiftbeam.transfer.model.TransferHistoryRecord
import org.json.JSONArray
import org.json.JSONObject

class HistoryStore(context: Context) {

    private val prefs = context.getSharedPreferences("swiftbeam_history", Context.MODE_PRIVATE)

    fun loadAll(): List<TransferHistoryRecord> {
        val raw = prefs.getString("records", null) ?: return emptyList()
        val list = mutableListOf<TransferHistoryRecord>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    TransferHistoryRecord(
                        fileName = obj.optString("fileName"),
                        fileSize = obj.optLong("fileSize"),
                        peerName = obj.optString("peerName"),
                        isSent = obj.optBoolean("isSent"),
                        savedUriString = obj.optString("savedUriString").ifBlank { null },
                        mimeType = obj.optString("mimeType", "*/*"),
                        verified = obj.optBoolean("verified", true),
                        timestampMs = obj.optLong("timestampMs")
                    )
                )
            }
        } catch (_: Exception) {
        }
        return list
    }

    fun addRecord(record: TransferHistoryRecord) {
        val current = loadAll().toMutableList()
        current.add(0, record)
        val trimmed = current.take(50)
        val arr = JSONArray()
        for (item in trimmed) {
            arr.put(
                JSONObject().apply {
                    put("fileName", item.fileName)
                    put("fileSize", item.fileSize)
                    put("peerName", item.peerName)
                    put("isSent", item.isSent)
                    put("savedUriString", item.savedUriString ?: "")
                    put("mimeType", item.mimeType)
                    put("verified", item.verified)
                    put("timestampMs", item.timestampMs)
                }
            )
        }
        prefs.edit().putString("records", arr.toString()).apply()
    }
}
