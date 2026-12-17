package net.slvrprojects.hlog2.core

import net.slvrprojects.hlog2.audio.WavWriter
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Locale

class SampleLanguageTest {

    @Test
    fun derivesLanguageFromLocale() {
        assertEquals("ru", SampleStore.languageTag(Locale.forLanguageTag("ru-RU")))
        assertEquals("en", SampleStore.languageTag(Locale.forLanguageTag("en-US")))
        assertEquals("ru", SampleStore.languageTag(Locale.forLanguageTag("de-DE")))
    }

    @Test
    fun readsLanguageFromSidecar() {
        val dir = Files.createTempDirectory("hlog2-language-test").toFile()
        try {
            val wav = File(dir, "s_20261215T090000Z_r_1000ms_pixel.wav")
            WavWriter.writeFile(wav, ShortArray(16000) { 1 }, 16000)
            File(dir, wav.nameWithoutExtension + ".json").writeText(
                """{"language":"en"}""",
                Charsets.UTF_8,
            )
            assertEquals("en", SampleStore.languageForFile(wav))
        } finally {
            dir.deleteRecursively()
        }
    }
}
