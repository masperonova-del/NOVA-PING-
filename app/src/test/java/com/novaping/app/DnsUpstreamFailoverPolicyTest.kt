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
        assertEquals(listOf(fallback, primary), policy.ordered())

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
}
