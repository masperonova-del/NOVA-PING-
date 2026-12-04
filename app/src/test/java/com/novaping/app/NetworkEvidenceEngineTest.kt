package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkEvidenceEngineTest {
    private fun icmpBatch(
        network: String = "Données mobiles",
        successful: Int = 0,
        kind: RttMeasurementKind = RttMeasurementKind.ICMP_ECHO_RTT
    ): RttProbeBatch {
        val attempts = (0 until 5).map { index ->
            val start = index * 2_000_000_000L
            if (index < successful) {
                val elapsed = 200_000_000L
                RttProbeAttempt(
                    sequence = index,
                    kind = kind,
                    startedAtElapsedNanos = start,
                    completedAtElapsedNanos = start + elapsed,
                    elapsedNanos = elapsed
                )
            } else {
                RttProbeAttempt(
                    sequence = index,
                    kind = kind,
                    startedAtElapsedNanos = start,
                    completedAtElapsedNanos = start + 1_000_000_000L,
                    elapsedNanos = null,
                    failure = RttAttemptFailure.TIMEOUT
                )
            }
        }
        return RttProbeBatch(
            targetLabel = "Cloudflare - référence publique",
            kind = kind,
            networkLabel = network,
            startedAtEpochMs = 1_000L,
            attempts = attempts
        )
    }

    private fun https(status: Int? = 204): RouteProbeOutcome =
        RouteProbeOutcome(
            host = "control.example",
            dnsMs = 10L,
            tcpConnectMs = 20L,
            tlsHandshakeMs = 30L,
            httpStatusLineMs = 40L,
            httpStatus = status,
            totalMs = 100L
        )

    private fun failedHttps(): RouteProbeOutcome =
        RouteProbeOutcome(
            host = "control.example",
            failure = RouteProbeFailure.TCP_CONNECT,
            totalMs = 1_800L
        )

    @Test
    fun distinguishesNoIcmpReplyFromInternetUnavailableWhenHttpsResponds() {
        val result = NetworkEvidenceEngine.assess(
            icmpBatch(successful = 0),
            listOf(https(), https(503), failedHttps())
        )

        assertEquals(
            NetworkEvidenceVerdict.ICMP_NO_REPLY_HTTPS_RESPONDING,
            result.verdict
        )
        assertEquals(0, result.icmpSuccessfulAttempts)
        assertEquals(5, result.icmpFailedAttempts)
        assertEquals(2, result.httpsCompletedEndpoints)
        assertEquals(1, result.httpsSuccessfulEndpoints)
        assertTrue(result.summary.contains("L'accès Internet n'est donc pas déclaré indisponible"))
    }

    @Test
    fun reportsBothReferenceTypesResponding() {
        val result = NetworkEvidenceEngine.assess(
            icmpBatch(network = "Wi-Fi", successful = 5),
            listOf(https(), https(), https())
        )

        assertEquals(NetworkEvidenceVerdict.BOTH_REFERENCE_TYPES_RESPONDING, result.verdict)
        assertEquals("Wi-Fi", result.networkLabel)
        assertEquals(5, result.icmpSuccessfulAttempts)
        assertEquals(3, result.httpsSuccessfulEndpoints)
        assertEquals(200.0, result.icmpMedianMs!!, 0.0)
        assertEquals(200.0, result.icmpP95ObservedMs!!, 0.0)
        assertEquals(0.0, result.icmpLossPercent, 0.0)
        assertEquals("Cloudflare - référence publique", result.icmpTargetLabel)
        assertEquals(RttMeasurementKind.ICMP_ECHO_RTT.name, result.icmpMeasurementKind)
    }

    @Test
    fun doesNotClaimGlobalInternetOutageWhenNoReferenceResponds() {
        val result = NetworkEvidenceEngine.assess(
            icmpBatch(successful = 0),
            listOf(failedHttps(), failedHttps(), failedHttps())
        )

        assertEquals(NetworkEvidenceVerdict.NO_REFERENCE_RESPONSES, result.verdict)
        assertTrue(result.summary.contains("ne suffit pas à prouver une coupure générale d'Internet"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsEvidenceFromDifferentSelectedNetworks() {
        NetworkEvidenceEngine.assess(
            icmpBatch(network = "Wi-Fi", successful = 5),
            listOf(https(), https()),
            expectedNetworkLabel = "Données mobiles"
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNonIcmpMeasurementBatch() {
        NetworkEvidenceEngine.assess(
            icmpBatch(successful = 5, kind = RttMeasurementKind.TCP_CONNECT_TIME),
            listOf(https(), https())
        )
    }

    @Test
    fun keepsSingleHttpsResponseAsPartialEvidence() {
        val result = NetworkEvidenceEngine.assess(
            icmpBatch(successful = 0),
            listOf(https(), failedHttps(), failedHttps())
        )

        assertEquals(NetworkEvidenceVerdict.PARTIAL_REFERENCE_EVIDENCE, result.verdict)
    }
}
