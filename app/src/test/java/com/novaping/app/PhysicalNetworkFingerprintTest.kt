package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhysicalNetworkFingerprintTest {
    @Test
    fun sameSavedWifiKeepsIdentityAcrossAndroidReconnectHandles() {
        val beforeReconnect = PhysicalNetworkFingerprint.wifi(
            ssid = "\"Home-WiFi\"",
            networkId = 7,
            bssid = "10:20:30:40:50:60"
        )
        // A mesh/extender may reconnect through another radio/BSSID while Android
        // retains the same saved Wi-Fi configuration on the device.
        val afterReconnect = PhysicalNetworkFingerprint.wifi(
            ssid = "Home-WiFi",
            networkId = 7,
            bssid = "10:20:30:40:50:61"
        )

        assertEquals(beforeReconnect, afterReconnect)
        assertTrue(beforeReconnect!!.startsWith("WIFI:"))
    }

    @Test
    fun differentSavedWifiConfigurationsDoNotShareAnIdentityJustBecauseSsidMatches() {
        val first = PhysicalNetworkFingerprint.wifi("Home-WiFi", 7, "10:20:30:40:50:60")
        val second = PhysicalNetworkFingerprint.wifi("Home-WiFi", 8, "10:20:30:40:50:60")

        assertNotEquals(first, second)
    }

    @Test
    fun bssidProvidesStableFallbackWhenSavedNetworkIdIsUnavailable() {
        val first = PhysicalNetworkFingerprint.wifi("Home-WiFi", -1, "10:20:30:40:50:60")
        val afterReconnect = PhysicalNetworkFingerprint.wifi("Home-WiFi", -1, "10:20:30:40:50:60")

        assertEquals(first, afterReconnect)
    }

    @Test
    fun redactedWifiIdentityIsUnknownInsteadOfUsingTransientConnectionHandle() {
        assertNull(PhysicalNetworkFingerprint.wifi("<unknown ssid>", -1, "02:00:00:00:00:00"))
        assertNull(PhysicalNetworkFingerprint.wifi(null, -1, null))
    }

    @Test
    fun redactedWifiCanUseConnectionScopedIdentityForCurrentSession() {
        val first = PhysicalNetworkFingerprint.wifiSession(123456L)
        val sameConnection = PhysicalNetworkFingerprint.wifiSession(123456L)
        val afterReconnect = PhysicalNetworkFingerprint.wifiSession(654321L)

        assertEquals(first, sameConnection)
        assertNotEquals(first, afterReconnect)
        assertTrue(first!!.startsWith("WIFI_SESSION:"))
    }

    @Test
    fun invalidNetworkHandleCannotProduceSessionIdentity() {
        assertNull(PhysicalNetworkFingerprint.wifiSession(0L))
        assertNull(PhysicalNetworkFingerprint.wifiSession(-1L))
    }

    @Test
    fun fingerprintDoesNotExposeRawSsidOrBssid() {
        val fingerprint = PhysicalNetworkFingerprint.wifi(
            "Private-Network-Name",
            12,
            "10:20:30:40:50:60"
        )!!

        assertEquals(false, fingerprint.contains("Private-Network-Name"))
        assertEquals(false, fingerprint.contains("10:20:30:40:50:60"))
    }
}
