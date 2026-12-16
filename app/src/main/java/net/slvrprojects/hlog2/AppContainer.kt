package net.slvrprojects.hlog2

import android.app.Application
import net.slvrprojects.hlog2.core.CallsignLog
import net.slvrprojects.hlog2.core.LocalSampleServer
import net.slvrprojects.hlog2.core.CaptureCore
import net.slvrprojects.hlog2.core.RecognitionCore
import net.slvrprojects.hlog2.core.SampleStore
import net.slvrprojects.hlog2.core.Settings

/**
 * Manual dependency injection container owned by [Hlog2Application].
 *
 * Keeps application-scoped state out of global `object` singletons and holds
 * only the application context, never an Activity.
 */
class AppContainer(application: Application) {

    private val appContext = application.applicationContext

    val settings = Settings(appContext)
    val sampleStore = SampleStore(appContext)
    val localSampleServer = LocalSampleServer(sampleStore.dir)
    val callsignLog = CallsignLog(appContext)
    val captureCore = CaptureCore(appContext, sampleStore, settings)
    val recognitionCore = RecognitionCore(appContext, callsignLog)
}
