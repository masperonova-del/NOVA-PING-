package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GameEndpointAutomaticAggregationTest {
    private fun packet(direction: Int, address: String = "8.8.8.8") = HevPacketMetadata(
        ipVersion = 4,
        remoteAddress = address,
        transport = 17,
        direction = direction,
        remotePort = 7500,
        packetLengthBytes = 120,
        fragmented = false
    )

    @Test
    fun automaticCountersAndTimesCoverEventsBeyondTheDetailedRing() {
        val session = GameEndpointObservationSession(
            gameId = "codm",
            gameAppPackage = "com.activision.callofduty.shooter",
            endpointObservationOptInGranted = true,
            startedAtEpochMs = 1_000L
        )

        repeat(600) { index ->
            val direction = if (index % 2 == 0) 1 else 2
            assertTrue(session.record(packet(direction), 1_000L + index))
        }

        val candidate = session.cumulativeCandidates().single()
        val summary = session.summary()

        assertEquals(600L, candidate.observationCount)
        assertEquals(300L, candidate.outboundPacketCount)
        assertEquals(300L, candidate.inboundPacketCount)
        assertEquals(72_000L, candidate.totalObservedBytes)
        assertEquals(120.0, candidate.averagePacketLengthBytes, 0.0001)
        assertEquals(120, candidate.minPacketLengthBytes)
        assertEquals(120, candidate.maxPacketLengthBytes)
        assertEquals(1_000L, candidate.firstObservedAtEpochMs)
        assertEquals(1_599L, candidate.lastObservedAtEpochMs)
        assertEquals(600L, summary.totalRecordedObservations)
        assertEquals(512, summary.retainedObservations)
        assertEquals(88L, summary.evictedObservations)
        assertEquals(1, summary.aggregatedEndpointCount)
        assertEquals(0L, summary.droppedAggregateObservations)
    }

    @Test
    fun aggregateEndpointCapIsBoundedAndReportsDroppedUpdates() {
        val session = GameEndpointObservationSession(
            gameId = "codm",
            gameAppPackage = "com.activision.callofduty.shooter",
            endpointObservationOptInGranted = true
        )
        val addresses = (1..254).map { "8.8.4.$it" } + listOf("8.8.5.1", "8.8.5.2")

        addresses.forEachIndexed { index, address ->
            assertTrue(session.record(packet(1, address), 2_000L + index))
        }
        repeat(3) { index ->
            assertTrue(session.record(packet(2, "8.8.5.3"), 3_000L + index))
        }

        assertEquals(256, session.summary().aggregatedEndpointCount)
        assertEquals(3L, session.summary().droppedAggregateObservations)
    }

    @Test
    fun clearingSessionRemovesCumulativeEndpointMetadata() {
        val session = GameEndpointObservationSession(
            gameId = "codm",
            gameAppPackage = "com.activision.callofduty.shooter",
            endpointObservationOptInGranted = true
        )
        assertTrue(session.record(packet(1), 2_000L))

        session.clear()

        assertTrue(session.cumulativeCandidates().isEmpty())
        assertEquals(0, session.summary().aggregatedEndpointCount)
        assertEquals(0L, session.summary().droppedAggregateObservations)
    }
}
