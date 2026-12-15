package net.slvrprojects.hlog2.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Log-mel front-end that reproduces ``training/hlog2train/features.py``:
 * centred STFT (reflect padding), Hann window, power spectrum, triangular mel
 * bank 300–3000 Hz, ``log(x + 1e-6)`` and per-utterance mean/std normalisation.
 *
 * All parameters, the mel bank and the window are exported by
 * ``hlog2train export`` (``metadata.json``, ``mel_bank.bin``, ``window.bin``),
 * so the app does not hard-code any of them.
 */
class FeatureExtractor(
    private val sampleRate: Int,
    private val nFft: Int,
    private val hopLength: Int,
    private val winLength: Int,
    private val nMels: Int,
    private val melBank: FloatArray,
    private val window: FloatArray,
) {

    data class Features(
        /** Row-major ``[frames, nMels]`` normalised log-mel values. */
        val values: FloatArray,
        val frames: Int,
        val bins: Int,
    )

    private val pad = nFft / 2
    private val spectrumBins = nFft / 2 + 1
    private val windowOffset = (nFft - winLength) / 2
    private val fft = BluesteinReal(nFft)
    private val workRe = FloatArray(fft.size)
    private val workIm = FloatArray(fft.size)
    private val power = FloatArray(spectrumBins)

    init {
        require(nFft > 0 && hopLength > 0 && winLength in 1..nFft && nMels > 0)
        require(melBank.size == nMels * spectrumBins) {
            "mel_bank size ${melBank.size} != $nMels x $spectrumBins"
        }
        require(window.size == winLength) {
            "window size ${window.size} != $winLength"
        }
    }

    val framesPerSecond: Float
        get() = sampleRate.toFloat() / hopLength

    /**
     * Extracts features from post-DSP PCM16 samples.  Returns ``null`` when
     * the clip is too short for the model (no frames / reflect padding would
     * need samples beyond the clip).
     */
    fun extract(samples: ShortArray): Features? {
        val n = samples.size
        if (n <= pad) return null
        val frames = (n + 2 * pad - nFft) / hopLength + 1
        if (frames <= 0) return null

        val padded = FloatArray(n + 2 * pad)
        for (i in 0 until pad) {
            padded[i] = samples[pad - i] / 32768f
            padded[pad + n + i] = samples[n - 2 - i] / 32768f
        }
        for (i in 0 until n) {
            padded[pad + i] = samples[i] / 32768f
        }

        val values = FloatArray(frames * nMels)
        for (t in 0 until frames) {
            fft.realPower(
                padded,
                t * hopLength,
                windowOffset,
                window,
                workRe,
                workIm,
                power,
            )
            val frameBase = t * nMels
            for (m in 0 until nMels) {
                val bankBase = m * spectrumBins
                var sum = 0f
                for (f in 0 until spectrumBins) {
                    sum += melBank[bankBase + f] * power[f]
                }
                values[frameBase + m] = ln(sum + 1e-6f)
            }
        }

        val mean = FloatArray(nMels)
        val std = FloatArray(nMels)
        for (m in 0 until nMels) {
            var sum = 0.0
            for (t in 0 until frames) sum += values[t * nMels + m]
            val mu = sum / frames
            var squares = 0.0
            for (t in 0 until frames) {
                val diff = values[t * nMels + m] - mu
                squares += diff * diff
            }
            mean[m] = mu.toFloat()
            std[m] = sqrt(squares / frames).toFloat()
        }
        for (t in 0 until frames) {
            val frameBase = t * nMels
            for (m in 0 until nMels) {
                values[frameBase + m] =
                    (values[frameBase + m] - mean[m]) / (std[m] + 1e-5f)
            }
        }
        return Features(values, frames, nMels)
    }
}

/**
 * Real-input DFT of arbitrary length via Bluestein's algorithm: the complex
 * transform is reduced to a power-of-two convolution computed with radix-2 FFT.
 * The training pipeline uses ``n_fft = 400`` (not a power of two), and the
 * app must compute the same spectrum bin for bin.
 */
private class BluesteinReal(private val n: Int) {
    val size: Int
    private val chirpRe = FloatArray(n)
    private val chirpIm = FloatArray(n)
    private val kernelRe: FloatArray
    private val kernelIm: FloatArray
    private val twiddleRe: FloatArray
    private val twiddleIm: FloatArray

    init {
        var m = 1
        while (m < 2 * n - 1) m = m shl 1
        size = m
        twiddleRe = FloatArray(size / 2)
        twiddleIm = FloatArray(size / 2)
        for (k in 0 until size / 2) {
            val angle = 2.0 * PI * k / size
            twiddleRe[k] = cos(angle).toFloat()
            twiddleIm[k] = (-sin(angle)).toFloat()
        }
        val twoN = 2L * n
        for (k in 0 until n) {
            val reduced = ((k.toLong() * k) % twoN).toInt()
            val angle = -PI * reduced / n
            chirpRe[k] = cos(angle).toFloat()
            chirpIm[k] = sin(angle).toFloat()
        }
        val bRe = FloatArray(size)
        val bIm = FloatArray(size)
        bRe[0] = 1f
        for (k in 1 until n) {
            val cr = chirpRe[k]
            val ci = -chirpIm[k]
            bRe[k] = cr
            bIm[k] = ci
            bRe[size - k] = cr
            bIm[size - k] = ci
        }
        transform(bRe, bIm, inverse = false)
        kernelRe = bRe
        kernelIm = bIm
    }

    fun realPower(
        samples: FloatArray,
        frameStart: Int,
        windowOffset: Int,
        window: FloatArray,
        workRe: FloatArray,
        workIm: FloatArray,
        power: FloatArray,
    ) {
        java.util.Arrays.fill(workRe, 0f)
        java.util.Arrays.fill(workIm, 0f)
        for (j in window.indices) {
            val pos = windowOffset + j
            val value = samples[frameStart + pos] * window[j]
            workRe[pos] = value * chirpRe[pos]
            workIm[pos] = value * chirpIm[pos]
        }
        transform(workRe, workIm, inverse = false)
        for (i in 0 until size) {
            val ar = workRe[i]
            val ai = workIm[i]
            workRe[i] = ar * kernelRe[i] - ai * kernelIm[i]
            workIm[i] = ar * kernelIm[i] + ai * kernelRe[i]
        }
        transform(workRe, workIm, inverse = true)
        for (f in power.indices) {
            val cr = chirpRe[f]
            val ci = chirpIm[f]
            val xr = workRe[f] * cr - workIm[f] * ci
            val xi = workRe[f] * ci + workIm[f] * cr
            power[f] = xr * xr + xi * xi
        }
    }

    private fun transform(re: FloatArray, im: FloatArray, inverse: Boolean) {
        var j = 0
        for (i in 1 until size) {
            var bit = size shr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]
                re[i] = re[j]
                re[j] = tr
                val ti = im[i]
                im[i] = im[j]
                im[j] = ti
            }
        }
        var len = 2
        while (len <= size) {
            val half = len shr 1
            val step = size / len
            var i = 0
            while (i < size) {
                for (k in 0 until half) {
                    val t = k * step
                    val wr = twiddleRe[t]
                    val wi = if (inverse) -twiddleIm[t] else twiddleIm[t]
                    val a = i + k
                    val b = a + half
                    val xr = re[b] * wr - im[b] * wi
                    val xi = re[b] * wi + im[b] * wr
                    re[b] = re[a] - xr
                    im[b] = im[a] - xi
                    re[a] += xr
                    im[a] += xi
                }
                i += len
            }
            len = len shl 1
        }
        if (inverse) {
            val inv = 1f / size
            for (i in 0 until size) {
                re[i] *= inv
                im[i] *= inv
            }
        }
    }
}
