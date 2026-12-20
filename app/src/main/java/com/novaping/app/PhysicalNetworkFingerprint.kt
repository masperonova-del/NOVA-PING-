package com.novaping.app

import java.security.MessageDigest

/**
 * Builds a stable, local-only identity for a saved Wi-Fi network.
 *
 * Android Network handles identify a live connection instance and can change
 * after a brief disconnect/reconnect. WifiInfo.networkId identifies the saved
 * network configuration on this device and normally survives that transition.
 * BSSID is a fallback when Android does not expose a saved network ID.
 *
 * Raw SSID/BSSID values are never returned or persisted; only a SHA-256 digest
 * is used as the comparison fingerprint. If Android redacts all stable fields,
 * wifiSession() provides a connection-scoped fallback that intentionally changes
 * after reconnect; it is never treated as a durable Wi-Fi identity.
 */
internal object PhysicalNetworkFingerprint {
    private val macAddressPattern = Regex("(?i)^(?:[0-9a-f]{2}:){5}[0-9a-f]{2}$")

    fun wifi(ssid: String?, networkId: Int, bssid: String?): String? {
        val normalizedSsid = normalizeSsid(ssid)
        val normalizedBssid = normalizeBssid(bssid)

        val identity = when {
            normalizedSsid != null && networkId >= 0 ->
                "wifi|ssid=$normalizedSsid|savedNetworkId=$networkId"
            normalizedSsid != null && normalizedBssid != null ->
                "wifi|ssid=$normalizedSsid|bssid=$normalizedBssid"
            normalizedBssid != null ->
                "wifi|bssid=$normalizedBssid"
            else -> return null
        }

        val digest = MessageDigest.getInstance("SHA-256")
            .digest(identity.toByteArray(Charsets.UTF_8))
        val hex = buildString(digest.size * 2) {
            digest.forEach { byte ->
                append("%02x".format(byte.toInt() and 0xff))
            }
        }
        return "WIFI:$hex"
    }

    /**
     * Last-resort identity for the currently live Wi-Fi connection.
     * A Network handle is transient by design: reconnecting yields a new
     * fingerprint and therefore requires a fresh comparison series.
     */
    fun wifiSession(networkHandle: Long): String? {
        if (networkHandle <= 0L) return null
        val identity = "wifi-session|networkHandle=$networkHandle"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(identity.toByteArray(Charsets.UTF_8))
        val hex = buildString(digest.size * 2) {
            digest.forEach { byte ->
                append("%02x".format(byte.toInt() and 0xff))
            }
        }
        return "WIFI_SESSION:$hex"
    }

    private fun normalizeSsid(raw: String?): String? {
        val value = raw?.trim()?.removeSurrounding("\"")?.trim()
            ?: return null
        if (value.isBlank() ||
            value.equals("<unknown ssid>", ignoreCase = true) ||
            value.equals("unknown ssid", ignoreCase = true)
        ) return null
        return value
    }

    private fun normalizeBssid(raw: String?): String? {
        val value = raw?.trim()?.lowercase() ?: return null
        if (!macAddressPattern.matches(value) ||
            value == "02:00:00:00:00:00" ||
            value == "00:00:00:00:00:00"
        ) return null
        return value
    }
}
