package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GameEndpointObservationSessionPhaseTest {
    private fun packet(direction: Int, time: Long, address: String = "8.8.8.8") = HevPacketMetadata(
        ipVersion = 4,
        remoteAddress = address,
        transport = 17,
        direction = direction,
        remotePort = 7500,
        packetLengthBytes = 120,
        fragmented = false
    )

    @Test
    fun phaseEvidenceUsesOnlyExplicitlyMarkedLobbyAndMatchWindows() {
        val session = GameEndpointObservationSession(
            gameId = "codm",
            gameAppPackage = "com.activision.callofduty.shooter",
            endpointObservationOptInGranted = true
        )

        assertTrue(session.record(packet(1, 1L), 1L))
        assertTrue(session.markPhase(GameSessionPhase.LOBBY))
        assertTrue(session.record(packet(2, 2L), 2L))
        assertTrue(session.markPhase(GameSessionPhase.MATCH))
        repeat(3) { index ->
            assertTrue(session.record(packet(if (index % 2 == 0) 1 else 2, index + 3L), index + 3L))
        }

        val evidence = session.evaluatePhaseEvidence().single()
        assertEquals(3, evidence.matchObservationCount)
        assertEquals(1, evidence.lobbyObservationCount)
        assertEquals(1, evidence.distinctMatchWindows)
        assertEquals(1, evidence.distinctVpnSessions)
        assertEquals(0.75, evidence.matchShare, 0.0001)
    }

    @Test
    fun duplicatePhaseMarkerDoesNotCreateAnotherMatchWindow() {
        val session = GameEndpointObservationSession(
            gameId = "codm",
            gameAppPackage = "com.activision.callofduty.shooter",
            endpointObservationOptInGranted = true
        )

        assertTrue(session.markPhase(GameSessionPhase.MATCH))
        assertFalse(session.markPhase(GameSessionPhase.MATCH))
        assertEquals(GameSessionPhase.MATCH, session.currentPhase())
    }

    @Test
    fun explicitMatchMarkersRetainWindowTimesAndTunnelNetworkIdentity() {
        val session = GameEndpointObservationSession(
            gameId = "codm",
            gameAppPackage = "com.activision.callofduty.shooter",
            endpointObservationOptInGranted = true,
            startedAtEpochMs = 1_000L
        )
        session.setNetworkIdentity("Wi-Fi", 77L)

        assertTrue(session.markPhase(GameSessionPhase.LOBBY, 2_000L))
        assertTrue(session.markPhase(GameSessionPhase.MATCH, 3_000L))
        val duringMatch = session.summary()
        assertEquals(3_000L, duringMatch.matchStartedAtEpochMs)
        assertEquals(null, duringMatch.matchEndedAtEpochMs)
        assertEquals("Wi-Fi", duringMatch.networkLabel)
        assertEquals(77L, duringMatch.networkHandle)
        assertTrue(duringMatch.matchWindowId!!.isNotBlank())

        assertTrue(session.markPhase(GameSessionPhase.POST_MATCH, 8_000L))
        val completed = session.summary()
        assertEquals(3_000L, completed.matchStartedAtEpochMs)
        assertEquals(8_000L, completed.matchEndedAtEpochMs)
        assertEquals(duringMatch.matchWindowId, completed.matchWindowId)
    }

    @Test
    fun postMatchWithoutMatchStartDoesNotCreateWindow() {
        val session = GameEndpointObservationSession(
            gameId = "codm",
            gameAppPackage = "com.activision.callofduty.shooter",
            endpointObservationOptInGranted = true
        )
        assertTrue(session.markPhase(GameSessionPhase.LOBBY, 2_000L))
        assertTrue(session.markPhase(GameSessionPhase.POST_MATCH, 8_000L))
        assertEquals(null, session.summary().matchWindowId)
        assertEquals(null, session.summary().matchStartedAtEpochMs)
        assertEquals(null, session.summary().matchEndedAtEpochMs)
    }

    @Test
    fun noPhaseEvidenceIsCreatedBeforeAnExplicitMarker() {
        val session = GameEndpointObservationSession(
            gameId = "codm",
            gameAppPackage = "com.activision.callofduty.shooter",
            endpointObservationOptInGranted = true
        )

        assertTrue(session.record(packet(1, 1L), 1L))
        assertTrue(session.evaluatePhaseEvidence().isEmpty())
    }
    @Test
    fun reportsAggregateCapAndCountsEveryUnaggregatedUpdate() {
        val session = GameEndpointObservationSession(
            gameId = "codm",
            gameAppPackage = "com.activision.callofduty.shooter",
            endpointObservationOptInGranted = true
        )
        assertTrue(session.markPhase(GameSessionPhase.MATCH, 1_000L))

        val first256Addresses = (1..254).map { "8.8.4.$it" } + listOf("8.8.5.1", "8.8.5.2")
        first256Addresses.forEachIndexed { index, address ->
            assertTrue(session.record(packet(1, 2_000L + index, address), 2_000L + index))
        }
        repeat(3) { index ->
            assertTrue(session.record(packet(2, 3_000L + index, "8.8.6.1"), 3_000L + index))
        }

        val summary = session.summary()
        assertEquals(256, summary.aggregatedEndpointCount)
        assertEquals(3L, summary.droppedPhaseAggregateObservations)
    }

    @Test
    fun cumulativePhaseEvidenceSurvivesDetailedObservationEvictionAcrossMatchWindows() {
        val session = GameEndpointObservationSession(
            gameId = "codm",
            gameAppPackage = "com.activision.callofduty.shooter",
            endpointObservationOptInGranted = true
        )

        assertTrue(session.markPhase(GameSessionPhase.LOBBY, 1_000L))
        repeat(4) { window ->
            repeat(200) { index ->
                assertTrue(session.record(packet(1, 2_000L + window * 1_000L + index), 2_000L + window * 1_000L + index))
            }
            assertTrue(session.markPhase(GameSessionPhase.MATCH, 3_000L + window * 1_000L))
            repeat(3) { index ->
                assertTrue(session.record(packet(if (index % 2 == 0) 1 else 2, 4_000L + window * 1_000L + index), 4_000L + window * 1_000L + index))
            }
            assertTrue(session.markPhase(GameSessionPhase.POST_MATCH, 5_000L + window * 1_000L))
            assertTrue(session.markPhase(GameSessionPhase.LOBBY, 6_000L + window * 1_000L))
        }

        val evidence = session.evaluatePhaseEvidence().single()

        assertEquals(12, evidence.matchObservationCount)
        assertEquals(4, evidence.distinctMatchWindows)
        assertEquals(4, evidence.inboundMatchPackets)
        assertEquals(8, evidence.outboundMatchPackets)
        assertEquals(512, session.observationCount())
        assertTrue(session.summary().evictedObservations > 0L)
    }

}
