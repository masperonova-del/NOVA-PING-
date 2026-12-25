package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GameSessionEvidenceEngineTest {
    private fun sample(
        phase: GameSessionPhase,
        window: String? = null,
        direction: GamePacketDirection = GamePacketDirection.OUTBOUND,
        time: Long = 1L,
        session: String = "vpn-1"
    ) = GameEndpointPhaseObservation(
        endpoint = "203.0.113.10",
        port = 7500,
        transport = GameEndpointTransport.UDP,
        direction = direction,
        packetLengthBytes = 120,
        observedAtEpochMs = time,
        vpnSessionId = session,
        matchWindowId = window,
        phase = phase
    )

    @Test
    fun strongEvidenceRequiresRepeatedMatchWindowsAndBidirectionalTraffic() {
        val observations = buildList {
            repeat(6) { add(sample(GameSessionPhase.MATCH, "match-a", if (it % 2 == 0) GamePacketDirection.OUTBOUND else GamePacketDirection.INBOUND, it + 1L, "vpn-a")) }
            repeat(6) { add(sample(GameSessionPhase.MATCH, "match-b", if (it % 2 == 0) GamePacketDirection.OUTBOUND else GamePacketDirection.INBOUND, it + 20L, "vpn-b")) }
            add(sample(GameSessionPhase.LOBBY, time = 40L))
        }

        val result = GameSessionEvidenceEngine.evaluate(observations).single()

        assertEquals(GameEndpointEvidenceLevel.STRONG, result.level)
        assertEquals(2, result.distinctMatchWindows)
        assertEquals(2, result.distinctVpnSessions)
        assertTrue(result.inboundMatchPackets > 0)
        assertTrue(result.outboundMatchPackets > 0)
    }

    @Test
    fun strongEvidenceRequiresAtLeastEightyPercentMatchShare() {
        val observations = buildList {
            repeat(15) {
                add(sample(
                    GameSessionPhase.MATCH,
                    "match-a",
                    if (it % 2 == 0) GamePacketDirection.OUTBOUND else GamePacketDirection.INBOUND,
                    it + 1L,
                    "vpn-a"
                ))
            }
            repeat(15) {
                add(sample(
                    GameSessionPhase.MATCH,
                    "match-b",
                    if (it % 2 == 0) GamePacketDirection.OUTBOUND else GamePacketDirection.INBOUND,
                    it + 20L,
                    "vpn-b"
                ))
            }
            repeat(20) { add(sample(GameSessionPhase.LOBBY, time = 100L + it)) }
        }

        val result = GameSessionEvidenceEngine.evaluate(observations).single()

        assertEquals(0.60, result.matchShare, 0.0001)
        assertTrue(result.score >= 75)
        assertEquals(GameEndpointEvidenceLevel.PROBABLE, result.level)
    }

    @Test
    fun lobbyOnlyTrafficIsNotReportedAsMatchEvidence() {
        val observations = List(20) { sample(GameSessionPhase.LOBBY, time = it + 1L) }

        assertTrue(GameSessionEvidenceEngine.evaluate(observations).isEmpty())
    }

    @Test
    fun oneMatchWindowCannotBecomeStrongEvidence() {
        val observations = List(12) {
            sample(
                GameSessionPhase.MATCH,
                "only-match",
                if (it % 2 == 0) GamePacketDirection.OUTBOUND else GamePacketDirection.INBOUND,
                it + 1L
            )
        }

        val result = GameSessionEvidenceEngine.evaluate(observations).single()

        assertTrue(result.level != GameEndpointEvidenceLevel.STRONG)
        assertEquals(1, result.distinctMatchWindows)
    }

    @Test
    fun invalidAndUnknownPhaseSamplesAreIgnored() {
        val valid = sample(GameSessionPhase.MATCH, "match-a", time = 1L)
        val unknown = sample(GameSessionPhase.UNKNOWN, "match-a", time = 2L)
        val invalid = valid.copy(port = 70000)

        assertTrue(GameSessionEvidenceEngine.evaluate(listOf(valid, unknown, invalid)).isEmpty())
    }

    @Test
    fun lobbyDominantEndpointGetsNoMoreThanPartialEvidence() {
        val observations = buildList {
            repeat(3) { add(sample(GameSessionPhase.MATCH, "match-a", time = it + 1L)) }
            repeat(12) { add(sample(GameSessionPhase.LOBBY, time = it + 10L)) }
        }

        val result = GameSessionEvidenceEngine.evaluate(observations).single()

        assertTrue(result.matchShare < 0.60)
        assertTrue(result.level != GameEndpointEvidenceLevel.STRONG)
    }
}
