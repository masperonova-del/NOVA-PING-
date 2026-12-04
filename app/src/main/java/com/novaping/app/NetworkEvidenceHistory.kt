package com.novaping.app

/**
 * One persisted cross-check session. The network handle is provenance only:
 * Android may allocate a new handle after reconnecting to the same transport.
 */
data class NetworkEvidenceHistoryEndpoint(
    val name: String,
    val totalMs: Long?,
    val httpStatus: Int?,
    val failure: String?
)

data class NetworkEvidenceHistoryEntry(
    val id: String,
    val timestampEpochMs: Long,
    val networkLabel: String,
    val networkHandle: Long,
    val icmpTargetLabel: String,
    val icmpMeasurementKind: String,
    val icmpSuccessful: Int,
    val icmpFailed: Int,
    val icmpMedianMs: Double?,
    val icmpP95Ms: Double?,
    val icmpLossPercent: Double,
    val httpsCompleted: Int,
    val httpsSuccessful: Int,
    val httpsEndpointCount: Int,
    val verdict: String,
    val summary: String,
    val endpoints: List<NetworkEvidenceHistoryEndpoint>
) {
    val icmpAttemptCount: Int get() = icmpSuccessful + icmpFailed
}

data class NetworkEvidenceEndpointDelta(
    val name: String,
    val totalMsDelta: Long?,
    val statusChanged: Boolean
)

data class NetworkEvidenceHistoryComparison(
    val older: NetworkEvidenceHistoryEntry,
    val newer: NetworkEvidenceHistoryEntry,
    val icmpMedianDeltaMs: Double?,
    val icmpP95DeltaMs: Double?,
    val endpointDeltas: List<NetworkEvidenceEndpointDelta>
)

object NetworkEvidenceHistoryComparator {
    /**
     * Only compare sessions made on the same transport with the same number
     * of ICMP attempts and the same ordered HTTPS control destinations.
     * Network handles must match: a reconnect or network switch starts a new comparison series.
     */
    fun compare(
        older: NetworkEvidenceHistoryEntry,
        newer: NetworkEvidenceHistoryEntry
    ): NetworkEvidenceHistoryComparison? {
        if (older.id == newer.id) return null
        if (older.timestampEpochMs >= newer.timestampEpochMs) return null
        if (older.networkLabel != newer.networkLabel) return null
        if (older.networkHandle != newer.networkHandle) return null
        if (older.icmpTargetLabel != newer.icmpTargetLabel) return null
        if (older.icmpMeasurementKind != newer.icmpMeasurementKind) return null
        if (older.icmpAttemptCount != newer.icmpAttemptCount) return null
        if (older.httpsEndpointCount != newer.httpsEndpointCount) return null
        if (older.endpoints.map { it.name } != newer.endpoints.map { it.name }) return null

        val endpointDeltas = older.endpoints.zip(newer.endpoints).map { (before, after) ->
            NetworkEvidenceEndpointDelta(
                name = before.name,
                totalMsDelta = if (before.totalMs != null && after.totalMs != null) {
                    after.totalMs - before.totalMs
                } else null,
                statusChanged = before.httpStatus != after.httpStatus ||
                    before.failure != after.failure
            )
        }
        return NetworkEvidenceHistoryComparison(
            older = older,
            newer = newer,
            icmpMedianDeltaMs = if (older.icmpMedianMs != null && newer.icmpMedianMs != null) {
                newer.icmpMedianMs - older.icmpMedianMs
            } else null,
            icmpP95DeltaMs = if (older.icmpP95Ms != null && newer.icmpP95Ms != null) {
                newer.icmpP95Ms - older.icmpP95Ms
            } else null,
            endpointDeltas = endpointDeltas
        )
    }

    fun latestComparable(
        entries: List<NetworkEvidenceHistoryEntry>
    ): NetworkEvidenceHistoryComparison? {
        val ordered = entries.sortedByDescending { it.timestampEpochMs }
        for (newerIndex in ordered.indices) {
            for (olderIndex in newerIndex + 1 until ordered.size) {
                compare(ordered[olderIndex], ordered[newerIndex])?.let { return it }
            }
        }
        return null
    }
}
