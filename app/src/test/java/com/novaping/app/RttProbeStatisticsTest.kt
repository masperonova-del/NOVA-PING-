package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RttProbeStatisticsTest {
    private fun success(sequence: Int, ms: Long) = successNanos(sequence, ms * 1_000_000L)

    private fun successNanos(sequence: Int, nanos: Long) = RttProbeAttempt(
        sequence = sequence,
        kind = RttMeasurementKind.ICMP_ECHO_RTT,
        startedAtElapsedNanos = sequence * 2_000_000_000L,
        completedAtElapsedNanos = sequence * 2_000_000_000L + nanos,
        elapsedNanos = nanos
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
        assertEquals(50_000_000L, stats.medianNanos)
        assertEquals(80_000_000L, stats.p95ObservedNanos)
        assertEquals(20_000_000L, stats.minNanos)
        assertEquals(80_000_000L, stats.maxNanos)
        assertEquals(20_000_000L, stats.jitterNanos)
        assertEquals(50.0, stats.medianMs!!, 0.0)
    }

    @Test
    fun preservesSubMillisecondPrecision() {
        val stats = RttProbeStatistics.from(
            listOf(successNanos(0, 250_000L), successNanos(1, 750_000L))
        )
        assertEquals(500_000L, stats.medianNanos)
        assertEquals(250_000L, stats.minNanos)
        assertEquals(750_000L, stats.maxNanos)
        assertEquals(0.5, stats.medianMs!!, 0.0)
    }

    @Test
    fun allFailedAttemptsHaveHundredPercentLossAndNoLatency() {
        val stats = RttProbeStatistics.from(listOf(timeout(0), timeout(1)))
        assertEquals(100.0, stats.lossPercent, 0.0)
        assertNull(stats.medianNanos)
        assertNull(stats.p95ObservedNanos)
        assertNull(stats.jitterNanos)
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
