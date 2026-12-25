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
 * Exclusive WireGuard backend adapter.
 *
 * All start/stop calls must run off the main thread. The supplied configuration
 * is parsed and retained only in memory; callers must never log or persist it.
 */
internal object WireGuardEngine {
    private const val TUNNEL_NAME = "NOVA-PING-WireGuard"
    @Volatile private var currentState: Tunnel.State = Tunnel.State.DOWN
    private var backend: GoBackend? = null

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
        check(currentState != Tunnel.State.UP) { "Le tunnel WireGuard est déjà actif" }
        check(VpnService.prepare(appContext) == null) {
            "Le consentement VPN Android est requis avant le démarrage WireGuard"
        }

        // Validate the complete profile before stopping the currently active HEV tunnel.
        // A malformed or unsuitable profile must not interrupt the user's connection.
        val config = Config.parse(BufferedReader(StringReader(configText)))
        val includedApps = config.getInterface().getIncludedApplications()
        check(WireGuardStartPolicy.isSingleGameAllowlist(includedApps, appContext.packageName)) {
            "La configuration doit cibler une seule application de jeu et exclure NOVA PING"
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

        // Only a validated profile may request the exclusive HEV -> WireGuard handoff.
        // Never trust a stale SharedPreferences state as proof that HEV released Android's VPN slot.
        val hevStopState = NovaVpnService.requestStopAndAwait(appContext)
        val connectivity = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val anotherVpnOwnsNetwork = connectivity.allNetworks.any { network ->
            connectivity.getNetworkCapabilities(network)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
        check(WireGuardStartPolicy.canProceedAfterHevStop(hevStopState, anotherVpnOwnsNetwork)) {
            "Arrêt HEV non confirmé ou un autre VPN reste actif (état : ${hevStopState ?: "délai dépassé"}). WireGuard reste désactivé."
        }

        val activeBackend = backend ?: GoBackend(appContext).also { backend = it }
        return try {
            activeBackend.setState(tunnel, Tunnel.State.UP, config).also { result ->
                check(result == Tunnel.State.UP) { "WireGuard n'a pas confirmé l'état actif" }
            }
        } catch (error: Exception) {
            currentState = Tunnel.State.DOWN
            throw error
        }
    }

    @Synchronized
    fun stop(): Tunnel.State {
        requireWorkerThread()
        val activeBackend = backend ?: return Tunnel.State.DOWN
        if (currentState == Tunnel.State.DOWN) return Tunnel.State.DOWN
        return activeBackend.setState(tunnel, Tunnel.State.DOWN, null)
    }
}

/** Pure allowlist policy, kept separate so the routing boundary can be unit-tested. */
internal object WireGuardStartPolicy {
    fun canProceedAfterHevStop(stopAcknowledgement: String?, anotherVpnActive: Boolean): Boolean =
        stopAcknowledgement == "stopped" && !anotherVpnActive

    fun isSingleGameAllowlist(includedApps: Set<String>, ownPackage: String): Boolean =
        includedApps.size == 1 && includedApps.none { it == ownPackage }
}
