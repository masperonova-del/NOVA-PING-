package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GameLaunchEventSelectorTest {
    @Test fun selectsMostRecentRecognizedGameWithinLookbackWindow() {
        val now = 1_000_000L
        val result = GameLaunchEventSelector.selectMostRecentKnownGame(
            listOf(
                GameLaunchEvent("com.activision.callofduty.shooter", now - 60_000L),
                GameLaunchEvent("com.tencent.ig", now - 10_000L)
            ),
            now
        )
        assertEquals("com.tencent.ig", result)
    }

    @Test fun ignoresUnknownPackagesAndStaleOrFutureEvents() {
        val now = 1_000_000L
        val result = GameLaunchEventSelector.selectMostRecentKnownGame(
            listOf(
                GameLaunchEvent("com.example.unknown", now - 1_000L),
                GameLaunchEvent("com.activision.callofduty.shooter", now - 16 * 60 * 1000L),
                GameLaunchEvent("com.tencent.ig", now + 1_000L)
            ),
            now
        )
        assertNull(result)
    }
}
