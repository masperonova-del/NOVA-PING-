package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelSessionEvidenceTest {

    private fun snapshot(
        tcpAttempts: Long = 0L,
        tcpSuccesses: Long = 0L,
        tcpFailures: Long = 0L,
        tcpUp: Long = 0L,
        tcpDown: Long = 0L,
        tcpErrors: Long = 0L,
        halfCloses: Long = 0L,
        udpAdmitted: Long = 0L,
        udpSent: Long = 0L,
        udpSendFailures: Long = 0L,
        udpReceived: Long = 0L,
        udpForwarded: Long = 0L,
        udpForwardFailures: Long = 0L
    ) = TunnelDataPathMetrics.Snapshot(
        tcpConnectAttempts = tcpAttempts,
        tcpConnectSuccesses = tcpSuccesses,
        tcpConnectFailures = tcpFailures,
        tcpClientToUpstreamBytes = tcpUp,
        tcpUpstreamToClientBytes = tcpDown,
        tcpCopyErrors = tcpErrors,
        tcpHalfCloseSuccesses = halfCloses,
        udpClientDatagramsAdmitted = udpAdmitted,
        udpUpstreamSendSuccesses = udpSent,
        udpUpstreamSendFailures = udpSendFailures,
        udpUpstreamDatagramsReceived = udpReceived,
        udpClientResponseForwards = udpForwarded,
        udpClientResponseForwardFailures = udpForwardFailures
    )

    @Test
    fun computesOnlyTheDeltaSinceThisSessionBaseline() {
        val evidence = TunnelSessionEvidence.begin(
            sessionId = "vpn-session-a",
            initialSnapshot = snapshot(tcpAttempts = 10, tcpUp = 500, udpAdmitted = 20),
            startedAtElapsedRealtimeMs = 1_000
        )

        val result = evidence.finish(
            finalSnapshot = snapshot(tcpAttempts = 13, tcpSuccesses = 2, tcpUp = 900, udpAdmitted = 27),
            finishedAtElapsedRealtimeMs = 4_000,
            workersTerminationConfirmed = true
        )

        assertEquals(TunnelSessionEvidence.Status.COMPLETE, result.status)
        assertEquals(3L, result.delta.tcpConnectAttempts)
        assertEquals(2L, result.delta.tcpConnectSuccesses)
        assertEquals(400L, result.delta.tcpClientToUpstreamBytes)
        assertEquals(7L, result.delta.udpClientDatagramsAdmitted)
        assertEquals(3_000L, result.durationMs)
        assertFalse(result.countersResetObserved)
    }

    @Test
    fun successiveSessionsKeepIndependentBaselines() {
        val first = TunnelSessionEvidence.begin("first", snapshot(tcpAttempts = 5), 100)
        val firstResult = first.finish(snapshot(tcpAttempts = 8), 200, true)

        val second = TunnelSessionEvidence.begin("second", snapshot(tcpAttempts = 8), 300)
        val secondResult = second.finish(snapshot(tcpAttempts = 10), 500, true)

        assertEquals(3L, firstResult.delta.tcpConnectAttempts)
        assertEquals(2L, secondResult.delta.tcpConnectAttempts)
        assertEquals("first", firstResult.sessionId)
        assertEquals("second", secondResult.sessionId)
    }

    @Test
    fun workerTimeoutProducesIncompleteEvidence() {
        val evidence = TunnelSessionEvidence.begin("timeout", snapshot(), 100)
        val result = evidence.finish(snapshot(tcpAttempts = 1), 200, false)

        assertEquals(TunnelSessionEvidence.Status.INCOMPLETE, result.status)
        assertFalse(result.workersTerminationConfirmed)
    }

    @Test
    fun startupFailureHasExplicitStatus() {
        val evidence = TunnelSessionEvidence.begin("startup-failure", snapshot(), 100)
        val result = evidence.finish(
            finalSnapshot = snapshot(tcpAttempts = 1),
            finishedAtElapsedRealtimeMs = 150,
            workersTerminationConfirmed = true,
            startFailed = true
        )

        assertEquals(TunnelSessionEvidence.Status.START_FAILED, result.status)
    }

    @Test
    fun counterResetIsFlaggedAndCurrentValueIsCountedAsNewInterval() {
        val evidence = TunnelSessionEvidence.begin(
            "reset",
            snapshot(tcpAttempts = 9, udpAdmitted = 12),
            100
        )
        val result = evidence.finish(
            finalSnapshot = snapshot(tcpAttempts = 2, udpAdmitted = 15),
            finishedAtElapsedRealtimeMs = 200,
            workersTerminationConfirmed = true
        )

        assertTrue(result.countersResetObserved)
        assertEquals(2L, result.delta.tcpConnectAttempts)
        assertEquals(3L, result.delta.udpClientDatagramsAdmitted)
    }

    @Test
    fun finishIsIdempotentAndKeepsTheFirstTerminalSnapshot() {
        val evidence = TunnelSessionEvidence.begin("once", snapshot(), 100)
        val first = evidence.finish(snapshot(tcpAttempts = 2), 200, true)
        val second = evidence.finish(snapshot(tcpAttempts = 99), 900, false)

        assertSame(first, second)
        assertEquals(2L, second.delta.tcpConnectAttempts)
        assertNotNull(evidence.result())
    }

    @Test
    fun durationNeverBecomesNegative() {
        val evidence = TunnelSessionEvidence.begin("clock", snapshot(), 500)
        val result = evidence.finish(snapshot(), 400, true)
        assertEquals(0L, result.durationMs)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsBlankSessionId() {
        TunnelSessionEvidence.begin("", snapshot(), 0)
    }
}
