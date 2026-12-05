package com.novaping.app

/**
 * Correlates public-reference network snapshots with an explicitly marked CODM
 * match window. This is temporal context only: it never converts public-target
 * RTT into CODM match-server RTT or proves that a network change caused lag.
 */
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

object CodmMatchEvidenceCorrelator {
    const val DEFAULT_MAX_DISTANCE_MS = 15 * 60 * 1000L

    /**
     * Selects the closest snapshot before match start and the closest snapshot
     * after match end. A snapshot must be within maxDistanceMs of its boundary.
     * Both snapshots must have the same network identity as the marked window.
     */
    fun correlate(
        window: CodmMatchWindow,
        entries: List<NetworkEvidenceHistoryEntry>,
        maxDistanceMs: Long = DEFAULT_MAX_DISTANCE_MS
    ): CodmMatchEvidenceCorrelation {
        require(maxDistanceMs >= 0L)

        val before = entries
            .filter { it.timestampEpochMs <= window.startedAtEpochMs }
            .filter { window.startedAtEpochMs - it.timestampEpochMs <= maxDistanceMs }
            .maxByOrNull { it.timestampEpochMs }

        val after = entries
            .filter { it.timestampEpochMs >= window.endedAtEpochMs }
            .filter { it.timestampEpochMs - window.endedAtEpochMs <= maxDistanceMs }
            .minByOrNull { it.timestampEpochMs }

        if (before == null) {
            return CodmMatchEvidenceCorrelation(
                CodmMatchCorrelationStatus.MISSING_BEFORE_SNAPSHOT,
                null, after, null,
                "Aucune mesure de référence suffisamment proche avant le début du match."
            )
        }
        if (after == null) {
            return CodmMatchEvidenceCorrelation(
                CodmMatchCorrelationStatus.MISSING_AFTER_SNAPSHOT,
                before, null, null,
                "Aucune mesure de référence suffisamment proche après la fin du match."
            )
        }

        val sameWindowNetwork = listOf(before, after).all {
            it.networkLabel == window.networkLabel &&
                it.networkHandle == window.networkHandle
        }
        if (!sameWindowNetwork) {
            return CodmMatchEvidenceCorrelation(
                CodmMatchCorrelationStatus.NETWORK_IDENTITY_MISMATCH,
                before, after, null,
                "Le réseau mesuré avant ou après le match ne correspond pas au réseau du marqueur de session."
            )
        }

        val comparison = NetworkEvidenceHistoryComparator.compare(before, after)
        if (comparison == null) {
            return CodmMatchEvidenceCorrelation(
                CodmMatchCorrelationStatus.INCOMPATIBLE_REFERENCE_MEASUREMENTS,
                before, after, null,
                "Les deux mesures ne partagent pas les mêmes paramètres de référence ; aucun écart n'est calculé."
            )
        }

        return CodmMatchEvidenceCorrelation(
            CodmMatchCorrelationStatus.CORRELATED_REFERENCE_EVIDENCE_ONLY,
            before, after, comparison,
            "Mesures publiques comparables avant et après le match. Cette corrélation décrit le réseau de référence, pas le ping du serveur CODM et n'établit aucune causalité."
        )
    }
}
