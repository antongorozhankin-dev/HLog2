package net.slvrprojects.hlog2.core

import net.slvrprojects.hlog2.audio.WavWriter
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Continuous recorder.
 *
 * Writes every captured frame from [start] to [stop]. Audio is split into
 * parts of [chunkMs] so long sessions stay easy to send around; nothing is
 * dropped between parts.
 *
 * File I/O happens on a dedicated thread: the audio thread only copies frames
 * into a bounded queue.
 */
class SessionRecorder(
    private val dir: File,
    private val sampleRate: Int,
    private val deviceSlug: String,
    private val chunkMs: Int = DEFAULT_CHUNK_MS,
    private val onPartClosed: (Part) -> Unit = {},
) {

    data class Part(
        val file: File,
        val startUtcMs: Long,
        val durationMs: Long,
    )

    private val queue = ArrayBlockingQueue<ShortArray>(QUEUE_FRAMES)
    private var thread: Thread? = null

    @Volatile
    private var running = false

    private var sessionStartUtcMs = 0L
    private var writtenSamples = 0L

    private var writer: WavWriter? = null
    private var currentFile: File? = null
    private var partStartUtcMs = 0L
    private var pendingPartStartUtcMs = 0L
    private var partSamples = 0
    private var samplesSinceHeaderFlush = 0

    @Volatile
    var droppedSamples: Long = 0L
        private set

    private val chunkSamples: Int =
        (sampleRate.toLong() * chunkMs / 1000L).toInt().coerceAtLeast(1)

    fun start(startUtcMs: Long) {
        if (running) return
        dir.mkdirs()
        sessionStartUtcMs = startUtcMs
        writtenSamples = 0L
        droppedSamples = 0L
        // The first file is created on the first frame, so a session that is
        // stopped immediately leaves no empty WAV on disk.
        pendingPartStartUtcMs = startUtcMs
        running = true
        thread = Thread(::loop, "hlog2-writer").apply { start() }
    }

    /** Called from the audio thread; must stay cheap and never block. */
    fun enqueue(pcm: ShortArray, length: Int = pcm.size) {
        if (!running || length <= 0) return
        val copy = pcm.copyOf(length)
        if (!queue.offer(copy)) {
            droppedSamples += length
        }
    }

    fun stop() {
        if (!running) return
        running = false
        val writerThread = thread
        thread = null
        writerThread?.join(STOP_TIMEOUT_MS)
        if (writerThread?.isAlive == true) {
            // Storage is hung. Let the writer thread drain and close the part
            // itself; racing it here could corrupt the file.
            return
        }
        queue.clear()
        closePart()
    }

    private fun loop() {
        while (running || queue.isNotEmpty()) {
            val chunk = try {
                queue.poll(50, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                null
            } ?: continue
            try {
                writeChunk(chunk)
            } catch (_: Throwable) {
                // never let a storage hiccup kill the writer thread
            }
        }
        closePart()
    }

    private fun writeChunk(pcm: ShortArray) {
        var offset = 0
        while (offset < pcm.size) {
            if (writer == null) {
                openPart(pendingPartStartUtcMs)
            }
            val space = chunkSamples - partSamples
            if (space <= 0) {
                closePart()
                continue
            }
            val take = minOf(space, pcm.size - offset)
            writer?.write(pcm, offset, take)
            partSamples += take
            writtenSamples += take
            offset += take
            samplesSinceHeaderFlush += take
            if (samplesSinceHeaderFlush >= sampleRate * HEADER_FLUSH_SECONDS) {
                writer?.flushHeader()
                samplesSinceHeaderFlush = 0
            }
            if (partSamples >= chunkSamples) {
                closePart()
            }
        }
    }

    private fun openPart(startUtcMs: Long) {
        partStartUtcMs = startUtcMs
        partSamples = 0
        samplesSinceHeaderFlush = 0
        val stamp = SampleNaming.formatStamp(startUtcMs)
        var suffix = 0
        var file: File
        do {
            file = File(dir, SampleNaming.buildFileName(stamp, KIND_TAG, 0, deviceSlug, suffix))
            suffix++
        } while (file.exists())
        currentFile = file
        writer = WavWriter(file, sampleRate)
    }

    private fun closePart() {
        val writer = this.writer ?: return
        val file = currentFile
        val samples = partSamples
        val startUtc = partStartUtcMs

        try {
            writer.close()
        } catch (_: Throwable) {
            // truncated part is still better than a crash
        }
        this.writer = null
        currentFile = null
        partSamples = 0
        pendingPartStartUtcMs = sessionStartUtcMs + writtenSamples * 1000L / sampleRate

        if (file == null || samples <= 0) {
            file?.delete()
            return
        }
        val durationMs = samples * 1000L / sampleRate
        val finalFile = renameToFinal(file, startUtc, durationMs)
        try {
            onPartClosed(Part(finalFile, startUtc, durationMs))
        } catch (_: Throwable) {
            // metadata problems must not stop recording
        }
    }

    private fun renameToFinal(file: File, startUtcMs: Long, durationMs: Long): File {
        val stamp = SampleNaming.formatStamp(startUtcMs)
        var suffix = 0
        while (suffix < MAX_RENAME_ATTEMPTS) {
            val candidate = File(dir, SampleNaming.buildFileName(stamp, KIND_TAG, durationMs, deviceSlug, suffix))
            if (candidate == file) return file
            if (!candidate.exists()) {
                return if (file.renameTo(candidate)) candidate else file
            }
            suffix++
        }
        return file
    }

    companion object {
        const val KIND_TAG = "r"
        const val DEFAULT_CHUNK_MS = 5 * 60 * 1000

        private const val QUEUE_FRAMES = 512
        private const val HEADER_FLUSH_SECONDS = 1
        private const val STOP_TIMEOUT_MS = 5_000L
        private const val MAX_RENAME_ATTEMPTS = 1_000
    }
}
