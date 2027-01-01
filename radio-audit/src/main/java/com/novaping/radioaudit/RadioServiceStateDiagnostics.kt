package com.novaping.radioaudit

/**
 * Bounded, monotonic history of Android cellular service-state changes.
 * Timestamps are SystemClock.elapsedRealtime() milliseconds.
 */
data class RadioServiceStateDiagnostics(
    val currentState: State,
    val transitions: List<Transition>
) {
    enum class State { UNKNOWN, IN_SERVICE, OUT_OF_SERVICE, EMERGENCY_ONLY, POWER_OFF }

    data class Transition(val state: State, val atElapsedMs: Long)

    companion object {
        const val MAX_HISTORY = 20
        fun empty() = RadioServiceStateDiagnostics(State.UNKNOWN, emptyList())
    }

    fun record(state: State, atElapsedMs: Long): RadioServiceStateDiagnostics {
        if (atElapsedMs < 0L || (transitions.lastOrNull()?.atElapsedMs?.let { atElapsedMs < it } == true)) {
            return this
        }
        if (state == currentState) return this
        val updated = transitions + Transition(state, atElapsedMs)
        return copy(currentState = state, transitions = updated.takeLast(MAX_HISTORY))
    }
}
