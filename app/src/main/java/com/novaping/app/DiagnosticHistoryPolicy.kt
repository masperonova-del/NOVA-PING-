package com.novaping.app

/**
 * Prevents diagnostic runs that never started a probe from creating empty history entries.
 * Any run with at least one completed probe attempt is worth preserving, even after an error.
 */
object DiagnosticHistoryPolicy {
    fun shouldPersist(attemptedRequests: Int): Boolean = attemptedRequests > 0
}
