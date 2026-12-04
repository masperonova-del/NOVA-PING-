package com.novaping.app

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
    val medianMs: Long?,
    val p95ObservedMs: Long?,
    val minMs: Long?,
    val maxMs: Long?,
    val jitterMs: Long?
) {
    init {
        require(totalAttempts > 0)
        require(successfulAttempts + failedAttempts == totalAttempts)
        require(lossPercent in 0.0..100.0)
    }

    companion object {
        fun from(attempts: List<RttProbeAttempt>): RttProbeStatistics {
            require(attempts.isNotEmpty()) { "At least one attempt is required" }
            require(attempts.map { it.sequence } == attempts.indices.toList()) {
                "Attempts must be complete and ordered from sequence zero"
            }
            require(attempts.map { it.kind }.distinct().size == 1) {
                "A batch cannot mix measurement kinds"
            }

            val values = attempts.mapNotNull { it.elapsedMs }
            val failed = attempts.size - values.size
            if (values.isEmpty()) {
                return RttProbeStatistics(
                    successfulAttempts = 0,
                    failedAttempts = failed,
                    totalAttempts = attempts.size,
                    lossPercent = 100.0,
                    medianMs = null,
                    p95ObservedMs = null,
                    minMs = null,
                    maxMs = null,
                    jitterMs = null
                )
            }

            val summary = SampleStatistics.summarizeAttempts(attempts.map { it.elapsedMs })
            return RttProbeStatistics(
                successfulAttempts = values.size,
                failedAttempts = failed,
                totalAttempts = attempts.size,
                lossPercent = failed * 100.0 / attempts.size,
                medianMs = summary.medianMs,
                p95ObservedMs = summary.p95ObservedMs,
                minMs = values.minOrNull(),
                maxMs = values.maxOrNull(),
                jitterMs = summary.meanAbsoluteVariationMs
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
