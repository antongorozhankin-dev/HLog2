package net.slvrprojects.hlog2.core

import net.slvrprojects.hlog2.BuildConfig
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import javax.net.ssl.HttpsURLConnection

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

    /** True when the upload endpoint and credentials were injected locally. */
    val isConfigured: Boolean
        get() = BuildConfig.LABELER_UPLOAD_URL.startsWith("https://") &&
            BuildConfig.LABELER_USER.isNotBlank() &&
            BuildConfig.LABELER_PASSWORD.isNotBlank()

    data class Result(
        val ok: Boolean = false,
        val imported: Int = 0,
        val duplicates: Int = 0,
        val clips: Int = 0,
        val total: Int = 0,
        val error: String? = null,
    )

    /** Checks that [name] is a plain `.wav` basename without path tricks. */
    fun isWavFileName(name: String): Boolean {
        if (name.length !in 5..MAX_NAME_LENGTH || name.startsWith(".")) return false
        if (!name.endsWith(".wav", ignoreCase = true)) return false
        return name.none { it == '/' || it == '\\' || it.isISOControl() || it == '\u007f' }
    }

    /**
     * Validates that [file] is a WAV written by this app: mono PCM16, 16 kHz,
     * canonical 44-byte RIFF/WAVE header and non-empty data.
     * Returns an error message or null when the file may be uploaded.
     */
    fun validateWavFile(file: File): String? {
        if (!file.isFile) return "файл не найден"
        if (!isWavFileName(file.name)) return "разрешены только файлы .wav"
        val size = file.length()
        if (size <= WAV_HEADER_SIZE) return "файл пустой или повреждён"
        if (size > MAX_FILE_BYTES) return "файл больше 64 МБ"

        val header = ByteArray(WAV_HEADER_SIZE)
        try {
            file.inputStream().use { input ->
                var offset = 0
                while (offset < header.size) {
                    val read = input.read(header, offset, header.size - offset)
                    if (read <= 0) return "файл повреждён"
                    offset += read
                }
            }
        } catch (_: Throwable) {
            return "не удалось прочитать файл"
        }

        if (String(header, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(header, 8, 4, Charsets.US_ASCII) != "WAVE"
        ) {
            return "файл не является WAV"
        }
        if (String(header, 12, 4, Charsets.US_ASCII) != "fmt " ||
            String(header, 36, 4, Charsets.US_ASCII) != "data"
        ) {
            return "нужен WAV 16 кГц моно PCM16"
        }
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val audioFormat = buffer.getShort(20).toInt() and 0xFFFF
        val channels = buffer.getShort(22).toInt() and 0xFFFF
        val sampleRate = buffer.getInt(24)
        val bitsPerSample = buffer.getShort(34).toInt() and 0xFFFF
        if (audioFormat != 1 || channels != 1 || sampleRate != SAMPLE_RATE || bitsPerSample != 16) {
            return "нужен WAV 16 кГц моно PCM16"
        }
        return null
    }

    /** Blocking upload; call from an IO dispatcher. */
    fun upload(file: File): Result {
        if (!isConfigured) return Result(error = "загрузка на сервер не настроена")
        validateWavFile(file)?.let { return Result(error = it) }

        var connection: HttpsURLConnection? = null
        return try {
            val encodedName = URLEncoder.encode(file.name, "UTF-8").replace("+", "%20")
            val url = URL("${BuildConfig.LABELER_UPLOAD_URL}?name=$encodedName")
            val http = url.openConnection() as? HttpsURLConnection
                ?: return Result(error = "нужно HTTPS-соединение")
            connection = http
            http.requestMethod = "POST"
            http.connectTimeout = 15_000
            http.readTimeout = 300_000
            http.doOutput = true
            http.instanceFollowRedirects = false
            http.useCaches = false
            http.setRequestProperty(
                "Authorization",
                "Basic " + Base64.getEncoder()
                    .encodeToString(
                        "${BuildConfig.LABELER_USER}:${BuildConfig.LABELER_PASSWORD}"
                            .toByteArray(Charsets.UTF_8),
                    ),
            )
            http.setRequestProperty("Content-Type", "audio/wav")
            http.setRequestProperty("Accept", "application/json")
            http.setFixedLengthStreamingMode(file.length())
            http.outputStream.use { output ->
                file.inputStream().use { input -> input.copyTo(output, 64 * 1024) }
            }
            val code = http.responseCode
            val stream = if (code in 200..299) http.inputStream else http.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            parseResponse(code, body)
        } catch (exc: Exception) {
            Result(
                error = exc.message?.takeIf { it.isNotBlank() } ?: "ошибка сети",
            )
        } finally {
            connection?.disconnect()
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
            return Result(error = "нет доступа к серверу (HTTP $code)")
        }
        if (code !in 200..299) {
            return Result(error = serverError ?: "сервер ответил HTTP $code")
        }
        if (json == null) return Result(error = "некорректный ответ сервера")
        if (!json.optBoolean("ok", false)) {
            return Result(error = serverError ?: "ошибка загрузки")
        }
        val imported = json.optInt("imported", 0)
        val duplicates = json.optInt("duplicates", 0)
        val rejected = json.optInt("rejected", 0)
        if (rejected > 0 && imported == 0 && duplicates == 0) {
            val firstError = json.optJSONArray("errors")?.optString(0).orEmpty()
            return Result(error = firstError.ifBlank { "файл отклонён сервером" })
        }
        return Result(
            ok = true,
            imported = imported,
            duplicates = duplicates,
            clips = json.optInt("clips", 0),
            total = json.optInt("total", 0),
        )
    }
}
