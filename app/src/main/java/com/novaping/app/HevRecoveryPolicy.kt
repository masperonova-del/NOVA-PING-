package com.novaping.app

/**
 * Fail-closed decision policy for restoring HEV after a failed WireGuard start.
 * This policy is deliberately independent of Android services and VPN backends.
 */
internal enum class HevRecoveryDecision {
    RESTORE,
    NO_AUTO_RESTART,
    BLOCKED,
    PENDING
}

internal data class HevRecoveryFacts(
    val wireGuardDownConfirmed: Boolean,
    val anotherVpnActive: Boolean,
    val hevStopState: String?,
    val hevWasActive: Boolean?,
    val originalGamePackage: String?,
    val currentGamePackage: String?,
    val wireGuardGamePackage: String?,
    val vpnAuthorizationPresent: Boolean
)

internal object HevRecoveryPolicy {
    fun decide(facts: HevRecoveryFacts): HevRecoveryDecision {
        if (!facts.wireGuardDownConfirmed || facts.anotherVpnActive) {
            return HevRecoveryDecision.BLOCKED
        }
        if (facts.hevStopState == null || facts.hevWasActive == null) {
            return HevRecoveryDecision.PENDING
        }
        if (facts.hevStopState != "stopped") {
            return HevRecoveryDecision.BLOCKED
        }
        if (!facts.hevWasActive) {
            return HevRecoveryDecision.NO_AUTO_RESTART
        }
        if (facts.originalGamePackage.isNullOrBlank() ||
            facts.currentGamePackage.isNullOrBlank() ||
            facts.originalGamePackage != facts.currentGamePackage ||
            facts.originalGamePackage != facts.wireGuardGamePackage
        ) {
            return HevRecoveryDecision.PENDING
        }
        if (!facts.vpnAuthorizationPresent) {
            return HevRecoveryDecision.PENDING
        }
        return HevRecoveryDecision.RESTORE
    }
}
