package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Test

class HevRecoveryPolicyTest {
    private fun validFacts(
        wireGuardDownConfirmed: Boolean = true,
        anotherVpnActive: Boolean = false,
        hevStopState: String? = "stopped",
        hevWasActive: Boolean? = true,
        originalGamePackage: String? = "com.activision.callofduty.shooter",
        currentGamePackage: String? = "com.activision.callofduty.shooter",
        wireGuardGamePackage: String? = "com.activision.callofduty.shooter",
        vpnAuthorizationPresent: Boolean = true
    ) = HevRecoveryFacts(
        wireGuardDownConfirmed = wireGuardDownConfirmed,
        anotherVpnActive = anotherVpnActive,
        hevStopState = hevStopState,
        hevWasActive = hevWasActive,
        originalGamePackage = originalGamePackage,
        currentGamePackage = currentGamePackage,
        wireGuardGamePackage = wireGuardGamePackage,
        vpnAuthorizationPresent = vpnAuthorizationPresent
    )

    @Test
    fun restoresOnlyWhenAllRequiredFactsAreConfirmed() {
        assertEquals(HevRecoveryDecision.RESTORE, HevRecoveryPolicy.decide(validFacts()))
    }

    @Test
    fun blocksRecoveryUntilWireGuardIsConfirmedDown() {
        assertEquals(
            HevRecoveryDecision.BLOCKED,
            HevRecoveryPolicy.decide(validFacts(wireGuardDownConfirmed = false))
        )
    }

    @Test
    fun blocksRecoveryWhileAnotherVpnOwnsTheVpnSlot() {
        assertEquals(
            HevRecoveryDecision.BLOCKED,
            HevRecoveryPolicy.decide(validFacts(anotherVpnActive = true))
        )
    }

    @Test
    fun doesNotRestartHevWhenItWasNotActiveBeforeHandoff() {
        assertEquals(
            HevRecoveryDecision.NO_AUTO_RESTART,
            HevRecoveryPolicy.decide(validFacts(hevWasActive = false))
        )
    }

    @Test
    fun waitsWhenStopAcknowledgementOrPriorActivityIsUnknown() {
        assertEquals(
            HevRecoveryDecision.PENDING,
            HevRecoveryPolicy.decide(validFacts(hevStopState = null))
        )
        assertEquals(
            HevRecoveryDecision.PENDING,
            HevRecoveryPolicy.decide(validFacts(hevWasActive = null))
        )
    }

    @Test
    fun blocksWhenHevDidNotConfirmStopped() {
        assertEquals(
            HevRecoveryDecision.BLOCKED,
            HevRecoveryPolicy.decide(validFacts(hevStopState = "error"))
        )
        assertEquals(
            HevRecoveryDecision.BLOCKED,
            HevRecoveryPolicy.decide(validFacts(hevStopState = "replaced"))
        )
    }

    @Test
    fun waitsWhenGameSelectionIsMissingOrChanged() {
        assertEquals(
            HevRecoveryDecision.PENDING,
            HevRecoveryPolicy.decide(validFacts(originalGamePackage = null))
        )
        assertEquals(
            HevRecoveryDecision.PENDING,
            HevRecoveryPolicy.decide(
                validFacts(currentGamePackage = "com.example.differentgame")
            )
        )
    }

    @Test
    fun waitsWhenWireGuardProfileTargetsAnotherGame() {
        assertEquals(
            HevRecoveryDecision.PENDING,
            HevRecoveryPolicy.decide(
                validFacts(wireGuardGamePackage = "com.example.othergame")
            )
        )
    }

    @Test
    fun waitsWhenVpnAuthorizationIsNoLongerPresent() {
        assertEquals(
            HevRecoveryDecision.PENDING,
            HevRecoveryPolicy.decide(validFacts(vpnAuthorizationPresent = false))
        )
    }
}
