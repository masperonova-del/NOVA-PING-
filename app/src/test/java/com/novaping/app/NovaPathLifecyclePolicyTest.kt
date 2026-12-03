package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NovaPathLifecyclePolicyTest {
    private fun metrics(score: Long?, eligible: Boolean) =
        NovaPathIntelligence.PathScoreMetrics(
            completedSamples = if (eligible) 3 else 0,
            attemptedSamples = 3,
            medianHttpsTotalMs = score,
            medianAbsoluteDeviationMs = 0L,
            score = score,
            eligible = eligible,
            explanation = "test"
        )

    @Test fun recommendsLowestEligibleScoreOnly() {
        assertEquals(
            1,
            NovaPathIntelligence.chooseRecommendedIndex(
                listOf(metrics(20L, true), metrics(12L, true), metrics(1L, false))
            )
        )
    }

    @Test fun refusesRecommendationWhenEveryCandidateIsIneligible() {
        assertNull(
            NovaPathIntelligence.chooseRecommendedIndex(
                listOf(metrics(null, false), metrics(null, false))
            )
        )
    }

    @Test fun socketSourceAddressMismatchAndUnavailableAreRejected() {
        assertTrue(NovaPathIntelligence.isSocketSourceAddressAccepted("matched"))
        assertTrue(NovaPathIntelligence.isSocketSourceAddressAccepted("not_requested"))
        assertFalse(NovaPathIntelligence.isSocketSourceAddressAccepted("mismatch"))
        assertFalse(NovaPathIntelligence.isSocketSourceAddressAccepted("unavailable"))
    }

    @Test fun selectedNetworkLossStopsLockedActiveTunnel() {
        assertTrue(
            NovaPathIntelligence.shouldStopAfterSelectedNetworkLoss(
                isSelectedNetwork = true,
                selectionLockEnabled = true,
                tunnelEstablished = true
            )
        )
    }

    @Test fun unrelatedNetworkLossDoesNotStopTunnel() {
        assertFalse(
            NovaPathIntelligence.shouldStopAfterSelectedNetworkLoss(
                isSelectedNetwork = false,
                selectionLockEnabled = true,
                tunnelEstablished = true
            )
        )
    }

    @Test fun lossDoesNotTriggerStopWhenTunnelIsNotLockedOrNotEstablished() {
        assertFalse(NovaPathIntelligence.shouldStopAfterSelectedNetworkLoss(true, false, true))
        assertFalse(NovaPathIntelligence.shouldStopAfterSelectedNetworkLoss(true, true, false))
    }
}
