package net.slvrprojects.hlog2.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SampleNamingTest {

    @Test
    fun buildsCanonicalName() {
        assertEquals(
            "s_20261213T142955Z_a_2150ms_RedmiNote12.wav",
            SampleNaming.buildFileName("20261213T142955Z", "a", 2150, "RedmiNote12"),
        )
    }

    @Test
    fun appendsCollisionSuffix() {
        assertEquals(
            "s_20261213T142955Z_m_5000ms_Pixel6a_3.wav",
            SampleNaming.buildFileName("20261213T142955Z", "m", 5000, "Pixel6a", suffix = 3),
        )
    }

    @Test
    fun parsesKindAndStamp() {
        val name = "s_20261213T142955Z_m_5000ms_Pixel6a_3.wav"
        assertEquals("m", SampleNaming.kindTag(name))
        assertEquals("20261213T142955Z", SampleNaming.stamp(name))
    }

    @Test
    fun parsesAutoKind() {
        assertEquals("a", SampleNaming.kindTag("s_20261213T142955Z_a_2150ms_RedmiNote12.wav"))
    }

    @Test
    fun ignoresForeignNames() {
        assertNull(SampleNaming.kindTag("voice_note.wav"))
        assertNull(SampleNaming.stamp("voice_note.wav"))
    }

    @Test
    fun deviceSlugNeverBreaksParsing() {
        val name = SampleNaming.buildFileName("20261213T142955Z", "a", 900, "SMG991B")
        assertEquals("a", SampleNaming.kindTag(name))
        assertEquals("20261213T142955Z", SampleNaming.stamp(name))
    }

    @Test
    fun deviceSlugIsSanitised() {
        assertEquals("RedmiNote12", SampleNaming.deviceSlug("Redmi Note 12"))
        assertEquals("device", SampleNaming.deviceSlug("???"))
        assertEquals("SMG991B", SampleNaming.deviceSlug("SM-G991B"))
    }

    @Test
    fun stampRoundTrip() {
        val ms = 1_765_633_200_000L
        val stamp = SampleNaming.formatStamp(ms)
        assertEquals("20251213T134000Z", stamp)
        assertEquals(ms, SampleNaming.parseStamp(stamp))
    }
}
