package net.slvrprojects.hlog2.audio

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * End-to-end inference check on a device/emulator: feature extraction, ORT
 * inference and CTC decoding must reproduce the Python export on a real clip.
 */
@RunWith(AndroidJUnit4::class)
class CallsignRecognizerDeviceTest {

    @Test
    fun recognizesRealClipLikePython() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val pcmBytes = instrumentation.context.assets
            .open("clip_000037.pcm")
            .use { it.readBytes() }
        val samples = ShortArray(pcmBytes.size / 2)
        ByteBuffer.wrap(pcmBytes)
            .order(ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer()
            .get(samples)

        val recognizer = CallsignRecognizer(instrumentation.targetContext)
        try {
            val groups = recognizer.recognize(samples)
            val text = groups.joinToString("") { it.text }
            // Python reference (callsign.onnx float32): hyp "UT7FA", conf 0.91.
            assertEquals("UT7FA", text)
            val confidence = groups.maxOf { it.confidence }
            assertTrue("confidence $confidence", confidence in 0.70f..0.99f)
        } finally {
            recognizer.close()
        }
    }

    @Test
    fun ignoresSilence() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val recognizer = CallsignRecognizer(instrumentation.targetContext)
        try {
            val groups = recognizer.recognize(ShortArray(16000))
            assertTrue(groups.isEmpty())
        } finally {
            recognizer.close()
        }
    }
}
