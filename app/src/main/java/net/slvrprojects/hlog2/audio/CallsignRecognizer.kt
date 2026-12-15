package net.slvrprojects.hlog2.audio

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Collections
import kotlin.math.exp

/**
 * On-device callsign recognizer.
 *
 * Loads the float32 Conformer-CTC model and the exported feature tables from
 * ``assets/model`` and reproduces the training pipeline: log-mel features,
 * ONNX inference and CTC greedy decoding.  The recognizer is used from a single
 * background inference thread; callers must not call [recognize] concurrently.
 */
class CallsignRecognizer(context: Context) : AutoCloseable {

    data class Group(
        val text: String,
        /** Mean probability of the emitted token frames. */
        val confidence: Float,
        /** Offset of the first emitted token from the start of the segment. */
        val startOffsetMs: Long,
    )

    private val environment: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val tokens: List<String>
    private val blankId: Int
    private val subsampling: Int
    private val hopLength: Int
    private val sampleRate: Int
    private val inputName: String
    private val extractor: FeatureExtractor
    private val silenceGapFrames: Int
    private val frameDurationMs: Float

    init {
        val assets = context.applicationContext.assets
        val metadata = JSONObject(
            assets.open("model/metadata.json").use { it.readBytes().toString(Charsets.UTF_8) },
        )
        val tokenArray = metadata.getJSONArray("tokens")
        tokens = List(tokenArray.length()) { tokenArray.getString(it) }
        blankId = metadata.optInt("blank_id", 0)
        subsampling = metadata.optInt("subsampling", 4)
        inputName = metadata.optJSONObject("input")?.optString("name")?.takeIf { it.isNotEmpty() }
            ?: "features"

        val feature = metadata.getJSONObject("features")
        sampleRate = feature.optInt("sample_rate", 16000)
        val nFft = feature.optInt("n_fft", 400)
        hopLength = feature.optInt("hop_length", 160)
        val winLength = feature.optInt("win_length", nFft)
        val nMels = feature.optInt("n_mels", 80)

        val melBank = readFloats(assets.open("model/mel_bank.bin").use { it.readBytes() })
        val window = readFloats(assets.open("model/window.bin").use { it.readBytes() })
        extractor = FeatureExtractor(
            sampleRate = sampleRate,
            nFft = nFft,
            hopLength = hopLength,
            winLength = winLength,
            nMels = nMels,
            melBank = melBank,
            window = window,
        )

        val files = metadata.getJSONObject("files")
        fun pick(key: String): String? =
            if (files.has(key) && !files.isNull(key)) {
                files.optString(key, "").ifEmpty { null }
            } else {
                null
            }
        // Prefer the float32 ONNX model: it is the most accurate and ships in
        // assets; int8/ORT variants remain as fallbacks.
        val modelFile = pick("model")
            ?: pick("model_ort")
            ?: pick("model_int8")
            ?: "callsign.onnx"
        val modelBytes = assets.open("model/$modelFile").use { it.readBytes() }
        val options = OrtSession.SessionOptions()
        session = environment.createSession(modelBytes, options)

        frameDurationMs = subsampling * hopLength * 1000f / sampleRate
        silenceGapFrames = maxOf(1, (800f / frameDurationMs).toInt())
        Log.d(
            TAG,
            "model loaded: file=$modelFile, tokens=${tokens.size}, sampling=$subsampling, " +
                "frame=${"%.0f".format(java.util.Locale.US, frameDurationMs)}ms",
        )
    }

    fun recognize(samples: ShortArray): List<Group> {
        val started = SystemClock.elapsedRealtime()
        Log.d(
            TAG,
            "model: recognize start, ${samples.size} samples " +
                "(${samples.size * 1000 / sampleRate}ms)",
        )
        val features = extractor.extract(samples)
        if (features == null) {
            Log.d(TAG, "model: segment too short for features")
            return emptyList()
        }
        Log.d(TAG, "model: features frames=${features.frames}, bins=${features.bins}")
        val input = OnnxTensor.createTensor(
            environment,
            FloatBuffer.wrap(features.values),
            longArrayOf(1L, features.frames.toLong(), features.bins.toLong()),
        )
        input.use { tensor ->
            session.run(Collections.singletonMap(inputName, tensor)).use { result ->
                val output = result.get(0) as OnnxTensor
                val buffer = output.floatBuffer
                val data = FloatArray(buffer.remaining())
                buffer.get(data)
                val numTokens = tokens.size
                if (numTokens <= 0 || data.size % numTokens != 0) {
                    Log.d(TAG, "model: unexpected output size=${data.size}")
                    return emptyList()
                }
                val outFrames = data.size / numTokens
                val groups = decode(data, outFrames, numTokens)
                Log.d(
                    TAG,
                    "model: done in ${SystemClock.elapsedRealtime() - started}ms, " +
                        "outFrames=$outFrames, groups=${groups.size}",
                )
                return groups
            }
        }
    }

    private fun decode(logprobs: FloatArray, outFrames: Int, numTokens: Int): List<Group> {
        val groups = ArrayList<Group>()
        var previous = blankId
        var lastEmittedFrame = -1_000_000
        var groupStartFrame = -1
        var scoreSum = 0.0
        var scoreCount = 0
        val text = StringBuilder()

        fun flush() {
            if (text.isEmpty()) return
            val offsetMs = (groupStartFrame * frameDurationMs).toLong()
            val confidence = if (scoreCount > 0) (scoreSum / scoreCount).toFloat() else 0f
            groups.add(Group(text.toString(), confidence, offsetMs))
            text.setLength(0)
            scoreSum = 0.0
            scoreCount = 0
            groupStartFrame = -1
        }

        for (frame in 0 until outFrames) {
            val base = frame * numTokens
            var bestId = 0
            var bestValue = logprobs[base]
            for (token in 1 until numTokens) {
                val value = logprobs[base + token]
                if (value > bestValue) {
                    bestValue = value
                    bestId = token
                }
            }
            if (bestId != blankId && bestId != previous) {
                if (text.isNotEmpty() && frame - lastEmittedFrame > silenceGapFrames) {
                    flush()
                }
                if (text.isEmpty()) groupStartFrame = frame
                if (bestId in tokens.indices) text.append(tokens[bestId])
                scoreSum += exp(bestValue.toDouble()).coerceIn(0.0, 1.0)
                scoreCount++
                lastEmittedFrame = frame
            }
            previous = bestId
        }
        flush()
        return groups
    }

    override fun close() {
        Log.d(TAG, "model: close")
        session.close()
    }

    private companion object {
        const val TAG = "Hlog2"
    }

    private fun readFloats(bytes: ByteArray): FloatArray {
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val values = FloatArray(buffer.remaining())
        buffer.get(values)
        return values
    }
}
