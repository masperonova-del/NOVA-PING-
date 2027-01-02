package com.novaping.app

/**
 * Immutable per-tunnel-session view over process-local SOCKS5 counters.
 *
 * The global counters are never reset. A session owns only its baseline and final
 * snapshots, so successive sessions cannot inherit each other's deltas.
 */
internal class TunnelSessionEvidence private constructor(
    val sessionId: String,
    private val initial: TunnelDataPathMetrics.Snapshot,
    private val startedAtElapsedRealtimeMs: Long
) {
    enum class Status {
        COMPLETE,
        INCOMPLETE,
        START_FAILED
    }

    data class Result(
        val sessionId: String,
        val status: Status,
        val durationMs: Long,
        val initial: TunnelDataPathMetrics.Snapshot,
        val final: TunnelDataPathMetrics.Snapshot,
        val delta: TunnelDataPathMetrics.Snapshot,
        val countersResetObserved: Boolean,
        val workersTerminationConfirmed: Boolean
    )

    private var terminalResult: Result? = null

    @Synchronized
    fun finish(
        finalSnapshot: TunnelDataPathMetrics.Snapshot,
        finishedAtElapsedRealtimeMs: Long,
        workersTerminationConfirmed: Boolean,
        startFailed: Boolean = false
    ): Result {
        terminalResult?.let { return it }

        val reset = hasCounterReset(initial, finalSnapshot)
        val result = Result(
            sessionId = sessionId,
            status = when {
                startFailed -> Status.START_FAILED
                workersTerminationConfirmed -> Status.COMPLETE
                else -> Status.INCOMPLETE
            },
            durationMs = (finishedAtElapsedRealtimeMs - startedAtElapsedRealtimeMs)
                .coerceAtLeast(0L),
            initial = initial,
            final = finalSnapshot,
            delta = deltaFrom(initial, finalSnapshot),
            countersResetObserved = reset,
            workersTerminationConfirmed = workersTerminationConfirmed
        )
        terminalResult = result
        return result
    }

    @Synchronized
    fun result(): Result? = terminalResult

    companion object {
        fun begin(
            sessionId: String,
            initialSnapshot: TunnelDataPathMetrics.Snapshot = TunnelDataPathMetrics.snapshot(),
            startedAtElapsedRealtimeMs: Long
        ): TunnelSessionEvidence {
            require(sessionId.isNotBlank()) { "sessionId must not be blank" }
            require(startedAtElapsedRealtimeMs >= 0L) { "start time must be non-negative" }
            return TunnelSessionEvidence(sessionId, initialSnapshot, startedAtElapsedRealtimeMs)
        }

        private fun delta(before: Long, after: Long): Long =
            if (after >= before) after - before else after

        private fun hasCounterReset(
            before: TunnelDataPathMetrics.Snapshot,
            after: TunnelDataPathMetrics.Snapshot
        ): Boolean = listOf(
            after.tcpConnectAttempts < before.tcpConnectAttempts,
            after.tcpConnectSuccesses < before.tcpConnectSuccesses,
            after.tcpConnectFailures < before.tcpConnectFailures,
            after.tcpClientToUpstreamBytes < before.tcpClientToUpstreamBytes,
            after.tcpUpstreamToClientBytes < before.tcpUpstreamToClientBytes,
            after.tcpCopyErrors < before.tcpCopyErrors,
            after.tcpHalfCloseSuccesses < before.tcpHalfCloseSuccesses,
            after.udpClientDatagramsAdmitted < before.udpClientDatagramsAdmitted,
            after.udpUpstreamSendSuccesses < before.udpUpstreamSendSuccesses,
            after.udpUpstreamSendFailures < before.udpUpstreamSendFailures,
            after.udpUpstreamDatagramsReceived < before.udpUpstreamDatagramsReceived,
            after.udpClientResponseForwards < before.udpClientResponseForwards,
            after.udpClientResponseForwardFailures < before.udpClientResponseForwardFailures
        ).any { it }

        private fun deltaFrom(
            before: TunnelDataPathMetrics.Snapshot,
            after: TunnelDataPathMetrics.Snapshot
        ) = TunnelDataPathMetrics.Snapshot(
            tcpConnectAttempts = delta(before.tcpConnectAttempts, after.tcpConnectAttempts),
            tcpConnectSuccesses = delta(before.tcpConnectSuccesses, after.tcpConnectSuccesses),
            tcpConnectFailures = delta(before.tcpConnectFailures, after.tcpConnectFailures),
            tcpClientToUpstreamBytes = delta(before.tcpClientToUpstreamBytes, after.tcpClientToUpstreamBytes),
            tcpUpstreamToClientBytes = delta(before.tcpUpstreamToClientBytes, after.tcpUpstreamToClientBytes),
            tcpCopyErrors = delta(before.tcpCopyErrors, after.tcpCopyErrors),
            tcpHalfCloseSuccesses = delta(before.tcpHalfCloseSuccesses, after.tcpHalfCloseSuccesses),
            udpClientDatagramsAdmitted = delta(before.udpClientDatagramsAdmitted, after.udpClientDatagramsAdmitted),
            udpUpstreamSendSuccesses = delta(before.udpUpstreamSendSuccesses, after.udpUpstreamSendSuccesses),
            udpUpstreamSendFailures = delta(before.udpUpstreamSendFailures, after.udpUpstreamSendFailures),
            udpUpstreamDatagramsReceived = delta(before.udpUpstreamDatagramsReceived, after.udpUpstreamDatagramsReceived),
            udpClientResponseForwards = delta(before.udpClientResponseForwards, after.udpClientResponseForwards),
            udpClientResponseForwardFailures = delta(before.udpClientResponseForwardFailures, after.udpClientResponseForwardFailures)
        )
    }
}
