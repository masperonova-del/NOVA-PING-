package com.novaping.app

/**
 * Converts the current Android network snapshot and observed transitions into
 * a conservative next action. This policy is advisory: it never changes routes.
 */
enum class AdaptiveAction {
    NO_NETWORK,
    RESTORE_CURRENT_CONNECTIVITY,
    HOLD_DURING_INSTABILITY,
    KEEP_CURRENT_NETWORK,
    VERIFY_NETWORK_BEFORE_SWITCH
}

enum class AdaptiveConfidence { LOW, MODERATE, HIGH }

data class AdaptiveDecision(
    val action: AdaptiveAction,
    val confidence: AdaptiveConfidence,
    val title: String,
    val explanation: String,
    val recentTransitionCount: Int
)

object AdaptiveOptimizationEngine {
    private const val DEFAULT_WINDOW_MS = 5 * 60 * 1000L
    private const val INSTABILITY_TRANSITION_THRESHOLD = 3

    fun decide(
        context: NetworkContext,
        events: List<NetworkStabilityEvent>,
        nowMillis: Long,
        windowMillis: Long = DEFAULT_WINDOW_MS
    ): AdaptiveDecision {
        require(nowMillis >= 0)
        require(windowMillis > 0)

        val recent = events.filter {
            it.timestampMillis <= nowMillis &&
                nowMillis - it.timestampMillis <= windowMillis &&
                it.type in TRANSITION_TYPES
        }
        val transitionCount = recent.size

        if (context.transport == NetworkTransport.NONE || !context.internetAvailable) {
            return decision(
                AdaptiveAction.NO_NETWORK, AdaptiveConfidence.HIGH,
                "Aucun accès réseau confirmé",
                "Aucun accès Internet utilisable n'est confirmé. Rétablis d'abord une connexion ; aucun basculement automatique n'est déclenché.",
                transitionCount
            )
        }

        if (!context.internetValidated) {
            return decision(
                AdaptiveAction.RESTORE_CURRENT_CONNECTIVITY, AdaptiveConfidence.MODERATE,
                "Connexion actuelle à vérifier",
                "Android ne valide pas encore l'accès Internet sur le réseau actif. Vérifie ce lien avant de changer de réseau.",
                transitionCount
            )
        }

        if (context.transport == NetworkTransport.VPN) {
            return decision(
                AdaptiveAction.VERIFY_NETWORK_BEFORE_SWITCH, AdaptiveConfidence.LOW,
                "VPN actif — chemin physique non évalué",
                "Le réseau visible est un VPN. Le transport physique sous-jacent n'est pas suffisamment établi pour recommander un changement.",
                transitionCount
            )
        }

        if (transitionCount >= INSTABILITY_TRANSITION_THRESHOLD) {
            return decision(
                AdaptiveAction.HOLD_DURING_INSTABILITY, AdaptiveConfidence.MODERATE,
                "Instabilité récente — éviter les basculements",
                "$transitionCount transitions réseau ont été observées dans la fenêtre des ${formatWindow(windowMillis)}. Conserve le réseau validé et observe sa stabilisation avant toute décision.",
                transitionCount
            )
        }

        return decision(
            AdaptiveAction.KEEP_CURRENT_NETWORK,
            if (transitionCount == 0) AdaptiveConfidence.MODERATE else AdaptiveConfidence.LOW,
            "Conserver le réseau actuel",
            "Le réseau actif est validé par Android. Aucune preuve suffisante ne justifie un changement. Les mesures HTTPS ne permettent pas de conclure sur le ping d'une partie CODM.",
            transitionCount
        )
    }

    private const val MILLIS_PER_SECOND = 1_000L
    private const val MILLIS_PER_MINUTE = 60 * MILLIS_PER_SECOND

    private fun formatWindow(windowMillis: Long): String = when {
        windowMillis % MILLIS_PER_MINUTE == 0L ->
            "${windowMillis / MILLIS_PER_MINUTE} minutes"
        windowMillis % MILLIS_PER_SECOND == 0L ->
            "${windowMillis / MILLIS_PER_SECOND} secondes"
        else -> "$windowMillis ms"
    }

    private fun decision(
        action: AdaptiveAction,
        confidence: AdaptiveConfidence,
        title: String,
        explanation: String,
        transitionCount: Int
    ) = AdaptiveDecision(action, confidence, title, explanation, transitionCount)

    private val TRANSITION_TYPES = setOf(
        NetworkStabilityEventType.WIFI_CONNECTED,
        NetworkStabilityEventType.WIFI_DISCONNECTED,
        NetworkStabilityEventType.MOBILE_DATA_CONNECTED,
        NetworkStabilityEventType.MOBILE_DATA_DISCONNECTED,
        NetworkStabilityEventType.INTERNET_LOST,
        NetworkStabilityEventType.INTERNET_RESTORED,
        NetworkStabilityEventType.DEFAULT_NETWORK_CHANGED
    )
}
