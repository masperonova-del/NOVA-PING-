package com.novaping.app

import kotlin.math.abs

/**
 * Identifies what was actually timed. Values must never be relabelled in UI.
 */
enum class RttMeasurementKind {
    ICMP_ECHO_RTT,
    UDP_ECHO_RTT,
    TCP_CONNECT_TIME,
    HTTPS_TRANSACTION_TIME,
    CODM_REPORTED_MATCH_PING,
    CODM_ENDPOINT_RTT
}

enum class RttAttemptFailure {
    TIMEOUT,
    DESTINATION_UNREACHABLE,
    DNS_FAILURE,
    SOCKET_ERROR,
    RESPONSE_MISMATCH,
    CANCELLED,
    UNSUPPORTED,
    NETWORK_UNAVAILABLE,
    UNKNOWN
}

/**
 * One bounded measurement attempt. elapsedNanos is measured with a monotonic
 * clock (SystemClock.elapsedRealtimeNanos), never wall-clock subtraction.
 */
data class RttProbeAttempt(
    val sequence: Int,
    val kind: RttMeasurementKind,
    val startedAtElapsedNanos: Long,
    val completedAtElapsedNanos: Long,
    val elapsedNanos: Long?,
    val failure: RttAttemptFailure? = null
) {
    init {
        require(sequence >= 0) { "sequence must be non-negative" }
        require(startedAtElapsedNanos >= 0L) { "start timestamp must be non-negative" }
        require(completedAtElapsedNanos >= startedAtElapsedNanos) {
            "completion must not precede start"
        }
        if (elapsedNanos == null) {
            require(failure != null) { "failed attempts require a failure category" }
        } else {
            require(elapsedNanos >= 0L) { "elapsed duration must be non-negative" }
            require(failure == null) { "successful attempts cannot have a failure category" }
            require(completedAtElapsedNanos - startedAtElapsedNanos == elapsedNanos) {
                "elapsed duration must match monotonic timestamps"
            }
        }
    }

    val elapsedMs: Long?
        get() = elapsedNanos?.div(NANOS_PER_MILLISECOND)

    companion object {
        private const val NANOS_PER_MILLISECOND = 1_000_000L
    }
}

data class RttProbeStatistics(
    val successfulAttempts: Int,
    val failedAttempts: Int,
    val totalAttempts: Int,
    val lossPercent: Double,
    val medianNanos: Long?,
    val p95ObservedNanos: Long?,
    val minNanos: Long?,
    val maxNanos: Long?,
    val jitterNanos: Long?
) {
    init {
        require(totalAttempts > 0)
        require(successfulAttempts + failedAttempts == totalAttempts)
        require(lossPercent in 0.0..100.0)
    }

    // Millisecond views are for display only; nanosecond values remain canonical.
    val medianMs: Double? get() = medianNanos?.toDouble()?.div(NANOS_PER_MILLISECOND)
    val p95ObservedMs: Double? get() = p95ObservedNanos?.toDouble()?.div(NANOS_PER_MILLISECOND)
    val minMs: Double? get() = minNanos?.toDouble()?.div(NANOS_PER_MILLISECOND)
    val maxMs: Double? get() = maxNanos?.toDouble()?.div(NANOS_PER_MILLISECOND)
    val jitterMs: Double? get() = jitterNanos?.toDouble()?.div(NANOS_PER_MILLISECOND)

    companion object {
        private const val NANOS_PER_MILLISECOND = 1_000_000L

        fun from(attempts: List<RttProbeAttempt>): RttProbeStatistics {
            require(attempts.isNotEmpty()) { "At least one attempt is required" }
            require(attempts.map { it.sequence } == attempts.indices.toList()) {
                "Attempts must be complete and ordered from sequence zero"
            }
            require(attempts.map { it.kind }.distinct().size == 1) {
                "A batch cannot mix measurement kinds"
            }

            val values = attempts.mapNotNull { it.elapsedNanos }
            val failed = attempts.size - values.size
            if (values.isEmpty()) {
                return RttProbeStatistics(
                    successfulAttempts = 0,
                    failedAttempts = failed,
                    totalAttempts = attempts.size,
                    lossPercent = 100.0,
                    medianNanos = null,
                    p95ObservedNanos = null,
                    minNanos = null,
                    maxNanos = null,
                    jitterNanos = null
                )
            }

            val sorted = values.sorted()
            val middle = sorted.size / 2
            val median = if (sorted.size % 2 == 0) {
                val lower = sorted[middle - 1]
                lower + (sorted[middle] - lower) / 2L
            } else {
                sorted[middle]
            }
            val nearestRank = (95L * sorted.size + 99L) / 100L
            val p95 = sorted[(nearestRank - 1L).toInt()]
            val adjacentDifferences = attempts.map { it.elapsedNanos }.zipWithNext()
                .mapNotNull { (first, second) ->
                    if (first != null && second != null) abs(first - second) else null
                }
            val jitter = adjacentDifferences.takeIf { it.isNotEmpty() }
                ?.average()?.toLong()

            return RttProbeStatistics(
                successfulAttempts = values.size,
                failedAttempts = failed,
                totalAttempts = attempts.size,
                lossPercent = failed * 100.0 / attempts.size,
                medianNanos = median,
                p95ObservedNanos = p95,
                minNanos = sorted.first(),
                maxNanos = sorted.last(),
                jitterNanos = jitter
            )
        }
    }
}

/**
 * Immutable batch provenance. targetLabel is user-facing and should not contain
 * a raw IP by default. networkLabel identifies the selected Android Network,
 * not a guessed SSID or VPN identity.
 */
data class RttProbeBatch(
    val targetLabel: String,
    val kind: RttMeasurementKind,
    val networkLabel: String,
    val startedAtEpochMs: Long,
    val attempts: List<RttProbeAttempt>
) {
    init {
        require(targetLabel.isNotBlank())
        require(networkLabel.isNotBlank())
        require(startedAtEpochMs > 0L)
        require(attempts.isNotEmpty())
        require(attempts.all { it.kind == kind }) { "Batch kind must match every attempt" }
        require(attempts.map { it.sequence } == attempts.indices.toList()) {
            "Batch attempts must be ordered and contiguous"
        }
    }

    val statistics: RttProbeStatistics
        get() = RttProbeStatistics.from(attempts)
}
