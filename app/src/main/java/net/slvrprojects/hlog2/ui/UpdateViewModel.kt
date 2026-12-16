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

data class UpdateInfo(
    val currentVersion: String,
    val release: ReleaseChecker.Release,
)

/** Checks the published version file once per screen lifetime and exposes a newer release if found. */
class UpdateViewModel(application: Application) : AndroidViewModel(application) {

    private val _update = MutableStateFlow<UpdateInfo?>(null)
    val update: StateFlow<UpdateInfo?> = _update.asStateFlow()

    init {
        viewModelScope.launch {
            val version = AppVersion.load(application)
            val release = withContext(Dispatchers.IO) {
                ReleaseChecker.checkForUpdate(version.name)
            }
            if (release != null) {
                _update.value = UpdateInfo(version.name, release)
            }
        }
    }

    fun dismiss() {
        _update.value = null
    }
}
