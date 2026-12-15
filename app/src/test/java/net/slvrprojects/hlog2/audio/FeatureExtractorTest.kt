package net.slvrprojects.hlog2.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class FeatureExtractorTest {

    @Test
    fun matchesTrainingFrontEnd() {
        val pcmBytes = resource("feature_input.bin")
        val samples = ShortArray(pcmBytes.size / 2)
        ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)

        val expectedBytes = resource("feature_expected.bin")
        val expected = FloatArray(expectedBytes.size / 4)
        ByteBuffer.wrap(expectedBytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(expected)

        val extractor = FeatureExtractor(
            sampleRate = 16000,
            nFft = 400,
            hopLength = 160,
            winLength = 400,
            nMels = 80,
            melBank = readFloats(modelAsset("mel_bank.bin")),
            window = readFloats(modelAsset("window.bin")),
        )
        val features = extractor.extract(samples)
        assertNotNull(features)
        features!!
        assertEquals(101, features.frames)
        assertEquals(80, features.bins)
        assertEquals(expected.size, features.values.size)

        var maxDiff = 0f
        var sumDiff = 0.0
        for (i in expected.indices) {
            val diff = kotlin.math.abs(expected[i] - features.values[i])
            if (diff > maxDiff) maxDiff = diff
            sumDiff += diff
        }
        val meanDiff = sumDiff / expected.size
        assertTrue("max diff $maxDiff, mean $meanDiff", maxDiff < 2e-3f)
        assertTrue("mean diff $meanDiff", meanDiff < 2e-4)
    }

    @Test
    fun tooShortClipReturnsNull() {
        val extractor = FeatureExtractor(
            sampleRate = 16000,
            nFft = 400,
            hopLength = 160,
            winLength = 400,
            nMels = 80,
            melBank = FloatArray(80 * 201),
            window = FloatArray(400),
        )
        assertEquals(null, extractor.extract(ShortArray(100)))
    }

    private fun resource(name: String): ByteArray =
        requireNotNull(javaClass.classLoader?.getResourceAsStream(name)) {
            "missing test resource $name"
        }.use { it.readBytes() }

    private fun modelAsset(name: String): ByteArray {
        val candidates = listOf(
            File("src/main/assets/model/$name"),
            File("app/src/main/assets/model/$name"),
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("missing model asset $name (cwd=${File(".").absolutePath})")
        return file.readBytes()
    }

    private fun readFloats(bytes: ByteArray): FloatArray {
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val values = FloatArray(buffer.remaining())
        buffer.get(values)
        return values
    }
}
