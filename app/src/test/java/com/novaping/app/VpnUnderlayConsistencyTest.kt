package com.novaping.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnUnderlayConsistencyTest {
    @Test fun acceptsMatchingWifiUnderlay() {
        assertTrue(
            VpnUnderlayConsistency.matches(
                NetworkTransport.WIFI,
                NetworkTransport.WIFI
            )
        )
    }

    @Test fun acceptsMatchingCellularUnderlay() {
        assertTrue(
            VpnUnderlayConsistency.matches(
                NetworkTransport.CELLULAR,
                NetworkTransport.CELLULAR
            )
        )
    }

    @Test fun acceptsMatchingEthernetUnderlay() {
        assertTrue(
            VpnUnderlayConsistency.matches(
                NetworkTransport.ETHERNET,
                NetworkTransport.ETHERNET
            )
        )
    }

    @Test fun rejectsDifferentUnderlayAndPhysicalTransports() {
        assertFalse(
            VpnUnderlayConsistency.matches(
                NetworkTransport.WIFI,
                NetworkTransport.CELLULAR
            )
        )
    }

    @Test fun rejectsMissingUnderlayReport() {
        assertFalse(
            VpnUnderlayConsistency.matches(
                NetworkTransport.WIFI,
                null
            )
        )
    }

    @Test fun rejectsVpnOrUnknownAsPhysicalUnderlayReport() {
        assertFalse(
            VpnUnderlayConsistency.matches(
                NetworkTransport.WIFI,
                NetworkTransport.VPN
            )
        )
        assertFalse(
            VpnUnderlayConsistency.matches(
                NetworkTransport.WIFI,
                NetworkTransport.OTHER
            )
        )
    }
}
