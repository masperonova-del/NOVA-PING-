package com.novaping.app

/**
 * Cross-checks two independent kinds of public-reference evidence.
 *
 * This engine never interprets a missing ICMP reply as proof that Internet
 * access is unavailable. HTTPS completion means an HTTP status line was
 * received; HTTP 2xx success is tracked separately.
 */
enum class NetworkEvidenceVerdict {
    ICMP_NO_REPLY_HTTPS_RESPONDING,
    BOTH_REFERENCE_TYPES_RESPONDING,
    ICMP_RESPONDS_HTTPS_CONTROLS_UNAVAILABLE,
    NO_REFERENCE_RESPONSES,
    PARTIAL_REFERENCE_EVIDENCE
}

data class NetworkEvidenceAssessment(
    val verdict: NetworkEvidenceVerdict,
    val networkLabel: String,
    val icmpTargetLabel: String,
    val icmpMeasurementKind: String,
    val icmpSuccessfulAttempts: Int,
    val icmpFailedAttempts: Int,
    val httpsCompletedEndpoints: Int,
    val httpsSuccessfulEndpoints: Int,
    val httpsEndpointCount: Int,
    val icmpMedianMs: Double?,
    val icmpP95ObservedMs: Double?,
    val icmpLossPercent: Double,
    val summary: String,
    val limitations: List<String>
)

object NetworkEvidenceEngine {
    private const val MIN_HTTPS_ENDPOINTS_FOR_CROSS_CHECK = 2

    fun assess(
        icmpBatch: RttProbeBatch,
        httpsOutcomes: List<RouteProbeOutcome>,
        expectedNetworkLabel: String = icmpBatch.networkLabel
    ): NetworkEvidenceAssessment {
        require(icmpBatch.kind == RttMeasurementKind.ICMP_ECHO_RTT) {
            "The ICMP evidence batch must contain actual ICMP Echo RTT measurements"
        }
        require(expectedNetworkLabel.isNotBlank())
        require(icmpBatch.networkLabel == expectedNetworkLabel) {
            "ICMP and HTTPS evidence must belong to the same selected network"
        }
        require(httpsOutcomes.isNotEmpty()) {
            "At least one HTTPS control endpoint result is required"
        }

        val stats = icmpBatch.statistics
        val completedHttps = httpsOutcomes.count { it.completed }
        val successfulHttps = httpsOutcomes.count { it.httpResponseSuccessful }

        val verdict = when {
            stats.successfulAttempts == 0 &&
                completedHttps >= MIN_HTTPS_ENDPOINTS_FOR_CROSS_CHECK ->
                NetworkEvidenceVerdict.ICMP_NO_REPLY_HTTPS_RESPONDING

            stats.successfulAttempts > 0 &&
                completedHttps >= MIN_HTTPS_ENDPOINTS_FOR_CROSS_CHECK ->
                NetworkEvidenceVerdict.BOTH_REFERENCE_TYPES_RESPONDING

            stats.successfulAttempts > 0 && completedHttps == 0 ->
                NetworkEvidenceVerdict.ICMP_RESPONDS_HTTPS_CONTROLS_UNAVAILABLE

            stats.successfulAttempts == 0 && completedHttps == 0 ->
                NetworkEvidenceVerdict.NO_REFERENCE_RESPONSES

            else -> NetworkEvidenceVerdict.PARTIAL_REFERENCE_EVIDENCE
        }

        val summary = when (verdict) {
            NetworkEvidenceVerdict.ICMP_NO_REPLY_HTTPS_RESPONDING ->
                "Aucune réponse ICMP, mais ${completedHttps}/${httpsOutcomes.size} points de contrôle HTTPS ont renvoyé une réponse HTTP. L'accès Internet n'est donc pas déclaré indisponible."

            NetworkEvidenceVerdict.BOTH_REFERENCE_TYPES_RESPONDING ->
                "Les mesures ICMP et HTTPS ont toutes deux obtenu des réponses sur le réseau sélectionné."

            NetworkEvidenceVerdict.ICMP_RESPONDS_HTTPS_CONTROLS_UNAVAILABLE ->
                "Des réponses ICMP ont été reçues, mais aucun des points de contrôle HTTPS testés n'a renvoyé de réponse HTTP."

            NetworkEvidenceVerdict.NO_REFERENCE_RESPONSES ->
                "Aucune réponse n'a été obtenue des cibles ICMP et HTTPS testées. Cela ne suffit pas à prouver une coupure générale d'Internet."

            NetworkEvidenceVerdict.PARTIAL_REFERENCE_EVIDENCE ->
                "Les résultats sont partiels : les éléments disponibles ne permettent pas de conclure de façon fiable."
        }

        return NetworkEvidenceAssessment(
            verdict = verdict,
            networkLabel = icmpBatch.networkLabel,
            icmpTargetLabel = icmpBatch.targetLabel,
            icmpMeasurementKind = icmpBatch.kind.name,
            icmpSuccessfulAttempts = stats.successfulAttempts,
            icmpFailedAttempts = stats.failedAttempts,
            httpsCompletedEndpoints = completedHttps,
            httpsSuccessfulEndpoints = successfulHttps,
            httpsEndpointCount = httpsOutcomes.size,
            icmpMedianMs = stats.medianMs,
            icmpP95ObservedMs = stats.p95ObservedMs,
            icmpLossPercent = stats.lossPercent,
            summary = summary,
            limitations = listOf(
                "Une absence de réponse ICMP peut provenir d'un filtrage ou d'une absence de réponse de la cible ; elle ne prouve pas une coupure Internet.",
                "Les points HTTPS sont des destinations publiques de contrôle, pas le serveur de match CODM.",
                "Une réponse HTTP non-2xx prouve qu'une réponse HTTP a été reçue, pas que le service a réussi son contrôle applicatif.",
                "Les résultats ne sont comparables que si les deux séries ont été mesurées sur le même réseau sélectionné et dans une période proche."
            )
        )
    }
}
