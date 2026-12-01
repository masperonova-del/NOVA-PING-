package com.novaping.app

/**
 * Describes how Android exposed the physical path at capture time.
 * A third-party VPN's configured underlay is not publicly readable on Android,
 * so one visible physical network is an inference, never a confirmed binding.
 */
enum class NetworkProvenanceLevel {
    OBSERVED_ACTIVE_NETWORK,
    INFERRED_SINGLE_VISIBLE_UNDERLAY,
    UNKNOWN
}

data class NetworkProvenanceAssessment(
    val level: NetworkProvenanceLevel,
    val explanation: String
) {
    val isUsableForComparison: Boolean
        get() = level != NetworkProvenanceLevel.UNKNOWN

    companion object {
        fun unknown(reason: String) = NetworkProvenanceAssessment(
            NetworkProvenanceLevel.UNKNOWN,
            reason
        )
    }
}

object NetworkProvenance {
    fun assess(
        vpnActive: Boolean,
        activeNetworkValidated: Boolean,
        validatedPhysicalCandidateCount: Int
    ): NetworkProvenanceAssessment {
        if (!vpnActive) {
            return if (activeNetworkValidated) {
                NetworkProvenanceAssessment(
                    NetworkProvenanceLevel.OBSERVED_ACTIVE_NETWORK,
                    "Réseau actif directement observé et validé par Android."
                )
            } else {
                NetworkProvenanceAssessment.unknown(
                    "Le réseau actif direct n'est pas validé par Android."
                )
            }
        }

        return when (validatedPhysicalCandidateCount) {
            1 -> NetworkProvenanceAssessment(
                NetworkProvenanceLevel.INFERRED_SINGLE_VISIBLE_UNDERLAY,
                "Un seul réseau physique validé est visible ; il constitue un candidat d'underlay, sans confirmation de liaison par Android."
            )
            0 -> NetworkProvenanceAssessment.unknown(
                "Aucun réseau physique validé visible sous le VPN."
            )
            else -> NetworkProvenanceAssessment.unknown(
                "Plusieurs réseaux physiques validés sont visibles ; l'underlay est ambigu."
            )
        }
    }
}
