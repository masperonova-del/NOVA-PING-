package com.novaping.app

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Looper
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.FileDescriptor
import java.io.IOException

/**
 * Checks whether this app process can create an IPv4 Linux ICMP datagram
 * (ping) socket and bind it to the explicitly selected physical Android
 * Network. It sends NO packets and therefore does NOT prove that an Echo
 * Request/Reply round trip is permitted or working.
 *
 * A successful result must be displayed as "socket ICMP accessible — échange
 * non testé", never as a successful ping. A real ICMP runner still needs
 * validated Echo Reply matching (source, type/code, identifier/sequence and
 * nonce) before recording RTT.
 */
internal class AndroidIcmpSocketCapabilityProbe(
    private val connectivityManager: ConnectivityManager
) {
    enum class Status {
        SOCKET_CREATED_AND_NETWORK_BOUND,
        UNSUPPORTED_BY_SYSTEM,
        NETWORK_UNAVAILABLE,
        SOCKET_ERROR
    }

    data class Result(
        val status: Status,
        val detail: String,
        val errno: Int? = null
    )

    fun check(network: Network): Result {
        check(!Looper.getMainLooper().isCurrentThread) {
            "ICMP capability checks must run on a worker thread"
        }

        val capabilities = connectivityManager.getNetworkCapabilities(network)
            ?: return Result(Status.NETWORK_UNAVAILABLE, "Le réseau sélectionné n'est plus disponible")

        val isSupportedPhysicalNetwork =
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) &&
                !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)

        if (!isSupportedPhysicalNetwork) {
            return Result(
                Status.NETWORK_UNAVAILABLE,
                "Le réseau doit être un Wi-Fi ou réseau mobile validé, hors VPN"
            )
        }

        var descriptor: FileDescriptor? = null
        return try {
            val socketFd = Os.socket(
                OsConstants.AF_INET,
                OsConstants.SOCK_DGRAM,
                OsConstants.IPPROTO_ICMP
            )
            descriptor = socketFd
            network.bindSocket(socketFd)
            Result(
                Status.SOCKET_CREATED_AND_NETWORK_BOUND,
                "Socket ICMP créé et lié au réseau sélectionné ; aucun échange ICMP n'a été envoyé"
            )
        } catch (error: ErrnoException) {
            val unsupportedErrnos = setOf(
                OsConstants.EPERM,
                OsConstants.EACCES,
                OsConstants.EPROTONOSUPPORT,
                OsConstants.EAFNOSUPPORT,
                OsConstants.EPROTOTYPE
            )
            val unsupported = error.errno in unsupportedErrnos
            Result(
                if (unsupported) Status.UNSUPPORTED_BY_SYSTEM else Status.SOCKET_ERROR,
                if (unsupported) {
                    "Android ou le noyau refuse l'accès au socket ICMP"
                } else {
                    "Échec système pendant la création ou liaison du socket ICMP"
                },
                error.errno
            )
        } catch (error: IOException) {
            Result(
                Status.SOCKET_ERROR,
                "Impossible de lier le socket ICMP au réseau sélectionné"
            )
        } finally {
            descriptor?.let {
                try {
                    Os.close(it)
                } catch (_: ErrnoException) {
                    // Best-effort close; the capability result is already determined.
                }
            }
        }
    }
}
