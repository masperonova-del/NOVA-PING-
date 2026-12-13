package com.novaping.app

/**
 * Conservative gate for comparing an externally managed VPN path.
 *
 * Android confirms the active VPN transport, but the public SDK does not expose
 * a provider-verified VPN underlay identity. A single validated physical network
 * is therefore used only as an inferred reference for experiment consistency.
 */
internal object VpnCandidateEligibility {
    fun isReady(
        vpnTransportActive: Boolean,
        ownNovaTunnelActive: Boolean,
        hasUniqueValidatedPhysicalNetwork: Boolean
    ): Boolean =
        vpnTransportActive &&
            !ownNovaTunnelActive &&
            hasUniqueValidatedPhysicalNetwork
}
