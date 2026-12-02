package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.InetAddress

class DnsUpstreamFailoverPolicyTest {
    @Test
    fun keepsNetworkPrimaryFirstWithoutLatencyEvidence() {
        val primary = InetAddress.getByName("192.0.2.1")
        val fallback = InetAddress.getByName("192.0.2.2")
        val policy = DnsUpstreamFailoverPolicy(primary, listOf(fallback))

        assertEquals(listOf(primary, fallback), policy.ordered())
    }

    @Test
    fun prefersRepeatedlyFasterAdvertisedFallbackOnlyAfterEnoughEvidence() {
        val primary = InetAddress.getByName("192.0.2.1")
        val fallback = InetAddress.getByName("192.0.2.2")
        val policy = DnsUpstreamFailoverPolicy(primary, listOf(fallback))

        repeat(3) {
            policy.recordSuccess(primary, 100)
            policy.recordSuccess(fallback, 50)
        }

        assertEquals(listOf(fallback, primary), policy.ordered())
    }

    @Test
    fun keepsPrimaryWhenFallbackImprovementIsBelowHysteresisThreshold() {
        val primary = InetAddress.getByName("192.0.2.1")
        val fallback = InetAddress.getByName("192.0.2.2")
        val policy = DnsUpstreamFailoverPolicy(primary, listOf(fallback))

        repeat(3) {
            policy.recordSuccess(primary, 100)
            policy.recordSuccess(fallback, 90)
        }

        assertEquals(listOf(primary, fallback), policy.ordered())
    }

    @Test
    fun temporarilySkipsAnUpstreamAfterRepeatedFailures() {
        val primary = InetAddress.getByName("192.0.2.1")
        val fallback = InetAddress.getByName("192.0.2.2")
        var now = 1_000L
        val policy = DnsUpstreamFailoverPolicy(primary, listOf(fallback)) { now }

        policy.recordFailure(primary)
        policy.recordFailure(primary)
        assertEquals(listOf(fallback), policy.ordered())

        now += 15_001L
        assertEquals(listOf(primary, fallback), policy.ordered())
    }


    @Test
    fun samplesAdvertisedFallbackPeriodicallyWithoutDuplicatingDnsQueries() {
        val primary = InetAddress.getByName("192.0.2.1")
        val fallback = InetAddress.getByName("192.0.2.2")
        val policy = DnsUpstreamFailoverPolicy(primary, listOf(fallback))

        repeat(9) {
            assertEquals(listOf(primary, fallback), policy.ordered())
        }
        assertEquals(listOf(fallback, primary), policy.ordered())
    }

    @Test
    fun deduplicatesAdvertisedServersAndUsesPrimaryAloneWhenNoFallbackExists() {
        val primary = InetAddress.getByName("192.0.2.1")
        val fallback = InetAddress.getByName("192.0.2.2")
        val deduplicated = DnsUpstreamFailoverPolicy(primary, listOf(primary, fallback, fallback))
        val primaryOnly = DnsUpstreamFailoverPolicy(primary, emptyList())

        assertEquals(listOf(primary, fallback), deduplicated.ordered())
        assertEquals(listOf(primary), primaryOnly.ordered())
    }

    @Test
    fun probesOnlyEarliestRecoveringUpstreamWhenAllServersAreCoolingDown() {
        val primary = InetAddress.getByName("192.0.2.1")
        val fallback = InetAddress.getByName("192.0.2.2")
        var now = 1_000L
        val policy = DnsUpstreamFailoverPolicy(primary, listOf(fallback)) { now }

        repeat(2) {
            policy.recordFailure(primary)
            policy.recordFailure(fallback)
        }
        assertEquals(listOf(primary), policy.ordered())

        // The probe fails again: primary receives the longer cooldown.
        policy.recordFailure(primary)
        now += 15_001L
        assertEquals(listOf(fallback), policy.ordered())
    }

    @Test
    fun successfulDnsResponseClearsFailureCooldown() {
        val primary = InetAddress.getByName("192.0.2.1")
        val fallback = InetAddress.getByName("192.0.2.2")
        var now = 1_000L
        val policy = DnsUpstreamFailoverPolicy(primary, listOf(fallback)) { now }

        repeat(2) { policy.recordFailure(primary) }
        assertEquals(listOf(fallback), policy.ordered())

        now += 15_001L
        assertEquals(listOf(primary, fallback), policy.ordered())
        policy.recordSuccess(primary, 25)
        assertEquals(listOf(primary, fallback), policy.ordered())
    }

    @Test
    fun diagnosticsExposeAggregateHealthWithoutResolverAddresses() {
        val primary = InetAddress.getByName("192.0.2.53")
        val fallback = InetAddress.getByName("192.0.2.54")
        var now = 10_000L
        val policy = DnsUpstreamFailoverPolicy(primary, listOf(fallback)) { now }

        policy.recordSuccess(primary, 42)
        policy.recordSuccess(fallback, 21)
        policy.recordFailure(fallback)

        val snapshot = policy.diagnosticsSnapshot()
        assertEquals("Primaire", snapshot[0].label)
        assertEquals(42L, snapshot[0].ewmaMillis)
        assertEquals(1, snapshot[0].successfulSamples)
        assertEquals("Secours 1", snapshot[1].label)
        assertEquals(21L, snapshot[1].ewmaMillis)
        assertEquals(1, snapshot[1].consecutiveFailures)
        assertEquals(0L, snapshot[1].cooldownRemainingMillis)
        assertEquals(false, snapshot.toString().contains("192.0.2.53"))
        assertEquals(false, snapshot.toString().contains("192.0.2.54"))
    }

    @Test
    fun diagnosticsReportRemainingCooldownWithoutExposingServerAddress() {
        val primary = InetAddress.getByName("192.0.2.1")
        var now = 5_000L
        val policy = DnsUpstreamFailoverPolicy(primary, emptyList()) { now }

        repeat(2) { policy.recordFailure(primary) }
        val snapshot = policy.diagnosticsSnapshot()

        assertEquals(15_000L, snapshot.single().cooldownRemainingMillis)
        now += 5_000L
        assertEquals(10_000L, policy.diagnosticsSnapshot().single().cooldownRemainingMillis)
    }

    @Test
    fun cooldownUsesElapsedMonotonicTimeAndExpiresAtItsDeadline() {
        val primary = InetAddress.getByName("192.0.2.1")
        val fallback = InetAddress.getByName("192.0.2.2")
        var elapsedMillis = 50_000L
        val policy = DnsUpstreamFailoverPolicy(primary, listOf(fallback)) { elapsedMillis }

        repeat(2) { policy.recordFailure(primary) }
        assertEquals(15_000L, policy.diagnosticsSnapshot()[0].cooldownRemainingMillis)
        assertEquals(listOf(fallback), policy.ordered())

        elapsedMillis += 14_999L
        assertEquals(1L, policy.diagnosticsSnapshot()[0].cooldownRemainingMillis)
        assertEquals(listOf(fallback), policy.ordered())

        elapsedMillis += 1L
        assertEquals(0L, policy.diagnosticsSnapshot()[0].cooldownRemainingMillis)
        assertEquals(listOf(primary, fallback), policy.ordered())
    }


    @Test
    fun escalatesCooldownAfterThirdConsecutiveFailure() {
        val primary = InetAddress.getByName("192.0.2.1")
        var elapsedMillis = 1_000L
        val policy = DnsUpstreamFailoverPolicy(primary, emptyList()) { elapsedMillis }

        repeat(2) { policy.recordFailure(primary) }
        assertEquals(15_000L, policy.diagnosticsSnapshot().single().cooldownRemainingMillis)

        elapsedMillis += 1_000L
        policy.recordFailure(primary)
        assertEquals(60_000L, policy.diagnosticsSnapshot().single().cooldownRemainingMillis)

        elapsedMillis += 59_999L
        assertEquals(1L, policy.diagnosticsSnapshot().single().cooldownRemainingMillis)
        elapsedMillis += 1L
        assertEquals(0L, policy.diagnosticsSnapshot().single().cooldownRemainingMillis)
    }

    @Test
    fun successfulResponseImmediatelyClearsAnActiveCooldown() {
        val primary = InetAddress.getByName("192.0.2.1")
        val fallback = InetAddress.getByName("192.0.2.2")
        var elapsedMillis = 5_000L
        val policy = DnsUpstreamFailoverPolicy(primary, listOf(fallback)) { elapsedMillis }

        repeat(2) { policy.recordFailure(primary) }
        assertEquals(15_000L, policy.diagnosticsSnapshot()[0].cooldownRemainingMillis)
        assertEquals(listOf(fallback), policy.ordered())

        policy.recordSuccess(primary, 35L)

        assertEquals(0L, policy.diagnosticsSnapshot()[0].cooldownRemainingMillis)
        assertEquals(0, policy.diagnosticsSnapshot()[0].consecutiveFailures)
        assertEquals(listOf(primary, fallback), policy.ordered())
    }

}
