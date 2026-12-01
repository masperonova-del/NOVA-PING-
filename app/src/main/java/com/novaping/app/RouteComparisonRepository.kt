package com.novaping.app

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class RouteComparisonPath { DIRECT, CANDIDATE }

/**
 * Local-only storage for the three DIRECT and three CANDIDATE batches of one
 * comparison experiment. Raw packet data, endpoint payloads, SSIDs and MAC
 * addresses are not stored.
 */
class RouteComparisonRepository(private val preferences: SharedPreferences) {
    companion object {
        private const val KEY_EXPERIMENT_ID = "route_comparison_experiment_id"
        private const val KEY_DIRECT = "route_comparison_direct_batches"
        private const val KEY_CANDIDATE = "route_comparison_candidate_batches"
        private const val KEY_EVIDENCE_HISTORY = "route_comparison_evidence_history"
        private const val KEY_ACKNOWLEDGED_CANDIDATE = "route_comparison_acknowledged_candidate"
        private const val KEY_ACKNOWLEDGEMENT_AT = "route_comparison_acknowledgement_at"
        private const val KEY_ACK_NETWORK = "route_comparison_ack_network"
        private const val KEY_ACK_TRANSPORT = "route_comparison_ack_transport"
        private const val KEY_ACK_PROFILE = "route_comparison_ack_profile"
        private const val KEY_ACK_TARGET = "route_comparison_ack_target"
        private const val KEY_ACK_DIRECT_PROVENANCE = "route_comparison_ack_direct_provenance"
        private const val KEY_ACK_CANDIDATE_PROVENANCE = "route_comparison_ack_candidate_provenance"
        private const val MAX_BATCHES_PER_PATH = 3
        private const val MAX_EVIDENCE_HISTORY = 30
    }

    @Synchronized
    fun experimentId(): String {
        val existing = preferences.getString(KEY_EXPERIMENT_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val created = UUID.randomUUID().toString()
        preferences.edit().putString(KEY_EXPERIMENT_ID, created).apply()
        return created
    }

    @Synchronized
    fun save(path: RouteComparisonPath, batch: RouteComparisonBatch) {
        require(batch.experimentId == experimentId()) {
            "Le lot appartient à une autre expérience."
        }
        val key = keyFor(path)
        val current = readArray(key)
        val next = JSONArray()
        val start = (current.length() - (MAX_BATCHES_PER_PATH - 1)).coerceAtLeast(0)
        for (index in start until current.length()) {
            val item = current.optJSONObject(index) ?: continue
            next.put(item)
        }
        next.put(encode(batch))
        preferences.edit().putString(key, next.toString()).apply()
    }

    @Synchronized
    fun batches(path: RouteComparisonPath): List<RouteComparisonBatch> {
        val array = readArray(keyFor(path))
        return (0 until array.length()).mapNotNull { index ->
            runCatching { decode(array.getJSONObject(index)) }.getOrNull()
        }
    }

    /**
     * Stores one completed experiment exactly once. Evidence survives reset so
     * independent experiments can accumulate without retaining raw probe data.
     */
    @Synchronized
    fun recordCompletedComparison(
        result: RouteComparisonResult,
        candidateId: String,
        completedAtEpochMs: Long = System.currentTimeMillis()
    ) {
        require(candidateId.isNotBlank())
        val id = experimentId()
        val directBatches = batches(RouteComparisonPath.DIRECT)
        val candidateBatches = batches(RouteComparisonPath.CANDIDATE)
        val requiredPairs = MeasurementPlan.ROUTE_COMPARISON_REQUIRED_PAIRS
        require(directBatches.size == requiredPairs && candidateBatches.size == requiredPairs) {
            "Une expérience complète exige exactement $requiredPairs lots DIRECT et $requiredPairs lots CANDIDATE."
        }
        require(directBatches.all { it.label == RouteComparisonPath.DIRECT.name && it.vpnLabel == null }) {
            "Les lots DIRECT ne correspondent pas au profil attendu."
        }
        require(candidateBatches.all {
            it.label == RouteComparisonPath.CANDIDATE.name && it.vpnLabel == candidateId
        }) { "Les lots CANDIDATE ne correspondent pas au candidat déclaré." }
        val allBatches = directBatches + candidateBatches
        require(allBatches.all { it.experimentId == id }) {
            "Tous les lots doivent appartenir à la même expérience."
        }
        require(allBatches.map { it.batchId }.distinct().size == allBatches.size) {
            "Chaque lot doit posséder un identifiant unique."
        }
        require(completedAtEpochMs > 0L) {
            "La date de fin de l'expérience doit être positive."
        }
        require(completedAtEpochMs >= allBatches.maxOf { it.completedAtEpochMs }) {
            "Une expérience ne peut pas être archivée avant la fin de tous ses lots."
        }
        val directProvenance = directBatches.map { it.provenanceLevel }.distinct()
        val candidateProvenance = candidateBatches.map { it.provenanceLevel }.distinct()
        require(directProvenance.size == 1 && candidateProvenance.size == 1 &&
            directProvenance.single() != NetworkProvenanceLevel.UNKNOWN &&
            candidateProvenance.single() != NetworkProvenanceLevel.UNKNOWN
        ) { "La provenance doit être connue et stable séparément pour DIRECT et CANDIDATE." }
        val reference = allBatches.first()
        require(allBatches.all {
            it.networkFingerprint == reference.networkFingerprint &&
                it.transport == reference.transport &&
                it.measurementProfile == reference.measurementProfile &&
                it.targetFingerprint == reference.targetFingerprint
        }) { "Les lots ne partagent pas le même contexte de mesure." }
        val independentlyComputed = RouteComparisonEngine.compare(directBatches, candidateBatches)
        require(
            independentlyComputed.verdict == result.verdict &&
                independentlyComputed.validPairs == result.validPairs &&
                result.validPairs >= requiredPairs &&
                result.verdict != RouteComparisonVerdict.INSUFFICIENT
        ) { "Le verdict fourni ne correspond pas à la comparaison recalculée depuis les lots archivés." }
        val history = readArray(KEY_EVIDENCE_HISTORY)
        if ((0 until history.length()).any { history.optJSONObject(it)?.optString("experimentId") == id }) {
            return
        }
        val latestArchivedAt = (0 until history.length()).mapNotNull { index ->
            history.optJSONObject(index)?.optLong("completedAtEpochMs")?.takeIf { it > 0L }
        }.maxOrNull()
        require(latestArchivedAt == null || completedAtEpochMs >= latestArchivedAt) {
            "Une expérience ne peut pas être ajoutée après une preuve plus récente si sa date de fin est antérieure."
        }
        history.put(JSONObject().apply {
            put("experimentId", id)
            put("candidateId", candidateId)
            put("completedAtEpochMs", completedAtEpochMs)
            put("verdict", result.verdict.name)
            put("validPairs", result.validPairs)
            put("summary", result.summary)
            put("networkFingerprint", reference.networkFingerprint)
            put("transport", reference.transport.name)
            put("measurementProfile", reference.measurementProfile)
            put("targetFingerprint", reference.targetFingerprint)
            put("directProvenanceLevel", directProvenance.single().name)
            put("candidateProvenanceLevel", candidateProvenance.single().name)
        })
        val trimmed = JSONArray()
        val start = (history.length() - MAX_EVIDENCE_HISTORY).coerceAtLeast(0)
        for (index in start until history.length()) {
            history.optJSONObject(index)?.let { trimmed.put(it) }
        }
        preferences.edit().putString(KEY_EVIDENCE_HISTORY, trimmed.toString()).apply()
    }

    /**
     * Records that the user acknowledged a recommendation. This is not a route
     * change and must never be interpreted as proof that Android changed paths.
     */
    @Synchronized
    fun recordRecommendationAcknowledgement(
        candidateId: String,
        acknowledgedAtEpochMs: Long = System.currentTimeMillis()
    ) {
        require(candidateId.isNotBlank())
        require(acknowledgedAtEpochMs > 0L)
        val latestEvidence = readArray(KEY_EVIDENCE_HISTORY).let { history ->
            (0 until history.length()).mapNotNull { index ->
                runCatching { decodeEvidence(history.getJSONObject(index)) }.getOrNull()
            }.lastOrNull()?.takeIf { it.candidateId == candidateId }
        }
        preferences.edit().apply {
            putString(KEY_ACKNOWLEDGED_CANDIDATE, candidateId)
            putLong(KEY_ACKNOWLEDGEMENT_AT, acknowledgedAtEpochMs)
            if (latestEvidence != null) {
                putString(KEY_ACK_NETWORK, latestEvidence.networkFingerprint)
                putString(KEY_ACK_TRANSPORT, latestEvidence.transport.name)
                putString(KEY_ACK_PROFILE, latestEvidence.measurementProfile)
                putString(KEY_ACK_TARGET, latestEvidence.targetFingerprint)
                putString(KEY_ACK_DIRECT_PROVENANCE, latestEvidence.directProvenanceLevel.name)
                putString(KEY_ACK_CANDIDATE_PROVENANCE, latestEvidence.candidateProvenanceLevel.name)
            } else {
                remove(KEY_ACK_NETWORK)
                remove(KEY_ACK_TRANSPORT)
                remove(KEY_ACK_PROFILE)
                remove(KEY_ACK_TARGET)
                remove(KEY_ACK_DIRECT_PROVENANCE)
                remove(KEY_ACK_CANDIDATE_PROVENANCE)
            }
        }.apply()
    }

    @Synchronized
    fun pathSelectionDecision(currentPathId: String, nowMillis: Long = System.currentTimeMillis()): PathSelectionDecision {
        // Decode each record independently. A malformed or legacy entry must not
        // hide otherwise valid evidence that was persisted before it.
        val decodedEvidence = readArray(KEY_EVIDENCE_HISTORY).let { history ->
            (0 until history.length()).mapNotNull { index ->
                runCatching { decodeEvidence(history.getJSONObject(index)) }.getOrNull()
            }
        }
        // Only the newest uninterrupted candidate sequence may contribute to
        // one recommendation. Filtering the whole history by candidate ID would
        // let old evidence for candidate A survive an intervening candidate B
        // and be reused if the user later labels a different configuration A.
        val latestEvidence = decodedEvidence.lastOrNull()
        val evidence = if (latestEvidence == null) {
            emptyList()
        } else {
            // A change of measurement context starts a new evidence sequence too.
            // Old results from another Wi-Fi/cellular network or probe profile must
            // neither inflate confidence nor permanently block a fresh sequence.
            decodedEvidence.asReversed()
                .takeWhile {
                    it.candidateId == latestEvidence.candidateId &&
                        it.networkFingerprint == latestEvidence.networkFingerprint &&
                        it.transport == latestEvidence.transport &&
                        it.measurementProfile == latestEvidence.measurementProfile &&
                        it.targetFingerprint == latestEvidence.targetFingerprint &&
                        it.directProvenanceLevel == latestEvidence.directProvenanceLevel &&
                        it.candidateProvenanceLevel == latestEvidence.candidateProvenanceLevel
                }
                .asReversed()
        }
        val latestCandidateId = latestEvidence?.candidateId
        val acknowledgedCandidate = preferences.getString(KEY_ACKNOWLEDGED_CANDIDATE, null)
        val acknowledgementAt = preferences.getLong(KEY_ACKNOWLEDGEMENT_AT, 0L)
        val acknowledgementMatchesLatestContext = latestEvidence != null &&
            preferences.getString(KEY_ACK_NETWORK, null) == latestEvidence.networkFingerprint &&
            preferences.getString(KEY_ACK_TRANSPORT, null) == latestEvidence.transport.name &&
            preferences.getString(KEY_ACK_PROFILE, null) == latestEvidence.measurementProfile &&
            preferences.getString(KEY_ACK_TARGET, null) == latestEvidence.targetFingerprint &&
            preferences.getString(KEY_ACK_DIRECT_PROVENANCE, null) == latestEvidence.directProvenanceLevel.name &&
            preferences.getString(KEY_ACK_CANDIDATE_PROVENANCE, null) == latestEvidence.candidateProvenanceLevel.name
        val recentAcknowledgement = acknowledgementAt.takeIf {
            acknowledgedCandidate == latestCandidateId &&
                acknowledgementMatchesLatestContext && it > 0L
        }
        return AdaptivePathSelectionPolicy.evaluate(
            currentPathId = currentPathId,
            evidence = evidence,
            nowMillis = nowMillis,
            lastAcknowledgementAtEpochMs = recentAcknowledgement
        )
    }

    private fun decodeEvidence(item: JSONObject): PathExperimentEvidence =
        PathExperimentEvidence(
            experimentId = item.getString("experimentId"),
            candidateId = item.getString("candidateId"),
            completedAtEpochMs = item.getLong("completedAtEpochMs"),
            result = RouteComparisonResult(
                verdict = RouteComparisonVerdict.valueOf(item.getString("verdict")),
                validPairs = item.getInt("validPairs"),
                summary = item.optString("summary"),
                limitations = listOf("Historique local de comparaisons HTTPS.")
            ),
            networkFingerprint = item.getString("networkFingerprint"),
            transport = NetworkTransport.valueOf(item.getString("transport")),
            measurementProfile = item.getString("measurementProfile"),
            targetFingerprint = item.getString("targetFingerprint"),
            directProvenanceLevel = runCatching {
                NetworkProvenanceLevel.valueOf(item.getString("directProvenanceLevel"))
            }.getOrDefault(NetworkProvenanceLevel.UNKNOWN),
            candidateProvenanceLevel = runCatching {
                NetworkProvenanceLevel.valueOf(item.getString("candidateProvenanceLevel"))
            }.getOrDefault(NetworkProvenanceLevel.UNKNOWN)
        )

    @Synchronized
    fun reset() {
        preferences.edit()
            .remove(KEY_DIRECT)
            .remove(KEY_CANDIDATE)
            .putString(KEY_EXPERIMENT_ID, UUID.randomUUID().toString())
            .apply()
    }

    private fun keyFor(path: RouteComparisonPath): String =
        if (path == RouteComparisonPath.DIRECT) KEY_DIRECT else KEY_CANDIDATE

    private fun readArray(key: String): JSONArray =
        runCatching { JSONArray(preferences.getString(key, "[]")) }.getOrDefault(JSONArray())

    private fun encode(batch: RouteComparisonBatch) = JSONObject().apply {
        put("label", batch.label)
        put("transport", batch.transport.name)
        put("vpnLabel", batch.vpnLabel ?: JSONObject.NULL)
        put("experimentId", batch.experimentId)
        put("batchId", batch.batchId)
        put("networkFingerprint", batch.networkFingerprint)
        put("startedAtEpochMs", batch.startedAtEpochMs)
        put("completedAtEpochMs", batch.completedAtEpochMs)
        put("measurementProfile", batch.measurementProfile)
        put("targetFingerprint", batch.targetFingerprint)
        put("provenanceLevel", batch.provenanceLevel.name)
        put("aggregates", JSONArray().apply {
            batch.aggregates.forEach { aggregate ->
                put(JSONObject().apply {
                    put("host", aggregate.host)
                    put("sampleCount", aggregate.sampleCount)
                    put("completeSamples", aggregate.completeSamples)
                    put("httpSuccessfulSamples", aggregate.httpSuccessfulSamples)
                    putPhase("dns", aggregate.dns)
                    putPhase("tcp", aggregate.tcp)
                    putPhase("tcpAttemptTotal", aggregate.tcpAttemptTotal)
                    putPhase("tls", aggregate.tls)
                    putPhase("httpStatusLine", aggregate.httpStatusLine)
                })
            }
        })
    }

    private fun JSONObject.putPhase(key: String, phase: PhaseStatistics) {
        put(key, JSONObject().apply {
            put("medianMs", phase.medianMs ?: JSONObject.NULL)
            put("p95ObservedMs", phase.p95ObservedMs ?: JSONObject.NULL)
            put("meanAbsoluteVariationMs", phase.meanAbsoluteVariationMs ?: JSONObject.NULL)
            put("successfulSamples", phase.successfulSamples)
            put("attemptedSamples", phase.attemptedSamples)
        })
    }

    private fun decode(json: JSONObject): RouteComparisonBatch {
        val aggregatesJson = json.getJSONArray("aggregates")
        val aggregates = (0 until aggregatesJson.length()).map { index ->
            val item = aggregatesJson.getJSONObject(index)
            RouteAggregate(
                host = item.getString("host"),
                sampleCount = item.getInt("sampleCount"),
                completeSamples = item.getInt("completeSamples"),
                httpSuccessfulSamples = item.getInt("httpSuccessfulSamples"),
                dns = item.readPhase("dns"),
                tcp = item.readPhase("tcp"),
                tcpAttemptTotal = item.readPhase("tcpAttemptTotal"),
                tls = item.readPhase("tls"),
                httpStatusLine = item.readPhase("httpStatusLine"),
                failures = emptyMap(),
                httpStatuses = emptyMap()
            )
        }
        return RouteComparisonBatch(
            label = json.getString("label"),
            transport = NetworkTransport.valueOf(json.getString("transport")),
            vpnLabel = if (json.isNull("vpnLabel")) null else json.getString("vpnLabel"),
            aggregates = aggregates,
            experimentId = json.getString("experimentId"),
            batchId = json.getString("batchId"),
            networkFingerprint = json.getString("networkFingerprint"),
            startedAtEpochMs = json.getLong("startedAtEpochMs"),
            completedAtEpochMs = json.getLong("completedAtEpochMs"),
            measurementProfile = json.getString("measurementProfile"),
            targetFingerprint = json.getString("targetFingerprint"),
            provenanceLevel = runCatching {
                NetworkProvenanceLevel.valueOf(json.getString("provenanceLevel"))
            }.getOrDefault(NetworkProvenanceLevel.UNKNOWN)
        )
    }

    private fun JSONObject.readPhase(key: String): PhaseStatistics {
        val phase = getJSONObject(key)
        return PhaseStatistics(
            medianMs = if (phase.isNull("medianMs")) null else phase.getLong("medianMs"),
            p95ObservedMs = if (phase.isNull("p95ObservedMs")) null else phase.getLong("p95ObservedMs"),
            meanAbsoluteVariationMs = if (phase.isNull("meanAbsoluteVariationMs")) null else phase.getLong("meanAbsoluteVariationMs"),
            successfulSamples = phase.getInt("successfulSamples"),
            attemptedSamples = phase.getInt("attemptedSamples")
        )
    }
}
