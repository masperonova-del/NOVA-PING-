package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GameEndpointObservationSessionPhaseTest {
    private fun packet(direction: Int, time: Long) = HevPacketMetadata(
        ipVersion = 4,
        remoteAddress = "8.8.8.8",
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
    fun noPhaseEvidenceIsCreatedBeforeAnExplicitMarker() {
        val session = GameEndpointObservationSession(
            gameId = "codm",
            gameAppPackage = "com.activision.callofduty.shooter",
            endpointObservationOptInGranted = true
        )

        assertTrue(session.record(packet(1, 1L), 1L))
        assertTrue(session.evaluatePhaseEvidence().isEmpty())
    }
}
