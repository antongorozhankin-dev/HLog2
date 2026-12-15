package net.slvrprojects.hlog2.core

import net.slvrprojects.hlog2.audio.WavWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SessionRecorderTest {

    private val sampleRate = 16000
    private val frame = 320

    private fun tempDir(): File = Files.createTempDirectory("hlog2-test").toFile()

    @Test
    fun writesEverythingFromStartToStop() {
        val dir = tempDir()
        try {
            val parts = mutableListOf<SessionRecorder.Part>()
            val start = 1_700_000_000_000L
            val recorder = SessionRecorder(dir, sampleRate, "TestDevice") { parts += it }

            recorder.start(start)
            repeat(50) { recorder.enqueue(ShortArray(frame)) }
            recorder.stop()

            assertEquals(1, parts.size)
            val part = parts.single()
            assertEquals(start, part.startUtcMs)
            assertEquals(1000L, part.durationMs)
            assertTrue(part.file.exists())
            assertEquals(WavWriter.HEADER_SIZE + 16000L * 2, part.file.length())
            assertEquals(1000L, WavWriter.durationMs(part.file, sampleRate))
            assertTrue(part.file.name.contains("_1000ms_"))
            assertEquals(SessionRecorder.KIND_TAG, SampleNaming.kindTag(part.file.name))
            assertEquals(0L, recorder.droppedSamples)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun splitsIntoPartsWithoutGaps() {
        val dir = tempDir()
        try {
            val parts = mutableListOf<SessionRecorder.Part>()
            val start = 1_700_000_000_000L
            val recorder = SessionRecorder(
                dir = dir,
                sampleRate = sampleRate,
                deviceSlug = "TestDevice",
                chunkMs = 100,
                onPartClosed = { parts += it },
            )

            recorder.start(start)
            repeat(10) { recorder.enqueue(ShortArray(frame)) }
            recorder.stop()

            assertEquals(2, parts.size)
            assertEquals(100L, parts[0].durationMs)
            assertEquals(100L, parts[1].durationMs)
            assertEquals(start, parts[0].startUtcMs)
            assertEquals(start + 100L, parts[1].startUtcMs)
            assertEquals(200L, parts.sumOf { it.durationMs })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun emptySessionCreatesNoFiles() {
        val dir = tempDir()
        try {
            val parts = mutableListOf<SessionRecorder.Part>()
            val recorder = SessionRecorder(dir, sampleRate, "TestDevice") { parts += it }
            recorder.start(1_700_000_000_000L)
            recorder.stop()

            assertTrue(parts.isEmpty())
            assertTrue(dir.listFiles().isNullOrEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun partNamesStayUnique() {
        val dir = tempDir()
        try {
            val start = 1_700_000_000_000L
            val first = mutableListOf<SessionRecorder.Part>()
            val second = mutableListOf<SessionRecorder.Part>()

            val a = SessionRecorder(dir, sampleRate, "TestDevice") { first += it }
            a.start(start)
            repeat(10) { a.enqueue(ShortArray(frame)) }
            a.stop()

            val b = SessionRecorder(dir, sampleRate, "TestDevice") { second += it }
            b.start(start)
            repeat(10) { b.enqueue(ShortArray(frame)) }
            b.stop()

            assertEquals(1, first.size)
            assertEquals(1, second.size)
            assertTrue(first[0].file.name != second[0].file.name)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun keepsAllFramesUnderLoad() {
        val dir = tempDir()
        try {
            val parts = mutableListOf<SessionRecorder.Part>()
            val recorder = SessionRecorder(dir, sampleRate, "TestDevice") { parts += it }
            recorder.start(1_700_000_000_000L)
            repeat(400) { recorder.enqueue(ShortArray(frame)) }
            recorder.stop()

            assertEquals(400L * frame * 1000L / sampleRate, parts.sumOf { it.durationMs })
            assertEquals(0L, recorder.droppedSamples)
        } finally {
            dir.deleteRecursively()
        }
    }
}
