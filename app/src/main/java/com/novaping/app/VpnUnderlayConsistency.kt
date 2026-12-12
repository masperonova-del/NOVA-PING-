package com.novaping.app

/**
 * Conservative consistency check between the only validated physical network
 * visible to the app and the underlay transport reported by Android's legacy
 * VPN NetworkInfo lookup. A missing or unsupported report is never accepted.
 */
internal object VpnUnderlayConsistency {
    fun matches(
        physicalTransport: NetworkTransport,
        reportedVpnUnderlayTransport: NetworkTransport?
    ): Boolean =
        reportedVpnUnderlayTransport != null &&
            reportedVpnUnderlayTransport in setOf(
                NetworkTransport.WIFI,
                NetworkTransport.CELLULAR,
                NetworkTransport.ETHERNET
            ) &&
            physicalTransport == reportedVpnUnderlayTransport
}
