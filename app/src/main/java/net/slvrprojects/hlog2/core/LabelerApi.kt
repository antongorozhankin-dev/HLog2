package net.slvrprojects.hlog2.core

import android.content.Context
import android.os.Build
import androidx.annotation.StringRes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import net.slvrprojects.crashstystics.CrashReporter
import net.slvrprojects.hlog2.BuildConfig
import net.slvrprojects.hlog2.R
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Client for the labeler API used by the "Разметка" tab.
 *
 * The endpoints live next to the existing web labeler (under `/api/app/`), behind
 * the same HTTPS + HTTP Basic protection. No personal codes are required:
 * the shared credentials are compiled into the app just like uploads. To make
 * abuse traceable, every request carries the Crashstystics installation id and
 * basic device info, and each submitted label is mirrored into a Crashstystics
 * event.
 */
object LabelerApi {

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .cache(null)
            .build()
    }

    data class Counts(
        val total: Int = 0,
        val processed: Int = 0,
        val labeled: Int = 0,
        val noise: Int = 0,
        val skip: Int = 0,
        val remaining: Int = 0,
        val durationMs: Long = 0L,
        val labeledDurationMs: Long = 0L,
    )

    data class Clip(
        val id: Int,
        val deviceModel: String,
        val startMs: Long,
        val endMs: Long,
        val durationMs: Long,
        val clipStartUtcMs: Long,
        val status: String,
        val callsign: String,
        val callsigns: List<String>,
        val tokens: List<String>,
        val language: String,
        val recorderCallsign: String,
        val waveform: List<Float>,
    )

    data class NextResult(
        val clip: Clip? = null,
        val counts: Counts? = null,
        val busy: Boolean = false,
        val error: Error? = null,
    )

    data class RecentItem(
        val id: Int,
        val index: Int,
        val callsign: String,
        val status: String,
    )

    data class RecentResult(
        val items: List<RecentItem> = emptyList(),
        val error: Error? = null,
    )

    data class SaveResult(
        val ok: Boolean = false,
        val clipId: Int = 0,
        val callsign: String = "",
        val replaced: Boolean = false,
        val counts: Counts? = null,
        val error: Error? = null,
    )

    sealed interface Error {
        data class Local(
            @StringRes val resId: Int,
            val args: List<Any> = emptyList(),
        ) : Error

        data class Access(val code: Int) : Error
        data class Http(val code: Int, val detail: String?) : Error
        data class Rejected(val detail: String?) : Error
        data class Network(val detail: String?, val cause: Throwable? = null) : Error
    }

    fun errorMessage(context: Context, error: Error): String = when (error) {
        is Error.Local -> context.getString(error.resId, *error.args.toTypedArray())
        is Error.Access -> context.getString(R.string.labeling_error_access, error.code)
        is Error.Http -> error.detail?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.labeling_error_http, error.code)
        is Error.Rejected -> error.detail?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.labeling_error_rejected)
        is Error.Network -> error.detail?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.labeling_error_network)
    }

    val isConfigured: Boolean
        get() = baseUrlOrNull() != null &&
            BuildConfig.LABELER_USER.isNotBlank() &&
            BuildConfig.LABELER_PASSWORD.isNotBlank()

    /** Crashstystics installation id, shared with telemetry so server audit and events match. */
    fun installationId(context: Context): String {
        val fromSdk = runCatching { CrashReporter.getInstance().installationId }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
        if (fromSdk != null) return fromSdk
        val prefs = context.applicationContext
            .getSharedPreferences("hlog2_labeler", Context.MODE_PRIVATE)
        val existing = prefs.getString("installation_id", null)?.takeIf { it.isNotBlank() }
        if (existing != null) return existing
        val generated = UUID.randomUUID().toString()
        prefs.edit().putString("installation_id", generated).apply()
        return generated
    }

    fun deviceModel(): String =
        listOf(Build.MANUFACTURER, Build.MODEL)
            .filter { !it.isNullOrBlank() }
            .joinToString(" ")
            .trim()

    suspend fun next(context: Context): NextResult {
        val base = baseUrlOrNull() ?: return NextResult(
            error = Error.Local(R.string.labeling_error_not_configured),
        )
        val url = base.newBuilder()
            .addPathSegment("api")
            .addPathSegment("app")
            .addPathSegment("next")
            .build()
        return requestState(context, url)
    }

    suspend fun clip(context: Context, id: Int): NextResult {
        if (id <= 0) return NextResult(error = Error.Rejected(null))
        val base = baseUrlOrNull() ?: return NextResult(
            error = Error.Local(R.string.labeling_error_not_configured),
        )
        val url = base.newBuilder()
            .addPathSegment("api")
            .addPathSegment("app")
            .addPathSegment("clip")
            .addQueryParameter("id", id.toString())
            .build()
        return requestState(context, url)
    }

    suspend fun recent(context: Context, limit: Int = 12): RecentResult {
        val base = baseUrlOrNull() ?: return RecentResult(
            error = Error.Local(R.string.labeling_error_not_configured),
        )
        val url = base.newBuilder()
            .addPathSegment("api")
            .addPathSegment("app")
            .addPathSegment("recent")
            .addQueryParameter("limit", limit.coerceIn(1, 50).toString())
            .build()
        val request = baseRequestBuilder(context, url).get().build()
        return try {
            val raw = execute(request)
            authorize(raw)?.let { return RecentResult(error = it) }
            val json = parseObject(raw.body) ?: return RecentResult(
                error = Error.Local(R.string.labeling_error_bad_response),
            )
            if (!json.optBoolean("ok", false)) {
                return RecentResult(error = Error.Rejected(json.optString("error").takeIf { it.isNotBlank() }))
            }
            val items = mutableListOf<RecentItem>()
            val array = json.optJSONArray("recent")
            if (array != null) {
                for (i in 0 until array.length()) {
                    val row = array.optJSONObject(i) ?: continue
                    items += RecentItem(
                        id = row.optInt("id", 0),
                        index = row.optInt("i", -1),
                        callsign = row.optString("callsign", ""),
                        status = row.optString("status", ""),
                    )
                }
            }
            RecentResult(items = items)
        } catch (e: IOException) {
            RecentResult(error = Error.Network(e.message?.takeIf { it.isNotBlank() }, e))
        }
    }

    suspend fun label(
        context: Context,
        clipId: Int,
        status: String,
        callsign: String,
        language: String,
        requestId: String,
    ): SaveResult {
        val base = baseUrlOrNull() ?: return SaveResult(
            error = Error.Local(R.string.labeling_error_not_configured),
        )
        val url = base.newBuilder()
            .addPathSegment("api")
            .addPathSegment("app")
            .addPathSegment("label")
            .build()
        val payload = JSONObject().apply {
            put("clipId", clipId)
            put("status", status)
            put("callsign", callsign)
            put("language", language)
            put("requestId", requestId)
        }
        val request = baseRequestBuilder(context, url)
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return try {
            val raw = execute(request)
            authorize(raw)?.let { return SaveResult(error = it) }
            val json = parseObject(raw.body)
            val detail = json?.optString("error")?.takeIf { it.isNotBlank() }
            if (raw.code !in 200..299) {
                return SaveResult(
                    error = if (raw.code == 400) Error.Rejected(detail) else Error.Http(raw.code, detail),
                )
            }
            if (json == null) {
                return SaveResult(error = Error.Local(R.string.labeling_error_bad_response))
            }
            if (!json.optBoolean("ok", false)) {
                return SaveResult(error = Error.Rejected(detail))
            }
            SaveResult(
                ok = true,
                clipId = json.optInt("clipId", clipId),
                callsign = json.optString("callsign", ""),
                replaced = json.optBoolean("replaced", false),
                counts = json.optJSONObject("counts")?.let(::parseCounts),
            )
        } catch (e: IOException) {
            SaveResult(error = Error.Network(e.message?.takeIf { it.isNotBlank() }, e))
        }
    }

    suspend fun downloadClip(context: Context, id: Int, target: File): Error? {
        if (!isConfigured) return Error.Local(R.string.labeling_error_not_configured)
        if (id <= 0) return Error.Local(R.string.labeling_error_audio)
        val base = baseUrlOrNull() ?: return Error.Local(R.string.labeling_error_not_configured)
        val url = base.newBuilder()
            .addPathSegment("clip")
            .addPathSegment("$id.wav")
            .build()
        val request = baseRequestBuilder(context, url)
            .header("Accept", "audio/wav")
            .get()
            .build()
        return withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use { response ->
                    if (response.code == 401 || response.code == 403) {
                        return@withContext Error.Access(response.code)
                    }
                    if (response.code !in 200..299) {
                        return@withContext Error.Http(response.code, null)
                    }
                    val parent = target.parentFile
                    if (parent != null && !parent.exists()) parent.mkdirs()
                    val temporary = File(parent, target.name + ".tmp")
                    try {
                        response.body.byteStream().use { input ->
                            temporary.outputStream().use { output ->
                                input.copyTo(output)
                            }
                        }
                        if (!isValidWav(temporary)) {
                            temporary.delete()
                            return@withContext Error.Local(R.string.labeling_error_audio)
                        }
                        if (target.exists()) target.delete()
                        if (!temporary.renameTo(target)) {
                            temporary.delete()
                            return@withContext Error.Local(R.string.labeling_error_audio_save)
                        }
                        null
                    } catch (_: Throwable) {
                        temporary.delete()
                        Error.Local(R.string.labeling_error_audio_save)
                    }
                }
            } catch (e: IOException) {
                Error.Network(e.message?.takeIf { it.isNotBlank() }, e)
            }
        }
    }

    private fun isValidWav(file: File): Boolean {
        if (file.length() <= WAV_HEADER_SIZE) return false
        return try {
            val header = ByteArray(12)
            file.inputStream().use { input ->
                if (input.read(header) != header.size) return false
            }
            String(header, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(header, 8, 4, Charsets.US_ASCII) == "WAVE"
        } catch (_: Throwable) {
            false
        }
    }

    private suspend fun requestState(context: Context, url: HttpUrl): NextResult {
        if (!isConfigured) return NextResult(
            error = Error.Local(R.string.labeling_error_not_configured),
        )
        val request = baseRequestBuilder(context, url).get().build()
        return try {
            val raw = execute(request)
            authorize(raw)?.let { return NextResult(error = it) }
            val json = parseObject(raw.body)
            val detail = json?.optString("error")?.takeIf { it.isNotBlank() }
            if (raw.code !in 200..299) {
                return NextResult(
                    error = if (raw.code == 400) Error.Rejected(detail) else Error.Http(raw.code, detail),
                )
            }
            if (json == null) {
                return NextResult(error = Error.Local(R.string.labeling_error_bad_response))
            }
            if (!json.optBoolean("ok", false)) {
                return NextResult(error = Error.Rejected(detail))
            }
            NextResult(
                clip = json.optJSONObject("clip")?.let(::parseClip),
                counts = json.optJSONObject("counts")?.let(::parseCounts),
                busy = json.optBoolean("busy", false),
            )
        } catch (e: IOException) {
            NextResult(error = Error.Network(e.message?.takeIf { it.isNotBlank() }, e))
        }
    }

    private fun baseRequestBuilder(context: Context, url: HttpUrl): Request.Builder {
        val installationId = headerSafe(installationId(context), 64)
        return Request.Builder()
            .url(url)
            .header(
                "Authorization",
                Credentials.basic(
                    BuildConfig.LABELER_USER,
                    BuildConfig.LABELER_PASSWORD,
                    Charsets.UTF_8,
                ),
            )
            .header("Accept", "application/json")
            .header("X-Hlog2-Device", installationId)
            .header("X-Hlog2-Device-Model", headerSafe(deviceModel(), 120))
            .header("X-Hlog2-Android", headerSafe(Build.VERSION.RELEASE.orEmpty(), 64))
            .header(
                "X-Hlog2-App-Version",
                headerSafe("${BuildConfig.VERSION_NAME}/${BuildConfig.VERSION_CODE}", 32),
            )
    }

    private suspend fun execute(request: Request): RawResponse =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use { RawResponse(it.code, it.body.string()) }
                    }
                    if (!continuation.isActive) return
                    result.fold(
                        onSuccess = { continuation.resume(it) },
                        onFailure = { continuation.resumeWithException(it) },
                    )
                }
            })
        }

    private fun authorize(raw: RawResponse): Error? {
        if (raw.code == 401 || raw.code == 403) return Error.Access(raw.code)
        return null
    }

    private fun baseUrlOrNull(): HttpUrl? {
        val upload = BuildConfig.LABELER_UPLOAD_URL.toHttpUrlOrNull() ?: return null
        if (upload.scheme != "https") return null
        val uploadPath = upload.encodedPath.trimEnd('/')
        val marker = "/api/upload"
        val index = uploadPath.indexOf(marker)
        val prefix = if (index >= 0) {
            uploadPath.substring(0, index)
        } else {
            uploadPath.substringBeforeLast('/', "")
        }.trimEnd('/')
        return upload.newBuilder()
            .encodedPath(if (prefix.isEmpty()) "/" else prefix)
            .query(null)
            .fragment(null)
            .build()
    }

    private fun parseObject(text: String): JSONObject? = try {
        if (text.isBlank()) null else JSONObject(text)
    } catch (_: Throwable) {
        null
    }

    private fun parseCounts(json: JSONObject): Counts = Counts(
        total = json.optInt("total", 0),
        processed = json.optInt("processed", 0),
        labeled = json.optInt("labeled", 0),
        noise = json.optInt("noise", 0),
        skip = json.optInt("skip", 0),
        remaining = json.optInt("remaining", 0),
        durationMs = json.optLong("durationMs", 0L),
        labeledDurationMs = json.optLong("labeledDurationMs", 0L),
    )

    private fun parseClip(json: JSONObject): Clip = Clip(
        id = json.optInt("id", 0),
        deviceModel = json.optString("deviceModel", ""),
        startMs = json.optLong("startMs", 0L),
        endMs = json.optLong("endMs", 0L),
        durationMs = json.optLong("durationMs", 0L),
        clipStartUtcMs = json.optLong("clipStartUtcMs", 0L),
        status = json.optString("status", ""),
        callsign = json.optString("callsign", ""),
        callsigns = json.optJSONArray("callsigns").toStringList(),
        tokens = json.optJSONArray("tokens").toStringList(),
        language = json.optString("language", ""),
        recorderCallsign = json.optString("recorderCallsign", ""),
        waveform = json.optJSONArray("waveform").toFloatList(),
    )

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        val result = ArrayList<String>(length())
        for (i in 0 until length()) {
            val value = optString(i, "")
            if (value.isNotEmpty()) result += value
        }
        return result
    }

    private fun JSONArray?.toFloatList(): List<Float> {
        if (this == null) return emptyList()
        val result = ArrayList<Float>(length())
        for (i in 0 until length()) {
            val value = optDouble(i, 0.0)
            if (value.isFinite()) result += value.toFloat()
        }
        return result
    }

    private fun headerSafe(value: String, limit: Int): String =
        value.filter { it.code in 0x20..0x7e }.take(limit)

    private data class RawResponse(val code: Int, val body: String)

    private const val WAV_HEADER_SIZE = 44L
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
}
