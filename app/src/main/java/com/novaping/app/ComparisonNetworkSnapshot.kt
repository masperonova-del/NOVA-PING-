package com.novaping.app

import android.net.Network

/**
 * Immutable snapshot of the physical underlay and Android network used by a
 * route-comparison probe. This is evidence context only: it does not select,
 * bind, or change a network.
 */
data class ComparisonNetworkSnapshot(
    val transport: NetworkTransport,
    val fingerprint: String,
    val vpnActive: Boolean,
    /** Android network used for the actual probe sockets (VPN network for candidate runs). */
    val probeNetworkHandle: Long = 0L,
    val probeNetwork: Network? = null
)
