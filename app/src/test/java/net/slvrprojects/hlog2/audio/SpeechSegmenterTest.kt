package net.slvrprojects.hlog2.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechSegmenterTest {

    private val frameSize = 320

    private fun frame(marker: Int): ShortArray =
        ShortArray(frameSize) { marker.toShort() }

    @Test
    fun cutsSpeechWithPreRollAndTail() {
        val segmenter = SpeechSegmenter()
        var startUtc = 1_000L
        var result: SpeechSegmenter.Segment? = null
        var frameIndex = 0

        fun feed(levelDb: Float) {
            val timestamp = startUtc + frameIndex * 20L
            val produced = segmenter.onFrame(frame(frameIndex), frameSize, levelDb, timestamp)
            if (produced != null) result = produced
            frameIndex++
        }

        repeat(30) { feed(-60f) }
        repeat(20) { feed(-20f) }
        repeat(60) { feed(-60f) }

        val segment = result
        assertNotNull("speech segment must be emitted after hangover", segment)
        segment!!
        // Calibration takes the first 25 frames; speech triggers on its 3rd
        // frame (32), 600 ms pre-roll keeps 30 frames from frame 3, speech
        // ends at frame 49 and 600 ms (30 frames) of trailing silence are kept.
        assertEquals(77L * 20L, segment.durationMs)
        assertEquals(77 * frameSize, segment.samples.size)
        assertEquals(startUtc + 3L * 20L, segment.startUtcMs)
    }

    @Test
    fun calibratesFloorAfterDigitalSilence() {
        val segmenter = SpeechSegmenter()
        var produced: SpeechSegmenter.Segment? = null
        var index = 0
        fun feed(levelDb: Float) {
            val segment = segmenter.onFrame(frame(index), frameSize, levelDb, index * 20L)
            if (segment != null) produced = segment
            index++
        }
        // Phone recordings start with digital silence then real ambient noise
        // around -64 dB; this used to keep the floor near -100 dB and treat the
        // whole recording as one endless voiced segment.
        repeat(5) { feed(-120f) }
        repeat(50) { feed(-63f) }
        repeat(200) { feed(-30f) }
        repeat(80) { feed(-63f) }
        val segment = produced
        assertNotNull("speech after ambient noise must be emitted", segment)
        assertTrue(requireNotNull(segment).durationMs in 4_000L..5_500L)
    }

    @Test
    fun flushReturnsOpenSegmentOnStop() {
        val segmenter = SpeechSegmenter()
        var index = 0
        fun feed(levelDb: Float) {
            segmenter.onFrame(frame(index), frameSize, levelDb, index * 20L)
            index++
        }
        repeat(30) { feed(-60f) }
        repeat(15) { feed(-20f) }
        val segment = segmenter.flush()
        assertNotNull("pending speech must be flushed when capture stops", segment)
        assertTrue(segment!!.durationMs >= 300L)
        assertNull(segmenter.flush())
    }

    @Test
    fun ignoresShortBlip() {
        val segmenter = SpeechSegmenter()
        var produced: SpeechSegmenter.Segment? = null
        var index = 0
        fun feed(levelDb: Float) {
            val timestamp = index * 20L
            val segment = segmenter.onFrame(frame(index), frameSize, levelDb, timestamp)
            if (segment != null) produced = segment
            index++
        }
        repeat(20) { feed(-60f) }
        repeat(3) { feed(-20f) }
        repeat(70) { feed(-60f) }
        assertNull("blip shorter than minVoicedMs must be dropped", produced)
    }

    @Test
    fun cutsLongSpeechAtMaxDuration() {
        val segmenter = SpeechSegmenter(maxDurationMs = 2_000)
        var produced: SpeechSegmenter.Segment? = null
        var index = 0
        repeat(10) {
            segmenter.onFrame(frame(index), frameSize, -60f, index * 20L)
            index++
        }
        while (index < 200 && produced == null) {
            produced = segmenter.onFrame(frame(index), frameSize, -20f, index * 20L)
            index++
        }
        assertTrue(produced != null)
        assertTrue(produced!!.durationMs <= 2_200L)
        assertEquals(2_000L, produced!!.durationMs)
    }
}
