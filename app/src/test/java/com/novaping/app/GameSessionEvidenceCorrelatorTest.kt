package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GameSessionEvidenceCorrelatorTest {
    private fun entry(id: String, time: Long, handle: Long = 42L) =
        NetworkEvidenceHistoryEntry(
            id, time, "Wi-Fi", handle, "Cloudflare", "ICMP_ECHO_RTT",
            5, 0, 100.0, 120.0, 0.0, 3, 3, 3,
            "BOTH_REFERENCE_TYPES_RESPONDING", "Reference controls responded",
            listOf(
                NetworkEvidenceHistoryEndpoint("Google", 20L, 204, null),
                NetworkEvidenceHistoryEndpoint("Cloudflare", 25L, 204, null),
                NetworkEvidenceHistoryEndpoint("Microsoft", 30L, 200, null)
            )
        )

    private fun window(gameId: String = "pubg") =
        GameSessionWindow(gameId, "session-1", 10_000L, 20_000L, "Wi-Fi", 42L)

    @Test fun correlatesSessionsForAnyGame() {
        val result = GameSessionEvidenceCorrelator.correlate(
            window(), listOf(entry("before", 9_000L), entry("after", 21_000L))
        )
        assertEquals(GameSessionCorrelationStatus.CORRELATED_REFERENCE_EVIDENCE_ONLY, result.status)
        assertNotNull(result.comparison)
        assertTrue(result.explanation.contains("pubg"))
    }

    @Test fun reportsMissingSnapshots() {
        val beforeMissing = GameSessionEvidenceCorrelator.correlate(window(), listOf(entry("after", 21_000L)))
        assertEquals(GameSessionCorrelationStatus.MISSING_BEFORE_SNAPSHOT, beforeMissing.status)
        assertNull(beforeMissing.before)
        val afterMissing = GameSessionEvidenceCorrelator.correlate(window(), listOf(entry("before", 9_000L)))
        assertEquals(GameSessionCorrelationStatus.MISSING_AFTER_SNAPSHOT, afterMissing.status)
        assertNull(afterMissing.after)
    }

    @Test fun rejectsNetworkMismatchAndStaleEvidence() {
        val mismatch = GameSessionEvidenceCorrelator.correlate(
            window(), listOf(entry("before", 9_000L), entry("after", 21_000L, 99L))
        )
        assertEquals(GameSessionCorrelationStatus.NETWORK_IDENTITY_MISMATCH, mismatch.status)
        assertNull(mismatch.comparison)
        val stale = GameSessionEvidenceCorrelator.correlate(
            window(), listOf(entry("before", 1L), entry("after", 40_000L)), 1_000L
        )
        assertEquals(GameSessionCorrelationStatus.MISSING_BEFORE_SNAPSHOT, stale.status)
    }
}
