package com.novaping.app

/**
 * Phase labels are supplied by an explicit session marker, never inferred from packet shape.
 * UNKNOWN observations are retained in neither the match nor lobby evidence denominator.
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
 * Scores correlation with explicitly marked match windows.
 *
 * This engine does not prove server ownership, calculate RTT, inspect payloads,
 * or infer a match phase from network patterns. Callers must provide phase markers.
 */
object GameSessionEvidenceEngine {
    fun evaluate(
        observations: List<GameEndpointPhaseObservation>,
        minimumMatchObservations: Int = 3
    ): List<GameEndpointEvidence> {
        require(minimumMatchObservations >= 1)
        return observations
            .asSequence()
            .filter(::isValid)
            .filter { it.phase == GameSessionPhase.MATCH || it.phase == GameSessionPhase.LOBBY }
            .groupBy { listOf(it.endpoint, it.port.toString(), it.transport.name).joinToString("|") }
            .values
            .mapNotNull { group ->
                val match = group.filter { it.phase == GameSessionPhase.MATCH }
                val lobby = group.filter { it.phase == GameSessionPhase.LOBBY }
                if (match.size < minimumMatchObservations) return@mapNotNull null

                val matchWindows = match.mapNotNull { it.matchWindowId }.toSet().size
                val sessions = match.map { it.vpnSessionId }.toSet().size
                val inbound = match.count { it.direction == GamePacketDirection.INBOUND }
                val outbound = match.count { it.direction == GamePacketDirection.OUTBOUND }
                val classified = match.size + lobby.size
                val share = if (classified == 0) 0.0 else match.size.toDouble() / classified
                var score = 0
                if (matchWindows >= 2) score += 30
                if (inbound > 0 && outbound > 0) score += 25
                if (match.size >= 10) score += 15
                if (share >= 0.80) score += 20 else if (share >= 0.60) score += 10
                if (sessions >= 2) score += 10
                val level = when {
                    score >= 75 -> GameEndpointEvidenceLevel.STRONG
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
                val first = group.first()
                GameEndpointEvidence(
                    endpoint = first.endpoint,
                    port = first.port,
                    transport = first.transport,
                    matchObservationCount = match.size,
                    lobbyObservationCount = lobby.size,
                    distinctMatchWindows = matchWindows,
                    distinctVpnSessions = sessions,
                    inboundMatchPackets = inbound,
                    outboundMatchPackets = outbound,
                    matchShare = share,
                    score = score,
                    level = level,
                    explanation = explanation
                )
            }
            .sortedWith(compareByDescending<GameEndpointEvidence> { it.score }
                .thenByDescending { it.matchObservationCount })
            .toList()
    }

    private fun isValid(item: GameEndpointPhaseObservation): Boolean =
        item.endpoint.isNotBlank() &&
            item.port in 1..65535 &&
            item.packetLengthBytes > 0 &&
            item.observedAtEpochMs > 0L &&
            item.vpnSessionId.isNotBlank() &&
            (item.phase != GameSessionPhase.MATCH || !item.matchWindowId.isNullOrBlank())
}
