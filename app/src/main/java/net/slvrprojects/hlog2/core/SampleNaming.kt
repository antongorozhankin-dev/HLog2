package net.slvrprojects.hlog2.core

import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Sample file naming contract.
 *
 * ```
 * s_<UTC yyyyMMddTHHmmssZ>_<m|a|r>_<durationMs>ms_<deviceSlug>[_<n>].wav
 * ```
 *
 * The kind tag sits right after the UTC stamp so it survives the collision
 * suffix, and the device slug keeps files from different phones apart when a
 * dataset is collected from several people.
 */
object SampleNaming {

    const val PREFIX = "s_"
    private const val STAMP_PATTERN = "yyyyMMdd'T'HHmmss'Z'"

    fun buildFileName(
        stampUtc: String,
        kindTag: String,
        durationMs: Long,
        deviceSlug: String,
        suffix: Int = 0,
    ): String {
        val base = "$PREFIX${stampUtc}_${kindTag}_${durationMs}ms_$deviceSlug"
        return if (suffix > 0) "${base}_$suffix.wav" else "$base.wav"
    }

    /** Returns the kind tag (`m` / `a` / `r`) or null when the name does not match. */
    fun kindTag(fileName: String): String? = partsOf(fileName)?.getOrNull(1)

    /** Returns the UTC stamp (`yyyyMMddTHHmmssZ`) or null when the name does not match. */
    fun stamp(fileName: String): String? = partsOf(fileName)?.getOrNull(0)?.takeIf { it.isNotEmpty() }

    fun formatStamp(utcMs: Long): String = stampFormat().format(Date(utcMs))

    fun parseStamp(stamp: String): Long? = try {
        stampFormat().parse(stamp)?.time
    } catch (_: ParseException) {
        null
    }

    /** Short tag for the device model, safe for file names. */
    fun deviceSlug(model: String): String = model
        .replace(Regex("[^A-Za-z0-9]+"), "")
        .take(14)
        .ifEmpty { "device" }

    private fun partsOf(fileName: String): List<String>? {
        val name = fileName.substringBeforeLast('.')
        if (!name.startsWith(PREFIX)) return null
        return name.removePrefix(PREFIX).split('_')
    }

    // SimpleDateFormat is not thread safe, so a fresh instance per call.
    private fun stampFormat() = SimpleDateFormat(STAMP_PATTERN, Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }
}
