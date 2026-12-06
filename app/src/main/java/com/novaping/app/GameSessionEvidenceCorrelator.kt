package com.novaping.app

/** Explicit time window for a selected game; never proof of server identity. */
data class GameSessionWindow(
    val gameId: String,
    val sessionId: String,
    val startedAtEpochMs: Long,
    val endedAtEpochMs: Long,
    val networkLabel: String,
    val networkHandle: Long
) {
    init {
        require(gameId.isNotBlank())
        require(sessionId.isNotBlank())
        require(startedAtEpochMs > 0L)
        require(endedAtEpochMs >= startedAtEpochMs)
        require(networkLabel.isNotBlank())
    }
}

enum class GameSessionCorrelationStatus {
    CORRELATED_REFERENCE_EVIDENCE_ONLY,
    MISSING_BEFORE_SNAPSHOT,
    MISSING_AFTER_SNAPSHOT,
    NETWORK_IDENTITY_MISMATCH,
    INCOMPATIBLE_REFERENCE_MEASUREMENTS
}

data class GameSessionEvidenceCorrelation(
    val status: GameSessionCorrelationStatus,
    val before: NetworkEvidenceHistoryEntry?,
    val after: NetworkEvidenceHistoryEntry?,
    val comparison: NetworkEvidenceHistoryComparison?,
    val explanation: String
)

/** Shared correlation engine for all games; only explicit markers define a session. */
object GameSessionEvidenceCorrelator {
    const val DEFAULT_MAX_DISTANCE_MS = 15 * 60 * 1000L

    fun correlate(
        window: GameSessionWindow,
        entries: List<NetworkEvidenceHistoryEntry>,
        maxDistanceMs: Long = DEFAULT_MAX_DISTANCE_MS
    ): GameSessionEvidenceCorrelation {
        require(maxDistanceMs >= 0L)
        val before = entries
            .filter { it.timestampEpochMs <= window.startedAtEpochMs }
            .filter { window.startedAtEpochMs - it.timestampEpochMs <= maxDistanceMs }
            .maxByOrNull { it.timestampEpochMs }
        val after = entries
            .filter { it.timestampEpochMs >= window.endedAtEpochMs }
            .filter { it.timestampEpochMs - window.endedAtEpochMs <= maxDistanceMs }
            .minByOrNull { it.timestampEpochMs }

        if (before == null) return GameSessionEvidenceCorrelation(
            GameSessionCorrelationStatus.MISSING_BEFORE_SNAPSHOT, null, after, null,
            "Aucune mesure de référence suffisamment proche avant le début de la session."
        )
        if (after == null) return GameSessionEvidenceCorrelation(
            GameSessionCorrelationStatus.MISSING_AFTER_SNAPSHOT, before, null, null,
            "Aucune mesure de référence suffisamment proche après la fin de la session."
        )
        if (listOf(before, after).any {
                it.networkLabel != window.networkLabel || it.networkHandle != window.networkHandle
            }
        ) return GameSessionEvidenceCorrelation(
            GameSessionCorrelationStatus.NETWORK_IDENTITY_MISMATCH, before, after, null,
            "Le réseau mesuré ne correspond pas au réseau du marqueur de session."
        )

        val comparison = NetworkEvidenceHistoryComparator.compare(before, after)
            ?: return GameSessionEvidenceCorrelation(
                GameSessionCorrelationStatus.INCOMPATIBLE_REFERENCE_MEASUREMENTS,
                before, after, null,
                "Les paramètres des mesures diffèrent ; aucun écart n'est calculé."
            )
        return GameSessionEvidenceCorrelation(
            GameSessionCorrelationStatus.CORRELATED_REFERENCE_EVIDENCE_ONLY,
            before, after, comparison,
            "Mesures publiques comparables autour de la session « ${window.gameId} ». Elles décrivent les références réseau, pas le ping du serveur de jeu et n'établissent aucune causalité."
        )
    }
}
