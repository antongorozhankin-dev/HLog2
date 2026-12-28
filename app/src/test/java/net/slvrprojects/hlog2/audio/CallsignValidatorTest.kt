package net.slvrprojects.hlog2.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallsignValidatorTest {

    @Test
    fun acceptsRegularAndPortableCallsigns() {
        assertEquals("R2ZIH", CallsignValidator.normalizeCallsign(" r2 zih "))
        assertEquals("RZ1AL/P", CallsignValidator.normalizeCallsign("RZ1AL/P"))
        assertEquals("UA1ACO/1", CallsignValidator.normalizeCallsign("ua1aco/1"))
        assertEquals("R2ZBJ/QRP/P", CallsignValidator.normalizeCallsign("R2ZBJ/QRP/P"))
        assertEquals("A0B", CallsignValidator.normalizeCallsign("A0B"))
    }

    @Test
    fun rejectsArbitraryTextAndProfanity() {
        for (bad in listOf(
            "",
            "хуй",
            "HUI",
            "H1UI",
            "R2XYU",
            "привет",
            "hello",
            "R2/3",
            "R2@ZIH",
            "R2ZIH?",
            "UA3ABC/P/M/QRP",
        )) {
            assertNull(bad, CallsignValidator.normalizeCallsign(bad))
            assertFalse(bad, CallsignValidator.isValidCallsign(bad))
        }
    }

    @Test
    fun detectsProfanityInAnyScript() {
        assertTrue(CallsignValidator.isOffensive("хуй"))
        assertTrue(CallsignValidator.isOffensive("H1UI"))
        assertFalse(CallsignValidator.isOffensive("R2ZIH"))
    }

    @Test
    fun rejectsInvalidLabelInputLocally() {
        for (bad in listOf(
            "хуй",
            "H1UI",
            "hello",
            "R2ZIH, hello",
            "R2@ZIH",
            "R2ZIH, UA3ABC, UT7FA, UR5FT, R1AN",
        )) {
            assertTrue(bad, CallsignValidator.hasInvalidLabelInput(bad))
        }
        for (good in listOf(
            "R2ZIH",
            "r2zih",
            "R2ZIH, UA3ABC/P",
            "Роман два Зинаида Иван Харитон",
            "Роман два Зинаида Иван Харитон, UA3ABC",
            "Romeo Two Zulu India Hotel",
        )) {
            assertFalse(good, CallsignValidator.hasInvalidLabelInput(good))
        }
    }
}
