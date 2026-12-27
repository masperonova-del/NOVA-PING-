package com.novaping.app

import java.util.UUID

/**
 * Cumulative endpoint totals for one selected-game VPN session.
 * These counters are independent of the bounded detailed-sample ring.
 */
internal data class GameEndpointTrafficSnapshot(
    val remoteAddress: String,
    val remotePort: Int,
    val transport: GameEndpointTransport,
    val observationCount: Long,
    val outboundPacketCount: Long,
    val inboundPacketCount: Long,
    val totalObservedBytes: Long,
    val averagePacketLengthBytes: Double,
    val minPacketLengthBytes: Int,
    val maxPacketLengthBytes: Int,
    val firstObservedAtEpochMs: Long,
    val lastObservedAtEpochMs: Long
)

internal data class GamePhaseMarker(
    val phase: String,
    val source: String,
    val atEpochMs: Long,
    val markerId: String = UUID.randomUUID().toString()
)

internal data class GameEndpointObservationSessionSummary(
    val sessionId: String,
    val startedAtEpochMs: Long,
    val endedAtEpochMs: Long?,
    val endReason: String?,
    val totalRecordedObservations: Long,
    val retainedObservations: Int,
    val evictedObservations: Long,
    val aggregatedEndpointCount: Int,
    val droppedAggregateObservations: Long,
    val phaseMarkers: List<GamePhaseMarker>,
    val automaticSuggestionsEnabled: Boolean
)

private data class MutableGameEndpointTrafficAggregate(
    val remoteAddress: String,
    val remotePort: Int,
    val transport: GameEndpointTransport,
    var observationCount: Long = 0L,
    var outboundPacketCount: Long = 0L,
    var inboundPacketCount: Long = 0L,
    var totalObservedBytes: Long = 0L,
    var minPacketLengthBytes: Int = Int.MAX_VALUE,
    var maxPacketLengthBytes: Int = 0,
    var firstObservedAtEpochMs: Long = 0L,
    var lastObservedAtEpochMs: Long = 0L
) {
    fun record(observation: GameEndpointObservation) {
        if (observationCount == 0L) {
            firstObservedAtEpochMs = observation.observedAtEpochMs
        }
        observationCount = saturatedAdd(observationCount, 1L)
        if (observation.direction == GamePacketDirection.OUTBOUND) {
            outboundPacketCount = saturatedAdd(outboundPacketCount, 1L)
        } else {
            inboundPacketCount = saturatedAdd(inboundPacketCount, 1L)
        }
        totalObservedBytes = saturatedAdd(
            totalObservedBytes,
            observation.packetLengthBytes.coerceAtLeast(0).toLong()
        )
        minPacketLengthBytes = minOf(minPacketLengthBytes, observation.packetLengthBytes)
        maxPacketLengthBytes = maxOf(maxPacketLengthBytes, observation.packetLengthBytes)
        lastObservedAtEpochMs = observation.observedAtEpochMs
    }

    fun snapshot(): GameEndpointTrafficSnapshot {
        val safeCount = observationCount.coerceAtLeast(1L)
        return GameEndpointTrafficSnapshot(
            remoteAddress = remoteAddress,
            remotePort = remotePort,
            transport = transport,
            observationCount = observationCount,
            outboundPacketCount = outboundPacketCount,
            inboundPacketCount = inboundPacketCount,
            totalObservedBytes = totalObservedBytes,
            averagePacketLengthBytes = totalObservedBytes.toDouble() / safeCount,
            minPacketLengthBytes = if (minPacketLengthBytes == Int.MAX_VALUE) 0 else minPacketLengthBytes,
            maxPacketLengthBytes = maxPacketLengthBytes,
            firstObservedAtEpochMs = firstObservedAtEpochMs,
            lastObservedAtEpochMs = lastObservedAtEpochMs
        )
    }

    private fun saturatedAdd(value: Long, increment: Long): Long =
        if (Long.MAX_VALUE - value < increment) Long.MAX_VALUE else value + increment
}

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
        const val MAX_PHASE_MARKERS = 128
        val ALLOWED_PHASES = setOf("lobby", "match_start", "match_end", "return_lobby", "traffic_transition")
        const val UDP_TRANSITION_GAP_MS = 30_000L
        val ALLOWED_MARKER_SOURCES = setOf("manual", "automatic_suggestion")
    }

    private val observations = ArrayDeque<GameEndpointObservation>()
    /*
     * Cumulative endpoint counters are updated before the detailed ring can evict
     * an old sample. Their memory use is bounded by the distinct-endpoint cap.
     */
    private val trafficAggregates = LinkedHashMap<String, MutableGameEndpointTrafficAggregate>()
    private var droppedAggregateObservations = 0L
    private var totalRecordedObservations = 0L
    private var evictedObservations = 0L
    private var endedAtEpochMs: Long? = null
    private var endReason: String? = null
    private val phaseMarkers = ArrayList<GamePhaseMarker>()
    private var automaticSuggestionsEnabled = true
    private var lastUdpEndpointKey: String? = null
    private var lastUdpObservedAtEpochMs: Long = 0L
    private var lastAutomaticSuggestionAtEpochMs: Long = 0L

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

        recordAutomaticTrafficTransition(observation)
        recordCumulativeAggregate(observation)
        if (observations.size == maxObservations) {
            observations.removeFirst()
            evictedObservations = saturatedAdd(evictedObservations, 1L)
        }
        observations.addLast(observation)
        totalRecordedObservations = saturatedAdd(totalRecordedObservations, 1L)
        return true
    }

    /** Enables or pauses heuristic hints without pausing endpoint collection. */
    @Synchronized
    fun setAutomaticSuggestionsEnabled(enabled: Boolean): Boolean {
        if (endedAtEpochMs != null) return false
        if (automaticSuggestionsEnabled != enabled) {
            automaticSuggestionsEnabled = enabled
            // Require a fresh UDP baseline after resuming; never infer a transition
            // from a long interval during which suggestions were paused.
            lastUdpEndpointKey = null
            lastUdpObservedAtEpochMs = 0L
            lastAutomaticSuggestionAtEpochMs = 0L
        }
        return true
    }

    /**
     * Emits only a traffic-transition suggestion: a different UDP endpoint appears
     * after the previous UDP flow has been quiet for a bounded interval. This is
     * not a lobby/match classifier and must never be displayed as a confirmed phase.
     */
    private fun recordAutomaticTrafficTransition(observation: GameEndpointObservation) {
        if (observation.transport != GameEndpointTransport.UDP) return
        val key = "${observation.remoteAddress}|${observation.remotePort}|UDP"
        val previousKey = lastUdpEndpointKey
        val gapMs = observation.observedAtEpochMs - lastUdpObservedAtEpochMs
        if (previousKey != null && key != previousKey &&
            automaticSuggestionsEnabled &&
            gapMs >= UDP_TRANSITION_GAP_MS &&
            observation.observedAtEpochMs - lastAutomaticSuggestionAtEpochMs >= UDP_TRANSITION_GAP_MS &&
            phaseMarkers.size < MAX_PHASE_MARKERS
        ) {
            phaseMarkers.add(
                GamePhaseMarker("traffic_transition", "automatic_suggestion", observation.observedAtEpochMs)
            )
            lastAutomaticSuggestionAtEpochMs = observation.observedAtEpochMs
        }
        lastUdpEndpointKey = key
        lastUdpObservedAtEpochMs = observation.observedAtEpochMs
    }

    private fun recordCumulativeAggregate(observation: GameEndpointObservation) {
        val key = "${observation.remoteAddress}|${observation.remotePort}|${observation.transport.name}"
        var aggregate = trafficAggregates[key]
        if (aggregate == null) {
            if (trafficAggregates.size >= DEFAULT_MAX_AGGREGATED_ENDPOINTS) {
                droppedAggregateObservations = saturatedAdd(droppedAggregateObservations, 1L)
                return
            }
            aggregate = MutableGameEndpointTrafficAggregate(
                remoteAddress = observation.remoteAddress,
                remotePort = observation.remotePort,
                transport = observation.transport
            )
            trafficAggregates[key] = aggregate
        }
        aggregate.record(observation)
    }

    /** Records an explicit user marker or a conservative automatic suggestion. */
    @Synchronized
    fun markPhase(
        phase: String,
        source: String = "manual",
        atEpochMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (endedAtEpochMs != null || phase !in ALLOWED_PHASES ||
            source !in ALLOWED_MARKER_SOURCES || atEpochMs <= 0L
        ) return false
        if (phaseMarkers.size >= MAX_PHASE_MARKERS) return false
        phaseMarkers.add(GamePhaseMarker(phase, source, atEpochMs.coerceAtLeast(startedAtEpochMs)))
        return true
    }

    @Synchronized
    fun candidates(): List<GameEndpointCandidate> =
        GameEndpointObservationRegistry.candidatesForGame(
            observations.toList(), gameId, gameAppPackage
        )

    /** Returns all-session counters, independent of the 512-sample detail ring. */
    @Synchronized
    fun cumulativeCandidates(): List<GameEndpointTrafficSnapshot> =
        trafficAggregates.values
            .map { it.snapshot() }
            .sortedWith(
                compareByDescending<GameEndpointTrafficSnapshot> { it.observationCount }
                    .thenByDescending { it.lastObservedAtEpochMs }
            )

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
            evictedObservations = evictedObservations,
            aggregatedEndpointCount = trafficAggregates.size,
            droppedAggregateObservations = droppedAggregateObservations,
            phaseMarkers = phaseMarkers.toList(),
            automaticSuggestionsEnabled = automaticSuggestionsEnabled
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
        trafficAggregates.clear()
        phaseMarkers.clear()
        lastUdpEndpointKey = null
        lastUdpObservedAtEpochMs = 0L
        lastAutomaticSuggestionAtEpochMs = 0L
        droppedAggregateObservations = 0L
    }

    private fun saturatedAdd(value: Long, increment: Long): Long =
        if (Long.MAX_VALUE - value < increment) Long.MAX_VALUE else value + increment
}
