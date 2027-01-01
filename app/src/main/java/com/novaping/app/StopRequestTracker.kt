package com.novaping.app

/**
 * Tracks callers waiting for the same HEV shutdown.
 *
 * The service can receive multiple stop commands while native teardown is already
 * in progress. Each request ID must be acknowledged when that teardown completes.
 */
internal class StopRequestTracker {
    private val lock = Any()
    private val pending = LinkedHashSet<String>()

    fun register(requestId: String?) {
        if (requestId.isNullOrBlank()) return
        synchronized(lock) { pending.add(requestId) }
    }

    fun drain(): List<String> = synchronized(lock) {
        pending.toList().also { pending.clear() }
    }
}
