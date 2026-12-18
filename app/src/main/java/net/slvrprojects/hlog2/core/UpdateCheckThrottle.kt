package net.slvrprojects.hlog2.core

/** Decides whether enough time has passed since the previous update check. */
object UpdateCheckThrottle {

    /** Default minimum interval between update requests: 10 minutes. */
    const val DEFAULT_INTERVAL_MS: Long = 10 * 60 * 1000L

    fun shouldCheck(
        lastCheckAtMs: Long,
        nowMs: Long,
        intervalMs: Long = DEFAULT_INTERVAL_MS,
    ): Boolean {
        if (lastCheckAtMs <= 0L) return true
        if (intervalMs <= 0L) return true
        if (nowMs < lastCheckAtMs) return true
        return nowMs - lastCheckAtMs >= intervalMs
    }
}
