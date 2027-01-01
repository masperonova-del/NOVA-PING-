package com.novaping.app

import com.wireguard.android.backend.Tunnel
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WireGuardStartPolicyTest {
    @Test
    fun permitsHandoffOnlyAfterFreshHevStopAcknowledgement() {
        assertTrue(WireGuardStartPolicy.canProceedAfterHevStop("stopped", false))
    }

    @Test
    fun rejectsHandoffWhenStopAcknowledgementIsMissingOrUnsuccessful() {
        assertFalse(WireGuardStartPolicy.canProceedAfterHevStop(null, false))
        assertFalse(WireGuardStartPolicy.canProceedAfterHevStop("error", false))
        assertFalse(WireGuardStartPolicy.canProceedAfterHevStop("replaced", false))
    }

    @Test
    fun rejectsHandoffWhileAnyVpnNetworkRemainsActive() {
        assertFalse(WireGuardStartPolicy.canProceedAfterHevStop("stopped", true))
    }

    @Test
    fun acceptsOnlyOneNonNovaApplication() {
        assertTrue(
            WireGuardStartPolicy.isSingleAppAllowlist(
                setOf("com.activision.callofduty.shooter"),
                "com.novaping.app"
            )
        )
        assertFalse(
            WireGuardStartPolicy.isSingleAppAllowlist(
                setOf("com.activision.callofduty.shooter", "com.example.other"),
                "com.novaping.app"
            )
        )
        assertFalse(
            WireGuardStartPolicy.isSingleAppAllowlist(
                setOf("com.novaping.app"),
                "com.novaping.app"
            )
        )
        assertFalse(
            WireGuardStartPolicy.isSingleAppAllowlist(emptySet(), "com.novaping.app")
        )
    }

    @Test
    fun rollbackIsAttemptedForUpAndTransitioningStatesButNotConfirmedDown() {
        assertTrue(WireGuardStartPolicy.shouldAttemptRollback(Tunnel.State.UP))
        assertTrue(WireGuardStartPolicy.shouldAttemptRollback(Tunnel.State.TOGGLE))
        assertFalse(WireGuardStartPolicy.shouldAttemptRollback(Tunnel.State.DOWN))
    }
}
