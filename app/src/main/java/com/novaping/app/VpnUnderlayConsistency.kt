package com.novaping.app

/**
 * Android does not expose a public API for reading a third-party VPN's configured
 * underlyingNetworks. A single validated, non-VPN Internet network is therefore
 * the only physical-network candidate we can safely associate with the VPN.
 * Multiple candidates or no candidate must remain inconclusive.
 */
internal object VpnUnderlayConsistency {
    fun hasSingleValidatedPhysicalNetwork(candidateCount: Int): Boolean =
        candidateCount == 1
}
