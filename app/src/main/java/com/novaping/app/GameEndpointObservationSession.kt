package com.novaping.app

import java.util.UUID

/**
 * Bounded, in-memory metadata observations for one selected-app VPN session.
 * Only packet headers are represented; payloads and application contents are excluded.
 */
internal data class GameEndpointObservationSessionSummary(
    val gameId: String,
    val sessionId: String,
    val startedAtEpochMs: Long,
    val endedAtEpochMs: Long?,
    val endReason: String?,
    val totalRecordedObservations: Long,
    val retainedObservations: Int,
    val evictedObservations: Long,
    val aggregatedEndpointCount: Int,
    val droppedPhaseAggregateObservations: Long,
    val matchWindowId: String?,
    val matchStartedAtEpochMs: Long?,
    val matchEndedAtEpochMs: Long?,
    val networkLabel: String,
    val networkHandle: Long
)

internal class GameEndpointObservationSession(
    private val gameId: String,
    private val gameAppPackage: String,
    private val endpointObservationOptInGranted: Boolean,
    val sessionId: String = UUID.randomUUID().toString(),
    private val maxObservations: Int = DEFAULT_MAX_OBSERVATIONS,
    val startedAtEpochMs: Long = System.currentTimeMillis()
) {
    companion object {
        const val DEFAULT_MAX_OBSERVATIONS = 512
        const val DEFAULT_MAX_AGGREGATED_ENDPOINTS = 256
    }

    private val observations = ArrayDeque<GameEndpointObservation>()
    /*
     * Unlike detailed packet samples, phase aggregates are cumulative for the
     * whole session. Memory remains bounded by the number of distinct endpoints.
     */
    private val phaseAggregates = LinkedHashMap<String, GameEndpointPhaseAggregate>()
    private var droppedPhaseAggregateObservations = 0L
    private var currentPhase = GameSessionPhase.UNKNOWN
    private var currentMatchWindowId: String? = null
    private var matchStartedAtEpochMs: Long? = null
    private var matchEndedAtEpochMs: Long? = null
    private var networkLabel: String = "Inconnu"
    private var networkHandle: Long = 0L
    private var totalRecordedObservations = 0L
    private var evictedObservations = 0L
    private var endedAtEpochMs: Long? = null
    private var endReason: String? = null

    init {
        require(gameId.isNotBlank())
        require(gameAppPackage.isNotBlank())
        require(sessionId.isNotBlank())
        require(maxObservations in 1..DEFAULT_MAX_OBSERVATIONS)
        require(startedAtEpochMs > 0L)
    }

    @Synchronized
    fun record(metadata: HevPacketMetadata, observedAtEpochMs: Long): Boolean {
        if (endedAtEpochMs != null || !endpointObservationOptInGranted || observedAtEpochMs <= 0L) {
            return false
        }
        val transport = when (metadata.transport) {
            6 -> GameEndpointTransport.TCP
            17 -> GameEndpointTransport.UDP
            else -> return false
        }
        val direction = when (metadata.direction) {
            1 -> GamePacketDirection.OUTBOUND
            2 -> GamePacketDirection.INBOUND
            else -> return false
        }
        val observation = GameEndpointObservation(
            gameId = gameId,
            gameAppPackage = gameAppPackage,
            sessionId = sessionId,
            remoteAddress = metadata.remoteAddress,
            remotePort = metadata.remotePort,
            transport = transport,
            direction = direction,
            packetLengthBytes = metadata.packetLengthBytes,
            observedAtEpochMs = observedAtEpochMs,
            endpointObservationOptInGranted = endpointObservationOptInGranted
        )
        if (!GameEndpointObservationRegistry.isAdmissible(observation, gameAppPackage)) {
            return false
        }
        if (observations.size == maxObservations) {
            observations.removeFirst()
            evictedObservations += 1
        }
        observations.addLast(observation)
        if (currentPhase == GameSessionPhase.MATCH || currentPhase == GameSessionPhase.LOBBY) {
            recordPhaseAggregate(observation)
        }
        totalRecordedObservations += 1
        return true
    }

    private fun recordPhaseAggregate(observation: GameEndpointObservation) {
        val key = "${observation.remoteAddress}|${observation.remotePort}|${observation.transport.name}"
        var aggregate = phaseAggregates[key]
        if (aggregate == null) {
            if (phaseAggregates.size >= DEFAULT_MAX_AGGREGATED_ENDPOINTS) {
                droppedPhaseAggregateObservations += 1
                return
            }
            aggregate = GameEndpointPhaseAggregate(
                endpoint = observation.remoteAddress,
                port = observation.remotePort,
                transport = observation.transport
            )
            phaseAggregates[key] = aggregate
        }
        aggregate.record(
            phase = currentPhase,
            matchWindowId = currentMatchWindowId,
            direction = observation.direction
        )
    }

    @Synchronized
    fun candidates(): List<GameEndpointCandidate> =
        GameEndpointObservationRegistry.candidatesForGame(
            observations.toList(), gameId, gameAppPackage
        )

    /** Changes the explicit phase label; packet patterns never infer this state. */
    @Synchronized
    fun markPhase(
        phase: GameSessionPhase,
        atEpochMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (endedAtEpochMs != null || phase == GameSessionPhase.UNKNOWN ||
            currentPhase == phase || atEpochMs <= 0L
        ) return false
        if (phase == GameSessionPhase.MATCH) {
            currentMatchWindowId = UUID.randomUUID().toString()
            matchStartedAtEpochMs = atEpochMs
            matchEndedAtEpochMs = null
        } else if (phase == GameSessionPhase.POST_MATCH && currentMatchWindowId != null) {
            matchEndedAtEpochMs = atEpochMs
        }
        currentPhase = phase
        return true
    }

    @Synchronized
    fun setNetworkIdentity(label: String, handle: Long) {
        require(label.isNotBlank())
        require(handle != 0L)
        networkLabel = label
        networkHandle = handle
    }

    @Synchronized
    fun currentPhase(): GameSessionPhase = currentPhase

    @Synchronized
    fun evaluatePhaseEvidence(): List<GameEndpointEvidence> =
        GameSessionEvidenceEngine.evaluateAggregates(phaseAggregates.values.toList())

    @Synchronized
    fun droppedPhaseAggregateObservationCount(): Long = droppedPhaseAggregateObservations

    @Synchronized
    fun observationCount(): Int = observations.size

    @Synchronized
    fun summary(): GameEndpointObservationSessionSummary =
        GameEndpointObservationSessionSummary(
            gameId = gameId,
            sessionId = sessionId,
            startedAtEpochMs = startedAtEpochMs,
            endedAtEpochMs = endedAtEpochMs,
            endReason = endReason,
            totalRecordedObservations = totalRecordedObservations,
            retainedObservations = observations.size,
            evictedObservations = evictedObservations,
            aggregatedEndpointCount = phaseAggregates.size,
            droppedPhaseAggregateObservations = droppedPhaseAggregateObservations,
            matchWindowId = currentMatchWindowId,
            matchStartedAtEpochMs = matchStartedAtEpochMs,
            matchEndedAtEpochMs = matchEndedAtEpochMs,
            networkLabel = networkLabel,
            networkHandle = networkHandle
        )

    /** Marks the session ended once; subsequent calls preserve the original end marker. */
    @Synchronized
    fun finish(
        reason: String,
        atEpochMs: Long = System.currentTimeMillis()
    ): GameEndpointObservationSessionSummary {
        require(reason.isNotBlank())
        if (endedAtEpochMs == null) {
            endedAtEpochMs = atEpochMs.coerceAtLeast(startedAtEpochMs)
            endReason = reason
        }
        return summary()
    }

    /** Drops all endpoint metadata held by this session from memory. */
    @Synchronized
    fun clear() {
        observations.clear()
        phaseAggregates.clear()
        droppedPhaseAggregateObservations = 0L
        currentPhase = GameSessionPhase.UNKNOWN
        currentMatchWindowId = null
        matchStartedAtEpochMs = null
        matchEndedAtEpochMs = null
        networkLabel = "Inconnu"
        networkHandle = 0L
    }
}
