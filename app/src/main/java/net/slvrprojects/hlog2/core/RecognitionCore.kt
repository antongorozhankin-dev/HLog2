package net.slvrprojects.hlog2.core

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import net.slvrprojects.hlog2.audio.AudioEngine
import net.slvrprojects.hlog2.audio.CallsignParser
import net.slvrprojects.hlog2.audio.CallsignRecognizer
import net.slvrprojects.hlog2.audio.SpeechSegmenter
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Recognition-only pipeline for the "Распознавание QSO" screen: microphone ->
 * VAD -> callsign model -> parser -> confirmation/dedup -> UI log.
 *
 * It does not record WAV samples; sample recording stays in [CaptureCore].
 */
object RecognitionCore {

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

    private const val TAG = "Hlog2"
    private const val PUBLISH_INTERVAL_MS = 80L
    private const val STATUS_LOG_INTERVAL_MS = 2_000L

    private const val MAX_DETECTIONS = 200
    private const val MIN_CONFIDENCE = 0.45f
    private const val JOURNAL_DEDUP_WINDOW_MS = 120_000L

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    private val stateLock = Any()
    private val detectLock = Any()

    private var engine: AudioEngine? = null
    private var callsignLog: CallsignLog? = null
    @Volatile
    private var recognizer: CallsignRecognizer? = null
    private var inferenceExecutor: ExecutorService? = null
    @Volatile
    private var running = false
    @Volatile
    private var sessionId = 0L
    private var startedAtElapsed = 0L
    private var lastPublishElapsed = 0L
    private var lastStatusLogElapsed = 0L
    private var sourceLabel = ""
    private var segmentsQueued = 0
    private var segmentsProcessed = 0

    private val lastLoggedAt = HashMap<String, Long>()

    fun init(context: Context) {
        val appContext = context.applicationContext
        if (callsignLog == null) {
            val log = CallsignLog(appContext)
            callsignLog = log
            val entries = runCatching { log.load() }.getOrDefault(emptyList())
            entries.forEach { entry ->
                val previous = lastLoggedAt[entry.callsign]
                if (previous == null || entry.utcMs > previous) {
                    lastLoggedAt[entry.callsign] = entry.utcMs
                }
            }
            Log.d(TAG, "recognition init: журнал прочитан, записей=${entries.size}")
        }
        if (inferenceExecutor == null) {
            inferenceExecutor = Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "hlog2-infer")
            }
        }
    }

    /**
     * Starts a new recognition session: clears the session list/counter, loads
     * the model if needed and starts microphone capture. Returns false only if
     * capture could not be started synchronously.
     */
    fun start(context: Context): Boolean {
        synchronized(stateLock) {
            if (running) {
                Log.d(TAG, "recognition start: уже запущено")
                return true
            }
            init(context)
            val appContext = context.applicationContext
            val loaded = recognizer
            running = true
            sessionId++
            val currentSession = sessionId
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
                Thread(
                    { loadModelAndStartEngine(appContext, currentSession) },
                    "hlog2-model-load",
                ).start()
            } else {
                startEngineLocked(appContext, currentSession)
            }
            return running
        }
    }

    fun clearError() {
        _ui.update { it.copy(error = null) }
    }

    fun stop() {
        synchronized(stateLock) {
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
    }

    private fun loadModelAndStartEngine(appContext: Context, expectedSession: Long) {
        Log.d(TAG, "model load: старт")
        try {
            val loaded = CallsignRecognizer(appContext)
            recognizer = loaded
            Log.i(TAG, "model load: успешно загружена")
            _ui.update {
                it.copy(
                    modelLoading = false,
                    modelReady = true,
                    modelError = null,
                )
            }
            synchronized(stateLock) {
                if (!running || sessionId != expectedSession) {
                    Log.d(TAG, "model load: сессия уже остановлена, аудио не запускаем")
                    return
                }
                startEngineLocked(appContext, expectedSession)
            }
        } catch (error: Throwable) {
            Log.e(TAG, "model load: ошибка", error)
            synchronized(stateLock) {
                if (sessionId == expectedSession) {
                    running = false
                }
                _ui.update {
                    it.copy(
                        running = false,
                        modelLoading = false,
                        modelReady = false,
                        modelError = error.message ?: "не удалось загрузить модель",
                        error = "Ошибка модели: ${error.message ?: error.javaClass.simpleName}",
                    )
                }
            }
        }
    }

    private fun startEngineLocked(appContext: Context, expectedSession: Long) {
        val audio = AudioEngine(
            sampleRate = AudioConstraints.SAMPLE_RATE,
            frameMs = AudioConstraints.FRAME_MS,
            ringSeconds = AudioConstraints.RING_SECONDS,
            // Cap a continuous transmission so long speech still yields live
            // recognition results instead of waiting for Stop to flush VAD.
            maxSegmentMs = 8_000,
        )
        audio.onLevel = ::onLevel
        audio.onBurst = ::onBurst
        audio.onSegment = ::onSegment
        audio.onError = ::onAudioError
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
                    error = it.error ?: "Не удалось запустить микрофон",
                )
            }
            return
        }
        if (!running || sessionId != expectedSession) {
            Log.d(TAG, "audio: сессия устарела во время запуска, останавливаем")
            audio.stop()
            if (engine === audio) engine = null
            return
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
    }

    private fun onAudioError(message: String) {
        Log.e(TAG, "audio error: $message")
        _ui.update { it.copy(error = message) }
    }

    private fun onLevel(level: AudioEngine.Level) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastPublishElapsed >= PUBLISH_INTERVAL_MS) {
            lastPublishElapsed = now
            val currentEngine = engine ?: return
            _ui.update {
                it.copy(
                    elapsedMs = now - startedAtElapsed,
                    levelDb = level.rmsDb,
                    peakDb = level.peakDb,
                    noiseFloorDb = currentEngine.detector.noiseFloorDb,
                )
            }
        }
        if (now - lastStatusLogElapsed >= STATUS_LOG_INTERVAL_MS) {
            lastStatusLogElapsed = now
            Log.d(
                TAG,
                "работа: elapsed=${now - startedAtElapsed}мс, " +
                    "level=${fmt(level.rmsDb)}дБ, peak=${fmt(level.peakDb)}дБ, " +
                    "noiseFloor=${fmt(engine?.detector?.noiseFloorDb ?: -95f)}дБ, " +
                    "source=$sourceLabel, segments=$segmentsProcessed/$segmentsQueued, " +
                    "detections=${_ui.value.detections.size}",
            )
        }
    }

    private fun onBurst(burst: net.slvrprojects.hlog2.audio.BurstDetector.Burst) {
        Log.d(TAG, "burst: длительность=${burst.durationMs}мс, пик=${fmt(burst.peakDb)}дБ")
    }

    private fun onSegment(segment: SpeechSegmenter.Segment) {
        val current = recognizer
        val executor = inferenceExecutor
        if (current == null || executor == null) {
            Log.d(TAG, "VAD: сегмент пропущен, модель/исполнитель ещё не готовы")
            return
        }
        segmentsQueued++
        Log.d(
            TAG,
            "VAD: сегмент #$segmentsQueued, ${segment.durationMs}мс, " +
                "${segment.samples.size} отсчётов, startUtc=${segment.startUtcMs}",
        )
        try {
            executor.execute { processSegment(current, segment) }
        } catch (error: Throwable) {
            Log.e(TAG, "VAD: не удалось поставить сегмент в очередь", error)
        }
    }

    private fun processSegment(recognizer: CallsignRecognizer, segment: SpeechSegmenter.Segment) {
        val current = ++segmentsProcessed
        Log.d(TAG, "recognize: сегмент #$current, ${segment.durationMs}мс -> модель")
        val started = SystemClock.elapsedRealtime()
        val groups = try {
            recognizer.recognize(segment.samples)
        } catch (error: Throwable) {
            Log.e(TAG, "recognize: ошибка инференса", error)
            val message = "Ошибка распознавания: ${error.message ?: error.javaClass.simpleName}"
            _ui.update { state ->
                if (state.modelError == message) state else state.copy(modelError = message)
            }
            return
        }
        val elapsed = SystemClock.elapsedRealtime() - started
        Log.d(TAG, "recognize: сегмент #$current готов за ${elapsed}мс, групп=${groups.size}")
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
        val detectedUtcMs = segment.startUtcMs + groups.minOf { it.startOffsetMs }
        for (callsign in candidates) {
            handleCandidate(callsign, confidence, detectedUtcMs)
        }
    }

    private fun handleCandidate(callsign: String, confidence: Float, utcMs: Long) {
        synchronized(detectLock) {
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

            // The journal keeps the longer dedup window so repeating QSO
            // phrases do not flood callsigns.jsonl.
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
            callsignLog?.append(entry)
        }
    }

    private fun fmt(value: Float): String = String.format(Locale.US, "%.2f", value)
}
