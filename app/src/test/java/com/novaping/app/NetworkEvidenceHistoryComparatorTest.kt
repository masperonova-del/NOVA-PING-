package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test

class NetworkEvidenceHistoryComparatorTest {
    private fun entry(
        id: String,
        time: Long,
        network: String = "Wi-Fi",
        handle: Long = time,
        median: Double? = 100.0,
        endpointNames: List<String> = listOf("Google", "Cloudflare", "Microsoft"),
        totals: List<Long?> = listOf(100L, 120L, 140L),
        statuses: List<Int?> = listOf(204, 204, 200),
        failures: List<String?> = listOf(null, null, null),
        successful: Int = 5,
        totalAttempts: Int = 5
    ) = NetworkEvidenceHistoryEntry(
        id = id,
        timestampEpochMs = time,
        networkLabel = network,
        networkHandle = handle,
        icmpTargetLabel = "Cloudflare reference",
        icmpMeasurementKind = RttMeasurementKind.ICMP_ECHO_RTT.name,
        icmpSuccessful = successful,
        icmpFailed = totalAttempts - successful,
        icmpMedianMs = median,
        icmpP95Ms = median,
        icmpLossPercent = if (totalAttempts == 0) 100.0 else
            (totalAttempts - successful) * 100.0 / totalAttempts,
        httpsCompleted = 3,
        httpsSuccessful = 3,
        httpsEndpointCount = endpointNames.size,
        verdict = "BOTH_REFERENCE_TYPES_RESPONDING",
        summary = "test",
        endpoints = endpointNames.indices.map { index ->
            NetworkEvidenceHistoryEndpoint(
                endpointNames[index], totals[index], statuses[index], failures[index]
            )
        }
    )

    @Test
    fun comparesLikeForLikeSessionsAndReportsDeltas() {
        val older = entry("a", 1_000, handle = 10, median = 100.0)
        val newer = entry(
            "b", 2_000, handle = 10, median = 125.0,
            totals = listOf(110L, 100L, 160L)
        )
        val result = NetworkEvidenceHistoryComparator.compare(older, newer)
        assertNotNull(result)
        assertEquals(25.0, result!!.icmpMedianDeltaMs!!, 0.0)
        assertEquals(25.0, result.icmpP95DeltaMs!!, 0.0)
        assertEquals(10L, result.endpointDeltas[0].totalMsDelta)
        assertEquals(-20L, result.endpointDeltas[1].totalMsDelta)
    }

    @Test
    fun rejectsDifferentAndroidNetworkHandlesEvenOnSameTransport() {
        val result = NetworkEvidenceHistoryComparator.compare(
            entry("a", 1_000, handle = 100),
            entry("b", 2_000, handle = 200)
        )
        assertNull(result)
    }

    @Test
    fun rejectsDifferentNetworksOrProbePlans() {
        assertNull(NetworkEvidenceHistoryComparator.compare(
            entry("a", 1_000, handle = 100), entry("b", 2_000, handle = 100, network = "Données mobiles")
        ))
        assertNull(NetworkEvidenceHistoryComparator.compare(
            entry("a", 1_000, handle = 100), entry("b", 2_000, handle = 100, successful = 4, totalAttempts = 6)
        ))
        assertNull(NetworkEvidenceHistoryComparator.compare(
            entry("a", 1_000, handle = 100),
            entry("b", 2_000, handle = 100).copy(icmpTargetLabel = "Other reference")
        ))
        assertNull(NetworkEvidenceHistoryComparator.compare(
            entry("a", 1_000), entry("b", 2_000, endpointNames = listOf("Google", "Cloudflare"))
        ))
    }


    @Test
    fun rejectsDifferentMeasurementKinds() {
        val older = entry("a", 1_000, handle = 100)
        val newer = entry("b", 2_000, handle = 100).copy(
            icmpMeasurementKind = RttMeasurementKind.TCP_CONNECT_TIME.name
        )
        assertNull(NetworkEvidenceHistoryComparator.compare(older, newer))
    }

    @Test
    fun leavesMedianDeltaUnavailableWhenEitherSessionHasNoIcmpMedian() {
        val older = entry("a", 1_000, handle = 100, median = null)
        val newer = entry("b", 2_000, handle = 100, median = 90.0)
        val result = NetworkEvidenceHistoryComparator.compare(older, newer)
        assertNotNull(result)
        assertNull(result!!.icmpMedianDeltaMs)
    }

    @Test
    fun refusesSameOrReverseChronology() {
        assertNull(NetworkEvidenceHistoryComparator.compare(entry("a", 2_000), entry("a", 2_000)))
        assertNull(NetworkEvidenceHistoryComparator.compare(entry("b", 2_000), entry("a", 1_000)))
    }

    @Test
    fun selectsNewestComparablePairAndTracksStatusChanges() {
        val old = entry("old", 1_000, handle = 10)
        val incompatible = entry("mobile", 2_000, network = "Données mobiles", handle = 20)
        val newest = entry(
            "new", 3_000, handle = 10, median = 90.0,
            statuses = listOf(204, 503, 200)
        )
        val result = NetworkEvidenceHistoryComparator.latestComparable(
            listOf(old, incompatible, newest)
        )
        assertNotNull(result)
        assertEquals("old", result!!.older.id)
        assertEquals("new", result.newer.id)
        assertEquals(true, result.endpointDeltas[1].statusChanged)
    }
}
