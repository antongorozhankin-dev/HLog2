package net.slvrprojects.hlog2.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckThrottleTest {

    @Test
    fun defaultIntervalIsTenMinutes() {
        assertEquals(10 * 60 * 1000L, UpdateCheckThrottle.DEFAULT_INTERVAL_MS)
    }

    @Test
    fun checksWhenNeverCheckedBefore() {
        assertTrue(UpdateCheckThrottle.shouldCheck(lastCheckAtMs = 0L, nowMs = 1_000L))
    }

    @Test
    fun skipsChecksWithinInterval() {
        val last = 1_000_000L
        val interval = UpdateCheckThrottle.DEFAULT_INTERVAL_MS
        assertFalse(UpdateCheckThrottle.shouldCheck(last, last + 1L))
        assertFalse(UpdateCheckThrottle.shouldCheck(last, last + interval - 1L))
    }

    @Test
    fun checksAtAndAfterInterval() {
        val last = 1_000_000L
        val interval = UpdateCheckThrottle.DEFAULT_INTERVAL_MS
        assertTrue(UpdateCheckThrottle.shouldCheck(last, last + interval))
        assertTrue(UpdateCheckThrottle.shouldCheck(last, last + interval + 1L))
    }

    @Test
    fun checksWhenClockMovedBackwards() {
        assertTrue(UpdateCheckThrottle.shouldCheck(lastCheckAtMs = 1_000_000L, nowMs = 500_000L))
    }

    @Test
    fun customIntervalIsRespected() {
        val last = 1_000L
        assertFalse(UpdateCheckThrottle.shouldCheck(last, last + 999L, intervalMs = 1_000L))
        assertTrue(UpdateCheckThrottle.shouldCheck(last, last + 1_000L, intervalMs = 1_000L))
    }
}
