package net.slvrprojects.hlog2.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.slvrprojects.hlog2.core.AppVersion
import net.slvrprojects.hlog2.core.ReleaseChecker
import net.slvrprojects.hlog2.core.Settings
import net.slvrprojects.hlog2.core.UpdateCheckThrottle

data class UpdateInfo(
    val currentVersion: String,
    val release: ReleaseChecker.Release,
)

/**
 * Checks the published version file on activity resume, at most once per
 * [UpdateCheckThrottle.DEFAULT_INTERVAL_MS], and exposes a newer release.
 */
class UpdateViewModel(
    application: Application,
    private val settings: Settings,
) : AndroidViewModel(application) {

    private val _update = MutableStateFlow<UpdateInfo?>(null)
    val update: StateFlow<UpdateInfo?> = _update.asStateFlow()

    private var checking = false

    /** Called from Activity.onResume(); throttled by the persisted last-check time. */
    fun onResume() {
        if (checking) return
        val nowMs = System.currentTimeMillis()
        if (!UpdateCheckThrottle.shouldCheck(settings.lastUpdateCheckAtMs, nowMs)) return
        settings.lastUpdateCheckAtMs = nowMs
        checking = true
        viewModelScope.launch {
            try {
                val version = AppVersion.load(getApplication())
                val release = withContext(Dispatchers.IO) {
                    ReleaseChecker.checkForUpdate(version.name)
                }
                if (release != null) {
                    _update.value = UpdateInfo(version.name, release)
                }
            } finally {
                checking = false
            }
        }
    }

    fun dismiss() {
        _update.value = null
    }
}
