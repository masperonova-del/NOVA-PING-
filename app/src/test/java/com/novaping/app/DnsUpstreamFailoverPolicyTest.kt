package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.InetAddress

class DnsUpstreamFailoverPolicyTest {
    @Test
    fun keepsNetworkPrimaryFirstAndPreservesFallbackOrder() {
        val primary = InetAddress.getByName("192.0.2.1")
        val fallbackA = InetAddress.getByName("192.0.2.2")
        val fallbackB = InetAddress.getByName("192.0.2.3")

        assertEquals(
            listOf(primary, fallbackA, fallbackB),
            DnsUpstreamFailoverPolicy.ordered(primary, listOf(fallbackA, fallbackB))
        )
    }

    @Test
    fun usesPrimaryAloneWhenNetworkAdvertisesNoFallback() {
        val primary = InetAddress.getByName("192.0.2.1")

        assertEquals(
            listOf(primary),
            DnsUpstreamFailoverPolicy.ordered(primary, emptyList())
        )
    }

    @Test
    fun removesDuplicateAdvertisedServersWithoutChangingPriority() {
        val primary = InetAddress.getByName("192.0.2.1")
        val fallback = InetAddress.getByName("192.0.2.2")

        assertEquals(
            listOf(primary, fallback),
            DnsUpstreamFailoverPolicy.ordered(primary, listOf(primary, fallback, fallback))
        )
    }
}
