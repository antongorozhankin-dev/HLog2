package net.slvrprojects.hlog2.audio

/** Removes DC offset and very low frequency rumble (AC coupling). */
class DcBlocker(private val pole: Float = 0.995f) {
    private var x1 = 0f
    private var y1 = 0f

    fun process(x: Float): Float {
        val y = x - x1 + pole * y1
        x1 = x
        y1 = y
        return y
    }

    fun reset() {
        x1 = 0f
        y1 = 0f
    }
}

/**
 * Microphone conditioning chain for SSB speech.
 *
 * DC block -> 4th order band-pass 300..2700 Hz -> soft saturator.
 * Everything is deterministic (no AGC): what the model hears during training
 * is exactly what it hears in production.
 */
class MicChain(sampleRate: Int) {
    private val dc = DcBlocker()
    private val highPassA = Biquad.highPass(sampleRate, LOW_CUT_HZ)
    private val highPassB = Biquad.highPass(sampleRate, LOW_CUT_HZ)
    private val lowPassA = Biquad.lowPass(sampleRate, HIGH_CUT_HZ)
    private val lowPassB = Biquad.lowPass(sampleRate, HIGH_CUT_HZ)

    fun process(x: Float): Float {
        var y = dc.process(x)
        y = highPassA.process(y)
        y = highPassB.process(y)
        y = lowPassA.process(y)
        y = lowPassB.process(y)
        return softClip(y)
    }

    private fun softClip(x: Float): Float = x / kotlin.math.sqrt(1f + x * x)

    companion object {
        const val LOW_CUT_HZ = 300f
        const val HIGH_CUT_HZ = 2700f
    }
}
