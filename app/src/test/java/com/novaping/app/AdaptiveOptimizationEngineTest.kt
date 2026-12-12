package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveOptimizationEngineTest {
    private fun context(
        transport: NetworkTransport = NetworkTransport.WIFI,
        internetAvailable: Boolean = true,
        validated: Boolean = true
    ) = NetworkContext.from(transport, internetAvailable, validated, false, null, 50_000, 10_000)

    private fun event(type: NetworkStabilityEventType, timestamp: Long) =
        NetworkStabilityEvent(type, timestamp, "test")

    @Test fun keepsAValidatedNetworkWhenThereIsNoEvidenceForSwitching() {
        val result = AdaptiveOptimizationEngine.decide(context(), emptyList(), 300_000L)
        assertEquals(AdaptiveAction.KEEP_CURRENT_NETWORK, result.action)
        assertEquals(AdaptiveConfidence.MODERATE, result.confidence)
    }

    @Test fun asksToRestoreConnectivityBeforeConsideringASwitch() {
        val result = AdaptiveOptimizationEngine.decide(
            context(internetAvailable = true, validated = false), emptyList(), 300_000L
        )
        assertEquals(AdaptiveAction.RESTORE_CURRENT_CONNECTIVITY, result.action)
    }

    @Test fun detectsMissingNetwork() {
        val result = AdaptiveOptimizationEngine.decide(
            context(NetworkTransport.NONE, false, false), emptyList(), 300_000L
        )
        assertEquals(AdaptiveAction.NO_NETWORK, result.action)
    }

    @Test fun holdsDuringRepeatedRecentTransitions() {
        val events = listOf(
            event(NetworkStabilityEventType.WIFI_DISCONNECTED, 100_000L),
            event(NetworkStabilityEventType.WIFI_CONNECTED, 110_000L),
            event(NetworkStabilityEventType.DEFAULT_NETWORK_CHANGED, 120_000L)
        )
        val result = AdaptiveOptimizationEngine.decide(context(), events, 130_000L)
        assertEquals(AdaptiveAction.HOLD_DURING_INSTABILITY, result.action)
        assertEquals(3, result.recentTransitionCount)
    }

    @Test fun explanationReflectsTheConfiguredObservationWindow() {
        val events = listOf(
            event(NetworkStabilityEventType.WIFI_DISCONNECTED, 100_000L),
            event(NetworkStabilityEventType.WIFI_CONNECTED, 110_000L),
            event(NetworkStabilityEventType.DEFAULT_NETWORK_CHANGED, 120_000L)
        )
        val result = AdaptiveOptimizationEngine.decide(
            context(), events, nowMillis = 130_000L, windowMillis = 120_000L
        )

        assertEquals(AdaptiveAction.HOLD_DURING_INSTABILITY, result.action)
        assertTrue(result.explanation.contains("2 minutes"))
        assertTrue(!result.explanation.contains("cinq dernières minutes"))
    }

    @Test fun formatsNonMinuteObservationWindowsInSeconds() {
        val events = listOf(
            event(NetworkStabilityEventType.WIFI_DISCONNECTED, 100_000L),
            event(NetworkStabilityEventType.WIFI_CONNECTED, 110_000L),
            event(NetworkStabilityEventType.DEFAULT_NETWORK_CHANGED, 120_000L)
        )
        val result = AdaptiveOptimizationEngine.decide(
            context(), events, nowMillis = 130_000L, windowMillis = 90_000L
        )

        assertTrue(result.explanation.contains("90 secondes"))
    }

    @Test fun ignoresOldAndFutureEvents() {
        val events = listOf(
            event(NetworkStabilityEventType.WIFI_DISCONNECTED, 1L),
            event(NetworkStabilityEventType.WIFI_CONNECTED, 500_000L)
        )
        val result = AdaptiveOptimizationEngine.decide(context(), events, 400_000L)
        assertEquals(AdaptiveAction.KEEP_CURRENT_NETWORK, result.action)
        assertEquals(0, result.recentTransitionCount)
    }

    @Test fun doesNotTreatVpnAsVerifiedPhysicalPath() {
        val result = AdaptiveOptimizationEngine.decide(
            context(NetworkTransport.VPN), emptyList(), 300_000L
        )
        assertEquals(AdaptiveAction.VERIFY_NETWORK_BEFORE_SWITCH, result.action)
        assertTrue(result.explanation.contains("transport physique"))
    }
}
