package com.novaping.radioaudit

import org.junit.Assert.assertEquals
import org.junit.Test

class RadioCallbackDiagnosticsTest {
    @Test fun firstCallbackRecordsDelay() {
        val result = RadioCallbackDiagnostics.empty().record(1_250L, 1_000L)
        assertEquals(1, result.callbackCount)
        assertEquals(250L, result.firstCallbackDelayMs)
        assertEquals(null, result.lastCallbackIntervalMs)
    }

    @Test fun subsequentCallbacksRecordIntervalWithoutChangingFirstDelay() {
        val first = RadioCallbackDiagnostics.empty().record(1_250L, 1_000L)
        val second = first.record(1_900L, 1_000L)
        assertEquals(2, second.callbackCount)
        assertEquals(250L, second.firstCallbackDelayMs)
        assertEquals(650L, second.lastCallbackIntervalMs)
    }

    @Test fun invalidTimeDoesNotChangeDiagnostics() {
        val empty = RadioCallbackDiagnostics.empty()
        assertEquals(empty, empty.record(900L, 1_000L))
        assertEquals(empty, empty.record(-1L, 1_000L))
    }
}
