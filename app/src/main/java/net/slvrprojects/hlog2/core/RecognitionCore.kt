package net.slvrprojects.hlog2.core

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
import net.slvrprojects.hlog2.R
import net.slvrprojects.hlog2.audio.AudioEngine
import net.slvrprojects.hlog2.audio.BurstDetector
import net.slvrprojects.hlog2.audio.CallsignParser
import net.slvrprojects.hlog2.audio.CallsignRecognizer
import net.slvrprojects.hlog2.audio.SpeechSegmenter
import java.util.Locale

/**
 * Recognition-only pipeline for the "Распознавание QSO" screen: microphone ->
 * VAD -> callsign model -> parser -> confirmation/dedup -> UI log.
 *
 * Created once by [net.slvrprojects.hlog2.AppContainer] and injected into the
 * foreground service and ViewModel. All state mutations happen on a single
 * coroutine actor (Channel + dedicated dispatcher); audio callbacks, model
 * loading and inference only post events into that actor. It does not record
 * WAV samples; sample recording stays in [CaptureCore].
 */
class RecognitionCore(
    private val appContext: Context,
    private val callsignLog: CallsignLog,
    private val recognizerFactory: (Context) -> CallsignRecognizer = ::CallsignRecognizer,
) {

    data class UiState(
        val running: Boolean = false,
        val elapsedMs: Long = 0L,
        val levelDb: Float = -120f,
        val peakDb: Float = -120f,
        val noiseFloorDb: Float = -95f,
        val source: String = "",
        val error: String? = null,
        val modelLoading: Boolean = false,
        val modelReady: Boolean = false,
        val modelError: String? = null,
        val segmentsProcessed: Int = 0,
        val detections: List<CallsignLog.Entry> = emptyList(),
    )

    private sealed interface Event {
        data object Initialize : Event
        data class Start(val ack: CompletableDeferred<Boolean>) : Event
        data class Stop(val ack: CompletableDeferred<Unit>?) : Event
        data object ClearError : Event
        data class Level(val session: Long, val level: AudioEngine.Level) : Event
        data class Burst(val session: Long, val burst: BurstDetector.Burst) : Event
        data class Segment(val session: Long, val segment: SpeechSegmenter.Segment) : Event
        data class AudioError(val session: Long, val error: AudioEngine.Error) : Event
        data class ModelLoaded(
            val session: Long,
            val recognizer: CallsignRecognizer,
        ) : Event
        data class ModelFailed(val session: Long, val error: Throwable) : Event
        data class SegmentRecognized(
            val session: Long,
            val segment: SpeechSegmenter.Segment,
            val groups: List<CallsignRecognizer.Group>?,
            val error: Throwable?,
            val elapsedMs: Long,
        ) : Event
    }

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private val ioDispatcher = Dispatchers.IO
    private val inferenceDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val events = Channel<Event>(Channel.UNLIMITED)

    private var engine: AudioEngine? = null
    private var recognizer: CallsignRecognizer? = null
    private var running = false
    private var sessionId = 0L
    private var startedAtElapsed = 0L
    private var lastPublishElapsed = 0L
    private var lastStatusLogElapsed = 0L
    private var sourceLabel = ""
    private var segmentsQueued = 0
    private var segmentsProcessed = 0
    private val lastLoggedAt = HashMap<String, Long>()

    init {
        scope.launch {
            for (event in events) {
                try {
                    handle(event)
                } catch (error: Throwable) {
                    Log.e(TAG, "recognition actor error", error)
                }
            }
        }
        events.trySend(Event.Initialize)
    }

    /** Starts a recognition session and returns true once it is active/loading. */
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

    fun clearError() {
        events.trySend(Event.ClearError)
    }

    private fun handle(event: Event) {
        when (event) {
            Event.Initialize -> loadJournal()
            is Event.Start -> event.ack.complete(startLocked())
            is Event.Stop -> {
                stopLocked()
                event.ack?.complete(Unit)
            }

            Event.ClearError -> _ui.update { it.copy(error = null) }
            is Event.Level -> handleLevel(event)
            is Event.Burst -> handleBurst(event)
            is Event.Segment -> handleSegment(event)
            is Event.AudioError -> handleAudioError(event)
            is Event.ModelLoaded -> handleModelLoaded(event)
            is Event.ModelFailed -> handleModelFailed(event)
            is Event.SegmentRecognized -> handleSegmentRecognized(event)
        }
    }

    private fun loadJournal() {
        val entries = runCatching { callsignLog.load() }.getOrDefault(emptyList())
        entries.forEach { entry ->
            val previous = lastLoggedAt[entry.callsign]
            if (previous == null || entry.utcMs > previous) {
                lastLoggedAt[entry.callsign] = entry.utcMs
            }
        }
        Log.d(TAG, "recognition init: журнал прочитан, записей=${entries.size}")
    }

    private fun startLocked(): Boolean {
        if (running) {
            Log.d(TAG, "recognition start: уже запущено")
            return true
        }
        val loaded = recognizer
        running = true
        val currentSession = ++sessionId
        startedAtElapsed = SystemClock.elapsedRealtime()
        lastPublishElapsed = 0L
        lastStatusLogElapsed = 0L
        segmentsQueued = 0
        segmentsProcessed = 0
        sourceLabel = ""
        Log.d(
            TAG,
            "recognition start: сессия=$currentSession, модель_готова=${loaded != null}",
        )
        _ui.value = UiState(
            running = true,
            modelLoading = loaded == null,
            modelReady = loaded != null,
            detections = emptyList(),
        )
        if (loaded == null) {
            Log.d(TAG, "recognition start: запуск загрузки модели")
            scope.launch(ioDispatcher) {
                try {
                    val model = recognizerFactory(appContext)
                    events.send(Event.ModelLoaded(currentSession, model))
                } catch (error: Throwable) {
                    events.send(Event.ModelFailed(currentSession, error))
                }
            }
            return true
        }
        return startEngineLocked(currentSession)
    }

    private fun stopLocked() {
        val current = engine
        if (!running && current == null) {
            Log.d(TAG, "recognition stop: уже остановлено")
            return
        }
        Log.d(
            TAG,
            "recognition stop: elapsed=${SystemClock.elapsedRealtime() - startedAtElapsed}мс, " +
                "очередь=$segmentsQueued, обработано=$segmentsProcessed",
        )
        running = false
        sessionId++
        engine = null
        if (current != null) {
            Log.d(TAG, "audio: остановка")
            current.stop()
            Log.d(TAG, "audio: остановлено")
        }
        _ui.update {
            it.copy(
                running = false,
                levelDb = -120f,
                peakDb = -120f,
                noiseFloorDb = -95f,
                modelLoading = false,
            )
        }
        Log.d(TAG, "recognition stopped")
    }

    private fun handleModelLoaded(event: Event.ModelLoaded) {
        if (!running || sessionId != event.session) {
            Log.d(TAG, "model load: сессия уже остановлена, аудио не запускаем")
            try {
                event.recognizer.close()
            } catch (error: Throwable) {
                Log.w(TAG, "model load: не удалось закрыть модель", error)
            }
            return
        }
        recognizer = event.recognizer
        Log.i(TAG, "model load: успешно загружена")
        _ui.update {
            it.copy(
                modelLoading = false,
                modelReady = true,
                modelError = null,
            )
        }
        startEngineLocked(event.session)
    }

    private fun handleModelFailed(event: Event.ModelFailed) {
        if (sessionId != event.session) return
        running = false
        Log.e(TAG, "model load: ошибка", event.error)
        val detail = event.error.message ?: event.error.javaClass.simpleName
        _ui.update {
            it.copy(
                running = false,
                modelLoading = false,
                modelReady = false,
                modelError = event.error.message ?: appContext.getString(R.string.error_model_unknown),
                error = appContext.getString(R.string.error_model, detail),
            )
        }
    }

    private fun startEngineLocked(expectedSession: Long): Boolean {
        val audio = AudioEngine(
            sampleRate = AudioConstraints.SAMPLE_RATE,
            frameMs = AudioConstraints.FRAME_MS,
            ringSeconds = AudioConstraints.RING_SECONDS,
            // Cap a continuous transmission so long speech still yields live
            // recognition results instead of waiting for Stop to flush VAD.
            maxSegmentMs = 8_000,
        )
        audio.onLevel = { level -> events.trySend(Event.Level(expectedSession, level)) }
        audio.onBurst = { burst -> events.trySend(Event.Burst(expectedSession, burst)) }
        audio.onSegment = { segment -> events.trySend(Event.Segment(expectedSession, segment)) }
        audio.onError = { error -> events.trySend(Event.AudioError(expectedSession, error)) }
        engine = audio
        Log.d(TAG, "audio: запуск захвата для распознавания")
        audio.start(appContext)
        if (!audio.isRunning) {
            Log.e(TAG, "audio: не удалось запустить микрофон")
            if (engine === audio) engine = null
            running = false
            _ui.update {
                it.copy(
                    running = false,
                    error = it.error ?: audio.lastError?.let(appContext::audioErrorMessage)
                        ?: appContext.getString(R.string.error_start_microphone),
                )
            }
            return false
        }
        if (!running || sessionId != expectedSession) {
            Log.d(TAG, "audio: сессия устарела во время запуска, останавливаем")
            audio.stop()
            if (engine === audio) engine = null
            return false
        }
        sourceLabel = audio.sourceLabel
        Log.i(TAG, "recognition started: источник=$sourceLabel")
        _ui.update {
            it.copy(
                running = true,
                source = audio.sourceLabel,
                error = null,
                elapsedMs = 0L,
                levelDb = -120f,
                peakDb = -120f,
                noiseFloorDb = -95f,
            )
        }
        return true
    }

    private fun handleAudioError(event: Event.AudioError) {
        if (event.session != sessionId) return
        Log.e(TAG, "audio error: ${event.error}")
        _ui.update { it.copy(error = appContext.audioErrorMessage(event.error)) }
    }

    private fun handleLevel(event: Event.Level) {
        if (!running || event.session != sessionId) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastPublishElapsed >= PUBLISH_INTERVAL_MS) {
            lastPublishElapsed = now
            val currentEngine = engine
            _ui.update {
                it.copy(
                    elapsedMs = now - startedAtElapsed,
                    levelDb = event.level.rmsDb,
                    peakDb = event.level.peakDb,
                    noiseFloorDb = currentEngine?.detector?.noiseFloorDb ?: it.noiseFloorDb,
                )
            }
        }
        if (now - lastStatusLogElapsed >= STATUS_LOG_INTERVAL_MS) {
            lastStatusLogElapsed = now
            Log.d(
                TAG,
                "работа: elapsed=${now - startedAtElapsed}мс, " +
                    "level=${fmt(event.level.rmsDb)}дБ, peak=${fmt(event.level.peakDb)}дБ, " +
                    "noiseFloor=${fmt(engine?.detector?.noiseFloorDb ?: -95f)}дБ, " +
                    "source=$sourceLabel, segments=$segmentsProcessed/$segmentsQueued, " +
                    "detections=${_ui.value.detections.size}",
            )
        }
    }

    private fun handleBurst(event: Event.Burst) {
        if (!running || event.session != sessionId) return
        Log.d(
            TAG,
            "burst: длительность=${event.burst.durationMs}мс, пик=${fmt(event.burst.peakDb)}дБ",
        )
    }

    private fun handleSegment(event: Event.Segment) {
        if (!running || event.session != sessionId) return
        val current = recognizer
        if (current == null) {
            Log.d(TAG, "VAD: сегмент пропущен, модель ещё не готова")
            return
        }
        segmentsQueued++
        Log.d(
            TAG,
            "VAD: сегмент #$segmentsQueued, ${event.segment.durationMs}мс, " +
                "${event.segment.samples.size} отсчётов, startUtc=${event.segment.startUtcMs}",
        )
        val segment = event.segment
        val session = event.session
        scope.launch(inferenceDispatcher) {
            val started = SystemClock.elapsedRealtime()
            try {
                val groups = current.recognize(segment.samples)
                val elapsed = SystemClock.elapsedRealtime() - started
                events.send(
                    Event.SegmentRecognized(
                        session = session,
                        segment = segment,
                        groups = groups,
                        error = null,
                        elapsedMs = elapsed,
                    ),
                )
            } catch (error: Throwable) {
                val elapsed = SystemClock.elapsedRealtime() - started
                events.send(
                    Event.SegmentRecognized(
                        session = session,
                        segment = segment,
                        groups = null,
                        error = error,
                        elapsedMs = elapsed,
                    ),
                )
            }
        }
    }

    private fun handleSegmentRecognized(event: Event.SegmentRecognized) {
        if (!running || event.session != sessionId) return
        val current = ++segmentsProcessed
        if (event.error != null) {
            Log.e(TAG, "recognize: ошибка инференса", event.error)
            val detail = event.error.message ?: event.error.javaClass.simpleName
            val message = appContext.getString(R.string.error_recognition, detail)
            _ui.update { state ->
                if (state.modelError == message) state else state.copy(modelError = message)
            }
            return
        }
        val groups = event.groups.orEmpty()
        Log.d(TAG, "recognize: сегмент #$current готов за ${event.elapsedMs}мс, групп=${groups.size}")
        _ui.update { it.copy(segmentsProcessed = current) }
        if (groups.isEmpty()) {
            Log.d(TAG, "recognize: сегмент #$current -> пусто (нет токенов)")
            return
        }
        Log.d(
            TAG,
            "recognize: группы=" +
                groups.joinToString { "\"${it.text}\"@${fmt(it.confidence)}" },
        )
        // The model splits tokens into groups on >=800 ms gaps, but a callsign
        // is often spelled slowly with pauses between letters ("R" ... "1" ...
        // "IH"). Parse the whole segment transcript, not individual groups.
        val raw = groups.joinToString("") { it.text }
        var weightedSum = 0.0
        var weightTotal = 0
        for (group in groups) {
            val weight = maxOf(1, group.text.length)
            weightedSum += group.confidence * weight
            weightTotal += weight
        }
        val confidence = (weightedSum / weightTotal).toFloat()
        Log.d(TAG, "recognize: raw=\"$raw\", confidence=${fmt(confidence)}")
        if (confidence < MIN_CONFIDENCE) {
            Log.d(TAG, "recognize: пропуск низкой уверенности \"$raw\" (${fmt(confidence)})")
            return
        }
        val candidates = CallsignParser.parse(raw)
        Log.d(TAG, "parser: \"$raw\" -> $candidates")
        val detectedUtcMs = event.segment.startUtcMs + groups.minOf { it.startOffsetMs }
        for (callsign in candidates) {
            handleCandidate(callsign, confidence, detectedUtcMs)
        }
    }

    private fun handleCandidate(callsign: String, confidence: Float, utcMs: Long) {
        // Add every valid recognition to the UI immediately, without waiting
        // for a repeated transmission or for Stop (which flushes the VAD).
        val entry = CallsignLog.Entry(
            utcMs = utcMs,
            callsign = callsign,
            confidence = confidence,
        )
        Log.i(
            TAG,
            "detected $callsign: confidence=${fmt(confidence)}, " +
                "utcMs=$utcMs, сессия_позывных=${_ui.value.detections.size + 1}",
        )
        _ui.update { state ->
            state.copy(
                detections = (state.detections + entry)
                    .sortedBy { it.utcMs }
                    .takeLast(MAX_DETECTIONS),
            )
        }

        // The journal keeps the longer dedup window so repeating QSO phrases
        // do not flood callsigns.jsonl.
        val previous = lastLoggedAt[callsign]
        if (previous != null && kotlin.math.abs(utcMs - previous) < JOURNAL_DEDUP_WINDOW_MS) {
            Log.d(
                TAG,
                "journal $callsign: дубликат в пределах " +
                    "${JOURNAL_DEDUP_WINDOW_MS}мс, не пишу в файл",
            )
            return
        }
        lastLoggedAt[callsign] = utcMs
        callsignLog.append(entry)
    }

    private fun fmt(value: Float): String = String.format(Locale.US, "%.2f", value)

    private companion object {
        const val TAG = "Hlog2"
        const val PUBLISH_INTERVAL_MS = 80L
        const val STATUS_LOG_INTERVAL_MS = 2_000L
        const val MAX_DETECTIONS = 200
        const val MIN_CONFIDENCE = 0.45f
        const val JOURNAL_DEDUP_WINDOW_MS = 120_000L
    }
}
