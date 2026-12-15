package net.slvrprojects.hlog2.core

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File

/** Persistent log of recognized callsigns: UTC time, callsign, confidence. */
class CallsignLog(context: Context) {

    data class Entry(
        val utcMs: Long,
        val callsign: String,
        val confidence: Float,
    )

    private val file: File = File(
        context.getExternalFilesDir(null) ?: context.filesDir,
        "callsigns.jsonl",
    ).apply {
        parentFile?.mkdirs()
    }

    @Synchronized
    fun load(): List<Entry> {
        if (!file.exists()) {
            Log.d(TAG, "CallsignLog: file does not exist yet: $file")
            return emptyList()
        }
        return try {
            val entries = file.readLines(Charsets.UTF_8).mapNotNull { line ->
                if (line.isBlank()) return@mapNotNull null
                runCatching {
                    val json = JSONObject(line)
                    Entry(
                        utcMs = json.getLong("utcMs"),
                        callsign = json.getString("callsign"),
                        confidence = json.optDouble("confidence", 0.0).toFloat(),
                    )
                }.getOrNull()
            }
            Log.d(TAG, "CallsignLog: loaded ${entries.size} entries from $file")
            entries
        } catch (error: Throwable) {
            Log.e(TAG, "CallsignLog: load failed", error)
            emptyList()
        }
    }

    @Synchronized
    fun append(entry: Entry) {
        try {
            val line = JSONObject().apply {
                put("utcMs", entry.utcMs)
                put("callsign", entry.callsign)
                put("confidence", entry.confidence)
            }.toString()
            file.appendText(line + "\n", Charsets.UTF_8)
            Log.d(TAG, "CallsignLog: appended ${entry.callsign} to $file")
        } catch (error: Throwable) {
            Log.e(TAG, "CallsignLog: append failed", error)
            // a logging failure must never stop listening
        }
    }

    private companion object {
        const val TAG = "Hlog2"
    }
}
