package net.slvrprojects.hlog2.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

class MicChainTest {

    private val sampleRate = 16000

    private fun gainAt(freq: Double, useChain: Boolean = true): Double {
        val chain = MicChain(sampleRate)
        val total = 16000
        val skip = 4000
        var inSquares = 0.0
        var outSquares = 0.0
        var outCount = 0
        for (i in 0 until total) {
            val value = (0.3 * sin(2.0 * PI * freq * i / sampleRate)).toFloat()
            val out = if (useChain) chain.process(value) else value
            if (i >= skip) {
                inSquares += value.toDouble() * value
                outSquares += out.toDouble() * out
                outCount++
            }
        }
        val inRms = sqrt(inSquares / outCount)
        val outRms = sqrt(outSquares / outCount)
        return outRms / inRms
    }

    @Test
    fun passesSpeechBandWithoutChange() {
        val gain = gainAt(1000.0)
        val gainDb = 20 * kotlin.math.log10(gain)
        assertTrue("gain at 1 kHz should be close to 0 dB but was $gainDb dB", kotlin.math.abs(gainDb) < 1.5)
    }

    @Test
    fun rejectsLowFrequencies() {
        assertTrue("100 Hz must be attenuated", gainAt(100.0) < 0.1)
    }

    @Test
    fun rejectsHighFrequencies() {
        assertTrue("6 kHz must be attenuated", gainAt(6000.0) < 0.1)
    }

    @Test
    fun outputIsBoundedBySoftClip() {
        val chain = MicChain(sampleRate)
        var max = 0f
        repeat(2000) {
            val out = chain.process(1f)
            if (kotlin.math.abs(out) > max) max = kotlin.math.abs(out)
        }
        assertTrue("saturator must keep output below 1.0", max <= 1.0f)
    }

    @Test
    fun dcOffsetIsRemoved() {
        val chain = MicChain(sampleRate)
        var last = 0f
        repeat(8000) { last = chain.process(0.5f) }
        assertTrue("DC must be blocked, last=$last", kotlin.math.abs(last) < 0.01f)
    }

    @Test
    fun silenceStaysSilent() {
        val chain = MicChain(sampleRate)
        repeat(1000) { assertEquals(0f, chain.process(0f), 1e-6f) }
    }
}
