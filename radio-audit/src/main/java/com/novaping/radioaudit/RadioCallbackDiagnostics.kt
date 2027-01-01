package com.novaping.radioaudit

/**
 * Pure timing model for Android signal callbacks.
 * Times use SystemClock.elapsedRealtime() milliseconds.
 */
data class RadioCallbackDiagnostics(
    val callbackCount: Int,
    val firstCallbackDelayMs: Long?,
    val lastCallbackIntervalMs: Long?,
    val longestCallbackIntervalMs: Long?,
    val lastCallbackAtElapsedMs: Long?
) {
    companion object {
        fun empty() = RadioCallbackDiagnostics(0, null, null, null, null)
    }

    fun record(callbackAtElapsedMs: Long, collectionStartedAtElapsedMs: Long): RadioCallbackDiagnostics {
        if (callbackAtElapsedMs < 0L || collectionStartedAtElapsedMs < 0L ||
            callbackAtElapsedMs < collectionStartedAtElapsedMs ||
            (lastCallbackAtElapsedMs != null && callbackAtElapsedMs <= lastCallbackAtElapsedMs)
        ) return this

        val interval = lastCallbackAtElapsedMs?.let { callbackAtElapsedMs - it }
        return copy(
            callbackCount = callbackCount + 1,
            firstCallbackDelayMs = firstCallbackDelayMs ?: (callbackAtElapsedMs - collectionStartedAtElapsedMs),
            lastCallbackIntervalMs = interval,
            longestCallbackIntervalMs = listOfNotNull(longestCallbackIntervalMs, interval).maxOrNull(),
            lastCallbackAtElapsedMs = callbackAtElapsedMs
        )
    }
}
