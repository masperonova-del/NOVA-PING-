package com.novaping.app

/**
 * Interprets Android Wi-Fi radio metadata. These values describe the local
 * wireless link only; they are not Internet throughput or game-server RTT.
 */
enum class WifiRadioQuality {
    NO_DATA, EXCELLENT, GOOD, FAIR, WEAK
}

enum class WifiRadioBand(val label: String) {
    UNKNOWN("inconnue"),
    GHZ_2_4("2,4 GHz"),
    GHZ_5("5 GHz"),
    GHZ_6("6 GHz")
}

data class WifiRadioSnapshot(
    val rssiDbm: Int?,
    val linkSpeedMbps: Int?,
    val frequencyMhz: Int?,
    val band: WifiRadioBand,
    val quality: WifiRadioQuality,
    val recommendation: String
) {
    fun summary(): String {
        val signal = when (quality) {
            WifiRadioQuality.NO_DATA -> "indisponible"
            WifiRadioQuality.EXCELLENT -> "excellent"
            WifiRadioQuality.GOOD -> "bon"
            WifiRadioQuality.FAIR -> "moyen"
            WifiRadioQuality.WEAK -> "faible"
        }
        return buildString {
            append("Signal Wi-Fi : ").append(signal)
            rssiDbm?.let { append(" (").append(it).append(" dBm)") }
            append("\nBande : ").append(band.label)
            linkSpeedMbps?.let { append("\nLiaison radio annoncée : ").append(it).append(" Mbit/s") }
            if (recommendation.isNotBlank()) append("\nConseil : ").append(recommendation)
            append("\nIndicateurs radio locaux ; ni ping CODM ni débit Internet mesuré.")
        }
    }
}

object WifiRadioIntelligence {
    fun evaluate(rssiDbm: Int?, linkSpeedMbps: Int?, frequencyMhz: Int?): WifiRadioSnapshot {
        val validRssi = rssiDbm?.takeIf { it in -127..0 }
        val validSpeed = linkSpeedMbps?.takeIf { it > 0 }
        val validFrequency = frequencyMhz?.takeIf { it in 2_000..8_000 }

        val quality = when {
            validRssi == null -> WifiRadioQuality.NO_DATA
            validRssi >= -55 -> WifiRadioQuality.EXCELLENT
            validRssi >= -67 -> WifiRadioQuality.GOOD
            validRssi >= -75 -> WifiRadioQuality.FAIR
            else -> WifiRadioQuality.WEAK
        }
        val band = when {
            validFrequency == null -> WifiRadioBand.UNKNOWN
            validFrequency in 2_400..2_500 -> WifiRadioBand.GHZ_2_4
            validFrequency in 4_900..5_900 -> WifiRadioBand.GHZ_5
            validFrequency in 5_925..7_125 -> WifiRadioBand.GHZ_6
            else -> WifiRadioBand.UNKNOWN
        }
        val recommendation = when (quality) {
            WifiRadioQuality.NO_DATA -> "Android ne fournit pas de niveau de signal exploitable."
            WifiRadioQuality.WEAK -> "Rapproche-toi du point d'accès et vérifie les obstacles ou le répéteur."
            WifiRadioQuality.FAIR -> "Si possible, teste plus près du point d'accès et compare plusieurs parties."
            WifiRadioQuality.GOOD, WifiRadioQuality.EXCELLENT -> "Le signal radio paraît correct ; la latence peut encore venir du routeur ou du réseau opérateur."
        }

        return WifiRadioSnapshot(
            rssiDbm = validRssi,
            linkSpeedMbps = validSpeed,
            frequencyMhz = validFrequency,
            band = band,
            quality = quality,
            recommendation = recommendation
        )
    }
}
