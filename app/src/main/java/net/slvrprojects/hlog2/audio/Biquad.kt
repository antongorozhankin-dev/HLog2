package net.slvrprojects.hlog2.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Biquad section in Direct Form I.
 *
 * Coefficients are normalised by a0 on construction, so every instance is
 * ready to use. Use [lowPass] / [highPass] / [bandPass] factories.
 */
class Biquad(
    private val b0: Float,
    private val b1: Float,
    private val b2: Float,
    private val a1: Float,
    private val a2: Float,
) {
    private var x1 = 0f
    private var x2 = 0f
    private var y1 = 0f
    private var y2 = 0f

    fun process(x: Float): Float {
        val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
        x2 = x1
        x1 = x
        y2 = y1
        y1 = y
        return y
    }

    fun reset() {
        x1 = 0f
        x2 = 0f
        y1 = 0f
        y2 = 0f
    }

    companion object {
        private const val Q_BUTTERWORTH = 0.70710678f

        fun lowPass(sampleRate: Int, freq: Float, q: Float = Q_BUTTERWORTH): Biquad =
            design(sampleRate, freq, q, Kind.LOW_PASS)

        fun highPass(sampleRate: Int, freq: Float, q: Float = Q_BUTTERWORTH): Biquad =
            design(sampleRate, freq, q, Kind.HIGH_PASS)

        /** Constant 0 dB peak gain band-pass. */
        fun bandPass(sampleRate: Int, freq: Float, q: Float = Q_BUTTERWORTH): Biquad =
            design(sampleRate, freq, q, Kind.BAND_PASS)

        private enum class Kind { LOW_PASS, HIGH_PASS, BAND_PASS }

        private fun design(sampleRate: Int, freq: Float, q: Float, kind: Kind): Biquad {
            val w0 = 2.0 * PI * freq / sampleRate
            val cosW = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha
            return when (kind) {
                Kind.LOW_PASS -> Biquad(
                    (((1.0 - cosW) / 2.0) / a0).toFloat(),
                    ((1.0 - cosW) / a0).toFloat(),
                    (((1.0 - cosW) / 2.0) / a0).toFloat(),
                    ((-2.0 * cosW) / a0).toFloat(),
                    ((1.0 - alpha) / a0).toFloat(),
                )
                Kind.HIGH_PASS -> Biquad(
                    (((1.0 + cosW) / 2.0) / a0).toFloat(),
                    (-(1.0 + cosW) / a0).toFloat(),
                    (((1.0 + cosW) / 2.0) / a0).toFloat(),
                    ((-2.0 * cosW) / a0).toFloat(),
                    ((1.0 - alpha) / a0).toFloat(),
                )
                Kind.BAND_PASS -> Biquad(
                    (alpha / a0).toFloat(),
                    0f,
                    (-alpha / a0).toFloat(),
                    ((-2.0 * cosW) / a0).toFloat(),
                    ((1.0 - alpha) / a0).toFloat(),
                )
            }
        }
    }
}
