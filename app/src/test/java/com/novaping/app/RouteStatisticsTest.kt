package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Test

class RouteStatisticsTest {
    @Test
    fun phaseVariationDoesNotBridgeAcrossFailedAttempts() {
        val outcomes = listOf(
            RouteProbeOutcome(host = "control.example", dnsMs = 10L, totalMs = 10L),
            RouteProbeOutcome(
                host = "control.example",
                failure = RouteProbeFailure.DNS,
                totalMs = 1800L
            ),
            RouteProbeOutcome(host = "control.example", dnsMs = 30L, totalMs = 30L),
            RouteProbeOutcome(host = "control.example", dnsMs = 40L, totalMs = 40L),
            RouteProbeOutcome(host = "control.example", dnsMs = 50L, totalMs = 50L)
        )

        val dns = RouteStatistics.aggregate(outcomes).dns

        assertEquals(4, dns.successfulSamples)
        assertEquals(5, dns.attemptedSamples)
        assertEquals(35L, dns.medianMs)
        assertEquals(50L, dns.p95ObservedMs)
        // Only 30->40 and 40->50 are adjacent successful attempts.
        // The failed second attempt must not be removed to create a 10->30 pair.
        assertEquals(10L, dns.meanAbsoluteVariationMs)
    }

    @Test
    fun emptyPhaseKeepsAttemptCountWithoutInventingLatency() {
        val outcomes = List(5) { index ->
            RouteProbeOutcome(
                host = "control.example",
                failure = RouteProbeFailure.TLS_HANDSHAKE,
                totalMs = 100L + index
            )
        }

        val tls = RouteStatistics.aggregate(outcomes).tls

        assertEquals(0, tls.successfulSamples)
        assertEquals(5, tls.attemptedSamples)
        assertEquals(null, tls.medianMs)
        assertEquals(null, tls.p95ObservedMs)
        assertEquals(null, tls.meanAbsoluteVariationMs)
    }
}
