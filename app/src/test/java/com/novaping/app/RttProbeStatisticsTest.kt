package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RttProbeStatisticsTest {
    private fun success(sequence: Int, ms: Long) = RttProbeAttempt(
        sequence = sequence,
        kind = RttMeasurementKind.ICMP_ECHO_RTT,
        startedAtElapsedNanos = sequence * 2_000_000_000L,
        completedAtElapsedNanos = sequence * 2_000_000_000L + ms * 1_000_000L,
        elapsedNanos = ms * 1_000_000L
    )

    private fun timeout(sequence: Int) = RttProbeAttempt(
        sequence = sequence,
        kind = RttMeasurementKind.ICMP_ECHO_RTT,
        startedAtElapsedNanos = sequence * 2_000_000_000L,
        completedAtElapsedNanos = sequence * 2_000_000_000L + 1_000_000_000L,
        elapsedNanos = null,
        failure = RttAttemptFailure.TIMEOUT
    )

    @Test
    fun calculatesMedianP95MinMaxJitterAndLoss() {
        val stats = RttProbeStatistics.from(
            listOf(success(0, 20), success(1, 40), timeout(2), success(3, 60), success(4, 80))
        )
        assertEquals(4, stats.successfulAttempts)
        assertEquals(1, stats.failedAttempts)
        assertEquals(5, stats.totalAttempts)
        assertEquals(20.0, stats.lossPercent, 0.0)
        assertEquals(50L, stats.medianMs)
        assertEquals(80L, stats.p95ObservedMs)
        assertEquals(20L, stats.minMs)
        assertEquals(80L, stats.maxMs)
        assertEquals(20L, stats.jitterMs)
    }

    @Test
    fun allFailedAttemptsHaveHundredPercentLossAndNoLatency() {
        val stats = RttProbeStatistics.from(listOf(timeout(0), timeout(1)))
        assertEquals(100.0, stats.lossPercent, 0.0)
        assertNull(stats.medianMs)
        assertNull(stats.p95ObservedMs)
        assertNull(stats.jitterMs)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsMixedMeasurementKinds() {
        val first = success(0, 30)
        val second = RttProbeAttempt(
            sequence = 1,
            kind = RttMeasurementKind.TCP_CONNECT_TIME,
            startedAtElapsedNanos = 2_000_000_000L,
            completedAtElapsedNanos = 2_030_000_000L,
            elapsedNanos = 30_000_000L
        )
        RttProbeStatistics.from(listOf(first, second))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNonContiguousSequenceNumbers() {
        RttProbeStatistics.from(listOf(success(1, 20)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsElapsedValueThatDoesNotMatchMonotonicTimestamps() {
        RttProbeAttempt(
            sequence = 0,
            kind = RttMeasurementKind.ICMP_ECHO_RTT,
            startedAtElapsedNanos = 10L,
            completedAtElapsedNanos = 30L,
            elapsedNanos = 19L
        )
    }

    @Test
    fun tcpConnectIsExplicitlyNotIcmp() {
        assertEquals(
            RttMeasurementKind.TCP_CONNECT_TIME,
            RttMeasurementKind.valueOf("TCP_CONNECT_TIME")
        )
    }
}
