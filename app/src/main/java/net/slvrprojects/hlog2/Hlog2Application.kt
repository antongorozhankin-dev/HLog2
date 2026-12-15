package net.slvrprojects.hlog2

import android.app.Application
import net.slvrprojects.crashstystics.CrashReporter
import net.slvrprojects.crashstystics.CrashReporterConfig

class Hlog2Application : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        val config = CrashReporterConfig.Builder()
            .endpoint(BuildConfig.CRASH_ENDPOINT)
            .apiKey(BuildConfig.CRASH_API_KEY)
            .collectBreadcrumbs(false)
            .collectUiClicks(true)
            .collectRootedStatus(false)
            .debugLogging(BuildConfig.DEBUG)
            .build()
        CrashReporter.init(this, config)
        container = AppContainer(this)
    }
}
