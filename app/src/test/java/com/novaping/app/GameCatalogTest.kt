package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GameCatalogTest {
    @Test fun exposesKnownGameProfilesWithoutInventingServerTargets() {
        assertEquals(5, GameCatalog.profiles.size)
        assertTrue(GameCatalog.profiles.all { it.serverEvidence == ServerEvidence.NOT_VERIFIED })
        assertTrue(GameCatalog.findByDisplayName("Call of Duty: Mobile").note.contains("ping de serveur"))
    }

    @Test fun resolvesKnownGamePackagesAndUsesSafeFallback() {
        assertEquals("codm", GameCatalog.findByPackageName("com.activision.callofduty.shooter").id)
        assertEquals("pubg", GameCatalog.findByPackageName("com.tencent.ig").id)
        assertEquals("freefire", GameCatalog.findByPackageName("com.dts.freefiremax").id)
        assertEquals("mobilelegends", GameCatalog.findByPackageName("com.mobile.legends").id)
        assertEquals("other", GameCatalog.findByPackageName("com.example.unknown").id)
        assertEquals("other", GameCatalog.findByPackageName("").id)
    }
}
