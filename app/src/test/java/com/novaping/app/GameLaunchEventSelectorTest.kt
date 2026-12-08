package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GameForegroundEventSelectorTest {
    @Test fun selectsMostRecentlyResumedRecognizedGame() {
        val now = 1_000_000L
        val result = GameForegroundEventSelector.selectMostRecentlyUsedKnownGame(
            listOf(
                GameForegroundEvent("com.activision.callofduty.shooter", now - 60_000L, true),
                GameForegroundEvent("com.tencent.ig", now - 10_000L, true)
            ),
            now
        )
        assertEquals("com.tencent.ig", result)
    }

    @Test fun ignoresNewerNonGameAppAndKeepsMostRecentlyUsedKnownGame() {
        val now = 1_000_000L
        val result = GameForegroundEventSelector.selectMostRecentlyUsedKnownGame(
            listOf(
                GameForegroundEvent("com.tencent.ig", now - 20_000L, true),
                GameForegroundEvent("com.example.browser", now - 1_000L, true)
            ),
            now
        )
        assertEquals("com.tencent.ig", result)
    }

    @Test fun pausedEventDoesNotEraseTheRecentGameResumeEvent() {
        val now = 1_000_000L
        val result = GameForegroundEventSelector.selectMostRecentlyUsedKnownGame(
            listOf(
                GameForegroundEvent("com.activision.callofduty.shooter", now - 2_000L, true),
                GameForegroundEvent("com.activision.callofduty.shooter", now - 1_000L, false)
            ),
            now
        )
        assertEquals("com.activision.callofduty.shooter", result)
    }

    @Test fun ignoresStaleAndFutureEvents() {
        val now = 1_000_000L
        val result = GameForegroundEventSelector.selectMostRecentlyUsedKnownGame(
            listOf(
                GameForegroundEvent("com.activision.callofduty.shooter", now - 16 * 60 * 1000L, true),
                GameForegroundEvent("com.tencent.ig", now + 1_000L, true)
            ),
            now
        )
        assertNull(result)
    }
}
