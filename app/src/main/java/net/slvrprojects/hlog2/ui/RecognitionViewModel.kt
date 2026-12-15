package net.slvrprojects.hlog2.ui

import android.app.Application
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.flow.StateFlow
import net.slvrprojects.hlog2.core.CaptureCore
import net.slvrprojects.hlog2.core.RecognitionCore
import net.slvrprojects.hlog2.service.CaptureService
import net.slvrprojects.hlog2.service.RecognitionService

/** Screen-scoped ViewModel for the callsign recognition tab. */
class RecognitionViewModel(
    private val app: Application,
    private val core: RecognitionCore,
    private val captureCore: CaptureCore,
) : ViewModel() {

    val ui: StateFlow<RecognitionCore.UiState> = core.ui

    fun start() {
        if (captureCore.ui.value.running) {
            CaptureService.stop(app)
        }
        RecognitionService.start(app)
    }

    fun stop() {
        RecognitionService.stop(app)
    }

    fun clearError() {
        core.clearError()
    }
}
