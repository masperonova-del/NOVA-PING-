package com.novaping.app

/** Compatibility model for the existing CODM-specific history UI. */
data class CodmMatchWindow(
    val matchId: String,
    val startedAtEpochMs: Long,
    val endedAtEpochMs: Long,
    val networkLabel: String,
    val networkHandle: Long
) {
    init {
        require(matchId.isNotBlank())
        require(startedAtEpochMs > 0L)
        require(endedAtEpochMs >= startedAtEpochMs)
        require(networkLabel.isNotBlank())
    }

    internal fun asGameSessionWindow() = GameSessionWindow(
        gameId = "codm",
        sessionId = matchId,
        startedAtEpochMs = startedAtEpochMs,
        endedAtEpochMs = endedAtEpochMs,
        networkLabel = networkLabel,
        networkHandle = networkHandle
    )
}

enum class CodmMatchCorrelationStatus {
    CORRELATED_REFERENCE_EVIDENCE_ONLY,
    MISSING_BEFORE_SNAPSHOT,
    MISSING_AFTER_SNAPSHOT,
    NETWORK_IDENTITY_MISMATCH,
    INCOMPATIBLE_REFERENCE_MEASUREMENTS
}

data class CodmMatchEvidenceCorrelation(
    val status: CodmMatchCorrelationStatus,
    val before: NetworkEvidenceHistoryEntry?,
    val after: NetworkEvidenceHistoryEntry?,
    val comparison: NetworkEvidenceHistoryComparison?,
    val explanation: String
)

/** Legacy CODM entry point delegating all logic to the generic session correlator. */
object CodmMatchEvidenceCorrelator {
    const val DEFAULT_MAX_DISTANCE_MS = GameSessionEvidenceCorrelator.DEFAULT_MAX_DISTANCE_MS

    fun correlate(
        window: CodmMatchWindow,
        entries: List<NetworkEvidenceHistoryEntry>,
        maxDistanceMs: Long = DEFAULT_MAX_DISTANCE_MS
    ): CodmMatchEvidenceCorrelation {
        val result = GameSessionEvidenceCorrelator.correlate(
            window.asGameSessionWindow(), entries, maxDistanceMs
        )
        val status = when (result.status) {
            GameSessionCorrelationStatus.CORRELATED_REFERENCE_EVIDENCE_ONLY ->
                CodmMatchCorrelationStatus.CORRELATED_REFERENCE_EVIDENCE_ONLY
            GameSessionCorrelationStatus.MISSING_BEFORE_SNAPSHOT ->
                CodmMatchCorrelationStatus.MISSING_BEFORE_SNAPSHOT
            GameSessionCorrelationStatus.MISSING_AFTER_SNAPSHOT ->
                CodmMatchCorrelationStatus.MISSING_AFTER_SNAPSHOT
            GameSessionCorrelationStatus.NETWORK_IDENTITY_MISMATCH ->
                CodmMatchCorrelationStatus.NETWORK_IDENTITY_MISMATCH
            GameSessionCorrelationStatus.INCOMPATIBLE_REFERENCE_MEASUREMENTS ->
                CodmMatchCorrelationStatus.INCOMPATIBLE_REFERENCE_MEASUREMENTS
        }
        val explanation = if (status == CodmMatchCorrelationStatus.CORRELATED_REFERENCE_EVIDENCE_ONLY) {
            "Mesures publiques comparables avant et après le match. Cette corrélation décrit le réseau de référence, pas le ping du serveur CODM et n'établit aucune causalité."
        } else result.explanation
        return CodmMatchEvidenceCorrelation(
            status, result.before, result.after, result.comparison, explanation
        )
    }
}
