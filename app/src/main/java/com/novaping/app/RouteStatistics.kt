package com.novaping.app

data class PhaseStatistics(
    val medianMs: Long?,
    val p95ObservedMs: Long?,
    val meanAbsoluteVariationMs: Long?,
    val successfulSamples: Int,
    val attemptedSamples: Int
)

data class RouteAggregate(
    val host: String,
    val sampleCount: Int,
    val completeSamples: Int,
    val httpSuccessfulSamples: Int,
    val dns: PhaseStatistics,
    val tcp: PhaseStatistics,
    val tcpAttemptTotal: PhaseStatistics,
    val tls: PhaseStatistics,
    val httpStatusLine: PhaseStatistics,
    val failures: Map<RouteProbeFailure, Int>,
    val httpStatuses: Map<Int, Int>
)

object RouteStatistics {
    fun aggregate(outcomes: List<RouteProbeOutcome>): RouteAggregate {
        require(outcomes.isNotEmpty()) { "At least one route sample is required" }
        return RouteAggregate(
            host = outcomes.first().host,
            sampleCount = outcomes.size,
            completeSamples = outcomes.count { it.completed },
            httpSuccessfulSamples = outcomes.count { it.httpResponseSuccessful },
            dns = phase(outcomes.map { it.dnsMs }),
            tcp = phase(outcomes.map { it.tcpConnectMs }),
            tcpAttemptTotal = phase(outcomes.map { it.tcpAttemptTotalMs }),
            tls = phase(outcomes.map { it.tlsHandshakeMs }),
            httpStatusLine = phase(outcomes.map { it.httpStatusLineMs }),
            failures = outcomes.mapNotNull { it.failure }.groupingBy { it }.eachCount(),
            httpStatuses = outcomes.mapNotNull { it.httpStatus }.groupingBy { it }.eachCount()
        )
    }

    /**
     * Keep null entries in the original attempt order. Removing failures before
     * calculating variation would incorrectly compare successful samples that
     * were not adjacent in time and understate/alter the measured jitter.
     */
    private fun phase(attempts: List<Long?>): PhaseStatistics {
        val successfulSamples = attempts.count { it != null }
        if (successfulSamples == 0) {
            return PhaseStatistics(null, null, null, 0, attempts.size)
        }
        val summary = SampleStatistics.summarizeAttempts(attempts)
        return PhaseStatistics(
            medianMs = summary.medianMs,
            p95ObservedMs = summary.p95ObservedMs,
            meanAbsoluteVariationMs = summary.meanAbsoluteVariationMs,
            successfulSamples = successfulSamples,
            attemptedSamples = attempts.size
        )
    }
}
