package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NovaPathIntelligenceTest {
    private fun outcome(totalMs: Long, completed: Boolean = true) = RouteProbeOutcome(
        host = "control.example",
        dnsMs = if (completed) 2 else null,
        tcpConnectMs = if (completed) 4 else null,
        tlsHandshakeMs = if (completed) 5 else null,
        httpStatusLineMs = if (completed) 3 else null,
        httpStatus = if (completed) 204 else null,
        totalMs = totalMs
    )

    @Test fun medianAndDispersionProduceStableScore() {
        val result = NovaPathIntelligence.scoreSamples(
            listOf(outcome(40), outcome(42), outcome(44))
        )
        assertTrue(result.eligible)
        assertEquals(42L, result.medianHttpsTotalMs)
        assertEquals(2L, result.medianAbsoluteDeviationMs)
        assertEquals(46L, result.score)
    }

    @Test fun insufficientCompletedSamplesAreNotRecommended() {
        val result = NovaPathIntelligence.scoreSamples(
            listOf(outcome(40), outcome(0, completed = false), outcome(0, completed = false))
        )
        assertTrue(!result.eligible)
        assertNull(result.score)
    }

    @Test fun failuresIncreaseScorePenalty() {
        val clean = NovaPathIntelligence.scoreSamples(
            listOf(outcome(40), outcome(40), outcome(40))
        )
        val unstable = NovaPathIntelligence.scoreSamples(
            listOf(outcome(40), outcome(40), outcome(0, completed = false), outcome(40))
        )
        assertTrue(unstable.score!! > clean.score!!)
    }
}
