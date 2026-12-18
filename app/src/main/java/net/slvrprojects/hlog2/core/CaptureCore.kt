package net.slvrprojects.hlog2.core

import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.slvrprojects.hlog2.R
import net.slvrprojects.hlog2.audio.AudioEngine
import net.slvrprojects.hlog2.audio.BurstDetector
import java.io.File

/**
 * Owner of the sample recording pipeline.
 *
 * Created once by [net.slvrprojects.hlog2.AppContainer] and injected into the
 * foreground service and ViewModel. State mutations are serialized through a
 * coroutine actor, so audio/writer callbacks never mutate state concurrently.
 * Recording runs continuously from Start to Stop and is split into parts of
 * [AudioConstraints.SESSION_CHUNK_MS]; nothing is trimmed. Callsign recognition
 * lives on a separate screen and in [RecognitionCore].
 */
class CaptureCore(
    private val appContext: Context,
    private val store: SampleStore,
    private val settings: Settings,
) {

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
        val recorderCallsign: String = "",
        val source: String = "",
        val error: String? = null,
    )

    private sealed interface Event {
        data object Initialize : Event
        data class Start(val ack: CompletableDeferred<Boolean>) : Event
        data class Stop(val ack: CompletableDeferred<Unit>?) : Event
        data object ClearError : Event
        data object HideMemo : Event
        data class SetRecorderCallsign(val callsign: String) : Event
        data class Level(val session: Long, val level: AudioEngine.Level) : Event
        data class Burst(val session: Long, val burst: BurstDetector.Burst) : Event
        data class AudioError(val session: Long, val error: AudioEngine.Error) : Event
        data class PartClosed(val part: SessionRecorder.Part) : Event
        data object SamplesChanged : Event
    }

    private val _ui = MutableStateFlow(
        UiState(recorderCallsign = settings.recorderCallsign),
    )
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private val ioDispatcher = Dispatchers.IO
    private val events = Channel<Event>(Channel.UNLIMITED)

    private var engine: AudioEngine? = null
    private var recorder: SessionRecorder? = null
    private var startedAtElapsed = 0L
    private var lastPublishElapsed = 0L
    private var sessionId = 0L
    private var burstCount = 0
    private var savedParts = 0
    private var sourceLabel = ""

    init {
        scope.launch {
            for (event in events) {
                try {
                    handle(event)
                } catch (error: Throwable) {
                    Log.e(TAG, "capture actor error", error)
                }
            }
        }
        events.trySend(Event.Initialize)
    }

    /** Returns true when capture actually started; false leaves no service running. */
    @SuppressLint("UsableSpace")
    suspend fun start(): Boolean {
        val ack = CompletableDeferred<Boolean>()
        events.send(Event.Start(ack))
        return ack.await()
    }

    suspend fun stop() {
        val ack = CompletableDeferred<Unit>()
        events.send(Event.Stop(ack))
        ack.await()
    }

    /** Fire-and-forget stop for Service.onDestroy. */
    fun requestStop() {
        events.trySend(Event.Stop(null))
    }

    /** Hides the placement memo; the choice is remembered across launches. */
    fun hideMemo() {
        events.trySend(Event.HideMemo)
    }

    /** Stores the recorder callsign in new sidecars and uploads. */
    fun setRecorderCallsign(callsign: String) {
        events.trySend(Event.SetRecorderCallsign(callsign))
    }

    fun listSamples(): List<SampleStore.SampleInfo> = store.list()

    fun deleteSample(info: SampleStore.SampleInfo) {
        scope.launch(ioDispatcher) {
            store.delete(info)
            events.send(Event.SamplesChanged)
        }
    }

    fun markSampleUploaded(info: SampleStore.SampleInfo) {
        scope.launch(ioDispatcher) {
            store.markUploaded(info.wav)
            events.send(Event.SamplesChanged)
        }
    }

    suspend fun exportAllSamples(target: File): File? =
        withContext(ioDispatcher) { store.zipAll(target) }

    fun samplesDir(): File = store.dir

    fun clearError() {
        events.trySend(Event.ClearError)
    }

    private fun handle(event: Event) {
        when (event) {
            Event.Initialize -> {
                _ui.update {
                    it.copy(
                        memoVisible = !settings.memoHidden,
                        recorderCallsign = settings.recorderCallsign,
                    )
                }
            }

            is Event.Start -> {
                event.ack.complete(startLocked())
            }

            is Event.Stop -> {
                stopLocked()
                event.ack?.complete(Unit)
            }

            Event.ClearError -> _ui.update { it.copy(error = null) }

            Event.HideMemo -> {
                settings.memoHidden = true
                _ui.update { it.copy(memoVisible = false) }
            }

            is Event.SetRecorderCallsign -> {
                settings.recorderCallsign = event.callsign
                _ui.update { it.copy(recorderCallsign = settings.recorderCallsign) }
            }

            is Event.Level -> {
                if (!_ui.value.running || event.session != sessionId) return
                val now = SystemClock.elapsedRealtime()
                if (now - lastPublishElapsed < PUBLISH_INTERVAL_MS) return
                lastPublishElapsed = now
                val currentEngine = engine ?: return
                _ui.update {
                    it.copy(
                        elapsedMs = now - startedAtElapsed,
                        levelDb = event.level.rmsDb,
                        peakDb = event.level.peakDb,
                        noiseFloorDb = currentEngine.detector.noiseFloorDb,
                        burstCount = burstCount,
                    )
                }
            }

            is Event.Burst -> {
                if (!_ui.value.running || event.session != sessionId) return
                burstCount++
                _ui.update { it.copy(burstCount = burstCount) }
            }

            is Event.AudioError -> {
                if (event.session != sessionId) return
                Log.e(TAG, "recording audio error: ${event.error}")
                _ui.update { it.copy(error = appContext.audioErrorMessage(event.error)) }
            }

            is Event.PartClosed -> {
                savedParts++
                Log.d(
                    TAG,
                    "recording part closed: ${event.part.file.name}, ${event.part.durationMs}мс",
                )
                store.writeMetadata(
                    file = event.part.file,
                    startUtcMs = event.part.startUtcMs,
                    durationMs = event.part.durationMs,
                    kind = SampleStore.Kind.SESSION,
                    extra = mapOf(
                        "source" to sourceLabel,
                        "recorderCallsign" to settings.recorderCallsign,
                    ),
                )
                _ui.update {
                    it.copy(
                        savedParts = savedParts,
                        samplesVersion = it.samplesVersion + 1,
                    )
                }
            }

            Event.SamplesChanged -> {
                _ui.update { it.copy(samplesVersion = it.samplesVersion + 1) }
            }
        }
    }

    @SuppressLint("UsableSpace")
    private fun startLocked(): Boolean {
        if (engine != null) return true

        val freeBytes = store.dir.usableSpace
        if (freeBytes in 1 until MIN_FREE_BYTES) {
            Log.e(TAG, "recording start: мало свободного места ($freeBytes байт)")
            _ui.update {
                it.copy(
                    error = appContext.getString(
                        R.string.error_low_space,
                        MIN_FREE_MB,
                        MB_PER_HOUR,
                    ),
                )
            }
            return false
        }

        Log.d(TAG, "recording start: инициализация захвата")
        val nextSession = ++sessionId
        val audio = AudioEngine(
            sampleRate = AudioConstraints.SAMPLE_RATE,
            frameMs = AudioConstraints.FRAME_MS,
            ringSeconds = AudioConstraints.RING_SECONDS,
        )
        val newRecorder = SessionRecorder(
            dir = store.dir,
            sampleRate = AudioConstraints.SAMPLE_RATE,
            deviceSlug = store.deviceSlug,
            chunkMs = AudioConstraints.SESSION_CHUNK_MS,
            onPartClosed = { part -> events.trySend(Event.PartClosed(part)) },
        )

        audio.onLevel = { level -> events.trySend(Event.Level(nextSession, level)) }
        audio.onBurst = { burst -> events.trySend(Event.Burst(nextSession, burst)) }
        audio.onAudio = { data, length -> newRecorder.enqueue(data, length) }
        audio.onError = { error -> events.trySend(Event.AudioError(nextSession, error)) }

        engine = audio
        recorder = newRecorder
        startedAtElapsed = SystemClock.elapsedRealtime()
        lastPublishElapsed = 0L
        burstCount = 0
        savedParts = 0

        newRecorder.start(System.currentTimeMillis())
        audio.start(appContext)
        if (!audio.isRunning) {
            Log.e(TAG, "recording start: не удалось запустить микрофон")
            newRecorder.stop()
            if (recorder === newRecorder) recorder = null
            if (engine === audio) engine = null
            _ui.update {
                it.copy(
                    running = false,
                    error = audio.lastError?.let(appContext::audioErrorMessage)
                        ?: appContext.getString(R.string.error_start_microphone),
                )
            }
            return false
        }

        sourceLabel = audio.sourceLabel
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
                source = audio.sourceLabel,
                error = null,
            )
        }
        return true
    }

    private fun stopLocked() {
        Log.d(TAG, "recording stop: elapsed=${SystemClock.elapsedRealtime() - startedAtElapsed}мс")
        val currentEngine = engine
        engine = null
        currentEngine?.stop()
        val currentRecorder = recorder
        recorder = null
        currentRecorder?.stop()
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

    private companion object {
        const val TAG = "Hlog2"
        const val PUBLISH_INTERVAL_MS = 80L

        /** Recording needs room: ~115 MB per hour, so refuse to start when nearly full. */
        const val MIN_FREE_BYTES = 200L * 1024 * 1024
        const val MIN_FREE_MB = 200
        const val MB_PER_HOUR = 115
    }
}
