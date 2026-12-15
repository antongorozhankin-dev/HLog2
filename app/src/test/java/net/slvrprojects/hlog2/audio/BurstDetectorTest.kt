package net.slvrprojects.hlog2.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BurstDetectorTest {

    private val detector = BurstDetector(frameMs = 20)

    private fun feed(levels: List<Float>, startMs: Long = 1_000L): List<BurstDetector.Burst> {
        val bursts = mutableListOf<BurstDetector.Burst>()
        levels.forEachIndexed { index, level ->
            detector.onLevel(level, startMs + index * 20L)?.let { bursts += it }
        }
        return bursts
    }

    @Test
    fun detectsSingleBurst() {
        val levels = List(50) { -80f } + List(25) { -50f } + List(40) { -80f }
        val bursts = feed(levels)

        assertEquals(1, bursts.size)
        val burst = bursts.first()
        assertEquals(1_000L + 50 * 20L, burst.startUtcMs)
        assertEquals(480L, burst.durationMs)
        assertEquals(-50f, burst.peakDb, 0.01f)
    }

    @Test
    fun ignoresShortClicks() {
        val levels = List(50) { -80f } + List(5) { -45f } + List(50) { -80f }
        assertTrue(feed(levels).isEmpty())
    }

    @Test
    fun ignoresSteadyNoise() {
        val levels = List(300) { -80f }
        assertTrue(feed(levels).isEmpty())
    }

    @Test
    fun splitsTwoBurstsWithPause() {
        val levels = List(40) { -80f } +
            List(25) { -50f } +
            List(40) { -80f } +
            List(25) { -50f } +
            List(40) { -80f }
        val bursts = feed(levels)
        assertEquals(2, bursts.size)
        assertTrue(bursts[1].startUtcMs > bursts[0].endUtcMs)
    }

    @Test
    fun noiseFloorFollowsSilence() {
        feed(List(200) { -90f })
        assertEquals(-90f, detector.noiseFloorDb, 5f)

        feed(List(200) { -60f })
        assertTrue(detector.noiseFloorDb < -70f)
    }

    @Test
    fun burstIsSplitWhenTooLong() {
        val levels = List(30) { -80f } + List(600) { -50f } + List(20) { -80f }
        val bursts = feed(levels)
        assertNotNull(bursts.firstOrNull())
        assertTrue(bursts.all { it.durationMs <= 8_000 + 20 })
    }

    @Test
    fun silenceProducesNothing() {
        assertNull(BurstDetector().onLevel(-120f, 0L))
    }
}
