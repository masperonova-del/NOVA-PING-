package com.novaping.app

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class RouteComparisonPath { DIRECT, CANDIDATE }

enum class RouteComparisonSaveResult { SAVED, NETWORK_CONTEXT_CHANGED, CAPACITY_REACHED }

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
        private const val KEY_PARTIAL_HISTORY = "route_comparison_partial_history"
        private const val KEY_ACKNOWLEDGED_CANDIDATE = "route_comparison_acknowledged_candidate"
        private const val KEY_ACKNOWLEDGEMENT_AT = "route_comparison_acknowledgement_at"
        private const val KEY_ACK_NETWORK = "route_comparison_ack_network"
        private const val KEY_ACK_TRANSPORT = "route_comparison_ack_transport"
        private const val KEY_ACK_PROFILE = "route_comparison_ack_profile"
        private const val KEY_ACK_TARGET = "route_comparison_ack_target"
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

    /**
     * Refuses to mix physical networks inside one experiment. A network change
     * invalidates only the unfinished DIRECT/CANDIDATE batches; archived evidence
     * remains available for later independent experiments.
     */
    @Synchronized
    fun prepareNetworkContext(transport: NetworkTransport, fingerprint: String): Boolean {
        require(fingerprint.isNotBlank()) { "L'identité du réseau physique est absente." }
        val existing = batches(RouteComparisonPath.DIRECT) + batches(RouteComparisonPath.CANDIDATE)
        val reference = existing.firstOrNull() ?: return true
        if (existing.all { it.transport == transport && it.networkFingerprint == fingerprint }) {
            return true
        }
        reset()
        return false
    }

    @Synchronized
    fun save(path: RouteComparisonPath, batch: RouteComparisonBatch): RouteComparisonSaveResult {
        require(batch.experimentId == experimentId()) {
            "Le lot appartient à une autre expérience."
        }
        val existing = batches(RouteComparisonPath.DIRECT) + batches(RouteComparisonPath.CANDIDATE)
        val reference = existing.firstOrNull()
        if (reference != null && existing.any {
                it.transport != batch.transport ||
                    it.networkFingerprint != batch.networkFingerprint ||
                    it.measurementProfile != batch.measurementProfile ||
                    it.targetFingerprint != batch.targetFingerprint
            }
        ) {
            reset()
            return RouteComparisonSaveResult.NETWORK_CONTEXT_CHANGED
        }
        val key = keyFor(path)
        val current = readArray(key)
        // Never evict an earlier measurement silently: each of the three
        // positions is part of the comparison's pair ordering and evidence.
        if (current.length() >= MAX_BATCHES_PER_PATH) {
            return RouteComparisonSaveResult.CAPACITY_REACHED
        }
        current.put(encode(batch))
        preferences.edit().putString(key, current.toString()).apply()
        return RouteComparisonSaveResult.SAVED
    }

    @Synchronized
    fun batches(path: RouteComparisonPath): List<RouteComparisonBatch> {
        val array = readArray(keyFor(path))
        return (0 until array.length()).mapNotNull { index ->
            runCatching { decode(array.getJSONObject(index)) }.getOrNull()
        }
    }

    /** A read-only summary of archived evidence, kept separate from the active experiment. */
    @Synchronized
    fun archivedEvidenceStatus(): String {
        val completed = readArray(KEY_EVIDENCE_HISTORY)
        val interrupted = readArray(KEY_PARTIAL_HISTORY)
        val latestCompleted = (0 until completed.length())
            .mapNotNull { completed.optJSONObject(it) }
            .maxByOrNull { it.optLong("completedAtEpochMs", 0L) }
        val latestText = latestCompleted?.let { record ->
            "Dernière archive terminée : ${record.optString("verdict", "INCONNU")} " +
                "(${record.optInt("validPairs")}/${MeasurementPlan.ROUTE_COMPARISON_REQUIRED_PAIRS} paires), " +
                "candidat ${record.optString("candidateId", "inconnu")}."
        } ?: "Aucune expérience terminée archivée."
        return "ARCHIVES — terminées : ${completed.length()} ; interrompues : ${interrupted.length()}.\n$latestText"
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
            // Keep the six aggregated batches with the archived verdict so export
            // remains possible after reset() starts the next experiment.
            put("directBatches", JSONArray().apply { directBatches.forEach { put(encode(it)) } })
            put("candidateBatches", JSONArray().apply { candidateBatches.forEach { put(encode(it)) } })
        })
        val trimmed = JSONArray()
        val start = (history.length() - MAX_EVIDENCE_HISTORY).coerceAtLeast(0)
        for (index in start until history.length()) {
            history.optJSONObject(index)?.let { trimmed.put(it) }
        }
        preferences.edit().putString(KEY_EVIDENCE_HISTORY, trimmed.toString()).apply()
    }

    /**
     * Exports archived comparison batches as a pair-aware CSV.
     * Pair identity follows the same stable batch ordering used by RouteComparisonEngine.
     * Older evidence records without batch payloads are intentionally skipped.
     */
    @Synchronized
    fun archivedComparisonsCsv(): String {
        val columns = listOf(
            "archive_status", "experiment_id", "candidate_id", "completed_at_epoch_ms", "verdict",
            "valid_pairs", "pair_id", "path", "batch_id", "batch_started_at_epoch_ms",
            "batch_completed_at_epoch_ms", "network_fingerprint", "transport",
            "measurement_profile", "target_fingerprint", "host", "sample_count",
            "complete_samples", "http_successful_samples",
            "dns_median_ms", "dns_p95_observed_ms", "dns_variation_ms", "dns_successful", "dns_attempted",
            "tcp_median_ms", "tcp_p95_observed_ms", "tcp_variation_ms", "tcp_successful", "tcp_attempted",
            "tcp_attempt_total_median_ms", "tcp_attempt_total_p95_observed_ms",
            "tcp_attempt_total_variation_ms", "tls_median_ms", "tls_p95_observed_ms",
            "tls_variation_ms", "tls_successful", "tls_attempted",
            "http_median_ms", "http_p95_observed_ms", "http_variation_ms",
            "http_successful", "http_attempted", "export_detail"
        )
        fun csv(value: String?): String {
            val safe = value.orEmpty()
            return "\"" + safe.replace("\"", "\"\"") + "\""
        }
        fun nullableNumber(json: JSONObject, key: String): String =
            if (json.isNull(key)) "" else json.optString(key, "")
        val rows = mutableListOf(columns.joinToString(","))
        val records = listOf(
            "COMPLETED" to readArray(KEY_EVIDENCE_HISTORY),
            "INTERRUPTED" to readArray(KEY_PARTIAL_HISTORY)
        )
        for ((archiveStatus, history) in records) {
          for (historyIndex in 0 until history.length()) {
            val record = history.optJSONObject(historyIndex) ?: continue
            val direct = record.optJSONArray("directBatches") ?: JSONArray()
            val candidate = record.optJSONArray("candidateBatches") ?: JSONArray()
            val pairCount = maxOf(direct.length(), candidate.length())
            if (pairCount == 0) {
                val metadataOnly = listOf(
                    archiveStatus, record.optString("experimentId"), record.optString("candidateId"),
                    record.optLong("completedAtEpochMs").takeIf { it > 0L }?.toString().orEmpty(),
                    record.optString("verdict", "INCOMPLETE"), record.optInt("validPairs").toString(),
                    "", "ARCHIVE_METADATA_ONLY"
                ) + List(34) { "" } + "ARCHIVE_METADATA_ONLY_NO_BATCH_PAYLOAD"
                rows += metadataOnly.joinToString(",") { csv(it) }
            }
            for (pairIndex in 0 until pairCount) {
                for ((pathName, array) in listOf("DIRECT" to direct, "CANDIDATE" to candidate)) {
                    val batch = array.optJSONObject(pairIndex)
                    if (batch == null) {
                        val missing = listOf(
                            archiveStatus, record.optString("experimentId"), record.optString("candidateId"),
                            record.optLong("completedAtEpochMs").takeIf { it > 0L }?.toString().orEmpty(),
                            record.optString("verdict", "INCOMPLETE"), record.optInt("validPairs").toString(),
                            "${record.optString("experimentId")}-P${pairIndex + 1}", pathName
                        ) + List(34) { "" } + "MISSING_BATCH_PAYLOAD"
                        rows += missing.joinToString(",") { csv(it) }
                        continue
                    }
                    val aggregates = batch.optJSONArray("aggregates") ?: JSONArray()
                    for (aggregateIndex in 0 until aggregates.length()) {
                        val aggregate = aggregates.optJSONObject(aggregateIndex) ?: continue
                        fun phase(name: String): JSONObject = aggregate.optJSONObject(name) ?: JSONObject()
                        val dns = phase("dns")
                        val tcp = phase("tcp")
                        val tcpTotal = phase("tcpAttemptTotal")
                        val tls = phase("tls")
                        val http = phase("httpStatusLine")
                        val values = listOf(
                            archiveStatus, record.optString("experimentId"), record.optString("candidateId"),
                            record.optLong("completedAtEpochMs").takeIf { it > 0L }?.toString().orEmpty(),
                            record.optString("verdict", "INCOMPLETE"), record.optInt("validPairs").toString(),
                            "${record.optString("experimentId")}-P${pairIndex + 1}",
                            pathName, batch.optString("batchId"), batch.optLong("startedAtEpochMs").toString(),
                            batch.optLong("completedAtEpochMs").toString(), batch.optString("networkFingerprint"),
                            batch.optString("transport"), batch.optString("measurementProfile"),
                            batch.optString("targetFingerprint"),
                            aggregate.optString("host"), aggregate.optInt("sampleCount").toString(),
                            aggregate.optInt("completeSamples").toString(),
                            aggregate.optInt("httpSuccessfulSamples").toString(),
                            nullableNumber(dns, "medianMs"), nullableNumber(dns, "p95ObservedMs"),
                            nullableNumber(dns, "meanAbsoluteVariationMs"),
                            dns.optInt("successfulSamples").toString(), dns.optInt("attemptedSamples").toString(),
                            nullableNumber(tcp, "medianMs"), nullableNumber(tcp, "p95ObservedMs"),
                            nullableNumber(tcp, "meanAbsoluteVariationMs"),
                            tcp.optInt("successfulSamples").toString(), tcp.optInt("attemptedSamples").toString(),
                            nullableNumber(tcpTotal, "medianMs"),
                            nullableNumber(tcpTotal, "p95ObservedMs"),
                            nullableNumber(tcpTotal, "meanAbsoluteVariationMs"),
                            nullableNumber(tls, "medianMs"), nullableNumber(tls, "p95ObservedMs"),
                            nullableNumber(tls, "meanAbsoluteVariationMs"),
                            tls.optInt("successfulSamples").toString(), tls.optInt("attemptedSamples").toString(),
                            nullableNumber(http, "medianMs"), nullableNumber(http, "p95ObservedMs"),
                            nullableNumber(http, "meanAbsoluteVariationMs"),
                            http.optInt("successfulSamples").toString(), http.optInt("attemptedSamples").toString(),
                            "MEASURED_BATCH"
                        )
                        rows += values.joinToString(",") { csv(it) }
                    }
                }
            }
          }
        }
        return rows.joinToString("\n")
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
            } else {
                remove(KEY_ACK_NETWORK)
                remove(KEY_ACK_TRANSPORT)
                remove(KEY_ACK_PROFILE)
                remove(KEY_ACK_TARGET)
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
                        it.targetFingerprint == latestEvidence.targetFingerprint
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
            preferences.getString(KEY_ACK_TARGET, null) == latestEvidence.targetFingerprint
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
            targetFingerprint = item.getString("targetFingerprint")
        )

    /**
     * Archives saved working batches before starting a new experiment.
     * Completed experiments call reset(false) after their full archive is committed.
     */
    @Synchronized
    fun reset(preserveIncomplete: Boolean = true) {
        if (preserveIncomplete) {
            val direct = batches(RouteComparisonPath.DIRECT)
            val candidate = batches(RouteComparisonPath.CANDIDATE)
            if (direct.isNotEmpty() || candidate.isNotEmpty()) {
                val id = experimentId()
                val completedHistory = readArray(KEY_EVIDENCE_HISTORY)
                val alreadyCompleted = (0 until completedHistory.length()).any {
                    completedHistory.optJSONObject(it)?.optString("experimentId") == id
                }
                val history = readArray(KEY_PARTIAL_HISTORY)
                if (!alreadyCompleted && (0 until history.length()).none {
                        history.optJSONObject(it)?.optString("experimentId") == id
                    }) {
                    val all = direct + candidate
                    val reference = all.firstOrNull()
                    history.put(JSONObject().apply {
                        put("experimentId", id)
                        put("candidateId", candidate.firstOrNull()?.vpnLabel.orEmpty())
                        put("completedAtEpochMs", JSONObject.NULL)
                        put("verdict", "INCOMPLETE")
                        put("validPairs", 0)
                        put("networkFingerprint", reference?.networkFingerprint.orEmpty())
                        put("transport", reference?.transport?.name.orEmpty())
                        put("measurementProfile", reference?.measurementProfile.orEmpty())
                        put("targetFingerprint", reference?.targetFingerprint.orEmpty())
                        put("directBatches", JSONArray().apply { direct.forEach { put(encode(it)) } })
                        put("candidateBatches", JSONArray().apply { candidate.forEach { put(encode(it)) } })
                    })
                    val trimmed = JSONArray()
                    val start = (history.length() - MAX_EVIDENCE_HISTORY).coerceAtLeast(0)
                    for (index in start until history.length()) {
                        history.optJSONObject(index)?.let { trimmed.put(it) }
                    }
                    preferences.edit().putString(KEY_PARTIAL_HISTORY, trimmed.toString()).apply()
                }
            }
        }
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
            targetFingerprint = json.getString("targetFingerprint")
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
