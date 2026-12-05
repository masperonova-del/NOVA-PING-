package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class CodmMatchEvidenceCorrelatorTest {
    private fun entry(
        id: String,
        time: Long,
        median: Double = 100.0,
        handle: Long = 42L,
        label: String = "Wi-Fi",
        target: String = "Cloudflare"
    ) = NetworkEvidenceHistoryEntry(
        id = id,
        timestampEpochMs = time,
        networkLabel = label,
        networkHandle = handle,
        icmpTargetLabel = target,
        icmpMeasurementKind = "ICMP_ECHO_RTT",
        icmpSuccessful = 5,
        icmpFailed = 0,
        icmpMedianMs = median,
        icmpP95Ms = median + 20.0,
        icmpLossPercent = 0.0,
        httpsCompleted = 3,
        httpsSuccessful = 3,
        httpsEndpointCount = 3,
        verdict = "BOTH_REFERENCE_TYPES_RESPONDING",
        summary = "Reference controls responded",
        endpoints = listOf(
            NetworkEvidenceHistoryEndpoint("Google", 20L, 204, null),
            NetworkEvidenceHistoryEndpoint("Cloudflare", 25L, 204, null),
            NetworkEvidenceHistoryEndpoint("Microsoft", 30L, 200, null)
        )
    )

    private fun window(
        start: Long = 10_000L,
        end: Long = 20_000L,
        handle: Long = 42L,
        label: String = "Wi-Fi"
    ) = CodmMatchWindow("match-1", start, end, label, handle)

    @Test
    fun correlatesClosestCompatibleSnapshotsAroundExplicitMatchWindow() {
        val before = entry("before", 9_000L, median = 120.0)
        val after = entry("after", 21_000L, median = 180.0)
        val fartherBefore = entry("older", 5_000L, median = 90.0)

        val result = CodmMatchEvidenceCorrelator.correlate(
            window(), listOf(fartherBefore, after, before)
        )

        assertEquals(CodmMatchCorrelationStatus.CORRELATED_REFERENCE_EVIDENCE_ONLY, result.status)
        assertEquals("before", result.before?.id)
        assertEquals("after", result.after?.id)
        assertEquals(60.0, result.comparison?.icmpMedianDeltaMs!!, 0.001)
    }

    @Test
    fun reportsMissingBeforeSnapshot() {
        val result = CodmMatchEvidenceCorrelator.correlate(
            window(), listOf(entry("after", 21_000L))
        )
        assertEquals(CodmMatchCorrelationStatus.MISSING_BEFORE_SNAPSHOT, result.status)
        assertNull(result.before)
    }

    @Test
    fun reportsMissingAfterSnapshot() {
        val result = CodmMatchEvidenceCorrelator.correlate(
            window(), listOf(entry("before", 9_000L))
        )
        assertEquals(CodmMatchCorrelationStatus.MISSING_AFTER_SNAPSHOT, result.status)
        assertNull(result.after)
    }

    @Test
    fun ignoresSnapshotsOutsideConfiguredTimeWindow() {
        val result = CodmMatchEvidenceCorrelator.correlate(
            window(), listOf(entry("before", 1L), entry("after", 40_000L)),
            maxDistanceMs = 1_000L
        )
        assertEquals(CodmMatchCorrelationStatus.MISSING_BEFORE_SNAPSHOT, result.status)
    }

    @Test
    fun rejectsDifferentNetworkHandleEvenWhenTransportLabelMatches() {
        val result = CodmMatchEvidenceCorrelator.correlate(
            window(),
            listOf(entry("before", 9_000L), entry("after", 21_000L, handle = 99L))
        )
        assertEquals(CodmMatchCorrelationStatus.NETWORK_IDENTITY_MISMATCH, result.status)
        assertNull(result.comparison)
    }

    @Test
    fun rejectsNetworkLabelMismatch() {
        val result = CodmMatchEvidenceCorrelator.correlate(
            window(),
            listOf(entry("before", 9_000L), entry("after", 21_000L, label = "Mobile"))
        )
        assertEquals(CodmMatchCorrelationStatus.NETWORK_IDENTITY_MISMATCH, result.status)
    }

    @Test
    fun refusesToCompareDifferentReferenceTargets() {
        val result = CodmMatchEvidenceCorrelator.correlate(
            window(),
            listOf(entry("before", 9_000L), entry("after", 21_000L, target = "Google"))
        )
        assertEquals(CodmMatchCorrelationStatus.INCOMPATIBLE_REFERENCE_MEASUREMENTS, result.status)
        assertNull(result.comparison)
    }

    @Test
    fun successfulCorrelationIsExplicitlyNotCodmServerRtt() {
        val result = CodmMatchEvidenceCorrelator.correlate(
            window(), listOf(entry("before", 9_000L), entry("after", 21_000L))
        )
        assertNotNull(result.comparison)
        assertEquals(
            "Mesures publiques comparables avant et après le match. Cette corrélation décrit le réseau de référence, pas le ping du serveur CODM et n'établit aucune causalité.",
            result.explanation
        )
    }
}
