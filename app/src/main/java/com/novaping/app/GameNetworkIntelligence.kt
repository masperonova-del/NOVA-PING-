package com.novaping.app

import java.nio.charset.StandardCharsets
import java.util.UUID

enum class GniEventSource {
    NETWORK_MONITOR,
    VPN_TUNNEL,
    ENDPOINT_OBSERVATION,
    GAME_PHASE,
    MEASUREMENT
}

enum class GniEventType {
    NETWORK_STATUS,
    NETWORK_TRANSITION,
    TUNNEL_STATE,
    TUNNEL_DATA_PATH_METRICS,
    FLOW_AGGREGATE,
    GAME_PHASE_MARKER,
    MEASUREMENT_RESULT
}

/**
 * Immutable event envelope. Packet and application payload bytes are never retained.
 * Session IDs identify the source session; null means the source could not provide one.
 */
data class GniEventEnvelope(
    val eventId: String,
    val sessionId: String?,
    val source: GniEventSource,
    val type: GniEventType,
    val occurredAtEpochMs: Long,
    val receivedAtElapsedRealtimeMs: Long,
    val payload: Map<String, String>,
    val sequence: Long = 0L,
    val networkGeneration: Long = 0L
) {
    init {
        require(eventId.isNotBlank())
        require(sessionId == null || sessionId.isNotBlank())
        require(occurredAtEpochMs > 0L)
        require(receivedAtElapsedRealtimeMs >= 0L)
        require(sequence >= 0L)
        require(networkGeneration >= 0L)
    }
}

data class GniTimelineSnapshot(
    val events: List<GniEventEnvelope>,
    val droppedEvents: Long,
    val networkGeneration: Long,
    val lastSequence: Long
)

/**
 * Bounded append-only timeline. It preserves arrival order and never rewrites source
 * timestamps. A confirmed default-network transition advances the generation.
 */
internal class GameNetworkIntelligenceTimeline(
    private val maxEvents: Int = DEFAULT_MAX_EVENTS,
    initialEvents: List<GniEventEnvelope> = emptyList(),
    initialDroppedEvents: Long = 0L,
    initialNetworkGeneration: Long = 0L,
    initialSequence: Long = 0L
) {
    companion object {
        const val DEFAULT_MAX_EVENTS = 2_048
    }

    private val events = ArrayDeque<GniEventEnvelope>()
    private val eventIds = HashSet<String>()
    private var droppedEvents = initialDroppedEvents.coerceAtLeast(0L)
    private var networkGeneration = initialNetworkGeneration.coerceAtLeast(0L)
    private var lastSequence = initialSequence.coerceAtLeast(0L)

    init {
        require(maxEvents in 1..DEFAULT_MAX_EVENTS)
        initialEvents.takeLast(maxEvents).forEach { event ->
            events.addLast(event)
            eventIds.add(event.eventId)
            lastSequence = maxOf(lastSequence, event.sequence)
            networkGeneration = maxOf(networkGeneration, event.networkGeneration)
        }
    }

    @Synchronized
    fun append(event: GniEventEnvelope): GniEventEnvelope? {
        if (event.eventId in eventIds) return null

        if (event.type == GniEventType.NETWORK_TRANSITION) {
            networkGeneration = if (networkGeneration == Long.MAX_VALUE) {
                Long.MAX_VALUE
            } else {
                networkGeneration + 1L
            }
        }

        lastSequence = if (lastSequence == Long.MAX_VALUE) Long.MAX_VALUE else lastSequence + 1L
        val sequenced = event.copy(
            sequence = lastSequence,
            networkGeneration = networkGeneration
        )

        if (events.size == maxEvents) {
            val removed = events.removeFirst()
            eventIds.remove(removed.eventId)
            droppedEvents = if (droppedEvents == Long.MAX_VALUE) {
                Long.MAX_VALUE
            } else {
                droppedEvents + 1L
            }
        }
        events.addLast(sequenced)
        eventIds.add(sequenced.eventId)
        return sequenced
    }

    @Synchronized
    fun snapshot(): GniTimelineSnapshot = GniTimelineSnapshot(
        events = events.toList(),
        droppedEvents = droppedEvents,
        networkGeneration = networkGeneration,
        lastSequence = lastSequence
    )
}

/** Converts existing NOVA PING sources into the common GNI event contract. */
internal object GniSourceAdapters {

    fun network(
        event: NetworkStabilityEvent,
        sourceSessionId: String?,
        receivedAtElapsedRealtimeMs: Long
    ): GniEventEnvelope = create(
        sessionId = sourceSessionId,
        source = GniEventSource.NETWORK_MONITOR,
        type = if (event.type == NetworkStabilityEventType.DEFAULT_NETWORK_CHANGED) {
            GniEventType.NETWORK_TRANSITION
        } else {
            GniEventType.NETWORK_STATUS
        },
        occurredAtEpochMs = event.timestampMillis,
        receivedAtElapsedRealtimeMs = receivedAtElapsedRealtimeMs,
        payload = mapOf(
            "source_event_type" to event.type.name,
            "details" to event.details
        )
    )

    fun tunnel(
        state: String,
        error: String?,
        sourceSessionId: String?,
        occurredAtEpochMs: Long,
        receivedAtElapsedRealtimeMs: Long
    ): GniEventEnvelope = create(
        sessionId = sourceSessionId,
        source = GniEventSource.VPN_TUNNEL,
        type = GniEventType.TUNNEL_STATE,
        occurredAtEpochMs = occurredAtEpochMs,
        receivedAtElapsedRealtimeMs = receivedAtElapsedRealtimeMs,
        payload = buildMap {
            put("state", state)
            if (!error.isNullOrBlank()) put("error", error)
        }
    )

    fun tunnelDataPath(
        cumulative: HevTunnelTransferMetrics,
        delta: HevTunnelTransferMetrics,
        sourceSessionId: String?,
        occurredAtEpochMs: Long,
        receivedAtElapsedRealtimeMs: Long
    ): GniEventEnvelope = create(
        sessionId = sourceSessionId,
        source = GniEventSource.VPN_TUNNEL,
        type = GniEventType.TUNNEL_DATA_PATH_METRICS,
        occurredAtEpochMs = occurredAtEpochMs,
        receivedAtElapsedRealtimeMs = receivedAtElapsedRealtimeMs,
        payload = mapOf(
            "tun_read_success_total" to cumulative.tunReadSuccess.toString(),
            "tun_write_success_total" to cumulative.tunWriteSuccess.toString(),
            "tun_write_would_block_total" to cumulative.tunWriteWouldBlock.toString(),
            "tun_write_error_total" to cumulative.tunWriteError.toString(),
            "tun_read_success_delta" to delta.tunReadSuccess.toString(),
            "tun_write_success_delta" to delta.tunWriteSuccess.toString(),
            "tun_write_would_block_delta" to delta.tunWriteWouldBlock.toString(),
            "tun_write_error_delta" to delta.tunWriteError.toString()
        )
    )

    fun socks5RelayDataPath(
        evidence: TunnelSessionEvidence.Result,
        occurredAtEpochMs: Long,
        receivedAtElapsedRealtimeMs: Long
    ): GniEventEnvelope {
        val delta = evidence.delta
        return create(
            sessionId = evidence.sessionId,
            source = GniEventSource.VPN_TUNNEL,
            type = GniEventType.TUNNEL_DATA_PATH_METRICS,
            occurredAtEpochMs = occurredAtEpochMs,
            receivedAtElapsedRealtimeMs = receivedAtElapsedRealtimeMs,
            payload = mapOf(
                "metric_layer" to "socks5_relay",
                "evidence_stage" to "session_final",
                "session_status" to evidence.status.name,
                "session_duration_ms" to evidence.durationMs.toString(),
                "counter_reset_observed" to evidence.countersResetObserved.toString(),
                "workers_termination_confirmed" to evidence.workersTerminationConfirmed.toString(),
                "tcp_connect_attempts_delta" to delta.tcpConnectAttempts.toString(),
                "tcp_connect_successes_delta" to delta.tcpConnectSuccesses.toString(),
                "tcp_connect_failures_delta" to delta.tcpConnectFailures.toString(),
                "tcp_client_to_upstream_bytes_delta" to delta.tcpClientToUpstreamBytes.toString(),
                "tcp_upstream_to_client_bytes_delta" to delta.tcpUpstreamToClientBytes.toString(),
                "tcp_copy_errors_delta" to delta.tcpCopyErrors.toString(),
                "tcp_half_close_successes_delta" to delta.tcpHalfCloseSuccesses.toString(),
                "udp_client_datagrams_admitted_delta" to delta.udpClientDatagramsAdmitted.toString(),
                "udp_upstream_send_successes_delta" to delta.udpUpstreamSendSuccesses.toString(),
                "udp_upstream_send_failures_delta" to delta.udpUpstreamSendFailures.toString(),
                "udp_upstream_datagrams_received_delta" to delta.udpUpstreamDatagramsReceived.toString(),
                "udp_client_response_forwards_delta" to delta.udpClientResponseForwards.toString(),
                "udp_client_response_forward_failures_delta" to delta.udpClientResponseForwardFailures.toString()
            )
        )
    }

    fun phase(
        marker: GamePhaseMarker,
        sourceSessionId: String,
        receivedAtElapsedRealtimeMs: Long
    ): GniEventEnvelope = create(
        sessionId = sourceSessionId,
        source = GniEventSource.GAME_PHASE,
        type = GniEventType.GAME_PHASE_MARKER,
        occurredAtEpochMs = marker.atEpochMs,
        receivedAtElapsedRealtimeMs = receivedAtElapsedRealtimeMs,
        payload = mapOf(
            "phase" to marker.phase,
            "marker_source" to marker.source,
            "marker_id" to marker.markerId
        ),
        dedupeKey = marker.markerId
    )

    fun flow(
        snapshot: GameEndpointTrafficSnapshot,
        sourceSessionId: String,
        receivedAtElapsedRealtimeMs: Long
    ): GniEventEnvelope = create(
        sessionId = sourceSessionId,
        source = GniEventSource.ENDPOINT_OBSERVATION,
        type = GniEventType.FLOW_AGGREGATE,
        occurredAtEpochMs = snapshot.lastObservedAtEpochMs,
        receivedAtElapsedRealtimeMs = receivedAtElapsedRealtimeMs,
        payload = mapOf(
            "remote_address" to snapshot.remoteAddress,
            "remote_port" to snapshot.remotePort.toString(),
            "transport" to snapshot.transport.name,
            "observation_count" to snapshot.observationCount.toString(),
            "outbound_packets" to snapshot.outboundPacketCount.toString(),
            "inbound_packets" to snapshot.inboundPacketCount.toString(),
            "total_observed_bytes" to snapshot.totalObservedBytes.toString(),
            "average_packet_length_bytes" to snapshot.averagePacketLengthBytes.toString(),
            "min_packet_length_bytes" to snapshot.minPacketLengthBytes.toString(),
            "max_packet_length_bytes" to snapshot.maxPacketLengthBytes.toString(),
            "first_observed_at_epoch_ms" to snapshot.firstObservedAtEpochMs.toString(),
            "last_observed_at_epoch_ms" to snapshot.lastObservedAtEpochMs.toString()
        ),
        dedupeKey = listOf(
            sourceSessionId,
            snapshot.remoteAddress,
            snapshot.remotePort.toString(),
            snapshot.transport.name,
            snapshot.lastObservedAtEpochMs.toString(),
            snapshot.observationCount.toString(),
            snapshot.outboundPacketCount.toString(),
            snapshot.inboundPacketCount.toString(),
            snapshot.totalObservedBytes.toString()
        ).joinToString("|")
    )

    fun measurement(
        measurementClass: String,
        destinationClass: String,
        method: String,
        sampleCount: Int,
        successCount: Int,
        sourceSessionId: String?,
        occurredAtEpochMs: Long,
        receivedAtElapsedRealtimeMs: Long,
        medianMs: Double? = null,
        p95Ms: Double? = null,
        variationMs: Double? = null
    ): GniEventEnvelope {
        require(measurementClass.isNotBlank())
        require(destinationClass.isNotBlank())
        require(method.isNotBlank())
        require(sampleCount >= 0)
        require(successCount in 0..sampleCount)
        return create(
            sessionId = sourceSessionId,
            source = GniEventSource.MEASUREMENT,
            type = GniEventType.MEASUREMENT_RESULT,
            occurredAtEpochMs = occurredAtEpochMs,
            receivedAtElapsedRealtimeMs = receivedAtElapsedRealtimeMs,
            payload = buildMap {
                put("measurement_class", measurementClass)
                put("destination_class", destinationClass)
                put("method", method)
                put("sample_count", sampleCount.toString())
                put("success_count", successCount.toString())
                medianMs?.let { put("median_ms", it.toString()) }
                p95Ms?.let { put("p95_ms", it.toString()) }
                variationMs?.let { put("variation_ms", it.toString()) }
            }
        )
    }

    private fun create(
        sessionId: String?,
        source: GniEventSource,
        type: GniEventType,
        occurredAtEpochMs: Long,
        receivedAtElapsedRealtimeMs: Long,
        payload: Map<String, String>,
        dedupeKey: String? = null
    ): GniEventEnvelope {
        val eventId = if (dedupeKey == null) {
            UUID.randomUUID().toString()
        } else {
            UUID.nameUUIDFromBytes(dedupeKey.toByteArray(StandardCharsets.UTF_8)).toString()
        }
        return GniEventEnvelope(
            eventId = eventId,
            sessionId = sessionId,
            source = source,
            type = type,
            occurredAtEpochMs = occurredAtEpochMs,
            receivedAtElapsedRealtimeMs = receivedAtElapsedRealtimeMs,
            payload = payload.toMap()
        )
    }
}
