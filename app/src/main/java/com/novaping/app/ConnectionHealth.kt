package com.novaping.app

/**
 * High-level connection observation state. This model deliberately does not
 * represent game-server latency or packet loss.
 */
enum class ConnectionHealthState {
    NETWORK_NOT_READY,
    INSUFFICIENT_DATA,
    ANOMALIES_OBSERVED,
    REGULAR_OBSERVATIONS,
    MONITORING_SUSPENDED
}

data class EndpointHealth(
    val host: String,
    val attempts: Int,
    val completedHttpsResponses: Int,
    val failures: Map<RouteProbeFailure, Int>,
    val httpStatuses: Map<Int, Int>,
    val dnsMedianMs: Long?,
    val tcpMedianMs: Long?,
    val tlsMedianMs: Long?,
    val httpStatusLineMedianMs: Long?
)

data class ConnectionHealthSnapshot(
    val state: ConnectionHealthState,
    val attemptedSamples: Int,
    val successfulHttpsResponses: Int,
    val requiredSuccessfulResponses: Int,
    val endpoints: List<EndpointHealth>,
    val explanation: String,
    val gameMatchRttLabel: String = "RTT de match non mesuré par NOVA PING dans cette configuration"
)

/**
 * Pure evaluator for the three-endpoint / three-attempt HTTPS diagnostic.
 *
 * Six successful HTTPS responses out of nine are the minimum data-quality
 * gate. This is an internal product rule, not a universal network standard.
 * HTTPS failures are never interpreted as IP packet loss.
 */
object ConnectionHealthEvaluator {
    const val DEFAULT_EXPECTED_ATTEMPTS = 9
    const val DEFAULT_MINIMUM_SUCCESSES = 6

    fun evaluate(
        context: NetworkContext,
        aggregates: List<RouteAggregate>,
        monitoringActive: Boolean = true,
        expectedAttempts: Int = DEFAULT_EXPECTED_ATTEMPTS,
        minimumSuccessfulResponses: Int = DEFAULT_MINIMUM_SUCCESSES
    ): ConnectionHealthSnapshot {
        require(expectedAttempts > 0) { "expectedAttempts must be positive" }
        require(minimumSuccessfulResponses in 1..expectedAttempts) {
            "minimumSuccessfulResponses must be between 1 and expectedAttempts"
        }

        val endpoints = aggregates.map { aggregate ->
            EndpointHealth(
                host = aggregate.host,
                attempts = aggregate.sampleCount,
                completedHttpsResponses = aggregate.completeSamples,
                failures = aggregate.failures,
                httpStatuses = aggregate.httpStatuses,
                dnsMedianMs = aggregate.dns.medianMs,
                tcpMedianMs = aggregate.tcp.medianMs,
                tlsMedianMs = aggregate.tls.medianMs,
                httpStatusLineMedianMs = aggregate.httpStatusLine.medianMs
            )
        }
        val attempted = aggregates.sumOf { it.sampleCount }
        val successful = aggregates.sumOf { it.completeSamples }

        val state: ConnectionHealthState
        val explanation: String
        when {
            !monitoringActive -> {
                state = ConnectionHealthState.MONITORING_SUSPENDED
                explanation = "La surveillance est suspendue ; aucun changement réseau pendant cette période n'est supposé connu."
            }
            !context.internetAvailable || !context.internetValidated -> {
                state = ConnectionHealthState.NETWORK_NOT_READY
                explanation = "Android ne confirme pas actuellement un accès Internet validé sur le réseau actif."
            }
            attempted != expectedAttempts || successful < minimumSuccessfulResponses -> {
                state = ConnectionHealthState.INSUFFICIENT_DATA
                explanation = "Mesures insuffisantes : $successful réponse(s) HTTPS complète(s) sur $attempted essai(s). Minimum requis : $minimumSuccessfulResponses/$expectedAttempts."
            }
            hasRepeatedAnomaly(aggregates) -> {
                state = ConnectionHealthState.ANOMALIES_OBSERVED
                explanation = "Des échecs répétés ou des délais élevés ont été observés sur au moins un point de contrôle HTTPS. Leur origine n'est pas déterminée."
            }
            else -> {
                state = ConnectionHealthState.REGULAR_OBSERVATIONS
                explanation = "Les points de contrôle HTTPS disposent d'un échantillon suffisant et aucune anomalie majeure définie par les heuristiques internes n'a été détectée."
            }
        }

        return ConnectionHealthSnapshot(
            state = state,
            attemptedSamples = attempted,
            successfulHttpsResponses = successful,
            requiredSuccessfulResponses = minimumSuccessfulResponses,
            endpoints = endpoints,
            explanation = explanation
        )
    }

    private fun hasRepeatedAnomaly(aggregates: List<RouteAggregate>): Boolean {
        return aggregates.any { aggregate ->
            aggregate.failures.values.sum() >= 2 ||
                aggregate.httpStatuses.filterKeys { it !in 200..299 }.values.sum() >= 2 ||
                (aggregate.dns.medianMs ?: 0L) >= 200L && aggregate.dns.successfulSamples >= 2 ||
                (aggregate.tcp.medianMs ?: 0L) >= 300L && aggregate.tcp.successfulSamples >= 2 ||
                (aggregate.tls.medianMs ?: 0L) >= 400L && aggregate.tls.successfulSamples >= 2 ||
                (aggregate.httpStatusLine.medianMs ?: 0L) >= 500L &&
                    aggregate.httpStatusLine.successfulSamples >= 2
        }
    }
}
