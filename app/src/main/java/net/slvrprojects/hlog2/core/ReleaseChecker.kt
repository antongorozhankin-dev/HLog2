package net.slvrprojects.hlog2.core

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/** Checks the latest published GitHub release and compares its version. */
object ReleaseChecker {

    private const val REPO_OWNER = "antongorozhankin-dev"
    private const val REPO_NAME = "HLog2"
    private const val LATEST_RELEASE_API =
        "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"
    const val RELEASES_URL = "https://github.com/$REPO_OWNER/$REPO_NAME/releases/latest"

    data class Release(
        val tagName: String,
        val versionName: String,
        val title: String?,
        val url: String,
    )

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .cache(null)
            .build()
    }

    fun normalizeVersion(raw: String): String =
        raw.trim().removePrefix("v").removePrefix("V")

    private fun parseVersion(raw: String): List<Int>? {
        val core = normalizeVersion(raw)
            .substringBefore('-')
            .substringBefore('+')
        if (core.isEmpty()) return null
        val parts = core.split('.')
        if (parts.size > 4) return null
        return parts.map { it.toIntOrNull() ?: return null }
    }

    /** Returns true when [latest] is a strictly newer dotted numeric version than [current]. */
    fun isNewerVersion(latest: String, current: String): Boolean {
        val latestParts = parseVersion(latest) ?: return false
        val currentParts = parseVersion(current) ?: return false
        val size = maxOf(latestParts.size, currentParts.size)
        for (index in 0 until size) {
            val latestPart = latestParts.getOrElse(index) { 0 }
            val currentPart = currentParts.getOrElse(index) { 0 }
            if (latestPart != currentPart) return latestPart > currentPart
        }
        return false
    }

    /** Fetches the latest release and returns it only when it is newer than [currentVersion]. */
    suspend fun checkForUpdate(currentVersion: String): Release? {
        val release = fetchLatestRelease(currentVersion) ?: return null
        return release.takeIf { isNewerVersion(it.versionName, currentVersion) }
    }

    private suspend fun fetchLatestRelease(currentVersion: String): Release? {
        val request = Request.Builder()
            .url(LATEST_RELEASE_API)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "$REPO_NAME/${normalizeVersion(currentVersion)}")
            .get()
            .build()
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    val release = runCatching {
                        response.use {
                            if (!it.isSuccessful) null else parseRelease(it.body.string())
                        }
                    }.getOrNull()
                    if (continuation.isActive) continuation.resume(release)
                }
            })
        }
    }

    private fun parseRelease(body: String): Release? {
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
        if (json.optBoolean("draft", false) || json.optBoolean("prerelease", false)) return null
        val tag = json.optString("tag_name").trim()
        if (tag.isEmpty()) return null
        val url = json.optString("html_url").trim().ifEmpty { RELEASES_URL }
        val title = json.optString("name").trim().takeIf { it.isNotEmpty() }
        return Release(
            tagName = tag,
            versionName = normalizeVersion(tag),
            title = title,
            url = url,
        )
    }
}
