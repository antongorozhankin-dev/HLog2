package net.slvrprojects.hlog2.ui

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.slvrprojects.hlog2.core.CaptureCore
import net.slvrprojects.hlog2.core.RecognitionCore
import net.slvrprojects.hlog2.core.SampleStore
import net.slvrprojects.hlog2.core.ServerUpload
import net.slvrprojects.hlog2.service.CaptureService
import net.slvrprojects.hlog2.service.RecognitionService
import java.io.File

sealed interface CaptureUiEvent {
    data class UploadFinished(val result: ServerUpload.Result) : CaptureUiEvent
    data class UploadSummary(
        val added: Int,
        val duplicates: Int,
        val failed: Int,
        val lastError: ServerUpload.Error?,
    ) : CaptureUiEvent

    data class UploadCancelled(val name: String) : CaptureUiEvent
}

/** Screen-scoped ViewModel for the sample recording tab. */
class CaptureViewModel(
    private val app: Application,
    private val core: CaptureCore,
    private val recognitionCore: RecognitionCore,
) : ViewModel() {

    val ui: StateFlow<CaptureCore.UiState> = core.ui

    private val _samples = MutableStateFlow<List<SampleStore.SampleInfo>>(emptyList())
    val samples: StateFlow<List<SampleStore.SampleInfo>> = _samples.asStateFlow()

    private val _uploads = MutableStateFlow<Map<String, Float>>(emptyMap())
    val uploads: StateFlow<Map<String, Float>> = _uploads.asStateFlow()

    private val _events = MutableSharedFlow<CaptureUiEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<CaptureUiEvent> = _events.asSharedFlow()

    private val activeJobs = mutableMapOf<String, Job>()
    private var uploadAllJob: Job? = null

    init {
        viewModelScope.launch {
            core.ui.map { it.samplesVersion }.distinctUntilChanged().collect {
                refreshSamples()
            }
        }
    }

    fun start() {
        if (recognitionCore.ui.value.running) {
            RecognitionService.stop(app)
        }
        CaptureService.start(app)
    }

    fun stop() {
        CaptureService.stop(app)
    }

    fun hideMemo() = core.hideMemo()

    fun clearError() = core.clearError()

    fun deleteSample(sample: SampleStore.SampleInfo) = core.deleteSample(sample)

    fun refreshSamples() {
        viewModelScope.launch {
            _samples.value = withContext(Dispatchers.IO) { core.listSamples() }
        }
    }

    fun exportAll(onReady: (File?) -> Unit) {
        viewModelScope.launch {
            val target = File(app.cacheDir, "hlog2_samples_${System.currentTimeMillis()}.zip")
            val result = core.exportAllSamples(target)
            if (result == null) {
                _samples.value = withContext(Dispatchers.IO) { core.listSamples() }
            }
            onReady(result)
        }
    }

    fun uploadSample(sample: SampleStore.SampleInfo) {
        val name = sample.wav.name
        if (activeJobs.containsKey(name) || uploadAllJob?.isActive == true) return
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            _uploads.update { it + (name to 0f) }
            val result = try {
                ServerUpload.upload(sample.wav) { progress ->
                    _uploads.update { it + (name to progress) }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                ServerUpload.Result(
                    error = ServerUpload.Error.Network(
                        error.message?.takeIf { it.isNotBlank() },
                    ),
                )
            } finally {
                _uploads.update { it - name }
                activeJobs.remove(name)
            }
            _events.emit(CaptureUiEvent.UploadFinished(result))
        }
        activeJobs[name] = job
        job.start()
    }

    fun uploadAll() {
        val items = _samples.value
        if (items.isEmpty() || activeJobs.isNotEmpty() || uploadAllJob?.isActive == true) return
        uploadAllJob = viewModelScope.launch {
            var added = 0
            var duplicates = 0
            var failed = 0
            var lastError: ServerUpload.Error? = null
            try {
                for (sample in items) {
                    val name = sample.wav.name
                    if (activeJobs.containsKey(name)) continue
                    _uploads.update { it + (name to 0f) }
                    val deferred = async {
                        ServerUpload.upload(sample.wav) { progress ->
                            _uploads.update { it + (name to progress) }
                        }
                    }
                    activeJobs[name] = deferred
                    try {
                        val result = deferred.await()
                        if (result.ok) {
                            if (result.imported > 0) added++ else if (result.duplicates > 0) duplicates++
                        } else {
                            failed++
                            lastError = result.error
                        }
                    } catch (cancel: CancellationException) {
                        if (!isActive) throw cancel
                    } catch (error: Throwable) {
                        failed++
                        lastError = ServerUpload.Error.Network(
                            error.message?.takeIf { it.isNotBlank() },
                        )
                    } finally {
                        _uploads.update { it - name }
                        activeJobs.remove(name)
                    }
                }
                if (isActive) {
                    _events.emit(
                        CaptureUiEvent.UploadSummary(added, duplicates, failed, lastError),
                    )
                }
            } finally {
                uploadAllJob = null
            }
        }
    }

    fun cancelUpload(name: String) {
        val job = activeJobs.remove(name)
        _uploads.update { it - name }
        job?.cancel()
        _events.tryEmit(CaptureUiEvent.UploadCancelled(name))
    }
}
