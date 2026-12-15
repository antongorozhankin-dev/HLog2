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

    private companion object {
        const val KEY_MEMO_HIDDEN = "memo_hidden"
    }
}
