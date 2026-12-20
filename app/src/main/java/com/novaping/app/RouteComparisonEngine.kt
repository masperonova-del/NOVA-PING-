package com.novaping.app

/**
 * One measured HTTPS-control batch. The network fingerprint must identify the
 * same physical underlay across DIRECT and CANDIDATE runs; it must not be a VPN
 * label, SSID, MAC address, or guessed value.
 */
data class RouteComparisonBatch(
    val label: String,
    val transport: NetworkTransport,
    val vpnLabel: String?,
    val aggregates: List<RouteAggregate>,
    val experimentId: String,
    val batchId: String,
    val networkFingerprint: String,
    val startedAtEpochMs: Long,
    val completedAtEpochMs: Long,
    val measurementProfile: String = "HTTPS_CONTROL_V1",
    val targetFingerprint: String = aggregates.map { it.host }.sorted().joinToString("|")
)

enum class RouteComparisonVerdict {
    INSUFFICIENT,
    INCONCLUSIVE,
    PROMISING,
    REGRESSION,
    LATENCY_IMPROVED_RELIABILITY_DEGRADED
}

data class RouteComparisonResult(
    val verdict: RouteComparisonVerdict,
    val validPairs: Int,
    val summary: String,
    val limitations: List<String>
)

/**
 * Compares repeated HTTPS control-endpoint batches. It never estimates game ping
 * and never changes Android routing.
 *
 * A pair is accepted only when both runs have complete provenance, the same
 * experiment/physical-network fingerprint/measurement profile/target set, and
 * the candidate run follows the direct run within the allowed pairing window.
 */
object RouteComparisonEngine {
    private const val REQUIRED_PAIRS = MeasurementPlan.ROUTE_COMPARISON_REQUIRED_PAIRS
    private const val REQUIRED_SAMPLES_PER_HOST = MeasurementPlan.ROUTE_SAMPLES_PER_TARGET
    private const val MIN_COMPLETE_SAMPLES = MeasurementPlan.MIN_COMPLETE_SAMPLES_FOR_BOOST_RECOMMENDATION
    private const val MAX_PAIR_GAP_MS = MeasurementPlan.ROUTE_COMPARISON_MAX_PAIR_GAP_MS
    private const val MATERIAL_CHANGE_PERCENT = MeasurementPlan.ROUTE_COMPARISON_MATERIAL_CHANGE_PERCENT

    fun compare(
        directBatches: List<RouteComparisonBatch>,
        candidateBatches: List<RouteComparisonBatch>
    ): RouteComparisonResult {
        val limitations = listOf(
            "Les destinations sont des points de contrôle HTTPS, pas les serveurs de match.",
            "La somme des phases DNS, TCP, TLS et HTTP est indicative, pas un RTT de bout en bout.",
            "Une amélioration HTTPS ne prouve pas une réduction du ping dans CODM.",
            "Le fingerprint doit représenter le même réseau physique sous-jacent ; Android peut ne pas exposer cette information pour certains VPN.",
            "Aucun routage n'est modifié et aucun VPN n'est activé."
        )
        if (directBatches.any { it.label != RouteComparisonPath.DIRECT.name || it.vpnLabel != null } ||
            candidateBatches.any {
                it.label != RouteComparisonPath.CANDIDATE.name || it.vpnLabel.isNullOrBlank()
            }
        ) {
            return insufficient(
                0, limitations,
                "Les lots doivent être explicitement identifiés DIRECT sans candidat et CANDIDATE avec un identifiant de candidat."
            )
        }
        if (directBatches.size != candidateBatches.size ||
            directBatches.size < REQUIRED_PAIRS
        ) {
            return insufficient(
                0, limitations,
                "Séries déséquilibrées ou incomplètes : DIRECT=${directBatches.size} lots, " +
                    "CANDIDATE=${candidateBatches.size} lots. Il faut le même nombre de lots et au moins $REQUIRED_PAIRS paires."
            )
        }

        val directIdentity = directBatches.map { it.label to it.experimentId }.distinct()
        val candidateIdentity = candidateBatches.map { Triple(it.label, it.vpnLabel, it.experimentId) }.distinct()
        if (directIdentity.size != 1 || candidateIdentity.size != 1) {
            return insufficient(0, limitations, "Le profil direct, le profil candidat ou l'identifiant d'expérience change entre les séries.")
        }

        val allBatchIds = (directBatches + candidateBatches).map { it.batchId }
        if (allBatchIds.any { it.isBlank() } || allBatchIds.distinct().size != allBatchIds.size) {
            return insufficient(0, limitations, "Chaque lot doit posséder un identifiant unique.")
        }

        val allBatches = directBatches + candidateBatches
        if (allBatches.map { it.networkFingerprint }.distinct().size != 1 ||
            allBatches.map { it.transport }.distinct().size != 1 ||
            allBatches.map { it.measurementProfile }.distinct().size != 1 ||
            allBatches.map { it.targetFingerprint }.distinct().size != 1
        ) {
            return insufficient(0, limitations, "Le réseau physique, le profil de mesure ou les destinations ont changé entre les paires.")
        }
        val chronologicalPairs = (1 until directBatches.size).all { index ->
            directBatches[index].startedAtEpochMs >= candidateBatches[index - 1].completedAtEpochMs
        }
        if (!chronologicalPairs) {
            return insufficient(0, limitations, "Les lots doivent être capturés dans l'ordre DIRECT puis CANDIDATE pour chacune des trois paires.")
        }

        val paired = directBatches.zip(candidateBatches).filter { (direct, candidate) ->
            isValidBatch(direct) &&
                isValidBatch(candidate) &&
                direct.experimentId == candidate.experimentId &&
                direct.transport == candidate.transport &&
                direct.networkFingerprint == candidate.networkFingerprint &&
                direct.measurementProfile == candidate.measurementProfile &&
                direct.targetFingerprint == candidate.targetFingerprint &&
                direct.aggregates.map { it.host }.toSet() ==
                    candidate.aggregates.map { it.host }.toSet() &&
                candidate.startedAtEpochMs >= direct.completedAtEpochMs &&
                candidate.startedAtEpochMs - direct.completedAtEpochMs <= MAX_PAIR_GAP_MS
        }
        if (paired.size < REQUIRED_PAIRS) {
            return insufficient(
                paired.size, limitations,
                "Comparaison insuffisante : ${paired.size}/$REQUIRED_PAIRS paires avec provenance, réseau physique, destinations et chronologie comparables."
            )
        }

        var improvedPairs = 0
        var latencyImprovedPairs = 0
        var reliabilityDegradedPairs = 0
        var regressedPairs = 0
        var comparablePairs = 0
        val regressionReasons = mutableListOf<String>()
        paired.forEach { (direct, candidate) ->
            val directByHost = direct.aggregates.associateBy { it.host }
            val candidateByHost = candidate.aggregates.associateBy { it.host }
            val comparisons = directByHost.keys.mapNotNull { host ->
                val baseline = directByHost[host] ?: return@mapNotNull null
                val trial = candidateByHost[host] ?: return@mapNotNull null
                val baseScore = phaseScore(baseline) ?: return@mapNotNull null
                val trialScore = phaseScore(trial) ?: return@mapNotNull null
                HostComparison(host, baseline, trial, baseScore to trialScore)
            }
            if (comparisons.isEmpty()) return@forEach

            val reliabilityPreserved = comparisons.all { comparison ->
                comparison.candidate.completeSamples >= comparison.baseline.completeSamples &&
                    comparison.candidate.httpSuccessfulSamples >= comparison.baseline.httpSuccessfulSamples
            }
            val better = comparisons.count { comparison ->
                val scores = comparison.scores
                materiallyBetter(scores.second.medianMs, scores.first.medianMs) &&
                    scores.second.p95Ms <= scores.first.p95Ms &&
                    !materiallyWorse(scores.second.variationMs, scores.first.variationMs)
            }
            val worse = comparisons.count { comparison ->
                val scores = comparison.scores
                materiallyWorse(scores.second.medianMs, scores.first.medianMs) ||
                    materiallyWorse(scores.second.p95Ms, scores.first.p95Ms) ||
                    materiallyWorse(scores.second.variationMs, scores.first.variationMs)
            }
            comparablePairs++
            val latencyImproved = better > comparisons.size / 2
            if (latencyImproved) latencyImprovedPairs++
            if (!reliabilityPreserved) reliabilityDegradedPairs++
            if (reliabilityPreserved && latencyImproved) improvedPairs++
            val pairRegressed = !reliabilityPreserved || worse > comparisons.size / 2
            if (pairRegressed) {
                regressedPairs++
                val details = comparisons.flatMap { comparison ->
                    val host = comparison.host
                    val base = comparison.baseline
                    val trial = comparison.candidate
                    val scores = comparison.scores
                    buildList {
                        if (trial.completeSamples < base.completeSamples) {
                            add("$host : échantillons complets ${trial.completeSamples}/${trial.sampleCount} contre ${base.completeSamples}/${base.sampleCount}")
                        }
                        if (trial.httpSuccessfulSamples < base.httpSuccessfulSamples) {
                            add("$host : succès HTTP ${trial.httpSuccessfulSamples}/${trial.sampleCount} contre ${base.httpSuccessfulSamples}/${base.sampleCount}")
                        }
                        if (materiallyWorse(scores.second.medianMs, scores.first.medianMs)) {
                            add("$host : médiane des phases +${scores.second.medianMs - scores.first.medianMs} ms")
                        }
                        if (materiallyWorse(scores.second.p95Ms, scores.first.p95Ms)) {
                            add("$host : P95 observé +${scores.second.p95Ms - scores.first.p95Ms} ms")
                        }
                        if (materiallyWorse(scores.second.variationMs, scores.first.variationMs)) {
                            add("$host : variation +${scores.second.variationMs - scores.first.variationMs} ms")
                        }
                    }
                }
                regressionReasons += "P$comparablePairs — " + details.distinct().joinToString("; ")
            }
        }

        val verdict = when {
            comparablePairs < REQUIRED_PAIRS -> RouteComparisonVerdict.INSUFFICIENT
            latencyImprovedPairs == comparablePairs && reliabilityDegradedPairs > 0 ->
                RouteComparisonVerdict.LATENCY_IMPROVED_RELIABILITY_DEGRADED
            improvedPairs == comparablePairs -> RouteComparisonVerdict.PROMISING
            regressedPairs == comparablePairs -> RouteComparisonVerdict.REGRESSION
            else -> RouteComparisonVerdict.INCONCLUSIVE
        }
        val summary = when (verdict) {
            RouteComparisonVerdict.PROMISING ->
                "Amélioration répétée et d'au moins 5 % sur la médiane des phases HTTPS ($improvedPairs/$comparablePairs séries), sans dégradation du P95 observé, de la variation ni du taux de réussite."
            RouteComparisonVerdict.REGRESSION ->
                "Le candidat dégrade sensiblement les mesures sans amélioration constante de la latence ($regressedPairs/$comparablePairs séries). " +
                    "Motifs observés : ${regressionReasons.joinToString(" | ")}."
            RouteComparisonVerdict.LATENCY_IMPROVED_RELIABILITY_DEGRADED ->
                "La latence des phases HTTPS s'améliore d'au moins 5 % dans toutes les séries ($latencyImprovedPairs/$comparablePairs), mais la fiabilité se dégrade dans $reliabilityDegradedPairs série(s). Ce candidat n'est pas considéré comme favorable. " +
                    "Motifs observés : ${regressionReasons.joinToString(" | ")}."
            RouteComparisonVerdict.INCONCLUSIVE ->
                "Les résultats ne montrent pas d'avantage suffisamment constant ou matériel ($improvedPairs/$comparablePairs séries favorables)."
            RouteComparisonVerdict.INSUFFICIENT ->
                "Les séries comparables ne contiennent pas assez de mesures exploitables."
        }
        return RouteComparisonResult(verdict, comparablePairs, summary, limitations)
    }

    fun isBatchEligible(batch: RouteComparisonBatch): Boolean =
        isValidBatch(batch) && batch.aggregates.all { phaseScore(it) != null }

    private fun materiallyBetter(candidate: Long, baseline: Long): Boolean =
        baseline > 0 && candidate * 100L <= baseline * (100L - MATERIAL_CHANGE_PERCENT)

    private fun materiallyWorse(candidate: Long, baseline: Long): Boolean =
        baseline > 0 && candidate * 100L >= baseline * (100L + MATERIAL_CHANGE_PERCENT)

    private fun insufficient(
        validPairs: Int,
        limitations: List<String>,
        reason: String
    ) = RouteComparisonResult(
        RouteComparisonVerdict.INSUFFICIENT,
        validPairs,
        reason,
        limitations
    )

    private fun isValidBatch(batch: RouteComparisonBatch): Boolean {
        if (batch.experimentId.isBlank() || batch.batchId.isBlank() ||
            batch.networkFingerprint.isBlank() || batch.measurementProfile.isBlank() ||
            batch.startedAtEpochMs <= 0L ||
            batch.completedAtEpochMs <= batch.startedAtEpochMs
        ) return false
        if (batch.aggregates.isEmpty()) return false
        val hosts = batch.aggregates.map { it.host }
        if (hosts.any { it.isBlank() } || hosts.distinct().size != hosts.size) return false
        if (batch.targetFingerprint != hosts.sorted().joinToString("|")) return false
        return batch.aggregates.all { aggregate ->
            val phases = listOf(
                aggregate.dns,
                aggregate.tcp,
                aggregate.tcpAttemptTotal,
                aggregate.tls,
                aggregate.httpStatusLine
            )
            aggregate.sampleCount == REQUIRED_SAMPLES_PER_HOST &&
                aggregate.completeSamples in MIN_COMPLETE_SAMPLES..aggregate.sampleCount &&
                aggregate.httpSuccessfulSamples in 0..aggregate.completeSamples &&
                phases.all { phase ->
                    phase.attemptedSamples == aggregate.sampleCount &&
                        phase.successfulSamples in MIN_COMPLETE_SAMPLES..phase.attemptedSamples
                }
        }
    }

    private data class AggregateScore(
        val medianMs: Long,
        val p95Ms: Long,
        val variationMs: Long
    )

    private data class HostComparison(
        val host: String,
        val baseline: RouteAggregate,
        val candidate: RouteAggregate,
        val scores: Pair<AggregateScore, AggregateScore>
    )

    private fun phaseScore(aggregate: RouteAggregate): AggregateScore? {
        val phases = listOf(aggregate.dns, aggregate.tcpAttemptTotal, aggregate.tls, aggregate.httpStatusLine)
        if (phases.any {
                it.successfulSamples < MIN_COMPLETE_SAMPLES ||
                    it.medianMs == null || it.p95ObservedMs == null ||
                    it.meanAbsoluteVariationMs == null
            }) return null
        return AggregateScore(
            medianMs = phases.sumOf { it.medianMs!! },
            p95Ms = phases.sumOf { it.p95ObservedMs!! },
            variationMs = phases.sumOf { it.meanAbsoluteVariationMs!! }
        )
    }
}
