package com.novaping.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnServiceRestartPolicyTest {
    @Test
    fun restoresOnlyAnExplicitlyRequestedAuthorizedSessionWithoutAnotherVpn() {
        assertTrue(
            VpnServiceRestartPolicy.shouldRestore(
                restartRequested = true,
                vpnAuthorizationPresent = true,
                selectedGamePresent = true,
                anotherVpnActive = false
            )
        )
    }

    @Test
    fun doesNotRestoreWhenTheUserStoppedTheTunnel() {
        assertFalse(
            VpnServiceRestartPolicy.shouldRestore(
                restartRequested = false,
                vpnAuthorizationPresent = true,
                selectedGamePresent = true,
                anotherVpnActive = false
            )
        )
    }

    @Test
    fun doesNotRestoreWithoutVpnAuthorizationOrSelectedGame() {
        assertFalse(
            VpnServiceRestartPolicy.shouldRestore(true, false, true, false)
        )
        assertFalse(
            VpnServiceRestartPolicy.shouldRestore(true, true, false, false)
        )
    }

    @Test
    fun doesNotReplaceAnotherActiveVpn() {
        assertFalse(
            VpnServiceRestartPolicy.shouldRestore(true, true, true, true)
        )
    }
}
