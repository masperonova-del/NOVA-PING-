package com.novaping.app

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Test
import org.json.JSONArray
import org.json.JSONObject

class RouteComparisonRepositoryTest {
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
    fun acknowledgementSurvivesRepositoryRecreation() {
        val preferences = InMemorySharedPreferences()
        val repository = RouteComparisonRepository(preferences)

        repeat(3) { index ->
            val experimentId = repository.experimentId()
            repository.save(
                RouteComparisonPath.DIRECT,
                sampleBatch(experimentId, batchId = "direct-$index")
            )
            repository.save(
                RouteComparisonPath.CANDIDATE,
                sampleBatch(experimentId, batchId = "candidate-$index").copy(
                    label = "CANDIDATE", vpnLabel = "relay-A",
                    startedAtEpochMs = 3_000L, completedAtEpochMs = 4_000L
                )
            )
            repository.recordCompletedComparison(
                RouteComparisonResult(
                    RouteComparisonVerdict.PROMISING,
                    3,
                    "HTTPS checkpoints improved",
                    emptyList()
                ),
                candidateId = "relay-A",
                completedAtEpochMs = 10_000L + index * 1_000L
            )
            repository.reset()
        }

        repository.recordRecommendationAcknowledgement(
            candidateId = "relay-A",
            acknowledgedAtEpochMs = 13_000L
        )

        val restoredDecision = RouteComparisonRepository(preferences)
            .pathSelectionDecision(currentPathId = "DIRECT", nowMillis = 14_000L)

        assertEquals(PathSelectionAction.HOLD_CURRENT_PATH, restoredDecision.action)
        assertEquals(3, restoredDecision.qualifyingExperiments)
    }

    @Test
    fun threeIndependentExperimentsSurviveResetAndEnableApprovalRequest() {
        val preferences = InMemorySharedPreferences()

        repeat(3) { index ->
            val repository = RouteComparisonRepository(preferences)
            val experimentId = repository.experimentId()
            repository.save(
                RouteComparisonPath.DIRECT,
                sampleBatch(experimentId, batchId = "direct-$index")
            )
            repository.save(
                RouteComparisonPath.CANDIDATE,
                sampleBatch(experimentId, batchId = "candidate-$index").copy(
                    label = "CANDIDATE",
                    vpnLabel = "relay-A",
                    startedAtEpochMs = 3_000L,
                    completedAtEpochMs = 4_000L
                )
            )
            repository.recordCompletedComparison(
                RouteComparisonResult(
                    RouteComparisonVerdict.PROMISING,
                    3,
                    "HTTPS controls improved",
                    listOf("HTTPS controls are not CODM match servers")
                ),
                candidateId = "relay-A",
                completedAtEpochMs = 10_000L + index * 1_000L
            )
            repository.reset()
        }

        val decision = RouteComparisonRepository(preferences)
            .pathSelectionDecision(currentPathId = "DIRECT", nowMillis = 14_000L)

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
            repository.save(
                RouteComparisonPath.DIRECT,
                sampleBatch(experimentId, batchId = "direct-$index")
            )
            repository.save(
                RouteComparisonPath.CANDIDATE,
                sampleBatch(experimentId, batchId = "candidate-$index").copy(
                    label = "CANDIDATE", vpnLabel = "relay-A",
                    startedAtEpochMs = 3_000L, completedAtEpochMs = 4_000L
                )
            )
            repository.recordCompletedComparison(
                RouteComparisonResult(
                    RouteComparisonVerdict.INCONCLUSIVE,
                    3,
                    "experiment-$index",
                    emptyList()
                ),
                candidateId = "relay-A",
                completedAtEpochMs = 20_000L + index * 1_000L
            )
            repository.reset()
        }

        val decision = RouteComparisonRepository(preferences)
            .pathSelectionDecision(currentPathId = "DIRECT", nowMillis = 24_000L)

        assertEquals(PathSelectionAction.COLLECT_MORE_EVIDENCE, decision.action)
    }

    @Test
    fun refusesToArchiveAnExperimentWithMismatchedNetworkContexts() {
        val preferences = InMemorySharedPreferences()
        val repository = RouteComparisonRepository(preferences)
        val experimentId = repository.experimentId()
        repository.save(
            RouteComparisonPath.DIRECT,
            sampleBatch(experimentId, batchId = "direct")
        )
        repository.save(
            RouteComparisonPath.CANDIDATE,
            sampleBatch(experimentId, batchId = "candidate").copy(
                label = "CANDIDATE",
                vpnLabel = "relay-A",
                startedAtEpochMs = 3_000L,
                completedAtEpochMs = 4_000L,
                networkFingerprint = "different-physical-network"
            )
        )

        try {
            repository.recordCompletedComparison(
                RouteComparisonResult(RouteComparisonVerdict.PROMISING, 3, "test", emptyList()),
                candidateId = "relay-A",
                completedAtEpochMs = 30_000L
            )
            throw AssertionError("Expected mismatched contexts to be rejected")
        } catch (_: IllegalArgumentException) {
            // Expected: evidence from different physical networks must not be combined.
        }
    }

    @Test
    fun malformedAndLegacyEvidenceDoNotHideValidHistory() {
        val preferences = InMemorySharedPreferences()
        val repository = RouteComparisonRepository(preferences)
        val experimentId = repository.experimentId()
        repository.save(RouteComparisonPath.DIRECT, sampleBatch(experimentId))
        repository.recordCompletedComparison(
            RouteComparisonResult(RouteComparisonVerdict.PROMISING, 3, "valid", emptyList()),
            candidateId = "relay-valid",
            completedAtEpochMs = 10_000L
        )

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
            put("targetFingerprint", "targets")
        })
        preferences.edit().putString("route_comparison_evidence_history", history.toString()).apply()

        val decision = RouteComparisonRepository(preferences)
            .pathSelectionDecision("DIRECT", 11_000L)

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

    private fun sampleBatch(experimentId: String, batchId: String = "batch-1"): RouteComparisonBatch {
        fun phase(value: Long) = PhaseStatistics(value, value + 2L, 1L, 3, 3)
        val aggregate = RouteAggregate(
            host = "cloudflare.com",
            sampleCount = 3,
            completeSamples = 3,
            httpSuccessfulSamples = 3,
            dns = phase(10),
            tcp = phase(11),
            tcpAttemptTotal = phase(12),
            tls = phase(13),
            httpStatusLine = phase(14),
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
            startedAtEpochMs = 1_000L,
            completedAtEpochMs = 2_000L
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
