package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionHealthEvaluatorTest {
    private val readyWifi = NetworkContext.from(
        NetworkTransport.WIFI, true, true, false, null, 50000, 10000
    )

    private fun aggregate(host: String, outcomes: List<RouteProbeOutcome>) =
        RouteStatistics.aggregate(outcomes.map { it.copy(host = host) })

    private fun success(host: String, elapsed: Long = 100) = RouteProbeOutcome(
        host = host,
        dnsMs = 10,
        tcpConnectMs = 20,
        tlsHandshakeMs = 30,
        httpStatusLineMs = elapsed,
        httpStatus = 204,
        totalMs = elapsed + 60
    )

    private fun fullCleanSet() = listOf(
        aggregate("google", listOf(success("google"), success("google"), success("google"))),
        aggregate("cloudflare", listOf(success("cloudflare"), success("cloudflare"), success("cloudflare"))),
        aggregate("microsoft", listOf(success("microsoft"), success("microsoft"), success("microsoft")))
    )

    @Test fun nineAttemptsAndSixSuccessesCanPassDataQualityGate() {
        val set = fullCleanSet().toMutableList()
        set[0] = aggregate("google", listOf(
            success("google"), success("google"),
            RouteProbeOutcome("google", failure = RouteProbeFailure.TIMEOUT, totalMs = 1800)
        ))
        val result = ConnectionHealthEvaluator.evaluate(readyWifi, set)
        assertEquals(ConnectionHealthState.REGULAR_OBSERVATIONS, result.state)
        assertEquals(9, result.attemptedSamples)
        assertEquals(8, result.successfulHttpsResponses)
    }

    @Test fun fewerThanSixSuccessfulResponsesIsInsufficient() {
        val set = fullCleanSet().toMutableList()
        set[0] = aggregate("google", listOf(
            success("google"),
            RouteProbeOutcome("google", failure = RouteProbeFailure.TIMEOUT, totalMs = 1800),
            RouteProbeOutcome("google", failure = RouteProbeFailure.TIMEOUT, totalMs = 1800)
        ))
        set[1] = aggregate("cloudflare", listOf(
            success("cloudflare"),
            RouteProbeOutcome("cloudflare", failure = RouteProbeFailure.DNS, totalMs = 20),
            RouteProbeOutcome("cloudflare", failure = RouteProbeFailure.DNS, totalMs = 20)
        ))
        set[2] = aggregate("microsoft", listOf(
            success("microsoft"),
            RouteProbeOutcome("microsoft", failure = RouteProbeFailure.TLS_HANDSHAKE, totalMs = 80),
            RouteProbeOutcome("microsoft", failure = RouteProbeFailure.TLS_HANDSHAKE, totalMs = 80)
        ))
        val result = ConnectionHealthEvaluator.evaluate(readyWifi, set)
        assertEquals(ConnectionHealthState.INSUFFICIENT_DATA, result.state)
        assertEquals(3, result.successfulHttpsResponses)
    }

    @Test fun incompleteNineAttemptSetIsInsufficientEvenWithSixSuccesses() {
        val set = listOf(
            aggregate("google", listOf(success("google"), success("google"), success("google"))),
            aggregate("cloudflare", listOf(success("cloudflare"), success("cloudflare"), success("cloudflare")))
        )
        assertEquals(
            ConnectionHealthState.INSUFFICIENT_DATA,
            ConnectionHealthEvaluator.evaluate(readyWifi, set).state
        )
    }

    @Test fun repeatedFailuresAreAnomaliesOnlyAfterQualityGate() {
        val set = fullCleanSet().toMutableList()
        set[0] = aggregate("google", listOf(
            RouteProbeOutcome("google", failure = RouteProbeFailure.DNS, totalMs = 20),
            RouteProbeOutcome("google", failure = RouteProbeFailure.DNS, totalMs = 20),
            success("google")
        ))
        val result = ConnectionHealthEvaluator.evaluate(readyWifi, set)
        assertEquals(ConnectionHealthState.ANOMALIES_OBSERVED, result.state)
    }

    @Test fun unvalidatedNetworkTakesPrecedenceOverProbeData() {
        val notReady = readyWifi.copy(internetValidated = false)
        assertEquals(
            ConnectionHealthState.NETWORK_NOT_READY,
            ConnectionHealthEvaluator.evaluate(notReady, fullCleanSet()).state
        )
    }

    @Test fun suspendedMonitoringDoesNotClaimCurrentStability() {
        val result = ConnectionHealthEvaluator.evaluate(
            readyWifi, fullCleanSet(), monitoringActive = false
        )
        assertEquals(ConnectionHealthState.MONITORING_SUSPENDED, result.state)
        assertTrue(result.explanation.contains("suspendue"))
    }

    @Test fun matchRttIsAlwaysExplicitlyUnmeasured() {
        val result = ConnectionHealthEvaluator.evaluate(readyWifi, fullCleanSet())
        assertTrue(result.gameMatchRttLabel.contains("non mesuré"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsImpossibleMinimumSampleThreshold() {
        ConnectionHealthEvaluator.evaluate(
            readyWifi, emptyList(), minimumSuccessfulResponses = 10
        )
    }
}
