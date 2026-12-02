package com.novaping.app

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
            WireGuardStartPolicy.isSingleGameAllowlist(
                setOf("com.activision.callofduty.shooter"),
                "com.novaping.app"
            )
        )
        assertFalse(
            WireGuardStartPolicy.isSingleGameAllowlist(
                setOf("com.activision.callofduty.shooter", "com.example.other"),
                "com.novaping.app"
            )
        )
        assertFalse(
            WireGuardStartPolicy.isSingleGameAllowlist(
                setOf("com.novaping.app"),
                "com.novaping.app"
            )
        )
        assertFalse(
            WireGuardStartPolicy.isSingleGameAllowlist(emptySet(), "com.novaping.app")
        )
    }
}
