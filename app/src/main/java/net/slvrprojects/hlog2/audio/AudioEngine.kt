package net.slvrprojects.hlog2.audio

import android.annotation.SuppressLint
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import android.util.Log
import androidx.core.content.ContextCompat
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Microphone capture thread.
 *
 * Reads 20 ms PCM16 frames, runs them through [MicChain], stores the result in
 * a [PcmRingBuffer] and reports levels / speech bursts.
 */
class AudioEngine(
    private val sampleRate: Int = SAMPLE_RATE,
    private val frameMs: Int = FRAME_MS,
    ringSeconds: Int = 60,
    maxSegmentMs: Int = 20_000,
) {

    data class Level(val rmsDb: Float, val peakDb: Float)

    sealed interface Error {
        data object PermissionDenied : Error
        data object MicrophoneUnavailable : Error
        data class ReadFailed(val code: Int) : Error
    }

    @Volatile
    var onLevel: ((Level) -> Unit)? = null

    @Volatile
    var onBurst: ((BurstDetector.Burst) -> Unit)? = null

    /** Raw (post-DSP) frames for the session recorder; the buffer is reused, copy it. */
    @Volatile
    var onAudio: ((ShortArray, Int) -> Unit)? = null

    /** Completed speech segment for callsign recognition (called on the audio thread). */
    @Volatile
    var onSegment: ((SpeechSegmenter.Segment) -> Unit)? = null

    @Volatile
    var onError: ((Error) -> Unit)? = null

    @Volatile
    var lastError: Error? = null
        private set

    val ring = PcmRingBuffer(sampleRate * ringSeconds, sampleRate)
    val detector = BurstDetector(frameMs = frameMs)
    val segmenter = SpeechSegmenter(
        sampleRate = sampleRate,
        frameMs = frameMs,
        maxDurationMs = maxSegmentMs,
    ).also {
        it.onDebug = { message -> Log.d(TAG, "VAD: $message") }
    }

    var sourceLabel: String = "MIC"
        private set

    val isRunning: Boolean get() = running

    private val chain = MicChain(sampleRate)
    private val frameSize = sampleRate * frameMs / 1000

    @Volatile
    private var running = false
    private var thread: Thread? = null
    private var recorder: AudioRecord? = null

    fun start(context: Context) {
        Log.d(TAG, "AudioEngine: start requested")
        if (running) {
            Log.d(TAG, "AudioEngine: already running")
            return
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Log.e(TAG, "AudioEngine: RECORD_AUDIO permission missing")
            fail(Error.PermissionDenied)
            return
        }
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val sources = mutableListOf<Int>()
        if (audioManager.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true") {
            sources += MediaRecorder.AudioSource.UNPROCESSED
        }
        sources += MediaRecorder.AudioSource.MIC

        for (source in sources) {
            Log.d(TAG, "AudioEngine: trying source ${sourceName(source)} ($source)")
            val record = openRecorder(source)
            if (record == null) {
                Log.e(TAG, "AudioEngine: source ${sourceName(source)} unavailable")
                continue
            }
            recorder = record
            sourceLabel = sourceName(source)
            lastError = null
            running = true
            Log.i(TAG, "AudioEngine: recording started, source=$sourceLabel")
            thread = Thread(::loop, "hlog2-audio").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
            return
        }
        Log.e(TAG, "AudioEngine: no audio source could be opened")
        fail(Error.MicrophoneUnavailable)
    }

    private fun fail(error: Error) {
        lastError = error
        onError?.invoke(error)
    }

    /**
     * Opens and starts the recorder for [source], returning null on any failure
     * so the caller can fall back to another audio source.
     * RECORD_AUDIO is checked by [start] before we get here.
     */
    @SuppressLint("MissingPermission")
    private fun openRecorder(source: Int): AudioRecord? {
        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) return null

        val record = try {
            AudioRecord.Builder()
                .setAudioSource(source)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(max(minBuffer * 2, frameSize * 2 * 8))
                .build()
        } catch (_: Throwable) {
            return null
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            releaseQuietly(record)
            return null
        }

        disableAudioEffects(record.audioSessionId)
        try {
            record.startRecording()
        } catch (_: Throwable) {
            releaseQuietly(record)
            return null
        }
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            releaseQuietly(record)
            return null
        }
        return record
    }

    private fun releaseQuietly(record: AudioRecord) {
        try {
            record.stop()
        } catch (_: Throwable) {
            // already stopped
        }
        try {
            record.release()
        } catch (_: Throwable) {
            // already released
        }
    }

    fun stop() {
        Log.d(TAG, "AudioEngine: stop requested")
        running = false
        thread?.join(1500)
        thread = null
        recorder?.let { record ->
            try {
                record.stop()
            } catch (_: IllegalStateException) {
                // recorder was already stopped
            }
            try {
                record.release()
            } catch (_: IllegalStateException) {
                // recorder was already released
            }
        }
        recorder = null
    }

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val record = recorder ?: return
        val buffer = ShortArray(frameSize)
        val output = ShortArray(frameSize)

        while (running) {
            val read = record.read(buffer, 0, buffer.size)
            if (read <= 0) {
                if (read == AudioRecord.ERROR_INVALID_OPERATION || read == AudioRecord.ERROR_BAD_VALUE) {
                    Log.e(TAG, "AudioEngine: read failed with code $read")
                    fail(Error.ReadFailed(read))
                    break
                }
                continue
            }

            var peak = 0f
            var sumSquares = 0.0
            for (i in 0 until read) {
                val processed = chain.process(buffer[i] / 32768f)
                val sample = (processed * 32767f).toInt().coerceIn(-32768, 32767)
                output[i] = sample.toShort()
                val normalised = sample / 32768f
                sumSquares += (normalised * normalised).toDouble()
                val absValue = abs(normalised)
                if (absValue > peak) peak = absValue
            }

            ring.write(output, read)
            onAudio?.invoke(output, read)

            val rmsDb = toDb(sqrt(sumSquares / read).toFloat())
            val peakDb = toDb(peak)
            val timestamp = System.currentTimeMillis()

            onLevel?.invoke(Level(rmsDb, peakDb))
            detector.onLevel(rmsDb, timestamp)?.let { burst -> onBurst?.invoke(burst) }
            segmenter.onFrame(output, read, rmsDb, timestamp)?.let { segment ->
                onSegment?.invoke(segment)
            }
        }

        segmenter.flush()?.let { segment ->
            Log.d(TAG, "AudioEngine: flushed segment ${segment.durationMs}ms on stop")
            onSegment?.invoke(segment)
        }
        running = false
        Log.d(TAG, "AudioEngine: loop finished")
    }

    private fun sourceName(source: Int): String = when (source) {
        MediaRecorder.AudioSource.UNPROCESSED -> "UNPROCESSED"
        else -> "MIC"
    }

    @SuppressLint("MissingPermission")
    private fun disableAudioEffects(sessionId: Int) {
        try {
            AutomaticGainControl.create(sessionId)?.apply {
                enabled = false
                release()
            }
        } catch (_: Throwable) {
            // effect is not available for this source / device
        }
        try {
            NoiseSuppressor.create(sessionId)?.apply {
                enabled = false
                release()
            }
        } catch (_: Throwable) {
            // effect is not available for this source / device
        }
        try {
            AcousticEchoCanceler.create(sessionId)?.apply {
                enabled = false
                release()
            }
        } catch (_: Throwable) {
            // effect is not available for this source / device
        }
    }

    private fun toDb(value: Float): Float {
        if (value <= 1e-6f) return -120f
        return (20f * log10(value)).coerceIn(-120f, 0f)
    }

    companion object {
        private const val TAG = "Hlog2"
        const val SAMPLE_RATE = 16000
        const val FRAME_MS = 20
    }
}
