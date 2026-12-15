package net.slvrprojects.hlog2.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import net.slvrprojects.hlog2.R
import java.io.File
import java.util.Locale

/** Dataset collection address: pressing the mail button always targets it. */
const val DATASET_EMAIL = "anton.gorozhankin@gmail.com"

/** Shares a sample or a zip with any installed app (mail, messenger, cloud). */
fun shareFile(context: Context, file: File, mimeType: String = "audio/wav", title: String? = null) {
    val chooserTitle = title ?: context.getString(R.string.share_title)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = mimeType
        putExtra(Intent.EXTRA_STREAM, uriFor(context, file))
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, chooserTitle))
}

/**
 * Opens the mail composer with [DATASET_EMAIL] already in the "To" field and the
 * sample attached.
 *
 * ACTION_SEND is needed to carry an attachment (ACTION_SENDTO cannot). To keep
 * the picker to email clients, installed mail apps are looked up by their
 * mailto: handler and each one gets an explicit ACTION_SEND target. A plain
 * selector is not used: on Android 11+ it can fail to resolve mail clients.
 */
fun emailFile(context: Context, file: File, mimeType: String = "audio/wav") {
    fun buildSend(): Intent = Intent(Intent.ACTION_SEND).apply {
        type = mimeType
        putExtra(Intent.EXTRA_EMAIL, arrayOf(DATASET_EMAIL))
        putExtra(
            Intent.EXTRA_SUBJECT,
            context.getString(R.string.email_subject, file.name),
        )
        putExtra(
            Intent.EXTRA_TEXT,
            context.getString(R.string.email_body, file.name, formatSize(context, file.length())),
        )
        putExtra(Intent.EXTRA_STREAM, uriFor(context, file))
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    val mailPackages = mailPackages(context)
    try {
        when {
            mailPackages.isEmpty() -> startGenericChooser(context, buildSend())
            mailPackages.size == 1 -> {
                context.startActivity(buildSend().setPackage(mailPackages.first()))
            }
            else -> {
                val first = buildSend().setPackage(mailPackages.first())
                val rest = mailPackages.drop(1)
                    .map { pkg -> buildSend().setPackage(pkg) }
                    .toTypedArray()
                val chooser = Intent.createChooser(
                    first,
                    context.getString(R.string.share_chooser_email),
                )
                    .putExtra(Intent.EXTRA_INITIAL_INTENTS, rest)
                context.startActivity(chooser)
            }
        }
    } catch (_: ActivityNotFoundException) {
        // The mail app turned out not to accept audio attachments: fall back to
        // the normal share sheet, the recipient is still prefilled.
        startGenericChooser(context, buildSend())
    }
}

private fun startGenericChooser(context: Context, intent: Intent) {
    try {
        context.startActivity(
            Intent.createChooser(intent, context.getString(R.string.share_chooser_email)),
        )
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, R.string.share_no_app, Toast.LENGTH_LONG).show()
    }
}

@Suppress("QueryPermissionsNeeded")
private fun mailPackages(context: Context): List<String> = context.packageManager
    .queryIntentActivities(Intent(Intent.ACTION_SENDTO, "mailto:".toUri()), 0)
    .map { it.activityInfo.packageName }
    .distinct()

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
