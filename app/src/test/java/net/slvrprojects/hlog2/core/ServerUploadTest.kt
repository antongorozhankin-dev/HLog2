package net.slvrprojects.hlog2.core

import net.slvrprojects.hlog2.audio.WavWriter
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ServerUploadTest {

    private fun tempDir(): File = Files.createTempDirectory("hlog2-upload-test").toFile()

    @Test
    fun acceptsWavFromAppWriter() {
        val dir = tempDir()
        try {
            val file = File(dir, "s_20261215T090000Z_r_1000ms_pixel.wav")
            WavWriter.writeFile(file, ShortArray(16000) { 1 }, 16000)
            assertTrue(ServerUpload.isWavFileName(file.name))
            assertNull(ServerUpload.validateWavFile(file))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun rejectsNonWavNamesAndPaths() {
        assertFalse(ServerUpload.isWavFileName("notes.txt"))
        assertFalse(ServerUpload.isWavFileName("sound.wav/../evil.wav"))
        assertFalse(ServerUpload.isWavFileName("../evil.wav"))
        assertFalse(ServerUpload.isWavFileName(".hidden.wav"))
        assertFalse(ServerUpload.isWavFileName("bad\\name.wav"))
        assertFalse(ServerUpload.isWavFileName("bad\u0000name.wav"))
        assertFalse(ServerUpload.isWavFileName(".wav"))
    }

    @Test
    fun rejectsFakeWavContent() {
        val dir = tempDir()
        try {
            val file = File(dir, "fake.wav")
            file.writeText("hello, not a wav")
            assertNotNull(ServerUpload.validateWavFile(file))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun rejectsTruncatedWav() {
        val dir = tempDir()
        try {
            val file = File(dir, "short.wav")
            file.writeBytes("RIFF".toByteArray())
            assertNotNull(ServerUpload.validateWavFile(file))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun rejectsWrongSampleRateOrChannels() {
        val dir = tempDir()
        try {
            val file = File(dir, "s_20261215T090000Z_r_1000ms_pixel.wav")
            WavWriter.writeFile(file, ShortArray(8000) { 1 }, 8000)
            assertNotNull(ServerUpload.validateWavFile(file))
        } finally {
            dir.deleteRecursively()
        }
    }
}
