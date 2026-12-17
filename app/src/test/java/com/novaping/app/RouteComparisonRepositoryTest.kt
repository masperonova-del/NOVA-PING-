package com.novaping.app

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Test
import org.json.JSONArray
import org.json.JSONObject

class RouteComparisonRepositoryTest {
    @Test
    fun interruptedBatchesSurviveResetAndAreIncludedInComparisonCsv() {
        val preferences = InMemorySharedPreferences()
        val repository = RouteComparisonRepository(preferences)
        val originalExperiment = repository.experimentId()
        val batch = sampleBatch(originalExperiment, "direct-preserved")

        repository.save(RouteComparisonPath.DIRECT, batch)
        repository.reset()

        assertEquals(0, repository.batches(RouteComparisonPath.DIRECT).size)
        assertEquals(false, originalExperiment == repository.experimentId())
        val csv = RouteComparisonRepository(preferences).archivedComparisonsCsv()
        assertEquals(true, csv.contains("INTERRUPTED"))
        assertEquals(true, csv.contains("direct-preserved"))
        assertEquals(true, csv.contains("wifi-fingerprint-1"))
    }

    @Test
    fun interruptedDirectAndCandidateBatchesAreArchivedOnceAcrossRepeatedReset() {
        val preferences = InMemorySharedPreferences()
        val repository = RouteComparisonRepository(preferences)
        val experimentId = repository.experimentId()
        val direct = sampleBatch(experimentId, "direct-interrupted")
        val candidate = sampleBatch(experimentId, "candidate-interrupted")
            .copy(label = RouteComparisonPath.CANDIDATE.name, vpnLabel = "relay-test")

        assertEquals(RouteComparisonSaveResult.SAVED, repository.save(RouteComparisonPath.DIRECT, direct))
        assertEquals(RouteComparisonSaveResult.SAVED, repository.save(RouteComparisonPath.CANDIDATE, candidate))

        repository.reset()
        repository.reset()

        val csv = RouteComparisonRepository(preferences).archivedComparisonsCsv()
        assertEquals(1, csv.lineSequence().count { it.contains("\"direct-interrupted\"") })
        assertEquals(1, csv.lineSequence().count { it.contains("\"candidate-interrupted\"") })
        assertEquals(true, csv.contains("\"DIRECT\""))
        assertEquals(true, csv.contains("\"CANDIDATE\""))
    }

    @Test
    fun completedCsvKeepsPairIdentityAndAllExpectedMeasurementColumns() {
        val preferences = InMemorySharedPreferences()
        val repository = RouteComparisonRepository(preferences)
        val experimentId = repository.experimentId()
        recordCompleteExperiment(repository, experimentId, "relay-csv", candidateScore = 5L)

        val csv = repository.archivedComparisonsCsv()
        val lines = csv.lines()
        val header = lines.first()

        assertEquals(true, header.contains("tcp_attempt_total_p95_observed_ms"))
        assertEquals(true, header.contains("http_p95_observed_ms"))
        assertEquals(true, header.contains("http_successful"))
        assertEquals(7, lines.size)
        assertEquals(6, lines.drop(1).count { it.contains("\"COMPLETED\"") })
        assertEquals(true, csv.contains("${experimentId}-P1"))
        assertEquals(true, csv.contains("${experimentId}-P2"))
        assertEquals(true, csv.contains("${experimentId}-P3"))
        assertEquals(true, csv.contains("\"DIRECT\""))
        assertEquals(true, csv.contains("\"CANDIDATE\""))
    }

    @Test
    fun legacyArchivesWithoutBatchPayloadRemainVisibleInCsvExport() {
        val preferences = InMemorySharedPreferences()
        val completed = JSONArray().apply {
            put(JSONObject().apply {
                put("experimentId", "legacy-completed-1")
                put("candidateId", "vpn")
                put("completedAtEpochMs", 10_000L)
                put("verdict", "REGRESSION")
                put("validPairs", 3)
            })
            put(JSONObject().apply {
                put("experimentId", "legacy-completed-2")
                put("candidateId", "vpn")
                put("completedAtEpochMs", 11_000L)
                put("verdict", "REGRESSION")
                put("validPairs", 3)
            })
        }
        val interrupted = JSONArray().put(JSONObject().apply {
            put("experimentId", "legacy-interrupted-1")
            put("candidateId", "vpn")
            put("verdict", "INCOMPLETE")
            put("validPairs", 0)
        })
        preferences.edit()
            .putString("route_comparison_evidence_history", completed.toString())
            .putString("route_comparison_partial_history", interrupted.toString())
            .apply()

        val repository = RouteComparisonRepository(preferences)
        val csv = repository.archivedComparisonsCsv()
        val lines = csv.lines()

        assertEquals("ARCHIVES — terminées : 2 ; interrompues : 1.", repository.archivedEvidenceStatus().substringBefore("\\n"))
        assertEquals(4, lines.size)
        assertEquals(3, lines.drop(1).count { it.contains("ARCHIVE_METADATA_ONLY_NO_BATCH_PAYLOAD") })
        assertEquals(true, csv.contains("legacy-completed-1"))
        assertEquals(true, csv.contains("legacy-completed-2"))
        assertEquals(true, csv.contains("legacy-interrupted-1"))
    }

    @Test
    fun unbalancedInterruptedArchiveExportsAnExplicitMissingCounterpart() {
        val preferences = InMemorySharedPreferences()
        val repository = RouteComparisonRepository(preferences)
        val experimentId = repository.experimentId()
        repository.save(RouteComparisonPath.DIRECT, sampleBatch(experimentId, "direct-only"))
        repository.reset()

        val csv = repository.archivedComparisonsCsv()
        assertEquals(3, csv.lines().size)
        assertEquals(true, csv.contains("\\"DIRECT\\""))
        assertEquals(true, csv.contains("\\"CANDIDATE\\""))
        assertEquals(1, csv.lineSequence().count { it.contains("MISSING_BATCH_PAYLOAD") })
    }

    @Test
    fun comparisonReportsExactSeriesCountsAndRejectsMislabelledPaths() {
        val experimentId = "comparison-counts"
        val direct = listOf(
            sampleBatch(experimentId, "direct-1"),
            sampleBatch(experimentId, "direct-2", startedAt = 3_000L, completedAt = 4_000L)
        )
        val candidate = listOf(
            sampleBatch(experimentId, "candidate-1", startedAt = 2_000L, completedAt = 2_500L)
                .copy(label = "CANDIDATE", vpnLabel = "relay"),
            sampleBatch(experimentId, "candidate-2", startedAt = 5_000L, completedAt = 5_500L)
                .copy(label = "CANDIDATE", vpnLabel = "relay"),
            sampleBatch(experimentId, "candidate-3", startedAt = 7_000L, completedAt = 7_500L)
                .copy(label = "CANDIDATE", vpnLabel = "relay")
        )

        val unbalanced = RouteComparisonEngine.compare(direct, candidate)
        assertEquals(RouteComparisonVerdict.INSUFFICIENT, unbalanced.verdict)
        assertEquals(0, unbalanced.validPairs)
        assertEquals(true, unbalanced.summary.contains("DIRECT=2 lots"))
        assertEquals(true, unbalanced.summary.contains("CANDIDATE=3 lots"))

        val mislabelled = RouteComparisonEngine.compare(
            listOf(direct.first().copy(label = "CANDIDATE")),
            listOf(candidate.first())
        )
        assertEquals(RouteComparisonVerdict.INSUFFICIENT, mislabelled.verdict)
        assertEquals(true, mislabelled.summary.contains("explicitement identifiés"))
    }

    @Test
    fun fourthBatchIsRejectedWithoutEvictingEarlierEvidence() {
        val preferences = InMemorySharedPreferences()
        val repository = RouteComparisonRepository(preferences)
        val experimentId = repository.experimentId()
        val firstThree = (1..3).map { index ->
            sampleBatch(experimentId, "direct-$index", startedAt = index * 1_000L, completedAt = index * 1_000L + 500L)
        }

        firstThree.forEach { batch ->
            assertEquals(RouteComparisonSaveResult.SAVED, repository.save(RouteComparisonPath.DIRECT, batch))
        }
        val overflow = sampleBatch(experimentId, "direct-overflow", startedAt = 4_000L, completedAt = 4_500L)

        assertEquals(
            RouteComparisonSaveResult.CAPACITY_REACHED,
            repository.save(RouteComparisonPath.DIRECT, overflow)
        )
        assertEquals(
            firstThree.map { it.batchId },
            repository.batches(RouteComparisonPath.DIRECT).map { it.batchId }
        )
    }

    @Test
    fun networkChangeResetsOnlyTheUnfinishedExperimentBeforeNewCapture() {
        val preferences = InMemorySharedPreferences()
        val repository = RouteComparisonRepository(preferences)
        val originalExperiment = repository.experimentId()
        repository.save(RouteComparisonPath.DIRECT, sampleBatch(originalExperiment))

        val prepared = repository.prepareNetworkContext(
            NetworkTransport.CELLULAR,
            "cellular-network-2"
        )

        assertEquals(false, prepared)
        assertEquals(originalExperiment == repository.experimentId(), false)
        assertEquals(0, repository.batches(RouteComparisonPath.DIRECT).size)
        assertEquals(0, repository.batches(RouteComparisonPath.CANDIDATE).size)
    }

    @Test
    fun saveRejectsAndResetsWhenMeasurementContextChangesUnexpectedly() {
        val preferences = InMemorySharedPreferences()
        val repository = RouteComparisonRepository(preferences)
        val experimentId = repository.experimentId()
        repository.save(RouteComparisonPath.DIRECT, sampleBatch(experimentId))

        val changed = sampleBatch(experimentId, "candidate-1").copy(
            label = "CANDIDATE",
            vpnLabel = "relay-A",
            transport = NetworkTransport.CELLULAR,
            networkFingerprint = "cellular-network-2"
        )
        val result = repository.save(RouteComparisonPath.CANDIDATE, changed)

        assertEquals(RouteComparisonSaveResult.NETWORK_CONTEXT_CHANGED, result)
        assertEquals(0, repository.batches(RouteComparisonPath.DIRECT).size)
        assertEquals(0, repository.batches(RouteComparisonPath.CANDIDATE).size)
    }

    @Test
    fun refusesToArchiveEvidenceWithoutBothCompletePaths() {
        val preferences = InMemorySharedPreferences()
        val repository = RouteComparisonRepository(preferences)
        val experimentId = repository.experimentId()

        repository.save(
            RouteComparisonPath.DIRECT,
            sampleBatch(experimentId)
        )
        try {
            repository.recordCompletedComparison(
                RouteComparisonResult(
                    RouteComparisonVerdict.PROMISING,
                    3,
                    "HTTPS checkpoints improved",
                    listOf("HTTPS controls are not CODM match servers")
                ),
                candidateId = "relay-A",
                completedAtEpochMs = 10_000L
            )
            throw AssertionError("Expected incomplete DIRECT/CANDIDATE paths to be rejected")
        } catch (_: IllegalArgumentException) {
            // Both complete paths are mandatory before evidence can be archived.
        }

        val decision = RouteComparisonRepository(preferences)
            .pathSelectionDecision(currentPathId = "DIRECT", nowMillis = 11_000L)
        assertEquals(PathSelectionAction.COLLECT_MORE_EVIDENCE, decision.action)
        assertEquals(0, decision.qualifyingExperiments)
    }

    @Test
    fun savedBatchesCanBeReadAfterRepositoryRecreation() {
        val preferences = InMemorySharedPreferences()
        val repository = RouteComparisonRepository(preferences)
        val experimentId = repository.experimentId()
        val batch = sampleBatch(experimentId)

        repository.save(RouteComparisonPath.DIRECT, batch)

        val restored = RouteComparisonRepository(preferences)
            .batches(RouteComparisonPath.DIRECT)

        assertEquals(1, restored.size)
        assertEquals(batch.experimentId, restored.single().experimentId)
        assertEquals(batch.networkFingerprint, restored.single().networkFingerprint)
        assertEquals(batch.measurementProfile, restored.single().measurementProfile)
        assertEquals(batch.targetFingerprint, restored.single().targetFingerprint)
        assertEquals(batch.aggregates.single().dns, restored.single().aggregates.single().dns)
    }


    @Test
    fun refusesToAppendAnOlderExperimentAfterNewerEvidence() {
        val preferences = InMemorySharedPreferences()
        val firstRepository = RouteComparisonRepository(preferences)
        val firstExperiment = firstRepository.experimentId()
        recordCompleteExperiment(
            firstRepository, firstExperiment, "relay-A", candidateScore = 5L,
            archiveCompletedAtEpochMs = 13_000L
        )
        firstRepository.reset()

        val secondRepository = RouteComparisonRepository(preferences)
        val secondExperiment = secondRepository.experimentId()
        try {
            recordCompleteExperiment(
                secondRepository, secondExperiment, "relay-A", candidateScore = 5L,
                archiveCompletedAtEpochMs = 12_500L
            )
            throw AssertionError("Expected out-of-order evidence to be rejected")
        } catch (_: IllegalArgumentException) {
            // Evidence history must remain chronological.
        }

        val decision = RouteComparisonRepository(preferences)
            .pathSelectionDecision("DIRECT", 20_000L)
        assertEquals(1, decision.qualifyingExperiments)
    }

    @Test
    fun refusesToArchiveEvidenceBeforeTheLastBatchHasCompleted() {
        val preferences = InMemorySharedPreferences()
        val repository = RouteComparisonRepository(preferences)
        val experimentId = repository.experimentId()
        val result = recordCompleteExperiment(repository, experimentId, "relay-A", candidateScore = 5L)

        try {
            repository.recordCompletedComparison(
                result,
                candidateId = "relay-A",
                completedAtEpochMs = 11_999L
            )
            throw AssertionError("Expected an experiment completion time earlier than its final batch to be rejected")
        } catch (_: IllegalArgumentException) {
            // The archive timestamp cannot precede the final measured batch.
        }
    }

    @Test
    fun acknowledgementSurvivesRepositoryRecreation() {
        val preferences = InMemorySharedPreferences()
        repeat(3) { index ->
            val repository = RouteComparisonRepository(preferences)
            val experimentId = repository.experimentId()
            val result = recordCompleteExperiment(repository, experimentId, "relay-A", candidateScore = 5L)
            assertEquals(RouteComparisonVerdict.PROMISING, result.verdict)
            repository.reset()
        }

        RouteComparisonRepository(preferences).recordRecommendationAcknowledgement(
            candidateId = "relay-A",
            acknowledgedAtEpochMs = 19_000L
        )
        val restoredDecision = RouteComparisonRepository(preferences)
            .pathSelectionDecision(currentPathId = "DIRECT", nowMillis = 20_000L)
        assertEquals(PathSelectionAction.HOLD_CURRENT_PATH, restoredDecision.action)
        assertEquals(3, restoredDecision.qualifyingExperiments)
    }

    @Test
    fun acknowledgementFromAnOlderMeasurementContextDoesNotSuppressApproval() {
        val preferences = InMemorySharedPreferences()
        repeat(3) {
            val repository = RouteComparisonRepository(preferences)
            val experimentId = repository.experimentId()
            recordCompleteExperiment(repository, experimentId, "relay-A", candidateScore = 5L)
            repository.reset()
        }

        RouteComparisonRepository(preferences).recordRecommendationAcknowledgement(
            candidateId = "relay-A",
            acknowledgedAtEpochMs = 19_000L
        )

        val history = JSONArray(preferences.getString("route_comparison_evidence_history", "[]"))
        for (index in 0 until history.length()) {
            history.getJSONObject(index).put("networkFingerprint", "wifi-new-context")
        }
        preferences.edit().putString("route_comparison_evidence_history", history.toString()).apply()

        val decision = RouteComparisonRepository(preferences)
            .pathSelectionDecision(currentPathId = "DIRECT", nowMillis = 20_000L)

        assertEquals(PathSelectionAction.REQUEST_USER_APPROVAL, decision.action)
        assertEquals(3, decision.qualifyingExperiments)
    }

    @Test
    fun threeIndependentExperimentsSurviveResetAndEnableApprovalRequest() {
        val preferences = InMemorySharedPreferences()
        repeat(3) {
            val repository = RouteComparisonRepository(preferences)
            val experimentId = repository.experimentId()
            val result = recordCompleteExperiment(repository, experimentId, "relay-A", candidateScore = 5L)
            assertEquals(RouteComparisonVerdict.PROMISING, result.verdict)
            repository.reset()
        }

        val decision = RouteComparisonRepository(preferences)
            .pathSelectionDecision(currentPathId = "DIRECT", nowMillis = 20_000L)
        assertEquals(PathSelectionAction.REQUEST_USER_APPROVAL, decision.action)
        assertEquals("relay-A", decision.candidateId)
        assertEquals(3, decision.qualifyingExperiments)
    }

    @Test
    fun anyRecordedRegressionBlocksApprovalAcrossIndependentExperiments() {
        val preferences = InMemorySharedPreferences()
        repeat(3) { index ->
            val repository = RouteComparisonRepository(preferences)
            val experimentId = repository.experimentId()
            val score = if (index == 1) 20L else 5L
            val result = recordCompleteExperiment(repository, experimentId, "relay-A", candidateScore = score)
            assertEquals(
                if (index == 1) RouteComparisonVerdict.REGRESSION else RouteComparisonVerdict.PROMISING,
                result.verdict
            )
            repository.reset()
        }

        val decision = RouteComparisonRepository(preferences)
            .pathSelectionDecision(currentPathId = "DIRECT", nowMillis = 20_000L)
        assertEquals(PathSelectionAction.REJECT_CANDIDATE, decision.action)
    }

    @Test
    fun refusesToArchiveAnExperimentWithMismatchedNetworkContexts() {
        val preferences = InMemorySharedPreferences()
        val repository = RouteComparisonRepository(preferences)
        val experimentId = repository.experimentId()
        repeat(3) { index ->
            val start = 1_000L + index * 4_000L
            repository.save(
                RouteComparisonPath.DIRECT,
                sampleBatch(experimentId, "direct-$index", 10L, start, start + 1_000L)
            )
            repository.save(
                RouteComparisonPath.CANDIDATE,
                sampleBatch(experimentId, "candidate-$index", 5L, start + 2_000L, start + 3_000L)
                    .copy(label = "CANDIDATE", vpnLabel = "relay-A",
                        networkFingerprint = if (index == 2) "different-physical-network" else "wifi-fingerprint-1")
            )
        }

        try {
            repository.recordCompletedComparison(
                RouteComparisonResult(RouteComparisonVerdict.PROMISING, 3, "forged", emptyList()),
                candidateId = "relay-A",
                completedAtEpochMs = 30_000L
            )
            throw AssertionError("Expected mismatched contexts to be rejected")
        } catch (_: IllegalArgumentException) {
            // Different physical-network fingerprints must never be combined.
        }
    }

    @Test
    fun evidenceBeforeAnInterveningCandidateCannotBeReused() {
        val preferences = InMemorySharedPreferences()
        repeat(2) {
            val repository = RouteComparisonRepository(preferences)
            val experimentId = repository.experimentId()
            recordCompleteExperiment(repository, experimentId, "relay-A", candidateScore = 5L)
            repository.reset()
        }

        val otherCandidateRepository = RouteComparisonRepository(preferences)
        val otherCandidateExperiment = otherCandidateRepository.experimentId()
        recordCompleteExperiment(otherCandidateRepository, otherCandidateExperiment, "relay-B", candidateScore = 5L)
        otherCandidateRepository.reset()

        val latestRepository = RouteComparisonRepository(preferences)
        val latestExperiment = latestRepository.experimentId()
        recordCompleteExperiment(latestRepository, latestExperiment, "relay-A", candidateScore = 5L)

        val decision = RouteComparisonRepository(preferences)
            .pathSelectionDecision("DIRECT", 20_000L)
        assertEquals(PathSelectionAction.COLLECT_MORE_EVIDENCE, decision.action)
        assertEquals("relay-A", decision.candidateId)
        assertEquals(1, decision.qualifyingExperiments)
    }

    @Test
    fun evidenceFromAnOlderMeasurementContextCannotBlockTheCurrentSequence() {
        val preferences = InMemorySharedPreferences()
        val firstRepository = RouteComparisonRepository(preferences)
        val firstExperiment = firstRepository.experimentId()
        recordCompleteExperiment(firstRepository, firstExperiment, "relay-A", candidateScore = 5L)
        firstRepository.reset()

        val history = JSONArray(preferences.getString("route_comparison_evidence_history", "[]"))
        history.getJSONObject(0).put("networkFingerprint", "wifi-old")
        preferences.edit().putString("route_comparison_evidence_history", history.toString()).apply()

        val latestRepository = RouteComparisonRepository(preferences)
        val latestExperiment = latestRepository.experimentId()
        recordCompleteExperiment(latestRepository, latestExperiment, "relay-A", candidateScore = 5L)

        val decision = RouteComparisonRepository(preferences)
            .pathSelectionDecision("DIRECT", 20_000L)
        assertEquals(PathSelectionAction.COLLECT_MORE_EVIDENCE, decision.action)
        assertEquals("relay-A", decision.candidateId)
        assertEquals(1, decision.qualifyingExperiments)
    }

    @Test
    fun malformedAndLegacyEvidenceDoNotHideValidHistory() {
        val preferences = InMemorySharedPreferences()
        val repository = RouteComparisonRepository(preferences)
        val experimentId = repository.experimentId()
        recordCompleteExperiment(repository, experimentId, "relay-valid", candidateScore = 5L)

        val history = JSONArray(preferences.getString("route_comparison_evidence_history", "[]"))
        history.put(JSONObject().apply {
            put("experimentId", "legacy")
            put("candidateId", "relay-legacy")
            put("completedAtEpochMs", 10_500L)
            put("verdict", "PROMISING")
            put("validPairs", 3)
        })
        history.put(JSONObject().apply {
            put("experimentId", "bad-enum")
            put("candidateId", "relay-invalid")
            put("completedAtEpochMs", 10_750L)
            put("verdict", "NOT_A_VERDICT")
            put("validPairs", 3)
            put("networkFingerprint", "wifi")
            put("transport", "NOT_A_TRANSPORT")
            put("measurementProfile", "HTTPS_CONTROL_V1")
            put("targetFingerprint", "cloudflare.com")
        })
        preferences.edit().putString("route_comparison_evidence_history", history.toString()).apply()

        val decision = RouteComparisonRepository(preferences)
            .pathSelectionDecision("DIRECT", 20_000L)
        assertEquals(PathSelectionAction.COLLECT_MORE_EVIDENCE, decision.action)
        assertEquals("relay-valid", decision.candidateId)
        assertEquals(1, decision.qualifyingExperiments)
    }

    @Test
    fun corruptEvidenceJsonDoesNotCrashRepositoryRestore() {
        val preferences = InMemorySharedPreferences()
        preferences.edit().putString("route_comparison_evidence_history", "{broken-json").apply()

        val decision = RouteComparisonRepository(preferences)
            .pathSelectionDecision("DIRECT", 11_000L)

        assertEquals(PathSelectionAction.COLLECT_MORE_EVIDENCE, decision.action)
        assertEquals(0, decision.qualifyingExperiments)
    }

    private fun recordCompleteExperiment(
        repository: RouteComparisonRepository,
        experimentId: String,
        candidateId: String,
        candidateScore: Long,
        archiveCompletedAtEpochMs: Long = 13_000L
    ): RouteComparisonResult {
        repeat(MeasurementPlan.ROUTE_COMPARISON_REQUIRED_PAIRS) { index ->
            val start = 1_000L + index * 4_000L
            repository.save(
                RouteComparisonPath.DIRECT,
                sampleBatch(experimentId, "direct-$index", 10L, start, start + 1_000L)
            )
            repository.save(
                RouteComparisonPath.CANDIDATE,
                sampleBatch(experimentId, "candidate-$index", candidateScore, start + 2_000L, start + 3_000L)
                    .copy(label = "CANDIDATE", vpnLabel = candidateId)
            )
        }
        return RouteComparisonEngine.compare(
            repository.batches(RouteComparisonPath.DIRECT),
            repository.batches(RouteComparisonPath.CANDIDATE)
        ).also {
            repository.recordCompletedComparison(it, candidateId, completedAtEpochMs = archiveCompletedAtEpochMs)
        }
    }

    private fun sampleBatch(
        experimentId: String,
        batchId: String = "batch-1",
        score: Long = 10L,
        startedAt: Long = 1_000L,
        completedAt: Long = 2_000L
    ): RouteComparisonBatch {
        fun phase(value: Long) = PhaseStatistics(value, value + 2L, 1L, 5, 5)
        val aggregate = RouteAggregate(
            host = "cloudflare.com",
            sampleCount = MeasurementPlan.ROUTE_SAMPLES_PER_TARGET,
            completeSamples = MeasurementPlan.ROUTE_SAMPLES_PER_TARGET,
            httpSuccessfulSamples = MeasurementPlan.ROUTE_SAMPLES_PER_TARGET,
            dns = phase(score),
            tcp = phase(score + 1L),
            tcpAttemptTotal = phase(score + 2L),
            tls = phase(score + 3L),
            httpStatusLine = phase(score + 4L),
            failures = emptyMap(),
            httpStatuses = emptyMap()
        )
        return RouteComparisonBatch(
            label = "DIRECT",
            transport = NetworkTransport.WIFI,
            vpnLabel = null,
            aggregates = listOf(aggregate),
            experimentId = experimentId,
            batchId = batchId,
            networkFingerprint = "wifi-fingerprint-1",
            startedAtEpochMs = startedAt,
            completedAtEpochMs = completedAt
        )
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val values = mutableMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = values.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? =
            values[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (values[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Editor()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class Editor : SharedPreferences.Editor {
            private val updates = mutableMapOf<String, Any?>()
            private val removals = mutableSetOf<String>()
            private var clearRequested = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) { updates[key] = value; removals.remove(key) }
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) { updates[key] = values?.toMutableSet(); removals.remove(key) }
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = put(key, value)
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = put(key, value)
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = put(key, value)
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = put(key, value)
            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) { removals.add(key); updates.remove(key) }
            }
            override fun clear(): SharedPreferences.Editor = apply { clearRequested = true }
            override fun commit(): Boolean {
                if (clearRequested) values.clear()
                removals.forEach(values::remove)
                updates.forEach { (key, value) ->
                    if (value == null) values.remove(key) else values[key] = value
                }
                return true
            }
            override fun apply() { commit() }

            private fun put(key: String?, value: Any): SharedPreferences.Editor = apply {
                if (key != null) { updates[key] = value; removals.remove(key) }
            }
        }
    }
}
