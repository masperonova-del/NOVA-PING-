package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpsCycleQualityTest {
    private val wifi = NetworkObservation(
        networkId = "wifi-1",
        transport = NetworkTransport.WIFI,
        internetAvailable = true,
        validated = true
    )

    private fun stableTraces(count: Int) = List(count) { index ->
        ProbeAttemptTrace(index.toLong(), index + 1L, wifi, wifi)
    }

    @Test fun fiveCompletedStableAttemptsProduceCycleMedian() {
        val outcomes = listOf(20L, 40L, 30L, 50L, 10L).map { ProbeOutcome(elapsedMs = it) }
        val summary = HttpsCycleQuality.summarize(outcomes, stableTraces(5))

        assertTrue(summary.isComplete)
        assertEquals(30L, summary.medianMs)
    }

    @Test fun partialCycleKeepsNoExploitableMedian() {
        val outcomes = listOf(20L, 40L, 30L).map { ProbeOutcome(elapsedMs = it) }
        val summary = HttpsCycleQuality.summarize(outcomes, stableTraces(3))

        assertFalse(summary.isComplete)
        assertNull(summary.medianMs)
    }

    @Test fun networkChangeDuringAttemptInvalidatesWholeCycleMedian() {
        val mobileNotYetValidated = wifi.copy(
            networkId = "mobile-2",
            transport = NetworkTransport.CELLULAR,
            validated = false
        )
        val traces = stableTraces(4) + ProbeAttemptTrace(5L, 6L, wifi, mobileNotYetValidated)
        val outcomes = listOf(20L, 40L, 30L, 50L, 10L).map { ProbeOutcome(elapsedMs = it) }

        val summary = HttpsCycleQuality.summarize(outcomes, traces)

        assertFalse(summary.isComplete)
        assertNull(summary.medianMs)
    }

    @Test fun completeCycleWithNoHttpResponseHasNoMedian() {
        val outcomes = List(5) { ProbeOutcome(failure = ProbeFailure.TIMEOUT) }
        val summary = HttpsCycleQuality.summarize(outcomes, stableTraces(5))

        assertTrue(summary.isComplete)
        assertNull(summary.medianMs)
    }

    @Test fun fiveOutcomesWithMissingNetworkTraceAreNotComplete() {
        val outcomes = listOf(20L, 40L, 30L, 50L, 10L).map { ProbeOutcome(elapsedMs = it) }
        val summary = HttpsCycleQuality.summarize(outcomes, stableTraces(4))

        assertFalse(summary.isComplete)
        assertNull(summary.medianMs)
    }
}
