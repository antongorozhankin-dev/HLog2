package net.slvrprojects.hlog2.ui

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import net.slvrprojects.hlog2.R
import java.io.File

/** Shares a sample or a zip with any installed app (messenger, cloud). */
fun shareFile(context: Context, file: File, mimeType: String = "audio/wav", title: String? = null) {
    val chooserTitle = title ?: context.getString(R.string.share_title)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = mimeType
        putExtra(Intent.EXTRA_STREAM, uriFor(context, file))
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, chooserTitle))
}

internal fun formatSize(context: Context, bytes: Long): String = when {
    bytes < 1024 -> context.getString(R.string.size_bytes, bytes.toInt())
    bytes < 1024 * 1024 -> context.getString(R.string.size_kb, bytes / 1024.0)
    else -> context.getString(R.string.size_mb, bytes / (1024.0 * 1024.0))
}

private fun uriFor(context: Context, file: File) = FileProvider.getUriForFile(
    context,
    "${context.packageName}.fileprovider",
    file,
)
