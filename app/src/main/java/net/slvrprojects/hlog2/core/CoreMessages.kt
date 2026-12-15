package net.slvrprojects.hlog2.core

import android.content.Context
import net.slvrprojects.hlog2.R
import net.slvrprojects.hlog2.audio.AudioEngine

/** Maps capture errors to localized user-facing messages. */
internal fun Context.audioErrorMessage(error: AudioEngine.Error): String = when (error) {
    AudioEngine.Error.PermissionDenied -> getString(R.string.error_mic_permission)
    AudioEngine.Error.MicrophoneUnavailable -> getString(R.string.error_mic_unavailable)
    is AudioEngine.Error.ReadFailed -> getString(R.string.error_audio_read, error.code)
}
