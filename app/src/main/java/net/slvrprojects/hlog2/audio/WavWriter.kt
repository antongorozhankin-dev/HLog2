package net.slvrprojects.hlog2.audio

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile

/**
 * Minimal streaming 16-bit PCM WAV writer.
 *
 * The header is reserved on creation and patched on [close], so the file stays
 * playable even if the process is killed only for already flushed data.
 * Maximum file size is 4 GiB (WAV limitation).
 */
class WavWriter(
    file: File,
    private val sampleRate: Int,
    private val channels: Int = 1,
) : Closeable {

    private val out = RandomAccessFile(file, "rw")
    private var dataBytes = 0L
    private var closed = false

    init {
        out.setLength(0)
        writeHeader(0)
    }

    @Synchronized
    fun write(samples: ShortArray, offset: Int = 0, length: Int = samples.size) {
        check(!closed) { "writer is closed" }
        val n = minOf(length, samples.size - offset)
        if (n <= 0) return
        val bytes = ByteArray(n * 2)
        var j = 0
        for (i in offset until offset + n) {
            val v = samples[i].toInt()
            bytes[j++] = (v and 0xFF).toByte()
            bytes[j++] = ((v shr 8) and 0xFF).toByte()
        }
        out.write(bytes)
        dataBytes += bytes.size
    }

    /**
     * Rewrites the header with the current data size. Called periodically so a
     * part stays playable even if the process is killed mid-recording.
     */
    @Synchronized
    fun flushHeader() {
        if (closed) return
        val position = out.filePointer
        out.seek(0)
        writeHeader(dataBytes)
        out.seek(position)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        out.seek(0)
        writeHeader(dataBytes)
        out.setLength(HEADER_SIZE + dataBytes)
        out.close()
    }

    private fun writeHeader(dataBytes: Long) {
        val byteRate = sampleRate * channels * BYTES_PER_SAMPLE
        val blockAlign = channels * BYTES_PER_SAMPLE
        val dataSize = dataBytes.coerceAtMost(0xFFFFFFFFL)

        writeAscii("RIFF")
        writeIntLe((36L + dataSize).toInt())
        writeAscii("WAVE")
        writeAscii("fmt ")
        writeIntLe(16)
        writeShortLe(1) // PCM
        writeShortLe(channels)
        writeIntLe(sampleRate)
        writeIntLe(byteRate)
        writeShortLe(blockAlign)
        writeShortLe(16)
        writeAscii("data")
        writeIntLe(dataSize.toInt())
    }

    private fun writeAscii(value: String) = out.write(value.toByteArray(Charsets.US_ASCII))

    private fun writeIntLe(value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 24) and 0xFF)
    }

    private fun writeShortLe(value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
    }

    companion object {
        const val HEADER_SIZE = 44L
        private const val BYTES_PER_SAMPLE = 2

        fun writeFile(file: File, samples: ShortArray, sampleRate: Int) {
            WavWriter(file, sampleRate).use { it.write(samples) }
        }

        fun durationMs(file: File, sampleRate: Int): Long {
            val dataBytes = (file.length() - HEADER_SIZE).coerceAtLeast(0)
            val oneSecond = sampleRate.toLong() * BYTES_PER_SAMPLE
            return if (oneSecond > 0) dataBytes * 1000L / oneSecond else 0L
        }
    }
}
