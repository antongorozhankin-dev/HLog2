package net.slvrprojects.hlog2.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import net.slvrprojects.hlog2.Hlog2Application

/** Creates screen ViewModels from the application DI container. */
class Hlog2ViewModelFactory(
    private val app: Hlog2Application,
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        val container = app.container
        val viewModel: ViewModel = when {
            modelClass.isAssignableFrom(RecognitionViewModel::class.java) -> RecognitionViewModel(
                app,
                container.recognitionCore,
                container.captureCore,
            )

            modelClass.isAssignableFrom(CaptureViewModel::class.java) -> CaptureViewModel(
                app,
                container.captureCore,
                container.recognitionCore,
                container.localSampleServer,
            )

            modelClass.isAssignableFrom(LabelingViewModel::class.java) -> LabelingViewModel(app)

            modelClass.isAssignableFrom(UpdateViewModel::class.java) -> UpdateViewModel(
                app,
                container.settings,
            )

            else -> throw IllegalArgumentException("Unknown ViewModel: ${modelClass.name}")
        }
        return viewModel as T
    }
}
