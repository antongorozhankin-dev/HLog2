package net.slvrprojects.hlog2.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallsignParserTest {

    @Test
    fun acceptsValidCallsigns() {
        assertTrue(CallsignParser.isValid("R2ZIH"))
        assertTrue(CallsignParser.isValid("UT7FA"))
        assertTrue(CallsignParser.isValid("UA1ACO/1"))
        assertTrue(CallsignParser.isValid("RZ1AL/P"))
        assertEquals(listOf("R2ZIH"), CallsignParser.parse("R2ZIH"))
        assertEquals(listOf("R1IH"), CallsignParser.parse("R1IH"))
    }

    @Test
    fun rejectsNoiseFragments() {
        assertFalse(CallsignParser.isValid("U"))
        assertFalse(CallsignParser.isValid("UA"))
        assertFalse(CallsignParser.isValid("A1A"))
        assertFalse(CallsignParser.isValid("UFF"))
        assertEquals(emptyList<String>(), CallsignParser.parse("U"))
        assertEquals(emptyList<String>(), CallsignParser.parse("R"))
        assertEquals(emptyList<String>(), CallsignParser.parse("UA"))
        assertEquals(emptyList<String>(), CallsignParser.parse("A1A"))
        assertEquals(emptyList<String>(), CallsignParser.parse("123456"))
    }

    @Test
    fun extractsCallsignFromExtraLetters() {
        assertEquals(listOf("UT7FA"), CallsignParser.parse("UUT7FA"))
        assertEquals(listOf("UR5FN"), CallsignParser.parse("JUR5FN"))
    }

    @Test
    fun collapsesRepeatedTransmission() {
        assertEquals(listOf("UR5FT"), CallsignParser.parse("UR5FTUR5FT"))
        assertEquals(listOf("UB1WBT"), CallsignParser.parse("UB1WBTUB1WBT"))
    }

    @Test
    fun splitsConcatenatedCallsigns() {
        assertEquals(
            listOf("UR5FI", "UR5FBU"),
            CallsignParser.parse("UR5FIUR5FBU"),
        )
        assertEquals(
            listOf("R2ZIH", "R2ZJT"),
            CallsignParser.parse("R2ZIHR2ZJT"),
        )
        assertEquals(
            listOf("UT7FA", "UR5FRG"),
            CallsignParser.parse("UT7FAUR5FRG"),
        )
        assertEquals(
            listOf("R2ZJT", "R2ZIH"),
            CallsignParser.parse("R2ZJTR2ZIH"),
        )
        assertEquals(listOf("R2ZJT"), CallsignParser.parse("R2ZJT"))
        assertTrue(CallsignParser.isValid("R2ZJT"))
    }

    @Test
    fun collapsesStutteredJFromSlowPhoneticSpelling() {
        assertEquals(listOf("R2ZJT"), CallsignParser.parse("R2ZJJT"))
        assertEquals(
            listOf("R2ZIH", "R2ZJT"),
            CallsignParser.parse("R2ZIHR2ZJJT"),
        )
        assertEquals(listOf("R2ZJT"), CallsignParser.parse("R2ZJJJT"))
    }

    @Test
    fun ignoresSpacesAndNonTokens() {
        assertEquals(listOf("RA1ALH"), CallsignParser.parse(" ra1alh "))
        assertEquals(listOf("RV1AQ"), CallsignParser.parse("R-V1AQ"))
    }
}
