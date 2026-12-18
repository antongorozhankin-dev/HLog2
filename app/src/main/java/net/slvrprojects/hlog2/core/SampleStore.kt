package net.slvrprojects.hlog2.core

import android.content.Context
import android.os.Build
import net.slvrprojects.hlog2.audio.WavWriter
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Storage for recorded audio parts (WAV + JSON sidecar).
 */
class SampleStore(context: Context) {

    enum class Kind(val tag: String) {
        /** Continuous session part written by [SessionRecorder]. */
        SESSION("r"),

        /** Legacy: burst auto-saved by an older build. */
        AUTO("a"),

        /** Legacy: snapshot saved by an older build. */
        MANUAL("m");

        companion object {
            fun fromTag(tag: String): Kind = entries.firstOrNull { it.tag == tag } ?: SESSION
        }
    }

    data class SampleInfo(
        val wav: File,
        val startUtcMs: Long,
        val durationMs: Long,
        val kind: Kind,
        val meta: JSONObject?,
    ) {
        val sizeBytes: Long get() = wav.length()
        val uploaded: Boolean get() = meta?.optBoolean("uploaded", false) == true
        val language: String
            get() = meta?.optString("language")
                ?.takeIf { it == LANGUAGE_RU || it == LANGUAGE_EN }
                ?: SampleStore.languageTag()
        val recorderCallsign: String
            get() = meta?.optString("recorderCallsign").orEmpty().trim().take(MAX_RECORDER_CHARS)
        val sidecar: File get() = File(wav.parentFile, wav.nameWithoutExtension + ".json")
    }

    val dir: File = File(
        context.getExternalFilesDir(null) ?: context.filesDir,
        "samples",
    ).apply { mkdirs() }

    /** Short device tag in the file name so samples from different phones never collide. */
    val deviceSlug: String = SampleNaming.deviceSlug(Build.MODEL)

    /** Writes the JSON sidecar next to a finished WAV part. */
    fun writeMetadata(
        file: File,
        startUtcMs: Long,
        durationMs: Long,
        kind: Kind,
        extra: Map<String, Any> = emptyMap(),
    ): JSONObject? = try {
        val meta = JSONObject().apply {
            put("app", "Hlog2")
            put("startUtcMs", startUtcMs)
            put("durationMs", durationMs)
            put("sampleRate", AudioConstraints.SAMPLE_RATE)
            put("kind", kind.tag)
            put("createdUtcMs", System.currentTimeMillis())
            put("deviceManufacturer", Build.MANUFACTURER)
            put("deviceModel", Build.MODEL)
            put("androidRelease", Build.VERSION.RELEASE)
            put("language", languageTag())
            extra.forEach { (key, value) -> put(key, value) }
        }
        File(dir, file.nameWithoutExtension + ".json")
            .writeText(meta.toString(2), Charsets.UTF_8)
        meta
    } catch (_: Throwable) {
        null
    }

    fun list(): List<SampleInfo> = dir.listFiles()
        ?.filter { it.isFile && it.extension == "wav" }
        ?.sortedByDescending { it.name }
        ?.map { file ->
            val meta = readMeta(File(dir, file.nameWithoutExtension + ".json"))
            val start = meta?.optLong("startUtcMs", 0L)?.takeIf { it > 0 }
                ?: SampleNaming.stamp(file.name)?.let(SampleNaming::parseStamp)
                ?: file.lastModified()
            SampleInfo(
                wav = file,
                startUtcMs = start,
                durationMs = WavWriter.durationMs(file, AudioConstraints.SAMPLE_RATE),
                kind = Kind.fromTag(SampleNaming.kindTag(file.name).orEmpty()),
                meta = meta,
            )
        }
        ?: emptyList()

    /** Marks [wav] as uploaded on the labeler server in its JSON sidecar. */
    fun markUploaded(wav: File): Boolean {
        if (!wav.isFile) return false
        return try {
            val metaFile = File(dir, wav.nameWithoutExtension + ".json")
            val meta = readMeta(metaFile) ?: JSONObject().apply {
                put("app", "Hlog2")
                put(
                    "startUtcMs",
                    SampleNaming.stamp(wav.name)?.let(SampleNaming::parseStamp) ?: wav.lastModified(),
                )
                put("durationMs", WavWriter.durationMs(wav, AudioConstraints.SAMPLE_RATE))
                put("kind", SampleNaming.kindTag(wav.name) ?: Kind.SESSION.tag)
                put("createdUtcMs", wav.lastModified())
                put("language", languageForFile(wav))
            }
            meta.put("uploaded", true)
            meta.put("uploadedUtcMs", System.currentTimeMillis())
            metaFile.writeText(meta.toString(2), Charsets.UTF_8)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun delete(sample: SampleInfo): Boolean {
        val metaDeleted = sample.sidecar.delete()
        return sample.wav.delete() || metaDeleted
    }

    fun zipAll(file: File): File? {
        val files = dir.listFiles()?.filter { it.isFile } ?: return null
        if (files.isEmpty()) return null
        return try {
            ZipOutputStream(file.outputStream().buffered()).use { zip ->
                files.sortedBy { it.name }.forEach { entryFile ->
                    zip.putNextEntry(ZipEntry(entryFile.name))
                    entryFile.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
            file
        } catch (_: Throwable) {
            null
        }
    }

    private fun readMeta(file: File): JSONObject? = try {
        if (file.exists()) JSONObject(file.readText(Charsets.UTF_8)) else null
    } catch (_: Throwable) {
        null
    }

    companion object {
        const val LANGUAGE_RU = "ru"
        const val LANGUAGE_EN = "en"
        const val MAX_RECORDER_CHARS = 64

        /** Automatically marks the recording language from the phone locale. */
        fun languageTag(locale: Locale = Locale.getDefault()): String =
            if (locale.language.equals(LANGUAGE_EN, ignoreCase = true)) {
                LANGUAGE_EN
            } else {
                LANGUAGE_RU
            }

        /** Reads the sidecar language tag, falling back to the device locale. */
        fun languageForFile(wav: File): String {
            val meta = readSidecar(wav)
            return meta?.optString("language")
                ?.takeIf { it == LANGUAGE_RU || it == LANGUAGE_EN }
                ?: languageTag()
        }

        /** Reads the optional callsign of the person who recorded the file. */
        fun recorderCallsignForFile(wav: File): String =
            readSidecar(wav)?.optString("recorderCallsign").orEmpty().trim().take(MAX_RECORDER_CHARS)

        private fun readSidecar(wav: File): JSONObject? {
            val sidecar = File(wav.parentFile, wav.nameWithoutExtension + ".json")
            return runCatching {
                if (sidecar.exists()) {
                    JSONObject(sidecar.readText(Charsets.UTF_8))
                } else {
                    null
                }
            }.getOrNull()
        }
    }
}
