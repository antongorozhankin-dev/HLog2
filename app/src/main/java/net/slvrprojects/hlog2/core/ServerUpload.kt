package net.slvrprojects.hlog2.core

import android.content.Context
import androidx.annotation.StringRes
import kotlinx.coroutines.suspendCancellableCoroutine
import net.slvrprojects.hlog2.BuildConfig
import net.slvrprojects.hlog2.R
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * Direct upload of recorded WAV parts to the online labeler.
 *
 * The labeler lives behind HTTPS + HTTP Basic auth and accepts only mono PCM16
 * 16 kHz WAV files. Both the client and server validate the extension, RIFF/WAVE
 * header and format before a file is imported.
 *
 * The endpoint and credentials are NOT stored in the repository: they are
 * injected at build time from local.properties/env into BuildConfig, so local
 * and release builds work while public source stays clean.
 */
object ServerUpload {

    const val MAX_FILE_BYTES = 64L * 1024 * 1024
    private const val MAX_NAME_LENGTH = 180
    private const val WAV_HEADER_SIZE = 44
    private const val SAMPLE_RATE = 16000
    private const val PROGRESS_CHUNK_BYTES = 64 * 1024

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)
            .writeTimeout(300, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .cache(null)
            .build()
    }

    /** True when the upload endpoint and credentials were injected locally. */
    val isConfigured: Boolean
        get() = BuildConfig.LABELER_UPLOAD_URL.startsWith("https://") &&
            BuildConfig.LABELER_USER.isNotBlank() &&
            BuildConfig.LABELER_PASSWORD.isNotBlank()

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

    data class Result(
        val ok: Boolean = false,
        val imported: Int = 0,
        val duplicates: Int = 0,
        val clips: Int = 0,
        val total: Int = 0,
        val error: Error? = null,
    )

    /** Resolves a structured upload error into a localized user-facing message. */
    fun errorMessage(context: Context, error: Error): String = when (error) {
        is Error.Local -> context.getString(
            error.resId,
            *error.args.toTypedArray(),
        )
        is Error.Access -> context.getString(R.string.upload_error_access, error.code)
        is Error.Http -> error.detail?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.upload_error_http, error.code)
        is Error.Rejected -> error.detail?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.upload_error_rejected)
        is Error.Network -> error.detail?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.upload_error_network)
    }

    /** Checks that [name] is a plain `.wav` basename without path tricks. */
    fun isWavFileName(name: String): Boolean {
        if (name.length !in 5..MAX_NAME_LENGTH || name.startsWith(".")) return false
        if (!name.endsWith(".wav", ignoreCase = true)) return false
        return name.none { it == '/' || it == '\\' || it.isISOControl() || it == '\u007f' }
    }

    /**
     * Validates that [file] is a WAV written by this app: mono PCM16, 16 kHz,
     * canonical 44-byte RIFF/WAVE header and non-empty data.
     * Returns an error or null when the file may be uploaded.
     */
    fun validateWavFile(file: File): Error? {
        if (!file.isFile) return local(R.string.upload_error_file_not_found)
        if (!isWavFileName(file.name)) return local(R.string.upload_error_only_wav)
        val size = file.length()
        if (size <= WAV_HEADER_SIZE) return local(R.string.upload_error_empty)
        if (size > MAX_FILE_BYTES) return local(R.string.upload_error_too_large)

        val header = ByteArray(WAV_HEADER_SIZE)
        try {
            file.inputStream().use { input ->
                var offset = 0
                while (offset < header.size) {
                    val read = input.read(header, offset, header.size - offset)
                    if (read <= 0) return local(R.string.upload_error_corrupt)
                    offset += read
                }
            }
        } catch (_: Throwable) {
            return local(R.string.upload_error_read)
        }

        if (String(header, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(header, 8, 4, Charsets.US_ASCII) != "WAVE"
        ) {
            return local(R.string.upload_error_not_wav)
        }
        if (String(header, 12, 4, Charsets.US_ASCII) != "fmt " ||
            String(header, 36, 4, Charsets.US_ASCII) != "data"
        ) {
            return local(R.string.upload_error_wav_format)
        }
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val audioFormat = buffer.getShort(20).toInt() and 0xFFFF
        val channels = buffer.getShort(22).toInt() and 0xFFFF
        val sampleRate = buffer.getInt(24)
        val bitsPerSample = buffer.getShort(34).toInt() and 0xFFFF
        if (audioFormat != 1 || channels != 1 || sampleRate != SAMPLE_RATE || bitsPerSample != 16) {
            return local(R.string.upload_error_wav_format)
        }
        return null
    }

    private fun local(@StringRes resId: Int, vararg args: Any): Error =
        Error.Local(resId, args.toList())

    /**
     * Asynchronous cancellable upload through OkHttp.
     *
     * [onProgress] is called with a 0..1 fraction as the file is streamed.
     * Cancelling the calling coroutine cancels the underlying HTTP call.
     */
    suspend fun upload(
        file: File,
        recorderCallsign: String = SampleStore.recorderCallsignForFile(file),
        onProgress: (Float) -> Unit = {},
    ): Result {
        if (!isConfigured) return Result(error = local(R.string.upload_error_not_configured))
        validateWavFile(file)?.let { return Result(error = it) }

        val baseUrl = BuildConfig.LABELER_UPLOAD_URL.toHttpUrlOrNull()
            ?: return Result(error = local(R.string.upload_error_https))
        if (baseUrl.scheme != "https") {
            return Result(error = local(R.string.upload_error_https))
        }
        val urlBuilder = baseUrl.newBuilder()
            .addQueryParameter("name", file.name)
            .addQueryParameter("language", SampleStore.languageForFile(file))
        recorderCallsign.trim().take(SampleStore.MAX_RECORDER_CHARS)
            .takeIf { it.isNotEmpty() }?.let { callsign ->
                urlBuilder.addQueryParameter("recorderCallsign", callsign)
            }
        val url = urlBuilder.build()
        val totalBytes = file.length()
        val requestBody = ProgressRequestBody(
            file = file,
            contentType = "audio/wav".toMediaType(),
            onProgress = { sent ->
                onProgress(
                    if (totalBytes > 0) {
                        (sent.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                    } else {
                        0f
                    },
                )
            },
        )
        val request = Request.Builder()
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
            .post(requestBody)
            .build()

        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!continuation.isActive) return
                    continuation.resume(
                        Result(
                            error = Error.Network(
                                e.message?.takeIf { it.isNotBlank() },
                                e,
                            ),
                        ),
                    )
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use {
                            val body = it.body.string()
                            parseResponse(it.code, body)
                        }
                    } catch (e: Throwable) {
                        Result(
                            error = Error.Network(
                                e.message?.takeIf { it.isNotBlank() },
                                e,
                            ),
                        )
                    }
                    if (continuation.isActive) continuation.resume(result)
                }
            })
        }
    }

    private fun parseResponse(code: Int, body: String): Result {
        val json = try {
            if (body.isBlank()) null else JSONObject(body)
        } catch (_: Throwable) {
            null
        }
        val serverError = json?.optString("error")?.takeIf { it.isNotBlank() }
        if (code == 401 || code == 403) {
            return Result(error = Error.Access(code))
        }
        if (code !in 200..299) {
            return Result(error = Error.Http(code, serverError))
        }
        if (json == null) {
            return Result(error = local(R.string.upload_error_bad_response))
        }
        if (!json.optBoolean("ok", false)) {
            return Result(error = Error.Rejected(serverError))
        }
        val imported = json.optInt("imported", 0)
        val duplicates = json.optInt("duplicates", 0)
        val rejected = json.optInt("rejected", 0)
        if (rejected > 0 && imported == 0 && duplicates == 0) {
            val firstError = json.optJSONArray("errors")?.optString(0)
            return Result(error = Error.Rejected(firstError))
        }
        return Result(
            ok = true,
            imported = imported,
            duplicates = duplicates,
            clips = json.optInt("clips", 0),
            total = json.optInt("total", 0),
        )
    }

    private class ProgressRequestBody(
        private val file: File,
        private val contentType: MediaType,
        private val onProgress: (Long) -> Unit,
    ) : RequestBody() {

        override fun contentType(): MediaType = contentType

        override fun contentLength(): Long = file.length()

        override fun writeTo(sink: BufferedSink) {
            file.inputStream().use { input ->
                val buffer = ByteArray(PROGRESS_CHUNK_BYTES)
                var sent = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    sink.write(buffer, 0, read)
                    sent += read
                    onProgress(sent)
                }
                sink.flush()
            }
        }
    }
}
