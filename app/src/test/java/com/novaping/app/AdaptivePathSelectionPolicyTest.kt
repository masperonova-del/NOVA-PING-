package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Test

class AdaptivePathSelectionPolicyTest {
    private fun evidence(
        experiment: String,
        candidate: String = "relay-A",
        verdict: RouteComparisonVerdict = RouteComparisonVerdict.PROMISING,
        pairs: Int = 3,
        completed: Long = 900_000L
    ) = PathExperimentEvidence(
        experiment,
        candidate,
        completed,
        RouteComparisonResult(verdict, pairs, "test", listOf("HTTPS control endpoints only")),
        networkFingerprint = "wifi-fingerprint-1",
        transport = NetworkTransport.WIFI,
        measurementProfile = "HTTPS_CONTROL_V1",
        targetFingerprint = "cloudflare|google|microsoft",
        directProvenanceLevel = NetworkProvenanceLevel.OBSERVED_ACTIVE_NETWORK,
        candidateProvenanceLevel = NetworkProvenanceLevel.INFERRED_SINGLE_VISIBLE_UNDERLAY
    )

    @Test fun requiresThreeIndependentPromisingExperiments() {
        val result = AdaptivePathSelectionPolicy.evaluate(
            "direct", listOf(evidence("e1"), evidence("e2")), 1_000_000L
        )
        assertEquals(PathSelectionAction.COLLECT_MORE_EVIDENCE, result.action)
        assertEquals(2, result.qualifyingExperiments)
    }

    @Test fun requestsHumanApprovalOnlyAfterThreeIndependentExperiments() {
        val result = AdaptivePathSelectionPolicy.evaluate(
            "direct",
            listOf(evidence("e1", completed = 700_000L),
                evidence("e2", completed = 800_000L),
                evidence("e3", completed = 900_000L)),
            1_000_000L
        )
        assertEquals(PathSelectionAction.REQUEST_USER_APPROVAL, result.action)
        assertEquals(3, result.qualifyingExperiments)
    }

    @Test fun duplicateExperimentIdsCannotInflateEvidence() {
        val result = AdaptivePathSelectionPolicy.evaluate(
            "direct", listOf(evidence("same"), evidence("same"), evidence("same")),
            1_000_000L
        )
        assertEquals(PathSelectionAction.COLLECT_MORE_EVIDENCE, result.action)
        assertEquals(1, result.qualifyingExperiments)
    }

    @Test fun regressionRejectsCandidate() {
        val result = AdaptivePathSelectionPolicy.evaluate(
            "direct",
            listOf(evidence("e1"), evidence("e2"),
                evidence("e3", verdict = RouteComparisonVerdict.REGRESSION)),
            1_000_000L
        )
        assertEquals(PathSelectionAction.REJECT_CANDIDATE, result.action)
    }

    @Test fun inconclusiveEvidenceBreaksTheFavorableStreak() {
        val result = AdaptivePathSelectionPolicy.evaluate(
            "direct",
            listOf(evidence("e1"), evidence("e2", verdict = RouteComparisonVerdict.INCONCLUSIVE),
                evidence("e3")),
            1_000_000L
        )
        assertEquals(PathSelectionAction.COLLECT_MORE_EVIDENCE, result.action)
    }

    @Test fun recentAcknowledgementPreventsRepeatedRecommendation() {
        val result = AdaptivePathSelectionPolicy.evaluate(
            "direct",
            listOf(evidence("e1", completed = 700_000L),
                evidence("e2", completed = 800_000L),
                evidence("e3", completed = 900_000L)),
            nowMillis = 1_000_000L,
            lastAcknowledgementAtEpochMs = 950_000L,
            cooldownMillis = 60_000L
        )
        assertEquals(PathSelectionAction.HOLD_CURRENT_PATH, result.action)
    }

    @Test fun futureAcknowledgementDoesNotSuppressRecommendation() {
        val result = AdaptivePathSelectionPolicy.evaluate(
            "direct",
            listOf(evidence("e1", completed = 700_000L),
                evidence("e2", completed = 800_000L),
                evidence("e3", completed = 900_000L)),
            nowMillis = 1_000_000L,
            lastAcknowledgementAtEpochMs = 1_000_001L,
            cooldownMillis = 60_000L
        )
        assertEquals(PathSelectionAction.REQUEST_USER_APPROVAL, result.action)
    }

    @Test fun rejectsStaleOrFutureEvidence() {
        val result = AdaptivePathSelectionPolicy.evaluate(
            "direct",
            listOf(evidence("old", completed = 1L), evidence("future", completed = 100_100_000L)),
            nowMillis = 100_000_000L
        )
        assertEquals(PathSelectionAction.COLLECT_MORE_EVIDENCE, result.action)
        assertEquals(0, result.qualifyingExperiments)
    }

    @Test fun keepsCandidateWhenItIsAlreadySelected() {
        val result = AdaptivePathSelectionPolicy.evaluate(
            "relay-A", listOf(evidence("e1")), 1_000_000L
        )
        assertEquals(PathSelectionAction.KEEP_ALREADY_SELECTED_PATH, result.action)
    }


    @Test fun refusesToCombineEvidenceFromDifferentPhysicalNetworks() {
        val result = AdaptivePathSelectionPolicy.evaluate(
            "direct",
            listOf(evidence("e1", completed = 700_000L),
                evidence("e2", completed = 800_000L),
                evidence("e3", completed = 900_000L).copy(networkFingerprint = "wifi-fingerprint-2")),
            1_000_000L
        )
        assertEquals(PathSelectionAction.COLLECT_MORE_EVIDENCE, result.action)
        assertEquals(0, result.qualifyingExperiments)
    }

    @Test fun refusesToCombineEvidenceFromDifferentMeasurementProfiles() {
        val result = AdaptivePathSelectionPolicy.evaluate(
            "direct",
            listOf(evidence("e1", completed = 700_000L),
                evidence("e2", completed = 800_000L),
                evidence("e3", completed = 900_000L).copy(measurementProfile = "HTTPS_CONTROL_V2")),
            1_000_000L
        )
        assertEquals(PathSelectionAction.COLLECT_MORE_EVIDENCE, result.action)
    }

    @Test fun refusesToMixDifferentProvenanceConfidenceAcrossExperiments() {
        val result = AdaptivePathSelectionPolicy.evaluate(
            "direct",
            listOf(evidence("e1", completed = 700_000L),
                evidence("e2", completed = 800_000L),
                evidence("e3", completed = 900_000L).copy(
                    candidateProvenanceLevel = NetworkProvenanceLevel.OBSERVED_ACTIVE_NETWORK
                )),
            1_000_000L
        )
        assertEquals(PathSelectionAction.COLLECT_MORE_EVIDENCE, result.action)
        assertEquals(0, result.qualifyingExperiments)
    }

    @Test fun unknownProvenanceCannotQualifyForAdaptiveApproval() {
        val result = AdaptivePathSelectionPolicy.evaluate(
            "direct", listOf(evidence("e1").copy(candidateProvenanceLevel = NetworkProvenanceLevel.UNKNOWN)),
            1_000_000L
        )
        assertEquals(PathSelectionAction.COLLECT_MORE_EVIDENCE, result.action)
        assertEquals(0, result.qualifyingExperiments)
    }

    @Test fun refusesToMixDifferentCandidates() {
        val result = AdaptivePathSelectionPolicy.evaluate(
            "direct", listOf(evidence("e1", candidate = "relay-A"),
                evidence("e2", candidate = "relay-B")), 1_000_000L
        )
        assertEquals(PathSelectionAction.HOLD_CURRENT_PATH, result.action)
    }
}
