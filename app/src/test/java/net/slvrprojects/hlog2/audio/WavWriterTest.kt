package net.slvrprojects.hlog2.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WavWriterTest {

    private val sampleRate = 16000

    @Test
    fun writesValidHeaderAndSamples() {
        val file = File.createTempFile("hlog2", ".wav")
        try {
            val samples = ShortArray(sampleRate / 10) { (it % 1000).toShort() }
            WavWriter.writeFile(file, samples, sampleRate)

            assertEquals(WavWriter.HEADER_SIZE + samples.size * 2, file.length())

            val bytes = file.readBytes()
            assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
            assertEquals("WAVE", String(bytes, 8, 4, Charsets.US_ASCII))
            assertEquals("fmt ", String(bytes, 12, 4, Charsets.US_ASCII))
            assertEquals("data", String(bytes, 36, 4, Charsets.US_ASCII))

            val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(1, header.getShort(20).toInt())          // PCM
            assertEquals(1, header.getShort(22).toInt())          // mono
            assertEquals(sampleRate, header.getInt(24))           // sample rate
            assertEquals(sampleRate * 2, header.getInt(28))       // byte rate
            assertEquals(16, header.getShort(34).toInt())         // bits per sample
            assertEquals(samples.size * 2, header.getInt(40))     // data size
            assertEquals(samples.size * 2 + 36, header.getInt(4)) // RIFF size

            val firstSample = header.getShort(44)
            assertEquals(samples[0], firstSample)
        } finally {
            file.delete()
        }
    }

    @Test
    fun durationMatchesContent() {
        val file = File.createTempFile("hlog2", ".wav")
        try {
            WavWriter.writeFile(file, ShortArray(sampleRate) { 1 }, sampleRate)
            assertEquals(1000L, WavWriter.durationMs(file, sampleRate))
        } finally {
            file.delete()
        }
    }

    @Test
    fun flushHeaderMakesPartPlayableBeforeClose() {
        val file = File.createTempFile("hlog2", ".wav")
        try {
            val writer = WavWriter(file, sampleRate)
            writer.write(ShortArray(320) { 7 })
            writer.flushHeader()

            val bytes = file.readBytes()
            val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(320 * 2, header.getInt(40))
            assertEquals(320 * 2 + 36, header.getInt(4))
            assertEquals(WavWriter.HEADER_SIZE + 640, file.length())

            writer.write(ShortArray(320) { 8 })
            writer.close()
            assertEquals(WavWriter.HEADER_SIZE + 1280, file.length())
        } finally {
            file.delete()
        }
    }

    @Test
    fun streamingWritePatchesHeaderOnClose() {
        val file = File.createTempFile("hlog2", ".wav")
        try {
            val writer = WavWriter(file, sampleRate)
            writer.write(ShortArray(100) { 5 })
            writer.write(ShortArray(100) { 6 })
            writer.close()

            assertEquals(WavWriter.HEADER_SIZE + 400, file.length())
            assertTrue(WavWriter.durationMs(file, sampleRate) >= 12)
        } finally {
            file.delete()
        }
    }
}
