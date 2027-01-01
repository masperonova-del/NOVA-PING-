package com.novaping.app

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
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

    @Test(timeout = 15_000)
    fun concurrentRegistrationsAreNotLostAcrossRepeatedDrains() {
        val tracker = StopRequestTracker()
        val workerCount = 8
        val requestsPerWorker = 250
        val ready = CountDownLatch(workerCount)
        val start = CountDownLatch(1)
        val finished = CountDownLatch(workerCount)
        val acknowledged = ConcurrentHashMap.newKeySet<String>()

        val drainer = Thread {
            while (finished.count > 0L) {
                tracker.drain().forEach { acknowledged.add(it) }
                Thread.yield()
            }
            tracker.drain().forEach { acknowledged.add(it) }
        }
        drainer.start()

        val workers = (0 until workerCount).map { worker ->
            Thread {
                ready.countDown()
                start.await()
                repeat(requestsPerWorker) { request ->
                    tracker.register("worker-$worker-request-$request")
                }
                finished.countDown()
            }.also { it.start() }
        }

        ready.await()
        start.countDown()
        workers.forEach { it.join() }
        drainer.join()

        assertEquals(workerCount * requestsPerWorker, acknowledged.size)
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
