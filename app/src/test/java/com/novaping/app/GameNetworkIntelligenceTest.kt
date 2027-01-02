package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GameNetworkIntelligenceTest {

    @Test
    fun networkAdapterPreservesSourceTimeAndSeparatesTransitionFromStatus() {
        val status = NetworkStabilityEvent(
            NetworkStabilityEventType.WIFI_CONNECTED,
            1_000L,
            "Wi-Fi disponible"
        )
        val transition = NetworkStabilityEvent(
            NetworkStabilityEventType.DEFAULT_NETWORK_CHANGED,
            2_000L,
            "Réseau actif passé de Wi-Fi à Données mobiles"
        )

        val statusEvent = GniSourceAdapters.network(status, "monitor-a", 10_000L)
        val transitionEvent = GniSourceAdapters.network(transition, "monitor-a", 11_000L)

        assertEquals(GniEventType.NETWORK_STATUS, statusEvent.type)
        assertEquals(GniEventType.NETWORK_TRANSITION, transitionEvent.type)
        assertEquals(2_000L, transitionEvent.occurredAtEpochMs)
        assertEquals(11_000L, transitionEvent.receivedAtElapsedRealtimeMs)
        assertEquals("DEFAULT_NETWORK_CHANGED", transitionEvent.payload["source_event_type"])
    }

    @Test
    fun timelineAssignsSequenceAndIncrementsGenerationOnlyForDefaultNetworkTransitions() {
        val timeline = GameNetworkIntelligenceTimeline(maxEvents = 8)
        val first = GniSourceAdapters.network(
            NetworkStabilityEvent(NetworkStabilityEventType.WIFI_CONNECTED, 1_000L, "Wi-Fi"),
            "monitor-a",
            10L
        )
        val second = GniSourceAdapters.network(
            NetworkStabilityEvent(NetworkStabilityEventType.DEFAULT_NETWORK_CHANGED, 2_000L, "Wi-Fi vers mobile"),
            "monitor-a",
            20L
        )
        val third = GniSourceAdapters.network(
            NetworkStabilityEvent(NetworkStabilityEventType.INTERNET_LOST, 3_000L, "Internet perdu"),
            "monitor-a",
            30L
        )

        val appendedFirst = timeline.append(first)
        val appendedSecond = timeline.append(second)
        val appendedThird = timeline.append(third)

        assertNotNull(appendedFirst)
        assertNotNull(appendedSecond)
        assertNotNull(appendedThird)
        assertEquals(1L, appendedFirst!!.sequence)
        assertEquals(0L, appendedFirst.networkGeneration)
        assertEquals(2L, appendedSecond!!.sequence)
        assertEquals(1L, appendedSecond.networkGeneration)
        assertEquals(1L, appendedThird!!.networkGeneration)
        assertEquals(1L, timeline.snapshot().networkGeneration)
    }

    @Test
    fun timelineDeduplicatesStableSourceEvents() {
        val timeline = GameNetworkIntelligenceTimeline()
        val marker = GamePhaseMarker("match_start", "manual", 5_000L)
        val first = GniSourceAdapters.phase(marker, "game-session-a", 100L)
        val duplicate = GniSourceAdapters.phase(marker, "game-session-a", 200L)

        assertNotNull(timeline.append(first))
        assertNull(timeline.append(duplicate))
        assertEquals(1, timeline.snapshot().events.size)

        val secondTapAtSameMillisecond = GniSourceAdapters.phase(
            GamePhaseMarker("match_start", "manual", 5_000L),
            "game-session-a",
            300L
        )
        assertNotNull(timeline.append(secondTapAtSameMillisecond))
        assertEquals(2, timeline.snapshot().events.size)
    }

    @Test
    fun repeatedNetworkEventsAreNotCollapsedAsDuplicateEvidence() {
        val timeline = GameNetworkIntelligenceTimeline()
        val sourceEvent = NetworkStabilityEvent(
            NetworkStabilityEventType.WIFI_CONNECTED,
            1_000L,
            "Wi-Fi détecté"
        )

        val first = GniSourceAdapters.network(sourceEvent, "monitor-a", 10L)
        val second = GniSourceAdapters.network(sourceEvent, "monitor-a", 11L)

        assertNotNull(timeline.append(first))
        assertNotNull(timeline.append(second))
        assertEquals(2, timeline.snapshot().events.size)
    }

    @Test
    fun timelineEvictsOldestAndExposesDropCount() {
        val timeline = GameNetworkIntelligenceTimeline(maxEvents = 2)
        val first = GniSourceAdapters.tunnel("starting", null, "vpn-a", 1_000L, 10L)
        val second = GniSourceAdapters.tunnel("ready", null, "vpn-a", 2_000L, 20L)
        val third = GniSourceAdapters.tunnel("stopped", null, "vpn-a", 3_000L, 30L)

        timeline.append(first)
        timeline.append(second)
        timeline.append(third)

        val snapshot = timeline.snapshot()
        assertEquals(2, snapshot.events.size)
        assertEquals(second.eventId, snapshot.events.first().eventId)
        assertEquals(1L, snapshot.droppedEvents)
        assertEquals(3L, snapshot.lastSequence)
    }

    @Test
    fun flowAdapterStoresAggregateMetadataWithoutPacketPayload() {
        val flow = GameEndpointTrafficSnapshot(
            remoteAddress = "203.0.113.10",
            remotePort = 7000,
            transport = GameEndpointTransport.UDP,
            observationCount = 12L,
            outboundPacketCount = 7L,
            inboundPacketCount = 5L,
            totalObservedBytes = 1_200L,
            averagePacketLengthBytes = 100.0,
            minPacketLengthBytes = 40,
            maxPacketLengthBytes = 200,
            firstObservedAtEpochMs = 1_000L,
            lastObservedAtEpochMs = 2_000L
        )

        val event = GniSourceAdapters.flow(flow, "game-session-a", 300L)

        assertEquals(GniEventType.FLOW_AGGREGATE, event.type)
        assertEquals("203.0.113.10", event.payload["remote_address"])
        assertEquals("7", event.payload["outbound_packets"])
        assertFalse(event.payload.keys.any { it.contains("payload", ignoreCase = true) })
    }

    @Test
    fun socks5RelayAdapterLabelsLayerAndPublishesOnlySessionDeltas() {
        val evidence = TunnelSessionEvidence.begin(
            sessionId = "relay-session-a",
            initialSnapshot = TunnelDataPathMetrics.Snapshot(
                10, 8, 2, 100, 200, 1, 7, 20, 18, 2, 15, 14, 1
            ),
            startedAtElapsedRealtimeMs = 100L
        ).finish(
            finalSnapshot = TunnelDataPathMetrics.Snapshot(
                13, 10, 3, 400, 500, 2, 9, 25, 22, 3, 19, 18, 1
            ),
            finishedAtElapsedRealtimeMs = 600L,
            workersTerminationConfirmed = false
        )

        val event = GniSourceAdapters.socks5RelayDataPath(evidence, 1_000L, 700L)

        assertEquals(GniEventSource.VPN_TUNNEL, event.source)
        assertEquals(GniEventType.TUNNEL_DATA_PATH_METRICS, event.type)
        assertEquals("relay-session-a", event.sessionId)
        assertEquals("socks5_relay", event.payload["metric_layer"])
        assertEquals("session_final", event.payload["evidence_stage"])
        assertEquals("INCOMPLETE", event.payload["session_status"])
        assertEquals("3", event.payload["tcp_connect_attempts_delta"])
        assertEquals("300", event.payload["tcp_client_to_upstream_bytes_delta"])
        assertEquals("5", event.payload["udp_client_datagrams_admitted_delta"])
        assertEquals("false", event.payload["workers_termination_confirmed"])
        assertFalse(event.payload.containsKey("remote_address"))
        assertFalse(event.payload.containsKey("packet_payload"))
    }

    @Test
    fun measurementAdapterRequiresAConsistentSampleCountAndKeepsMeasurementClassExplicit() {
        val event = GniSourceAdapters.measurement(
            measurementClass = "https_response",
            destinationClass = "public_control_endpoint",
            method = "HTTPS",
            sampleCount = 5,
            successCount = 4,
            sourceSessionId = "probe-session",
            occurredAtEpochMs = 5_000L,
            receivedAtElapsedRealtimeMs = 500L,
            medianMs = 120.0
        )

        assertEquals(GniEventType.MEASUREMENT_RESULT, event.type)
        assertEquals("https_response", event.payload["measurement_class"])
        assertEquals("public_control_endpoint", event.payload["destination_class"])
        assertEquals("120.0", event.payload["median_ms"])
    }

    @Test(expected = IllegalArgumentException::class)
    fun measurementAdapterRejectsSuccessesAboveSampleCount() {
        GniSourceAdapters.measurement(
            measurementClass = "tcp_connect",
            destinationClass = "cooperative_endpoint",
            method = "TCP_CONNECT",
            sampleCount = 3,
            successCount = 4,
            sourceSessionId = "probe-session",
            occurredAtEpochMs = 5_000L,
            receivedAtElapsedRealtimeMs = 500L
        )
    }
}
