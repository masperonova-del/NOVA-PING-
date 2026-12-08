package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ForegroundGameUsageAccessTest {
    @Test fun ignoresNewerNonGameEventsAndSelectsLatestKnownGameResume() {
        val selected = GameForegroundEventSelector.selectMostRecentlyUsedKnownGame(
            events = listOf(
                GameForegroundEvent("com.activision.callofduty.shooter", 1_000L, true),
                GameForegroundEvent("com.tencent.ig", 2_000L, true),
                GameForegroundEvent("com.novaping.app", 3_000L, true)
            ),
            nowMillis = 3_000L
        )

        assertEquals("com.tencent.ig", selected)
    }

    @Test fun ignoresPausedGameEventsAndUsesMostRecentResume() {
        val selected = GameForegroundEventSelector.selectMostRecentlyUsedKnownGame(
            events = listOf(
                GameForegroundEvent("com.activision.callofduty.shooter", 1_000L, true),
                GameForegroundEvent("com.activision.callofduty.shooter", 2_000L, false),
                GameForegroundEvent("com.tencent.ig", 2_500L, true)
            ),
            nowMillis = 3_000L
        )

        assertEquals("com.tencent.ig", selected)
    }

    @Test fun ignoresEventsOutsideLookbackAndFutureEvents() {
        val selected = GameForegroundEventSelector.selectMostRecentlyUsedKnownGame(
            events = listOf(
                GameForegroundEvent("com.activision.callofduty.shooter", 100L, true),
                GameForegroundEvent("com.tencent.ig", 20_000L, true)
            ),
            nowMillis = 1_000_000L
        )

        assertNull(selected)
    }

    @Test fun returnsNullWhenNoKnownGameWasResumed() {
        val selected = GameForegroundEventSelector.selectMostRecentlyUsedKnownGame(
            events = listOf(
                GameForegroundEvent("com.novaping.app", 1_000L, true),
                GameForegroundEvent("com.activision.callofduty.shooter", 2_000L, false)
            ),
            nowMillis = 2_000L
        )

        assertNull(selected)
    }
}
