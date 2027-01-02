package com.novaping.app

/**
 * Guards automatic recovery after Android recreates the foreground VPN service.
 * Recovery is permitted only for a previously requested session with valid consent,
 * a still-installed selected game, and no competing Android VPN transport.
 */
internal object VpnServiceRestartPolicy {
    fun shouldRestore(
        restartRequested: Boolean,
        vpnAuthorizationPresent: Boolean,
        selectedGamePresent: Boolean,
        anotherVpnActive: Boolean
    ): Boolean = restartRequested &&
        vpnAuthorizationPresent &&
        selectedGamePresent &&
        !anotherVpnActive
}
