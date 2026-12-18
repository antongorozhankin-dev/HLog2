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
import net.slvrprojects.hlog2.core.LocalSampleServer
import net.slvrprojects.hlog2.core.RecognitionCore
import net.slvrprojects.hlog2.core.SampleStore
import net.slvrprojects.hlog2.core.ServerUpload
import net.slvrprojects.hlog2.core.UploadTelemetry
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
    private val localSampleServer: LocalSampleServer,
) : ViewModel() {

    val ui: StateFlow<CaptureCore.UiState> = core.ui
    val exportStatus: StateFlow<LocalSampleServer.Status> = localSampleServer.status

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

    fun setRecorderCallsign(callsign: String) = core.setRecorderCallsign(callsign)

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
            val startedAt = System.nanoTime()
            UploadTelemetry.started(sample.wav, UploadTelemetry.MODE_SINGLE)
            val result = try {
                ServerUpload.upload(sample.wav, uploadCallsign(sample.wav)) { progress ->
                    _uploads.update { it + (name to progress) }
                }
            } catch (cancel: CancellationException) {
                UploadTelemetry.cancelled(
                    name,
                    UploadTelemetry.MODE_SINGLE,
                    elapsedMs(startedAt),
                )
                throw cancel
            } catch (error: Throwable) {
                ServerUpload.Result(
                    error = ServerUpload.Error.Network(
                        error.message?.takeIf { it.isNotBlank() },
                        error,
                    ),
                )
            } finally {
                _uploads.update { it - name }
                activeJobs.remove(name)
            }
            val durationMs = elapsedMs(startedAt)
            if (result.ok) {
                core.markSampleUploaded(sample)
                UploadTelemetry.succeeded(
                    sample.wav,
                    result,
                    UploadTelemetry.MODE_SINGLE,
                    durationMs,
                )
            } else {
                UploadTelemetry.failed(
                    sample.wav,
                    result.error,
                    UploadTelemetry.MODE_SINGLE,
                    durationMs,
                )
            }
            _events.emit(CaptureUiEvent.UploadFinished(result))
        }
        activeJobs[name] = job
        job.start()
    }

    fun uploadAll() {
        val items = _samples.value.filterNot { it.uploaded }
        if (items.isEmpty() || activeJobs.isNotEmpty() || uploadAllJob?.isActive == true) return
        uploadAllJob = viewModelScope.launch {
            val allStartedAt = System.nanoTime()
            UploadTelemetry.allStarted(items.size, items.sumOf { it.wav.length() })
            var added = 0
            var duplicates = 0
            var failed = 0
            var lastError: ServerUpload.Error? = null
            try {
                for (sample in items) {
                    val name = sample.wav.name
                    if (activeJobs.containsKey(name)) continue
                    _uploads.update { it + (name to 0f) }
                    val startedAt = System.nanoTime()
                    UploadTelemetry.started(sample.wav, UploadTelemetry.MODE_ALL)
                    val deferred = async {
                        ServerUpload.upload(sample.wav, uploadCallsign(sample.wav)) { progress ->
                            _uploads.update { it + (name to progress) }
                        }
                    }
                    activeJobs[name] = deferred
                    try {
                        val result = deferred.await()
                        val durationMs = elapsedMs(startedAt)
                        if (result.ok) {
                            if (result.imported > 0) {
                                added++
                            } else if (result.duplicates > 0) {
                                duplicates++
                            }
                            core.markSampleUploaded(sample)
                            UploadTelemetry.succeeded(
                                sample.wav,
                                result,
                                UploadTelemetry.MODE_ALL,
                                durationMs,
                            )
                        } else {
                            failed++
                            lastError = result.error
                            UploadTelemetry.failed(
                                sample.wav,
                                result.error,
                                UploadTelemetry.MODE_ALL,
                                durationMs,
                            )
                        }
                    } catch (cancel: CancellationException) {
                        UploadTelemetry.cancelled(
                            name,
                            UploadTelemetry.MODE_ALL,
                            elapsedMs(startedAt),
                        )
                        if (!isActive) throw cancel
                    } catch (error: Throwable) {
                        failed++
                        lastError = ServerUpload.Error.Network(
                            error.message?.takeIf { it.isNotBlank() },
                            error,
                        )
                        UploadTelemetry.failed(
                            sample.wav,
                            lastError,
                            UploadTelemetry.MODE_ALL,
                            elapsedMs(startedAt),
                        )
                    } finally {
                        _uploads.update { it - name }
                        activeJobs.remove(name)
                    }
                }
                if (isActive) {
                    val durationMs = elapsedMs(allStartedAt)
                    UploadTelemetry.summary(
                        UploadTelemetry.MODE_ALL,
                        items.size,
                        added,
                        duplicates,
                        failed,
                        lastError,
                        durationMs,
                    )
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

    fun startPcExport() = localSampleServer.start()

    fun stopPcExport() = localSampleServer.stop()

    fun refreshPcExportAddress() = localSampleServer.refreshAddresses()

    override fun onCleared() {
        localSampleServer.stop()
        super.onCleared()
    }

    private fun uploadCallsign(wav: File): String =
        SampleStore.recorderCallsignForFile(wav).ifBlank {
            ui.value.recorderCallsign.trim()
        }

    private fun elapsedMs(startedNanos: Long): Long =
        (System.nanoTime() - startedNanos) / 1_000_000L
}
