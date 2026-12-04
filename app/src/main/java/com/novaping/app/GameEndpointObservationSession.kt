package com.novaping.app

import java.util.UUID

/**
 * Bounded, in-memory metadata observations for one selected-app VPN session.
 * Only packet headers are represented; payloads and application contents are excluded.
 */
internal data class GameEndpointObservationSessionSummary(
    val sessionId: String,
    val startedAtEpochMs: Long,
    val endedAtEpochMs: Long?,
    val endReason: String?,
    val totalRecordedObservations: Long,
    val retainedObservations: Int,
    val evictedObservations: Long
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
    }

    private val observations = ArrayDeque<GameEndpointObservation>()
    private val phaseObservations = ArrayDeque<GameEndpointPhaseObservation>()
    private var currentPhase = GameSessionPhase.UNKNOWN
    private var currentMatchWindowId: String? = null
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
            if (phaseObservations.size == maxObservations) phaseObservations.removeFirst()
            phaseObservations.addLast(
                GameEndpointPhaseObservation(
                    endpoint = observation.remoteAddress,
                    port = observation.remotePort,
                    transport = observation.transport,
                    direction = observation.direction,
                    packetLengthBytes = observation.packetLengthBytes,
                    observedAtEpochMs = observation.observedAtEpochMs,
                    vpnSessionId = observation.sessionId,
                    matchWindowId = currentMatchWindowId,
                    phase = currentPhase
                )
            )
        }
        totalRecordedObservations += 1
        return true
    }

    @Synchronized
    fun candidates(): List<GameEndpointCandidate> =
        GameEndpointObservationRegistry.candidatesForGame(
            observations.toList(), gameId, gameAppPackage
        )

    /** Changes the explicit phase label; packet patterns never infer this state. */
    @Synchronized
    fun markPhase(phase: GameSessionPhase): Boolean {
        if (endedAtEpochMs != null || phase == GameSessionPhase.UNKNOWN || currentPhase == phase) return false
        currentPhase = phase
        currentMatchWindowId = if (phase == GameSessionPhase.MATCH) UUID.randomUUID().toString() else null
        return true
    }

    @Synchronized
    fun currentPhase(): GameSessionPhase = currentPhase

    @Synchronized
    fun evaluatePhaseEvidence(): List<GameEndpointEvidence> =
        GameSessionEvidenceEngine.evaluate(phaseObservations.toList())

    @Synchronized
    fun observationCount(): Int = observations.size

    @Synchronized
    fun summary(): GameEndpointObservationSessionSummary =
        GameEndpointObservationSessionSummary(
            sessionId = sessionId,
            startedAtEpochMs = startedAtEpochMs,
            endedAtEpochMs = endedAtEpochMs,
            endReason = endReason,
            totalRecordedObservations = totalRecordedObservations,
            retainedObservations = observations.size,
            evictedObservations = evictedObservations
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
        phaseObservations.clear()
        currentPhase = GameSessionPhase.UNKNOWN
        currentMatchWindowId = null
    }
}
