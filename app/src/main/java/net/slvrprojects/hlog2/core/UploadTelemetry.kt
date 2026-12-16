package net.slvrprojects.hlog2.core

import android.util.Log
import net.slvrprojects.crashstystics.CrashReporter
import java.io.File

/**
 * Отправляет в crashstystics информационные события загрузки в формате
 * Firebase Events (kind=event), а сетевые исключения — как non-fatal.
 *
 * Секреты и полные пути не логируются: только имя WAV-файла, размер,
 * классификация ошибки и текст сетевой ошибки.
 */
object UploadTelemetry {
    private const val TAG = "Hlog2UploadTelemetry"
    const val MODE_SINGLE = "single"
    const val MODE_ALL = "all"

    fun allStarted(fileCount: Int, totalBytes: Long) {
        event(
            "upload_all_started",
            mapOf(
                "file_count" to fileCount,
                "total_bytes" to totalBytes,
            ),
        )
    }

    fun started(file: File, mode: String) {
        event(
            "upload_started",
            mapOf(
                "mode" to mode,
                "file" to file.name,
                "file_size_bytes" to file.length(),
            ),
        )
    }

    fun succeeded(file: File, result: ServerUpload.Result, mode: String, durationMs: Long) {
        event(
            "upload_succeeded",
            mapOf(
                "mode" to mode,
                "file" to file.name,
                "file_size_bytes" to file.length(),
                "duration_ms" to durationMs,
                "imported" to result.imported,
                "duplicates" to result.duplicates,
                "clips" to result.clips,
                "total" to result.total,
            ),
        )
    }

    fun failed(file: File, error: ServerUpload.Error?, mode: String, durationMs: Long) {
        val cause = (error as? ServerUpload.Error.Network)?.cause
        if (cause != null) {
            safely("recordException") { reporter()?.recordException(cause) }
        }
        val params = LinkedHashMap<String, Any?>()
        params["mode"] = mode
        params["file"] = file.name
        params["file_size_bytes"] = file.length()
        params["duration_ms"] = durationMs
        putError(params, error, prefix = "")
        event("upload_failed", params)
    }

    fun summary(
        mode: String,
        totalFiles: Int,
        added: Int,
        duplicates: Int,
        failed: Int,
        lastError: ServerUpload.Error?,
        durationMs: Long,
    ) {
        val params = LinkedHashMap<String, Any?>()
        params["mode"] = mode
        params["total_files"] = totalFiles
        params["added"] = added
        params["duplicates"] = duplicates
        params["failed"] = failed
        params["duration_ms"] = durationMs
        if (lastError != null) {
            putError(params, lastError, prefix = "last_")
        }
        event("upload_summary", params)
    }

    fun cancelled(fileName: String, mode: String, durationMs: Long) {
        event(
            "upload_cancelled",
            mapOf(
                "mode" to mode,
                "file" to fileName,
                "duration_ms" to durationMs,
            ),
        )
    }

    fun event(name: String, params: Map<String, Any?> = emptyMap()) {
        safely("logEvent($name)") {
            reporter()?.logEvent(name, params)
        }
    }

    private fun putError(params: MutableMap<String, Any?>, error: ServerUpload.Error?, prefix: String) {
        if (error == null) {
            return
        }
        when (error) {
            is ServerUpload.Error.Local -> {
                params["${prefix}error_type"] = "local"
                params["${prefix}error_code"] = error.resId
            }
            is ServerUpload.Error.Access -> {
                params["${prefix}error_type"] = "access"
                params["${prefix}http_code"] = error.code
            }
            is ServerUpload.Error.Http -> {
                params["${prefix}error_type"] = "http"
                params["${prefix}http_code"] = error.code
                putDetail(params, "${prefix}error_message", error.detail)
            }
            is ServerUpload.Error.Rejected -> {
                params["${prefix}error_type"] = "rejected"
                putDetail(params, "${prefix}error_message", error.detail)
            }
            is ServerUpload.Error.Network -> {
                params["${prefix}error_type"] = "network"
                val cause = error.cause
                if (cause != null) {
                    params["${prefix}exception_type"] = cause.javaClass.name
                }
                putDetail(
                    params,
                    "${prefix}error_message",
                    error.detail ?: cause?.message ?: cause?.javaClass?.name,
                )
            }
        }
    }

    private fun putDetail(params: MutableMap<String, Any?>, key: String, value: String?) {
        if (!value.isNullOrBlank()) {
            params[key] = value
        }
    }

    private fun reporter(): CrashReporter? {
        return try {
            CrashReporter.getInstance()
        } catch (_: Throwable) {
            null
        }
    }

    private inline fun safely(action: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            try {
                Log.w(TAG, "Telemetry failed: $action", t)
            } catch (_: Throwable) {
            }
        }
    }
}
