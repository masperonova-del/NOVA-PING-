package com.novaping.app

/**
 * Guards one measured comparison trial against changes to the validated physical
 * underlay. It observes only; it never requests or performs a route change.
 */
class RouteExperimentGuard(
    private val prepared: ComparisonNetworkSnapshot
) {
    private var aborted = false
    private var completed = false
    private var reason: String? = null

    @Synchronized
    fun validate(current: ComparisonNetworkSnapshot?): Boolean {
        if (aborted || completed) return false
        val failure = when {
            current == null -> "Le réseau physique n'est plus identifiable ou validé."
            current.fingerprint != prepared.fingerprint ->
                "Le réseau physique a changé pendant l'expérience."
            current.transport != prepared.transport ->
                "Le type de transport physique a changé pendant l'expérience."
            current.vpnActive != prepared.vpnActive ->
                "L'état du VPN a changé pendant l'expérience."
            current.probeNetworkHandle != prepared.probeNetworkHandle ->
                "Le réseau Android utilisé pour les sondes a changé pendant l'expérience."
            else -> null
        }
        if (failure != null) {
            aborted = true
            reason = failure
            return false
        }
        return true
    }

    @Synchronized
    fun complete(): Boolean {
        if (aborted || completed) return false
        completed = true
        return true
    }

    @Synchronized
    fun abortReason(): String =
        reason ?: "L'expérience n'est plus active ou a déjà été clôturée."

    @Synchronized
    fun isAborted(): Boolean = aborted
}
