package com.novaping.app

import java.net.InetAddress

/**
 * Preserves the network-provided DNS server as primary and tries other
 * advertised servers only when the current upstream fails.
 */
internal object DnsUpstreamFailoverPolicy {
    fun ordered(primary: InetAddress, advertisedFallbacks: List<InetAddress>): List<InetAddress> =
        (listOf(primary) + advertisedFallbacks).distinct()
}
