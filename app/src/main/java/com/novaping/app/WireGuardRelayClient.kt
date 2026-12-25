package com.novaping.app

import android.content.Context
import com.wireguard.android.backend.Tunnel

/**
 * Public relay parameters. This model deliberately has no client private-key
 * field; the device identity store injects that key only while building the
 * transient WireGuard configuration.
 */
internal data class WireGuardRelayProfile(
    val interfaceAddressesCidr: List<String>,
    val dnsServers: List<String>,
    val peerPublicKey: String,
    val endpointHost: String,
    val endpointPort: Int,
    val selectedGamePackage: String,
    val persistentKeepaliveSeconds: Int = 25
)

/**
 * App-facing boundary for a NOVA-managed relay connection.
 *
 * Calls are synchronous and must be dispatched from a worker thread. Android
 * VPN consent must already have been granted before connect() is called.
 */
internal object WireGuardRelayClient {
    fun clientPublicKey(context: Context): String =
        WireGuardClientIdentityStore.publicKey(context)

    fun connect(context: Context, profile: WireGuardRelayProfile): Tunnel.State {
        // The config contains the private key only in memory. Never log or persist it.
        val transientConfig = WireGuardClientIdentityStore.buildConfig(context, profile)
        return WireGuardEngine.start(context.applicationContext, transientConfig)
    }

    fun disconnect(): Tunnel.State = WireGuardEngine.stop()

    fun state(): Tunnel.State = WireGuardEngine.state()

    fun deleteClientIdentity(context: Context) {
        check(WireGuardEngine.state() != Tunnel.State.UP) {
            "Arrête le tunnel WireGuard avant de supprimer l'identité"
        }
        WireGuardClientIdentityStore.deleteIdentity(context)
    }
}
