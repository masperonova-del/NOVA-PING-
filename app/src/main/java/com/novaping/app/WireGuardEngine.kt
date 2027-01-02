package com.novaping.app

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Looper
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import java.io.BufferedReader
import java.io.StringReader

/**
 * Minimal backend boundary. It allows lifecycle sequencing to be tested without
 * constructing Android's VPN service or starting a real tunnel.
 */
internal interface WireGuardBackendPort {
    fun getState(tunnel: Tunnel): Tunnel.State
    fun setState(tunnel: Tunnel, state: Tunnel.State, config: Config?): Tunnel.State
}

private class GoBackendPort(private val delegate: GoBackend) : WireGuardBackendPort {
    override fun getState(tunnel: Tunnel): Tunnel.State = delegate.getState(tunnel)

    override fun setState(
        tunnel: Tunnel,
        state: Tunnel.State,
        config: Config?
    ): Tunnel.State = delegate.setState(tunnel, state, config)
}

/**
 * Keeps the failed-UP recovery sequence deterministic and independently testable.
 * The original start exception remains primary; cleanup failures are suppressed.
 */
internal object WireGuardBackendLifecycle {
    fun startWithRollback(
        backend: WireGuardBackendPort,
        tunnel: Tunnel,
        config: Config?,
        onState: (Tunnel.State) -> Unit = {}
    ): Tunnel.State {
        return try {
            backend.setState(tunnel, Tunnel.State.UP, config).also { result ->
                onState(result)
                check(result == Tunnel.State.UP) {
                    "WireGuard n'a pas confirmé l'état actif"
                }
            }
        } catch (error: Exception) {
            try {
                val actualState = backend.getState(tunnel)
                onState(actualState)
                if (WireGuardStartPolicy.shouldAttemptRollback(actualState)) {
                    val rollbackState = backend.setState(tunnel, Tunnel.State.DOWN, null)
                    onState(rollbackState)
                    check(rollbackState == Tunnel.State.DOWN) {
                        "Le backend n'a pas confirmé l'arrêt après l'échec du démarrage"
                    }
                }
            } catch (cleanupError: Exception) {
                error.addSuppressed(cleanupError)
            }
            throw error
        }
    }
}

/**
 * Exclusive WireGuard backend adapter.
 *
 * All start/stop calls must run off the main thread. The supplied configuration
 * is parsed and retained only in memory; callers must never log or persist it.
 */
internal object WireGuardEngine {
    private const val TUNNEL_NAME = "NOVA-PING-WireGuard"
    @Volatile private var currentState: Tunnel.State = Tunnel.State.DOWN
    private var backend: WireGuardBackendPort? = null

    private val tunnel = object : Tunnel {
        override fun getName(): String = TUNNEL_NAME
        override fun onStateChange(newState: Tunnel.State) {
            currentState = newState
        }
    }

    private fun requireWorkerThread() {
        check(Looper.myLooper() != Looper.getMainLooper()) {
            "Les opérations WireGuard synchrones doivent être exécutées depuis un thread de travail"
        }
    }

    fun detectVersion(context: Context): String =
        GoBackend(context.applicationContext).getVersion()

    fun state(): Tunnel.State = currentState

    @Synchronized
    fun start(context: Context, configText: String): Tunnel.State {
        requireWorkerThread()
        val appContext = context.applicationContext
        check(VpnService.prepare(appContext) == null) {
            "Le consentement VPN Android est requis avant le démarrage WireGuard"
        }

        // Validate the complete profile before stopping the currently active HEV tunnel.
        // A malformed or unsuitable profile must not interrupt the user's connection.
        val config = Config.parse(BufferedReader(StringReader(configText)))
        val includedApps = config.getInterface().getIncludedApplications()
        check(WireGuardStartPolicy.isSingleAppAllowlist(includedApps, appContext.packageName)) {
            "La configuration doit cibler une seule application installée et exclure NOVA PING"
        }
        check(config.getPeers().size == 1) {
            "Un seul relais WireGuard est accepté pour ce profil"
        }
        val selectedPackage = includedApps.single()
        try {
            appContext.packageManager.getApplicationInfo(selectedPackage, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            throw IllegalArgumentException("L'application de jeu configurée n'est pas installée")
        }

        // Reconcile the cached callback state with the backend before touching HEV.
        // The backend is authoritative for this process; a failed query must fail closed.
        val activeBackend = backend ?: GoBackendPort(GoBackend(appContext)).also { backend = it }
        val backendState = activeBackend.getState(tunnel)
        currentState = backendState
        check(backendState == Tunnel.State.DOWN) {
            "Le tunnel WireGuard est déjà actif selon le backend"
        }

        // Only a validated profile may request the exclusive HEV -> WireGuard handoff.
        // Never trust a stale SharedPreferences state as proof that HEV released Android's VPN slot.
        val hevStopResult = NovaVpnService.requestStopAndAwait(appContext)
        val connectivity = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val anotherVpnOwnsNetwork = connectivity.allNetworks.any { network ->
            connectivity.getNetworkCapabilities(network)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
        check(WireGuardStartPolicy.canProceedAfterHevStop(hevStopResult?.state, anotherVpnOwnsNetwork)) {
            "Arrêt HEV non confirmé ou un autre VPN reste actif (état : ${hevStopResult?.state ?: "délai dépassé"}). WireGuard reste désactivé."
        }

        return try {
            WireGuardBackendLifecycle.startWithRollback(
                backend = activeBackend,
                tunnel = tunnel,
                config = config,
                onState = { currentState = it }
            )
        } catch (startError: Exception) {
            // Re-query the authoritative backend after rollback. Never infer DOWN from
            // the exception or cached callback state, and fail closed if the query fails.
            val wireGuardDownConfirmed = runCatching {
                activeBackend.getState(tunnel).also { currentState = it } == Tunnel.State.DOWN
            }.getOrDefault(false)
            val anotherVpnStillActive = runCatching {
                connectivity.allNetworks.any { network ->
                    connectivity.getNetworkCapabilities(network)
                        ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
                }
            }.getOrDefault(true)

            val decision = HevRecoveryPolicy.decide(
                HevRecoveryFacts(
                    wireGuardDownConfirmed = wireGuardDownConfirmed,
                    anotherVpnActive = anotherVpnStillActive,
                    hevStopState = hevStopResult?.state,
                    hevWasActive = hevStopResult?.wasActive,
                    originalGamePackage = hevStopResult?.gamePackage,
                    currentGamePackage = NovaVpnService.readSelectedGamePackage(appContext),
                    wireGuardGamePackage = selectedPackage,
                    vpnAuthorizationPresent = VpnService.prepare(appContext) == null
                )
            )

            when (decision) {
                HevRecoveryDecision.RESTORE -> {
                    try {
                        val recoveryState = NovaVpnService.requestStartAndAwait(appContext)
                        if (recoveryState != "ready") {
                            startError.addSuppressed(
                                IllegalStateException(
                                    "Récupération HEV non confirmée (état : ${recoveryState ?: "délai dépassé"})."
                                )
                            )
                        }
                    } catch (recoveryError: Exception) {
                        startError.addSuppressed(recoveryError)
                    }
                }
                HevRecoveryDecision.NO_AUTO_RESTART -> startError.addSuppressed(
                    IllegalStateException("HEV était arrêté avant la transition : aucun redémarrage automatique.")
                )
                HevRecoveryDecision.BLOCKED -> startError.addSuppressed(
                    IllegalStateException("Récupération HEV bloquée : WireGuard DOWN ou slot VPN non confirmé.")
                )
                HevRecoveryDecision.PENDING -> startError.addSuppressed(
                    IllegalStateException("Récupération HEV en attente : consentement, jeu ou état initial non confirmé.")
                )
            }
            throw startError
        }
    }

    @Synchronized
    fun stop(): Tunnel.State {
        requireWorkerThread()
        val activeBackend = backend ?: return Tunnel.State.DOWN
        val actualState = activeBackend.getState(tunnel)
        currentState = actualState
        if (actualState == Tunnel.State.DOWN) return Tunnel.State.DOWN
        return activeBackend.setState(tunnel, Tunnel.State.DOWN, null).also { result ->
            currentState = result
            check(result == Tunnel.State.DOWN) {
                "WireGuard n'a pas confirmé l'arrêt du tunnel"
            }
        }
    }
}

/** Pure allowlist and lifecycle policies, kept separate for unit testing. */
internal object WireGuardStartPolicy {
    fun canProceedAfterHevStop(stopAcknowledgement: String?, anotherVpnActive: Boolean): Boolean =
        stopAcknowledgement == "stopped" && !anotherVpnActive

    fun isSingleAppAllowlist(includedApps: Set<String>, ownPackage: String): Boolean =
        includedApps.size == 1 && includedApps.none { it == ownPackage }

    fun shouldAttemptRollback(state: Tunnel.State): Boolean =
        state != Tunnel.State.DOWN
}
