package com.novaping.app

/**
 * Phase labels are supplied by explicit user markers, never inferred from packet shape.
 * Neither this model nor its aggregate stores packet payloads.
 */
enum class GameSessionPhase { UNKNOWN, LOBBY, MATCH, POST_MATCH }

data class GameEndpointPhaseObservation(
    val endpoint: String,
    val port: Int,
    val transport: GameEndpointTransport,
    val direction: GamePacketDirection,
    val packetLengthBytes: Int,
    val observedAtEpochMs: Long,
    val vpnSessionId: String,
    val matchWindowId: String?,
    val phase: GameSessionPhase
)

/** Cumulative per-endpoint counters retained independently of the detailed sample ring. */
internal data class GameEndpointPhaseAggregate(
    val endpoint: String,
    val port: Int,
    val transport: GameEndpointTransport,
    var matchObservationCount: Int = 0,
    var lobbyObservationCount: Int = 0,
    var distinctMatchWindows: Int = 0,
    var inboundMatchPackets: Int = 0,
    var outboundMatchPackets: Int = 0,
    var lastCountedMatchWindowId: String? = null
) {
    fun record(phase: GameSessionPhase, matchWindowId: String?, direction: GamePacketDirection) {
        when (phase) {
            GameSessionPhase.MATCH -> {
                matchObservationCount = incrementSaturated(matchObservationCount)
                if (!matchWindowId.isNullOrBlank() && lastCountedMatchWindowId != matchWindowId) {
                    distinctMatchWindows = incrementSaturated(distinctMatchWindows)
                    lastCountedMatchWindowId = matchWindowId
                }
                if (direction == GamePacketDirection.INBOUND) {
                    inboundMatchPackets = incrementSaturated(inboundMatchPackets)
                } else {
                    outboundMatchPackets = incrementSaturated(outboundMatchPackets)
                }
            }
            GameSessionPhase.LOBBY ->
                lobbyObservationCount = incrementSaturated(lobbyObservationCount)
            else -> Unit
        }
    }

    private fun incrementSaturated(value: Int): Int =
        if (value == Int.MAX_VALUE) value else value + 1
}

enum class GameEndpointEvidenceLevel { INSUFFICIENT, POSSIBLE, PROBABLE, STRONG }

data class GameEndpointEvidence(
    val endpoint: String,
    val port: Int,
    val transport: GameEndpointTransport,
    val matchObservationCount: Int,
    val lobbyObservationCount: Int,
    val distinctMatchWindows: Int,
    val distinctVpnSessions: Int,
    val inboundMatchPackets: Int,
    val outboundMatchPackets: Int,
    val matchShare: Double,
    val score: Int,
    val level: GameEndpointEvidenceLevel,
    val explanation: String
)

/**
 * Correlates endpoint metadata with explicitly marked match windows.
 * It does not prove server ownership, calculate RTT, inspect payloads, or infer phases.
 */
object GameSessionEvidenceEngine {
    fun evaluate(
        observations: List<GameEndpointPhaseObservation>,
        minimumMatchObservations: Int = 3
    ): List<GameEndpointEvidence> {
        require(minimumMatchObservations >= 1)
        val groups = observations
            .asSequence()
            .filter(::isValid)
            .filter { it.phase == GameSessionPhase.MATCH || it.phase == GameSessionPhase.LOBBY }
            .groupBy { listOf(it.endpoint, it.port.toString(), it.transport.name).joinToString("|") }
        return groups.values.mapNotNull { group ->
            val match = group.filter { it.phase == GameSessionPhase.MATCH }
            val lobby = group.filter { it.phase == GameSessionPhase.LOBBY }
            if (match.size < minimumMatchObservations) return@mapNotNull null
            val first = group.first()
            score(
                endpoint = first.endpoint,
                port = first.port,
                transport = first.transport,
                matchCount = match.size,
                lobbyCount = lobby.size,
                windows = match.mapNotNull { it.matchWindowId }.toSet().size,
                sessions = match.map { it.vpnSessionId }.toSet().size,
                inbound = match.count { it.direction == GamePacketDirection.INBOUND },
                outbound = match.count { it.direction == GamePacketDirection.OUTBOUND }
            )
        }.sortedWith(compareByDescending<GameEndpointEvidence> { it.score }
            .thenByDescending { it.matchObservationCount })
    }

    internal fun evaluateAggregates(
        aggregates: List<GameEndpointPhaseAggregate>,
        minimumMatchObservations: Int = 3
    ): List<GameEndpointEvidence> {
        require(minimumMatchObservations >= 1)
        return aggregates.asSequence()
            .filter { it.endpoint.isNotBlank() && it.port in 1..65535 }
            .filter { it.matchObservationCount >= minimumMatchObservations }
            .map {
                score(
                    endpoint = it.endpoint,
                    port = it.port,
                    transport = it.transport,
                    matchCount = it.matchObservationCount,
                    lobbyCount = it.lobbyObservationCount,
                    windows = it.distinctMatchWindows,
                    sessions = if (it.matchObservationCount > 0) 1 else 0,
                    inbound = it.inboundMatchPackets,
                    outbound = it.outboundMatchPackets
                )
            }
            .sortedWith(compareByDescending<GameEndpointEvidence> { it.score }
                .thenByDescending { it.matchObservationCount })
            .toList()
    }

    private fun score(
        endpoint: String,
        port: Int,
        transport: GameEndpointTransport,
        matchCount: Int,
        lobbyCount: Int,
        windows: Int,
        sessions: Int,
        inbound: Int,
        outbound: Int
    ): GameEndpointEvidence {
        val classified = matchCount + lobbyCount
        val share = if (classified == 0) 0.0 else matchCount.toDouble() / classified
        var score = 0
        if (windows >= 2) score += 30
        if (inbound > 0 && outbound > 0) score += 25
        if (matchCount >= 10) score += 15
        if (share >= 0.80) score += 20 else if (share >= 0.60) score += 10
        if (sessions >= 2) score += 10
        val level = when {
            score >= 75 && share >= 0.80 -> GameEndpointEvidenceLevel.STRONG
            score >= 50 -> GameEndpointEvidenceLevel.PROBABLE
            score >= 30 -> GameEndpointEvidenceLevel.POSSIBLE
            else -> GameEndpointEvidenceLevel.INSUFFICIENT
        }
        val explanation = when (level) {
            GameEndpointEvidenceLevel.STRONG ->
                "Corrélation forte avec plusieurs fenêtres de match; rôle serveur non confirmé."
            GameEndpointEvidenceLevel.PROBABLE ->
                "Corrélation probable avec les fenêtres de match; rôle serveur non confirmé."
            GameEndpointEvidenceLevel.POSSIBLE ->
                "Indices partiels; collecte supplémentaire nécessaire."
            GameEndpointEvidenceLevel.INSUFFICIENT ->
                "Preuves insuffisantes pour associer ce flux aux matchs."
        }
        return GameEndpointEvidence(
            endpoint, port, transport, matchCount, lobbyCount, windows, sessions,
            inbound, outbound, share, score, level, explanation
        )
    }

    private fun isValid(item: GameEndpointPhaseObservation): Boolean =
        item.endpoint.isNotBlank() &&
            item.port in 1..65535 &&
            item.packetLengthBytes > 0 &&
            item.observedAtEpochMs > 0L &&
            item.vpnSessionId.isNotBlank() &&
            (item.phase != GameSessionPhase.MATCH || !item.matchWindowId.isNullOrBlank())
}
