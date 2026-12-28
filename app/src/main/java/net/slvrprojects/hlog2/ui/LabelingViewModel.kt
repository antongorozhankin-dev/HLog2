package net.slvrprojects.hlog2.ui

import android.app.Application
import android.media.AudioAttributes
import android.media.MediaPlayer
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import net.slvrprojects.hlog2.R
import net.slvrprojects.hlog2.audio.CallsignValidator
import net.slvrprojects.hlog2.core.LabelTelemetry
import net.slvrprojects.hlog2.core.LabelerApi
import java.io.File
import java.util.UUID

data class LabelingUiState(
    val loading: Boolean = false,
    val clip: LabelerApi.Clip? = null,
    val counts: LabelerApi.Counts? = null,
    val recent: List<LabelerApi.RecentItem> = emptyList(),
    val input: String = "",
    val language: String = "ru",
    val submitting: Boolean = false,
    val audioReady: Boolean = false,
    val playing: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val relabeling: Boolean = false,
    val done: Boolean = false,
    val error: String? = null,
)

/** Screen-scoped ViewModel for the "Разметка" tab. */
class LabelingViewModel(private val app: Application) : ViewModel() {

    private val _ui = MutableStateFlow(LabelingUiState())
    val ui: StateFlow<LabelingUiState> = _ui.asStateFlow()

    private var player: MediaPlayer? = null
    private var loadingJob: Job? = null
    private var progressJob: Job? = null

    init {
        loadNext()
    }

    fun refresh() {
        loadNext()
    }

    fun loadNext() {
        if (_ui.value.submitting) return
        loadingJob?.cancel()
        loadingJob = viewModelScope.launch {
            releasePlayer()
            _ui.update {
                it.copy(
                    loading = true,
                    clip = null,
                    input = "",
                    audioReady = false,
                    playing = false,
                    positionMs = 0L,
                    durationMs = 0L,
                    relabeling = false,
                    done = false,
                    error = null,
                )
            }
            val result = LabelerApi.next(app)
            if (result.error != null) {
                _ui.update {
                    it.copy(
                        loading = false,
                        error = LabelerApi.errorMessage(app, result.error),
                    )
                }
                loadRecent()
                return@launch
            }
            val clip = result.clip
            if (clip == null) {
                _ui.update {
                    it.copy(
                        loading = false,
                        clip = null,
                        counts = result.counts,
                        done = !result.busy,
                        error = if (result.busy) {
                            app.getString(R.string.labeling_busy)
                        } else {
                            null
                        },
                    )
                }
                loadRecent()
                return@launch
            }
            showClip(clip, result.counts)
        }
    }

    fun openClip(id: Int) {
        if (id <= 0 || _ui.value.submitting) return
        loadingJob?.cancel()
        loadingJob = viewModelScope.launch {
            releasePlayer()
            _ui.update {
                it.copy(
                    loading = true,
                    clip = null,
                    input = "",
                    audioReady = false,
                    playing = false,
                    positionMs = 0L,
                    durationMs = 0L,
                    relabeling = false,
                    done = false,
                    error = null,
                )
            }
            val result = LabelerApi.clip(app, id)
            if (result.error != null) {
                _ui.update {
                    it.copy(
                        loading = false,
                        error = LabelerApi.errorMessage(app, result.error),
                    )
                }
                return@launch
            }
            val clip = result.clip
            if (clip == null) {
                _ui.update {
                    it.copy(
                        loading = false,
                        error = app.getString(R.string.labeling_error_bad_response),
                    )
                }
                return@launch
            }
            showClip(clip, result.counts)
        }
    }

    private suspend fun showClip(clip: LabelerApi.Clip, counts: LabelerApi.Counts?) {
        val file = clipFile(clip.id)
        var audioError: LabelerApi.Error? = null
        if (!file.isFile || file.length() <= WAV_HEADER_SIZE) {
            audioError = LabelerApi.downloadClip(app, clip.id, file)
        }
        if (audioError != null) {
            _ui.update {
                it.copy(
                    loading = false,
                    clip = clip,
                    counts = counts,
                    input = clip.callsign,
                    language = normalizeLanguage(clip.language),
                    relabeling = clip.status.isNotBlank(),
                    audioReady = false,
                    playing = false,
                    positionMs = 0L,
                    durationMs = clip.durationMs.coerceAtLeast(0L),
                    error = LabelerApi.errorMessage(app, audioError),
                )
            }
            loadRecent()
            return
        }
        val prepared = preparePlayer(file)
        if (!prepared) file.delete()
        _ui.update {
            it.copy(
                loading = false,
                clip = clip,
                counts = counts,
                input = clip.callsign,
                language = normalizeLanguage(clip.language),
                relabeling = clip.status.isNotBlank(),
                audioReady = prepared,
                playing = false,
                positionMs = 0L,
                durationMs = clip.durationMs.coerceAtLeast(0L),
                done = false,
                error = if (prepared) null else app.getString(R.string.labeling_error_audio),
            )
        }
        loadRecent()
    }

    private fun loadRecent() {
        viewModelScope.launch {
            val result = LabelerApi.recent(app)
            if (result.error == null) {
                _ui.update { it.copy(recent = result.items) }
            }
        }
    }

    fun onInputChange(value: String) {
        _ui.update {
            it.copy(input = value.take(CallsignValidator.MAX_LABEL_TEXT), error = null)
        }
    }

    fun setLanguage(language: String) {
        _ui.update { it.copy(language = normalizeLanguage(language)) }
    }

    fun clearError() {
        _ui.update { it.copy(error = null) }
    }

    fun save(status: String) {
        val current = _ui.value
        if (current.submitting || current.loading) return
        if (!current.audioReady) {
            _ui.update { it.copy(error = app.getString(R.string.labeling_error_audio)) }
            return
        }
        val clip = current.clip ?: return
        val text = current.input.trim()
        if (status == "labeled" && text.isEmpty()) {
            _ui.update { it.copy(error = app.getString(R.string.labeling_need_callsign)) }
            return
        }
        if (status == "labeled" && CallsignValidator.hasInvalidLabelInput(text)) {
            _ui.update { it.copy(error = app.getString(R.string.labeling_invalid_callsign)) }
            return
        }
        val callsign = if (status == "labeled") text else ""
        val language = normalizeLanguage(current.language)
        val requestId = UUID.randomUUID().toString()
        _ui.update { it.copy(submitting = true, error = null) }
        viewModelScope.launch {
            val startedAt = System.nanoTime()
            val result = LabelerApi.label(
                context = app,
                clipId = clip.id,
                status = status,
                callsign = callsign,
                language = language,
                requestId = requestId,
            )
            val durationMs = (System.nanoTime() - startedAt) / 1_000_000L
            LabelTelemetry.submitted(
                context = app,
                clipId = clip.id,
                status = status,
                callsign = callsign,
                language = language,
                requestId = requestId,
                replaced = result.replaced,
                durationMs = durationMs,
                error = result.error,
            )
            if (result.error != null) {
                _ui.update {
                    it.copy(
                        submitting = false,
                        error = LabelerApi.errorMessage(app, result.error),
                    )
                }
                return@launch
            }
            _ui.update {
                it.copy(
                    submitting = false,
                    counts = result.counts ?: it.counts,
                )
            }
            loadNext()
        }
    }

    fun playPause() {
        val current = _ui.value
        if (!current.audioReady || current.clip == null) return
        val mediaPlayer = player ?: return
        try {
            if (mediaPlayer.isPlaying) {
                mediaPlayer.pause()
                stopProgressUpdates()
                _ui.update {
                    it.copy(
                        playing = false,
                        positionMs = playerPositionMs(mediaPlayer),
                    )
                }
            } else {
                val duration = playerDurationMs(mediaPlayer)
                if (duration > 0L && playerPositionMs(mediaPlayer) >= duration) {
                    mediaPlayer.seekTo(0)
                    _ui.update { it.copy(positionMs = 0L) }
                }
                mediaPlayer.start()
                _ui.update { it.copy(playing = true) }
                startProgressUpdates()
            }
        } catch (_: Throwable) {
            stopProgressUpdates()
            _ui.update { it.copy(playing = false) }
        }
    }

    fun replay() {
        val current = _ui.value
        if (!current.audioReady || current.clip == null) return
        val mediaPlayer = player ?: return
        try {
            mediaPlayer.seekTo(0)
            mediaPlayer.start()
            _ui.update { it.copy(playing = true, positionMs = 0L) }
            startProgressUpdates()
        } catch (_: Throwable) {
            stopProgressUpdates()
            _ui.update { it.copy(playing = false) }
        }
    }

    fun seekTo(positionMs: Long) {
        val current = _ui.value
        if (!current.audioReady || current.clip == null) return
        val mediaPlayer = player ?: return
        val duration = current.durationMs.coerceAtLeast(0L)
        val target = if (duration > 0L) {
            positionMs.coerceIn(0L, duration)
        } else {
            positionMs.coerceAtLeast(0L)
        }
        try {
            mediaPlayer.seekTo(target.toInt())
            _ui.update { it.copy(positionMs = target) }
        } catch (_: Throwable) {
        }
    }

    fun pause() {
        val mediaPlayer = player ?: return
        try {
            if (mediaPlayer.isPlaying) mediaPlayer.pause()
        } catch (_: Throwable) {
        }
        stopProgressUpdates()
        _ui.update {
            it.copy(
                playing = false,
                positionMs = playerPositionMs(mediaPlayer),
            )
        }
    }

    private fun startProgressUpdates() {
        progressJob?.cancel()
        progressJob = viewModelScope.launch {
            while (isActive) {
                val mediaPlayer = player ?: break
                val position = playerPositionMs(mediaPlayer)
                val duration = playerDurationMs(mediaPlayer)
                _ui.update { state ->
                    val effectiveDuration = if (duration > 0L) duration else state.durationMs
                    state.copy(
                        positionMs = if (effectiveDuration > 0L) {
                            position.coerceIn(0L, effectiveDuration)
                        } else {
                            position
                        },
                        durationMs = effectiveDuration,
                    )
                }
                delay(PROGRESS_INTERVAL_MS)
            }
        }
    }

    private fun stopProgressUpdates() {
        progressJob?.cancel()
        progressJob = null
    }

    private fun playerPositionMs(mediaPlayer: MediaPlayer): Long =
        try {
            mediaPlayer.currentPosition.toLong().coerceAtLeast(0L)
        } catch (_: Throwable) {
            0L
        }

    private fun playerDurationMs(mediaPlayer: MediaPlayer): Long =
        try {
            mediaPlayer.duration.toLong().coerceAtLeast(0L)
        } catch (_: Throwable) {
            0L
        }

    private fun clipFile(id: Int): File =
        File(File(app.cacheDir, "labeler"), "clip_$id.wav")

    private fun normalizeLanguage(value: String): String =
        if (value.trim().lowercase() == "en") "en" else "ru"

    private fun preparePlayer(file: File): Boolean {
        releasePlayer()
        return try {
            val mediaPlayer = MediaPlayer()
            mediaPlayer.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            mediaPlayer.setDataSource(file.absolutePath)
            mediaPlayer.setOnCompletionListener { completed ->
                stopProgressUpdates()
                val duration = playerDurationMs(completed)
                _ui.update { state ->
                    val effectiveDuration = if (duration > 0L) duration else state.durationMs
                    state.copy(
                        playing = false,
                        positionMs = effectiveDuration,
                        durationMs = effectiveDuration,
                    )
                }
            }
            mediaPlayer.setOnErrorListener { _, _, _ ->
                releasePlayer()
                _ui.update { it.copy(playing = false) }
                true
            }
            mediaPlayer.prepare()
            player = mediaPlayer
            true
        } catch (_: Throwable) {
            releasePlayer()
            false
        }
    }

    private fun releasePlayer() {
        stopProgressUpdates()
        val mediaPlayer = player
        player = null
        if (mediaPlayer != null) {
            try {
                if (mediaPlayer.isPlaying) mediaPlayer.stop()
            } catch (_: Throwable) {
            }
            try {
                mediaPlayer.reset()
            } catch (_: Throwable) {
            }
            try {
                mediaPlayer.release()
            } catch (_: Throwable) {
            }
        }
    }

    override fun onCleared() {
        releasePlayer()
        super.onCleared()
    }

    private companion object {
        const val WAV_HEADER_SIZE = 44L
        const val PROGRESS_INTERVAL_MS = 100L
    }
}
