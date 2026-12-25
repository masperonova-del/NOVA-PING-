package com.novaping.app

import java.util.Base64
import java.net.Inet6Address
import java.net.InetAddress

/**
 * Builds a transient WireGuard client configuration for a single selected game.
 *
 * The returned text contains the interface private key. Callers must keep it in
 * memory only, never log it, persist it in preferences, or commit it.
 */
internal data class WireGuardRelayParameters(
    val interfacePrivateKey: String,
    val interfaceAddressesCidr: List<String>,
    val dnsServers: List<String>,
    val peerPublicKey: String,
    val endpointHost: String,
    val endpointPort: Int,
    val selectedGamePackage: String,
    val persistentKeepaliveSeconds: Int = 25
)

internal object WireGuardConfigFactory {
    private val packagePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
    private val hostnamePattern = Regex(
        "(?=.{1,253}$)(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\\.)*[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?"
    )
    private val ipv4Pattern = Regex("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")
    private val ipv6Pattern = Regex("[0-9A-Fa-f:]+")
    
    fun build(parameters: WireGuardRelayParameters): String {
        require(isWireGuardKey(parameters.interfacePrivateKey)) {
            "Clé privée WireGuard invalide"
        }
        require(isWireGuardKey(parameters.peerPublicKey)) {
            "Clé publique du relais invalide"
        }
        require(
            parameters.interfaceAddressesCidr.isNotEmpty() &&
                parameters.interfaceAddressesCidr.distinct().size == parameters.interfaceAddressesCidr.size &&
                parameters.interfaceAddressesCidr.all(::isCidr)
        ) {
            "Les adresses d'interface doivent être une liste CIDR valide sans doublons"
        }
        require(parameters.dnsServers.isNotEmpty() && parameters.dnsServers.all(::isIpAddress)) {
            "Les DNS doivent être des adresses IP numériques"
        }
        require(isEndpointHost(parameters.endpointHost)) {
            "Nom d'hôte du relais invalide"
        }
        require(parameters.endpointPort in 1..65_535) {
            "Port du relais invalide"
        }
        require(packagePattern.matches(parameters.selectedGamePackage)) {
            "Identifiant d'application invalide"
        }
        require(parameters.selectedGamePackage != "com.novaping.app") {
            "NOVA PING ne peut pas être routé comme jeu"
        }
        require(parameters.persistentKeepaliveSeconds in 0..120) {
            "Intervalle keepalive invalide"
        }

        val endpoint = if (parameters.endpointHost.contains(":")) {
            "[${parameters.endpointHost}]:${parameters.endpointPort}"
        } else {
            "${parameters.endpointHost}:${parameters.endpointPort}"
        }
        val dns = parameters.dnsServers.joinToString(", ")
        return """
            [Interface]
            PrivateKey = ${parameters.interfacePrivateKey}
            Address = ${parameters.interfaceAddressesCidr.joinToString(", ")}
            DNS = $dns
            IncludedApplications = ${parameters.selectedGamePackage}

            [Peer]
            PublicKey = ${parameters.peerPublicKey}
            AllowedIPs = 0.0.0.0/0, ::/0
            Endpoint = $endpoint
            PersistentKeepalive = ${parameters.persistentKeepaliveSeconds}
        """.trimIndent()
    }

    private fun isWireGuardKey(value: String): Boolean = runCatching {
        value.length == 44 && Base64.getDecoder().decode(value).size == 32
    }.getOrDefault(false)

    private fun isEndpointHost(host: String): Boolean {
        if (host.isBlank() || host.any(Char::isWhitespace)) return false
        if (ipv4Pattern.matches(host)) return isValidIpv4(host)
        if (host.contains(":")) return isValidIpv6(host)
        return hostnamePattern.matches(host)
    }

    private fun isIpAddress(value: String): Boolean {
        if (ipv4Pattern.matches(value)) return isValidIpv4(value)
        return isValidIpv6(value)
    }

    private fun isCidr(value: String): Boolean {
        val parts = value.split("/")
        if (parts.size != 2) return false
        val prefix = parts[1].toIntOrNull() ?: return false
        val address = parts[0]
        return when {
            ipv4Pattern.matches(address) -> prefix in 0..32 && isValidIpv4(address)
            address.contains(":") && isValidIpv6(address) ->
                prefix in 0..128
            else -> false
        }
    }

    private fun isValidIpv4(value: String): Boolean =
        value.split(".").all { part -> part.toIntOrNull()?.let { it in 0..255 } == true }

    private fun isValidIpv6(value: String): Boolean = runCatching {
        value.contains(":") && InetAddress.getByName(value) is Inet6Address
    }.getOrDefault(false)
}
