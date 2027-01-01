package com.novaping.radioaudit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class RadioServiceStateDiagnosticsTest {
    @Test fun recordsStateChangesWithElapsedRealtime() {
        val first = RadioServiceStateDiagnostics.empty()
            .record(RadioServiceStateDiagnostics.State.IN_SERVICE, 100L)
            .record(RadioServiceStateDiagnostics.State.OUT_OF_SERVICE, 250L)
        assertEquals(RadioServiceStateDiagnostics.State.OUT_OF_SERVICE, first.currentState)
        assertEquals(
            listOf(
                RadioServiceStateDiagnostics.Transition(RadioServiceStateDiagnostics.State.IN_SERVICE, 100L),
                RadioServiceStateDiagnostics.Transition(RadioServiceStateDiagnostics.State.OUT_OF_SERVICE, 250L)
            ),
            first.transitions
        )
    }

    @Test fun ignoresDuplicateStates() {
        val first = RadioServiceStateDiagnostics.empty()
            .record(RadioServiceStateDiagnostics.State.IN_SERVICE, 100L)
        assertEquals(first, first.record(RadioServiceStateDiagnostics.State.IN_SERVICE, 200L))
    }

    @Test fun rejectsNegativeAndOutOfOrderTimestamps() {
        val first = RadioServiceStateDiagnostics.empty()
            .record(RadioServiceStateDiagnostics.State.IN_SERVICE, 100L)
        assertEquals(first, first.record(RadioServiceStateDiagnostics.State.OUT_OF_SERVICE, -1L))
        assertEquals(first, first.record(RadioServiceStateDiagnostics.State.OUT_OF_SERVICE, 99L))
    }

    @Test fun retainsOnlyMostRecentTwentyTransitions() {
        var result = RadioServiceStateDiagnostics.empty()
        repeat(25) { index ->
            val state = if (index % 2 == 0) RadioServiceStateDiagnostics.State.IN_SERVICE
                else RadioServiceStateDiagnostics.State.OUT_OF_SERVICE
            result = result.record(state, index.toLong() + 1L)
        }
        assertEquals(RadioServiceStateDiagnostics.MAX_HISTORY, result.transitions.size)
        assertEquals(6L, result.transitions.first().atElapsedMs)
        assertEquals(25L, result.transitions.last().atElapsedMs)
    }
}
