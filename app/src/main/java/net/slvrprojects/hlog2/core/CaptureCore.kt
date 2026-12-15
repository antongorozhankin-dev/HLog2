package net.slvrprojects.hlog2.core

import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import net.slvrprojects.hlog2.audio.AudioEngine
import net.slvrprojects.hlog2.audio.BurstDetector
import java.io.File

/**
 * Single owner of the sample recording pipeline.
 *
 * Recording runs continuously from Start to Stop and is stored as parts of
 * [AudioConstraints.SESSION_CHUNK_MS]; nothing is trimmed. Callsign recognition
 * lives on a separate screen and in [RecognitionCore].
 */
object CaptureCore {

    data class UiState(
        val running: Boolean = false,
        val elapsedMs: Long = 0L,
        val levelDb: Float = -120f,
        val peakDb: Float = -120f,
        val noiseFloorDb: Float = -95f,
        val burstCount: Int = 0,
        val savedParts: Int = 0,
        val samplesVersion: Int = 0,
        val memoVisible: Boolean = true,
        val source: String = "",
        val error: String? = null,
    )

    private const val TAG = "Hlog2"
    private const val PUBLISH_INTERVAL_MS = 80L

    /** Recording needs room: ~115 MB per hour, so refuse to start when nearly full. */
    private const val MIN_FREE_BYTES = 200L * 1024 * 1024

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    private var engine: AudioEngine? = null
    private var recorder: SessionRecorder? = null
    private var store: SampleStore? = null
    private var settings: Settings? = null
    private var startedAtElapsed = 0L
    private var lastPublishElapsed = 0L
    private var burstCount = 0
    private var savedParts = 0
    private var sourceLabel = ""

    fun init(context: Context) {
        val appContext = context.applicationContext
        if (store == null) {
            store = SampleStore(appContext)
        }
        if (settings == null) {
            val loaded = Settings(appContext)
            settings = loaded
            _ui.update { it.copy(memoVisible = !loaded.memoHidden) }
        }
    }

    /** Returns true when capture actually started; false leaves no service running. */
    @SuppressLint("UsableSpace")
    fun start(context: Context): Boolean {
        if (engine != null) return true
        init(context)
        val appContext = context.applicationContext
        val store = this.store ?: return false

        val freeBytes = store.dir.usableSpace
        if (freeBytes in 1 until MIN_FREE_BYTES) {
            Log.e(TAG, "recording start: мало свободного места ($freeBytes байт)")
            _ui.update {
                it.copy(
                    error = "Мало свободного места: нужно не меньше 200 МБ " +
                        "(запись занимает около 115 МБ в час)",
                )
            }
            return false
        }

        Log.d(TAG, "recording start: инициализация захвата")
        val engine = AudioEngine(
            sampleRate = AudioConstraints.SAMPLE_RATE,
            frameMs = AudioConstraints.FRAME_MS,
            ringSeconds = AudioConstraints.RING_SECONDS,
        )
        val recorder = SessionRecorder(
            dir = store.dir,
            sampleRate = AudioConstraints.SAMPLE_RATE,
            deviceSlug = store.deviceSlug,
            chunkMs = AudioConstraints.SESSION_CHUNK_MS,
            onPartClosed = ::onPartClosed,
        )

        engine.onLevel = ::onLevel
        engine.onBurst = ::onBurst
        engine.onAudio = { data, length -> recorder.enqueue(data, length) }
        engine.onError = { message ->
            Log.e(TAG, "recording audio error: $message")
            _ui.update { it.copy(error = message) }
        }

        this.engine = engine
        this.recorder = recorder
        startedAtElapsed = SystemClock.elapsedRealtime()
        lastPublishElapsed = 0L
        burstCount = 0
        savedParts = 0

        recorder.start(System.currentTimeMillis())
        engine.start(appContext)
        if (!engine.isRunning) {
            Log.e(TAG, "recording start: не удалось запустить микрофон")
            recorder.stop()
            this.recorder = null
            this.engine = null
            _ui.update { it.copy(running = false) }
            return false
        }

        sourceLabel = engine.sourceLabel
        Log.i(TAG, "recording started: источник=$sourceLabel")
        _ui.update {
            it.copy(
                running = true,
                elapsedMs = 0L,
                levelDb = -120f,
                peakDb = -120f,
                noiseFloorDb = -95f,
                burstCount = 0,
                savedParts = 0,
                source = engine.sourceLabel,
                error = null,
            )
        }
        return true
    }

    fun stop() {
        Log.d(TAG, "recording stop: elapsed=${SystemClock.elapsedRealtime() - startedAtElapsed}мс")
        engine?.stop()
        engine = null
        recorder?.stop()
        recorder = null
        _ui.update {
            it.copy(
                running = false,
                levelDb = -120f,
                peakDb = -120f,
                samplesVersion = it.samplesVersion + 1,
            )
        }
        Log.d(TAG, "recording stopped")
    }

    /** Hides the placement memo; the choice is remembered across launches. */
    fun hideMemo() {
        settings?.memoHidden = true
        _ui.update { it.copy(memoVisible = false) }
    }

    fun listSamples(): List<SampleStore.SampleInfo> = store?.list() ?: emptyList()

    fun deleteSample(info: SampleStore.SampleInfo) {
        val store = store ?: return
        Thread {
            store.delete(info)
            _ui.update { it.copy(samplesVersion = it.samplesVersion + 1) }
        }.start()
    }

    fun exportAllSamples(target: File): File? = store?.zipAll(target)

    fun samplesDir(): File? = store?.dir

    fun clearError() {
        _ui.update { it.copy(error = null) }
    }

    private fun onPartClosed(part: SessionRecorder.Part) {
        savedParts++
        Log.d(TAG, "recording part closed: ${part.file.name}, ${part.durationMs}мс")
        store?.writeMetadata(
            file = part.file,
            startUtcMs = part.startUtcMs,
            durationMs = part.durationMs,
            kind = SampleStore.Kind.SESSION,
            extra = mapOf("source" to sourceLabel),
        )
        _ui.update {
            it.copy(
                savedParts = savedParts,
                samplesVersion = it.samplesVersion + 1,
            )
        }
    }

    private fun onLevel(level: AudioEngine.Level) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastPublishElapsed < PUBLISH_INTERVAL_MS) return
        lastPublishElapsed = now
        val engine = engine ?: return
        _ui.update {
            it.copy(
                elapsedMs = now - startedAtElapsed,
                levelDb = level.rmsDb,
                peakDb = level.peakDb,
                noiseFloorDb = engine.detector.noiseFloorDb,
                burstCount = burstCount,
            )
        }
    }

    private fun onBurst(burst: BurstDetector.Burst) {
        burstCount++
        _ui.update { it.copy(burstCount = burstCount) }
    }
}
