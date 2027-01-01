package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StopRequestTrackerTest {
    @Test
    fun drainsEveryDistinctPendingRequestExactlyOnce() {
        val tracker = StopRequestTracker()
        tracker.register("request-a")
        tracker.register("request-b")
        tracker.register("request-a")

        assertEquals(listOf("request-a", "request-b"), tracker.drain())
        assertTrue(tracker.drain().isEmpty())
    }

    @Test
    fun ignoresMissingOrBlankRequestIds() {
        val tracker = StopRequestTracker()
        tracker.register(null)
        tracker.register("")
        tracker.register("   ")

        assertTrue(tracker.drain().isEmpty())
    }

    @Test
    fun acceptsRequestsRegisteredAfterPreviousDrain() {
        val tracker = StopRequestTracker()
        tracker.register("request-a")
        assertEquals(listOf("request-a"), tracker.drain())

        tracker.register("request-b")
        assertEquals(listOf("request-b"), tracker.drain())
    }
}
