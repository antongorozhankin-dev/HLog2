package net.slvrprojects.hlog2.core

import android.content.Context
import androidx.core.content.edit

/** Small persisted settings store. */
class Settings(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("hlog2", Context.MODE_PRIVATE)

    var memoHidden: Boolean
        get() = prefs.getBoolean(KEY_MEMO_HIDDEN, false)
        set(value) = prefs.edit { putBoolean(KEY_MEMO_HIDDEN, value) }

    /** Informational callsign of the operator who records the sample parts. */
    var recorderCallsign: String
        get() = prefs.getString(KEY_RECORDER_CALLSIGN, "").orEmpty().trim().take(MAX_CALLSIGN_LENGTH)
        set(value) = prefs.edit {
            putString(KEY_RECORDER_CALLSIGN, value.trim().take(MAX_CALLSIGN_LENGTH))
        }

    /** Wall-clock time of the last update check attempt, or 0 if never checked. */
    var lastUpdateCheckAtMs: Long
        get() = prefs.getLong(KEY_LAST_UPDATE_CHECK_AT, 0L)
        set(value) = prefs.edit { putLong(KEY_LAST_UPDATE_CHECK_AT, value) }

    private companion object {
        const val KEY_MEMO_HIDDEN = "memo_hidden"
        const val KEY_RECORDER_CALLSIGN = "recorder_callsign"
        const val KEY_LAST_UPDATE_CHECK_AT = "last_update_check_at"
        const val MAX_CALLSIGN_LENGTH = 64
    }
}
