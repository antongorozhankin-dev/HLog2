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

    private companion object {
        const val KEY_MEMO_HIDDEN = "memo_hidden"
        const val KEY_RECORDER_CALLSIGN = "recorder_callsign"
        const val MAX_CALLSIGN_LENGTH = 64
    }
}
