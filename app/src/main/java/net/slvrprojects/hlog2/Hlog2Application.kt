package net.slvrprojects.hlog2

import android.app.Application
import net.slvrprojects.crashstystics.CrashReporter
import net.slvrprojects.crashstystics.CrashReporterConfig
import net.slvrprojects.crashstystics.CrashReporterServicesConfig

class Hlog2Application : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        val builder = CrashReporterConfig.Builder()
            .collectBreadcrumbs(false)
            .collectUiClicks(true)
            .collectRootedStatus(false)
            .debugLogging(BuildConfig.DEBUG)
        CrashReporterServicesConfig.loadFromAssets(this, CRASH_CONFIG_ASSET)?.applyTo(builder)
        CrashReporter.init(this, builder.build())
        container = AppContainer(this)
    }

    private companion object {
        const val CRASH_CONFIG_ASSET = "csr-config.json"
    }
}
