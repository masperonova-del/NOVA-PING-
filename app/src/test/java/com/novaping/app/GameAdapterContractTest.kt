package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GameAdapterContractTest {
    @Test fun registryExposesTheFourDeclaredGameAdapters() {
        assertEquals(
            setOf("codm", "pubg", "freefire", "mobilelegends"),
            GameAdapterRegistry.all().map { it.profile.id }.toSet()
        )
    }

    @Test fun packageNamesResolveOnlyToTheirDeclaredGame() {
        assertEquals("codm", GameAdapterRegistry.findByPackageName(
            "com.activision.callofduty.shooter"
        )?.profile?.id)
        assertEquals("pubg", GameAdapterRegistry.findByPackageName("com.tencent.ig")?.profile?.id)
        assertEquals("freefire", GameAdapterRegistry.findByPackageName(
            "com.dts.freefiremax"
        )?.profile?.id)
        assertEquals("mobilelegends", GameAdapterRegistry.findByPackageName(
            "com.mobile.legends"
        )?.profile?.id)
        assertNull(GameAdapterRegistry.findByPackageName("com.example.unknown"))
        assertNull(GameAdapterRegistry.findByPackageName(""))
    }

    @Test fun pickerIncludesKnownGamesEvenWhenAndroidCategoryIsMissing() {
        assertTrue(GameAdapterRegistry.isEligibleForGamePicker(
            "com.activision.callofduty.shooter", false
        ))
        assertTrue(GameAdapterRegistry.isEligibleForGamePicker(
            "com.example.othergame", true
        ))
        assertFalse(GameAdapterRegistry.isEligibleForGamePicker(
            "com.example.utility", false
        ))
    }

    @Test fun sessionIdentityRequiresKnownPackageAndNonBlankSessionId() {
        val identity = GameAdapterRegistry.createSessionIdentity(
            "com.tencent.ig", "session-123"
        )
        assertNotNull(identity)
        assertEquals("pubg", identity?.gameId)
        assertEquals("com.tencent.ig", identity?.packageName)
        assertEquals("session-123", identity?.sessionId)
        assertEquals(GameSessionDetectionMode.MANUAL_MARKERS_ONLY, identity?.detectionMode)
        assertEquals(GameServerIdentityStatus.NOT_VERIFIED, identity?.serverIdentityStatus)

        assertNull(GameAdapterRegistry.createSessionIdentity("com.tencent.ig", " "))
        assertNull(GameAdapterRegistry.createSessionIdentity("com.unknown.game", "session-456"))
    }

    @Test fun adaptersDoNotClaimAutomaticMatchDetectionOrVerifiedServers() {
        GameAdapterRegistry.all().forEach { adapter ->
            assertEquals(GameSessionDetectionMode.MANUAL_MARKERS_ONLY, adapter.detectionMode)
            assertFalse(adapter.profile.serverEvidence == ServerEvidence.VERIFIED_MEASURABLE_ENDPOINT)
        }
        assertTrue(GameAdapterRegistry.all().all {
            it.profile.serverEvidence == ServerEvidence.NOT_VERIFIED
        })
    }
}
