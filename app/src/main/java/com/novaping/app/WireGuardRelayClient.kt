package com.novaping.app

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
 * Small app-facing boundary for a NOVA-managed relay connection.
 *
 * Calls are synchronous and must be dispatched from a worker thread. Android
 * VPN consent must already have been granted before connect() is called.
 */
internal object WireGuardRelayClient {
    fun clientPublicKey(context: Context): String =
        WireGuardClientIdentityStore.publicKey(context)

    fun connect(context: Context, profile: WireGuardRelayProfile): com.wireguard.android.backend.Tunnel.State {
        val transientConfig = WireGuardClientIdentityStore.buildConfig(context, profile)
        return try {
            WireGuardEngine.start(context.applicationContext, transientConfig)
        } finally {
            // Kotlin strings cannot be reliably zeroized; do not retain, log,
            // or persist transientConfig beyond the backend start call.
        }
    }

    fun disconnect(): com.wireguard.android.backend.Tunnel.State =
        WireGuardEngine.stop()

    fun deleteClientIdentity(context: Context) {
        check(WireGuardEngine.state() != com.wireguard.android.backend.Tunnel.State.UP) {
            "Arrête le tunnel WireGuard avant de supprimer l'identité"
        }
        WireGuardClientIdentityStore.deleteIdentity(context)
    }
}
