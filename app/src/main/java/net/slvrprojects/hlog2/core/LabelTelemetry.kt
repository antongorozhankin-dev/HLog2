package net.slvrprojects.hlog2.core

import android.content.Context
import android.os.Build
import android.util.Log
import net.slvrprojects.crashstystics.CrashReporter
import net.slvrprojects.hlog2.BuildConfig

/**
 * Отправляет в Crashstystics информационные события разметки (kind=event).
 *
 * Событие содержит данные телефона и installation id, чтобы по журналу
 * Crashstystics можно было сопоставить метку с устройством и отозвать мусор.
 * Сам отчёт Crashstystics дополнительно обогащается полным снимком устройства.
 */
object LabelTelemetry {
    private const val TAG = "Hlog2LabelTelemetry"

    fun submitted(
        context: Context,
        clipId: Int,
        status: String,
        callsign: String,
        language: String,
        requestId: String,
        replaced: Boolean,
        durationMs: Long,
        error: LabelerApi.Error?,
    ) {
        val params = LinkedHashMap<String, Any?>()
        params["clip_id"] = clipId
        params["status"] = status
        params["callsign"] = callsign.trim().take(80)
        params["language"] = language
        params["request_id"] = requestId
        params["replaced"] = replaced
        params["duration_ms"] = durationMs
        params["device_manufacturer"] = Build.MANUFACTURER.orEmpty().take(64)
        params["device_model"] = Build.MODEL.orEmpty().take(64)
        params["android_release"] = Build.VERSION.RELEASE.orEmpty().take(32)
        params["android_sdk"] = Build.VERSION.SDK_INT
        params["app_version"] = BuildConfig.VERSION_NAME
        params["app_version_code"] = BuildConfig.VERSION_CODE
        params["installation_id"] = LabelerApi.installationId(context)
        if (error != null) {
            putError(params, error)
            event("label_failed", params)
        } else {
            event("label_submitted", params)
        }
    }

    private fun putError(params: MutableMap<String, Any?>, error: LabelerApi.Error) {
        when (error) {
            is LabelerApi.Error.Local -> {
                params["error_type"] = "local"
                params["error_code"] = error.resId
            }
            is LabelerApi.Error.Access -> {
                params["error_type"] = "access"
                params["http_code"] = error.code
            }
            is LabelerApi.Error.Http -> {
                params["error_type"] = "http"
                params["http_code"] = error.code
                error.detail?.takeIf { it.isNotBlank() }?.let {
                    params["error_message"] = it.take(240)
                }
            }
            is LabelerApi.Error.Rejected -> {
                params["error_type"] = "rejected"
                error.detail?.takeIf { it.isNotBlank() }?.let {
                    params["error_message"] = it.take(240)
                }
            }
            is LabelerApi.Error.Network -> {
                params["error_type"] = "network"
                error.cause?.let { params["exception_type"] = it.javaClass.name }
                (error.detail ?: error.cause?.message)?.takeIf { it.isNotBlank() }?.let {
                    params["error_message"] = it.take(240)
                }
            }
        }
    }

    private fun event(name: String, params: Map<String, Any?>) {
        try {
            CrashReporter.getInstance().logEvent(name, params)
        } catch (t: Throwable) {
            try {
                Log.w(TAG, "Не удалось отправить событие $name", t)
            } catch (_: Throwable) {
            }
        }
    }
}
