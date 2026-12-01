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

enum class RouteComparisonVerdict { INSUFFICIENT, INCONCLUSIVE, PROMISING, REGRESSION }

data class RouteComparisonResult(
    val verdict: RouteComparisonVerdict,
    val validPairs: Int,
    val summary: String,
    val limitations: List<String>,
    /** One human-readable diagnostic per DIRECT/CANDIDATE pair, in capture order. */
    val pairDiagnostics: List<String> = emptyList()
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
        if (directBatches.size != candidateBatches.size ||
            directBatches.size < REQUIRED_PAIRS
        ) {
            return insufficient(0, limitations, "Les deux séries doivent contenir le même nombre de lots et au moins $REQUIRED_PAIRS paires.")
        }

        val reference = directBatches.first()
        val allBatchIds = (directBatches + candidateBatches).map { it.batchId }
        val duplicateBatchIds = allBatchIds.filter { it.isNotBlank() }.groupingBy { it }.eachCount()
            .filterValues { it > 1 }.keys

        val pairEvaluations = directBatches.zip(candidateBatches).mapIndexed { index, (direct, candidate) ->
            val reasons = pairRejectionReasons(direct, candidate).toMutableList()
            if (direct.label != reference.label || direct.experimentId != reference.experimentId) {
                reasons.add("profil DIRECT ou identifiant d'expérience différent des autres lots")
            }
            if (candidate.label != candidateBatches.first().label ||
                candidate.vpnLabel != candidateBatches.first().vpnLabel ||
                candidate.experimentId != candidateBatches.first().experimentId
            ) {
                reasons.add("profil CANDIDATE, VPN ou identifiant d'expérience différent des autres lots")
            }
            if (direct.networkFingerprint != reference.networkFingerprint ||
                candidate.networkFingerprint != reference.networkFingerprint
            ) reasons.add("réseau physique différent du réseau de référence de l'expérience")
            if (direct.transport != reference.transport || candidate.transport != reference.transport) {
                reasons.add("transport différent du transport de référence de l'expérience")
            }
            if (direct.measurementProfile != reference.measurementProfile ||
                candidate.measurementProfile != reference.measurementProfile
            ) reasons.add("profil de mesure différent du profil de référence de l'expérience")
            if (direct.targetFingerprint != reference.targetFingerprint ||
                candidate.targetFingerprint != reference.targetFingerprint
            ) reasons.add("destinations différentes de celles de référence de l'expérience")
            if (direct.batchId.isBlank() || candidate.batchId.isBlank() ||
                direct.batchId in duplicateBatchIds || candidate.batchId in duplicateBatchIds
            ) reasons.add("identifiant de lot absent ou dupliqué")
            if (index > 0 && direct.startedAtEpochMs < candidateBatches[index - 1].completedAtEpochMs) {
                reasons.add("ordre global invalide : DIRECT a commencé avant la fin du CANDIDATE précédent")
            }
            reasons.distinct()
        }
        val pairDiagnostics = pairEvaluations.mapIndexed { index, reasons ->
            if (reasons.isEmpty()) {
                "Paire ${index + 1} : valide."
            } else {
                "Paire ${index + 1} : rejetée — ${reasons.joinToString("; ")}."
            }
        }
        val paired = directBatches.zip(candidateBatches).filterIndexed { index, _ ->
            pairEvaluations[index].isEmpty()
        }
        if (paired.size < REQUIRED_PAIRS) {
            return insufficient(
                paired.size, limitations,
                "Comparaison insuffisante : ${paired.size}/$REQUIRED_PAIRS paires comparables. Consulte le diagnostic individuel de chaque paire.",
                pairDiagnostics
            )
        }

        var improvedPairs = 0
        var regressedPairs = 0
        var comparablePairs = 0
        paired.forEach { (direct, candidate) ->
            val directByHost = direct.aggregates.associateBy { it.host }
            val candidateByHost = candidate.aggregates.associateBy { it.host }
            val comparisons = directByHost.keys.mapNotNull { host ->
                val baseline = directByHost[host] ?: return@mapNotNull null
                val trial = candidateByHost[host] ?: return@mapNotNull null
                val baseScore = phaseScore(baseline) ?: return@mapNotNull null
                val trialScore = phaseScore(trial) ?: return@mapNotNull null
                Triple(baseline, trial, baseScore to trialScore)
            }
            if (comparisons.isEmpty()) return@forEach

            val reliabilityPreserved = comparisons.all { (base, trial, _) ->
                trial.completeSamples >= base.completeSamples &&
                    trial.httpSuccessfulSamples >= base.httpSuccessfulSamples
            }
            val better = comparisons.count { (_, _, scores) ->
                materiallyBetter(scores.second.medianMs, scores.first.medianMs) &&
                    scores.second.p95Ms <= scores.first.p95Ms &&
                    !materiallyWorse(scores.second.variationMs, scores.first.variationMs)
            }
            val worse = comparisons.count { (_, _, scores) ->
                materiallyWorse(scores.second.medianMs, scores.first.medianMs) ||
                    materiallyWorse(scores.second.p95Ms, scores.first.p95Ms) ||
                    materiallyWorse(scores.second.variationMs, scores.first.variationMs)
            }
            comparablePairs++
            if (reliabilityPreserved && better > comparisons.size / 2) improvedPairs++
            if (!reliabilityPreserved || worse > comparisons.size / 2) regressedPairs++
        }

        val verdict = when {
            comparablePairs < REQUIRED_PAIRS -> RouteComparisonVerdict.INSUFFICIENT
            improvedPairs == comparablePairs -> RouteComparisonVerdict.PROMISING
            regressedPairs == comparablePairs -> RouteComparisonVerdict.REGRESSION
            else -> RouteComparisonVerdict.INCONCLUSIVE
        }
        val summary = when (verdict) {
            RouteComparisonVerdict.PROMISING ->
                "Amélioration répétée et d'au moins 5 % sur la médiane des phases HTTPS ($improvedPairs/$comparablePairs séries), sans dégradation du P95 observé, de la variation ni du taux de réussite."
            RouteComparisonVerdict.REGRESSION ->
                "Le candidat dégrade sensiblement les mesures ou ne préserve pas leur fiabilité ($regressedPairs/$comparablePairs séries)."
            RouteComparisonVerdict.INCONCLUSIVE ->
                "Les résultats ne montrent pas d'avantage suffisamment constant ou matériel ($improvedPairs/$comparablePairs séries favorables)."
            RouteComparisonVerdict.INSUFFICIENT ->
                "Les séries comparables ne contiennent pas assez de mesures exploitables."
        }
        return RouteComparisonResult(verdict, comparablePairs, summary, limitations, pairDiagnostics)
    }

    fun isBatchEligible(batch: RouteComparisonBatch): Boolean =
        batchRejectionReasons(batch).isEmpty() && batch.aggregates.all { phaseScore(it) != null }

    /**
     * Returns all concrete reasons why one DIRECT/CANDIDATE pair cannot be compared.
     * These diagnostics never relax eligibility: they explain the existing strict rules.
     */
    private fun pairRejectionReasons(
        direct: RouteComparisonBatch,
        candidate: RouteComparisonBatch
    ): List<String> = buildList {
        addAll(batchRejectionReasons(direct).map { "lot DIRECT : $it" })
        addAll(batchRejectionReasons(candidate).map { "lot CANDIDATE : $it" })
        if (direct.experimentId != candidate.experimentId) add("identifiant d'expérience différent")
        if (direct.transport != candidate.transport) add("transport physique différent")
        if (direct.networkFingerprint != candidate.networkFingerprint) add("fingerprint du réseau physique différent")
        if (direct.measurementProfile != candidate.measurementProfile) add("profil de mesure différent")
        if (direct.targetFingerprint != candidate.targetFingerprint) add("empreinte des destinations différente")
        if (direct.aggregates.map { it.host }.toSet() != candidate.aggregates.map { it.host }.toSet()) {
            add("liste des destinations HTTPS différente")
        }
        if (candidate.startedAtEpochMs < direct.completedAtEpochMs) {
            add("CANDIDATE a commencé avant la fin de DIRECT")
        } else if (candidate.startedAtEpochMs - direct.completedAtEpochMs > MAX_PAIR_GAP_MS) {
            add("écart DIRECT→CANDIDATE supérieur à 30 minutes")
        }
    }

    private fun batchRejectionReasons(batch: RouteComparisonBatch): List<String> = buildList {
        if (batch.experimentId.isBlank()) add("identifiant d'expérience absent")
        if (batch.batchId.isBlank()) add("identifiant de lot absent")
        if (batch.networkFingerprint.isBlank()) add("fingerprint réseau absent")
        if (batch.measurementProfile.isBlank()) add("profil de mesure absent")
        if (batch.startedAtEpochMs <= 0L || batch.completedAtEpochMs <= batch.startedAtEpochMs) {
            add("horodatage de début/fin invalide")
        }
        if (batch.aggregates.isEmpty()) {
            add("aucune destination mesurée")
        } else {
            val hosts = batch.aggregates.map { it.host }
            if (hosts.any { it.isBlank() }) add("nom de destination absent")
            if (hosts.distinct().size != hosts.size) add("destination HTTPS dupliquée")
            if (batch.targetFingerprint != hosts.sorted().joinToString("|")) {
                add("empreinte des destinations incohérente avec les hôtes mesurés")
            }
            batch.aggregates.forEach { aggregate ->
                if (aggregate.sampleCount != REQUIRED_SAMPLES_PER_HOST) {
                    add("${aggregate.host} : ${aggregate.sampleCount}/$REQUIRED_SAMPLES_PER_HOST échantillons planifiés")
                }
                if (aggregate.completeSamples !in MIN_COMPLETE_SAMPLES..aggregate.sampleCount) {
                    add("${aggregate.host} : nombre d'échantillons complets insuffisant")
                }
                if (aggregate.httpSuccessfulSamples !in 0..aggregate.completeSamples) {
                    add("${aggregate.host} : compteur HTTP incohérent")
                }
                val phases = listOf(
                    "DNS" to aggregate.dns,
                    "TCP" to aggregate.tcp,
                    "TCP total" to aggregate.tcpAttemptTotal,
                    "TLS" to aggregate.tls,
                    "HTTP" to aggregate.httpStatusLine
                )
                phases.forEach { (name, phase) ->
                    if (phase.attemptedSamples != aggregate.sampleCount) {
                        add("${aggregate.host} : nombre d'essais $name incohérent")
                    }
                    if (phase.successfulSamples !in MIN_COMPLETE_SAMPLES..phase.attemptedSamples) {
                        add("${aggregate.host} : phase $name avec trop peu de réussites")
                    }
                    if (phase.medianMs == null || phase.p95ObservedMs == null ||
                        phase.meanAbsoluteVariationMs == null
                    ) {
                        add("${aggregate.host} : statistiques $name incomplètes")
                    }
                }
            }
        }
    }

    private fun materiallyBetter(candidate: Long, baseline: Long): Boolean =
        baseline > 0 && candidate * 100L <= baseline * (100L - MATERIAL_CHANGE_PERCENT)

    private fun materiallyWorse(candidate: Long, baseline: Long): Boolean =
        baseline > 0 && candidate * 100L >= baseline * (100L + MATERIAL_CHANGE_PERCENT)

    private fun insufficient(
        validPairs: Int,
        limitations: List<String>,
        reason: String,
        pairDiagnostics: List<String> = emptyList()
    ) = RouteComparisonResult(
        RouteComparisonVerdict.INSUFFICIENT,
        validPairs,
        reason,
        limitations,
        pairDiagnostics
    )

    private fun isValidBatch(batch: RouteComparisonBatch): Boolean =
        batchRejectionReasons(batch).isEmpty()

    private data class AggregateScore(
        val medianMs: Long,
        val p95Ms: Long,
        val variationMs: Long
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
