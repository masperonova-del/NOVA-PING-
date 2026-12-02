package com.novaping.app

/**
 * Readiness gate for a future remote relay.
 *
 * This is deliberately not a connector: it cannot start a tunnel, alter Android
 * routing, or claim that a relay is active. It prevents an unverified endpoint
 * from being promoted to an executable route.
 */
enum class RelayTransportSecurity {
    UNENCRYPTED,
    ENCRYPTED_AND_AUTHENTICATED
}

data class RelayCandidate(
    val id: String,
    val host: String,
    val port: Int,
    val transportSecurity: RelayTransportSecurity,
    val udpSupported: Boolean,
    val serverIdentityVerified: Boolean,
    val healthCheckPassed: Boolean
)

data class RelayActivationContext(
    val userApproved: Boolean,
    val vpnConsentPresent: Boolean,
    val physicalNetworkFingerprint: String,
    val comparisonNetworkFingerprint: String
)

enum class RelayGateAction {
    COLLECT_CONFIGURATION,
    REJECT_INSECURE_CANDIDATE,
    VERIFY_SERVER_IDENTITY,
    RUN_HEALTH_CHECK,
    REQUEST_USER_APPROVAL,
    HOLD_NETWORK_CHANGED,
    READY_FOR_SEPARATE_TUNNEL_IMPLEMENTATION
}

data class RelayGateDecision(
    val action: RelayGateAction,
    val canStartTunnel: Boolean,
    val explanation: String
)

object RelayActivationGate {
    fun evaluate(
        candidate: RelayCandidate?,
        context: RelayActivationContext
    ): RelayGateDecision {
        if (candidate == null ||
            candidate.id.isBlank() ||
            candidate.host.isBlank() ||
            candidate.host.any { it.isWhitespace() } ||
            candidate.host.contains("://") ||
            candidate.host.contains("/") ||
            candidate.port !in 1..65_535
        ) {
            return decision(
                RelayGateAction.COLLECT_CONFIGURATION,
                "Configuration du relais incomplète ou invalide."
            )
        }

        if (candidate.transportSecurity != RelayTransportSecurity.ENCRYPTED_AND_AUTHENTICATED) {
            return decision(
                RelayGateAction.REJECT_INSECURE_CANDIDATE,
                "Un relais distant non chiffré et non authentifié est interdit. Les identifiants SOCKS5 ne doivent jamais être envoyés en clair sur Internet."
            )
        }

        if (!candidate.serverIdentityVerified) {
            return decision(
                RelayGateAction.VERIFY_SERVER_IDENTITY,
                "L'identité cryptographique du serveur doit être vérifiée avant toute connexion."
            )
        }

        if (!candidate.udpSupported) {
            return decision(
                RelayGateAction.REJECT_INSECURE_CANDIDATE,
                "Le relais ne déclare pas la prise en charge UDP, indispensable pour le périmètre de test gaming."
            )
        }

        if (!candidate.healthCheckPassed) {
            return decision(
                RelayGateAction.RUN_HEALTH_CHECK,
                "Le relais doit réussir un contrôle de disponibilité indépendant avant d'être proposé."
            )
        }

        if (context.physicalNetworkFingerprint.isBlank() ||
            context.comparisonNetworkFingerprint.isBlank() ||
            context.physicalNetworkFingerprint != context.comparisonNetworkFingerprint
        ) {
            return decision(
                RelayGateAction.HOLD_NETWORK_CHANGED,
                "Le réseau physique ne correspond plus à celui des mesures. Les preuves précédentes sont invalidées."
            )
        }

        if (!context.vpnConsentPresent) {
            return decision(
                RelayGateAction.REQUEST_USER_APPROVAL,
                "Le consentement VPN Android est requis avant tout démarrage."
            )
        }

        if (!context.userApproved) {
            return decision(
                RelayGateAction.REQUEST_USER_APPROVAL,
                "Une validation explicite de l'utilisateur est requise."
            )
        }

        return RelayGateDecision(
            RelayGateAction.READY_FOR_SEPARATE_TUNNEL_IMPLEMENTATION,
            false,
            "Configuration et prérequis validés. Le connecteur de tunnel distant n'est pas encore implémenté ; aucun routage ne peut démarrer."
        )
    }

    private fun decision(action: RelayGateAction, explanation: String) =
        RelayGateDecision(action, false, explanation)
}
