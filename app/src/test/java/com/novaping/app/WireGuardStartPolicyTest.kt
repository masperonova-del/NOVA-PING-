package com.novaping.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WireGuardStartPolicyTest {
    @Test
    fun allowsStartWhenHevHasNeverRun() {
        assertTrue(WireGuardStartPolicy.canStartAlongsideHev(null))
    }

    @Test
    fun allowsStartAfterHevStopped() {
        assertTrue(WireGuardStartPolicy.canStartAlongsideHev("stopped"))
    }

    @Test
    fun allowsStartAfterHevWasReplaced() {
        assertTrue(WireGuardStartPolicy.canStartAlongsideHev("replaced"))
    }

    @Test
    fun rejectsStartWhileHevIsStartingOrReady() {
        assertFalse(WireGuardStartPolicy.canStartAlongsideHev("starting"))
        assertFalse(WireGuardStartPolicy.canStartAlongsideHev("ready"))
    }

    @Test
    fun rejectsUnknownOrFailedHevState() {
        assertFalse(WireGuardStartPolicy.canStartAlongsideHev("error"))
        assertFalse(WireGuardStartPolicy.canStartAlongsideHev("unknown"))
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
