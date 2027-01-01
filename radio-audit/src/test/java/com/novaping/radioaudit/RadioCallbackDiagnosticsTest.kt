package com.novaping.radioaudit

import org.junit.Assert.assertEquals
import org.junit.Test

class RadioCallbackDiagnosticsTest {
    @Test fun firstCallbackRecordsDelay() {
        val result = RadioCallbackDiagnostics.empty().record(1_250L, 1_000L)
        assertEquals(1, result.callbackCount)
        assertEquals(250L, result.firstCallbackDelayMs)
        assertEquals(null, result.lastCallbackIntervalMs)
        assertEquals(null, result.longestCallbackIntervalMs)
    }

    @Test fun subsequentCallbacksRecordLastAndLongestIntervals() {
        val first = RadioCallbackDiagnostics.empty().record(1_250L, 1_000L)
        val second = first.record(1_900L, 1_000L).record(2_100L, 1_000L)
        assertEquals(3, second.callbackCount)
        assertEquals(250L, second.firstCallbackDelayMs)
        assertEquals(200L, second.lastCallbackIntervalMs)
        assertEquals(650L, second.longestCallbackIntervalMs)
    }

    @Test fun invalidOrOutOfOrderTimeDoesNotChangeDiagnostics() {
        val empty = RadioCallbackDiagnostics.empty()
        assertEquals(empty, empty.record(900L, 1_000L))
        assertEquals(empty, empty.record(-1L, 1_000L))

        val first = empty.record(1_250L, 1_000L)
        assertEquals(first, first.record(1_250L, 1_000L))
        assertEquals(first, first.record(1_200L, 1_000L))
    }
}
