package com.novaping.app

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Measures TCP connection-establishment time on one explicitly selected,
 * currently validated Wi-Fi or cellular Network.
 *
 * This is NOT ICMP echo RTT and must be presented as "temps de connexion TCP".
 * Do not target observed CODM endpoints: this runner is for controlled,
 * documented diagnostic endpoints only.
 *
 * Call from a worker thread. Each socket is created by the selected Network's
 * SocketFactory so Android binds the connection to that network.
 */
internal class AndroidTcpConnectProbe(
    private val connectivityManager: ConnectivityManager
) {
    fun measureBatch(
        network: Network,
        targetHost: String,
        targetPort: Int,
        networkLabel: String,
        attemptCount: Int = DEFAULT_ATTEMPT_COUNT,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
        targetLabel: String = "Serveur de référence",
        cancelled: AtomicBoolean = AtomicBoolean(false)
    ): RttProbeBatch {
        require(targetHost.isNotBlank()) { "targetHost must not be blank" }
        require(targetPort in 1..65535) { "targetPort must be a valid TCP port" }
        require(networkLabel.isNotBlank()) { "networkLabel must not be blank" }
        require(targetLabel.isNotBlank()) { "targetLabel must not be blank" }
        require(attemptCount in 1..MAX_ATTEMPTS) { "attemptCount must be between 1 and $MAX_ATTEMPTS" }
        require(timeoutMs in 100..MAX_TIMEOUT_MS) { "timeoutMs must be between 100 and $MAX_TIMEOUT_MS" }
        check(!android.os.Looper.getMainLooper().isCurrentThread) {
            "TCP measurements must run on a worker thread"
        }

        val capabilities = connectivityManager.getNetworkCapabilities(network)
            ?: throw IllegalStateException("Le réseau sélectionné n'est plus disponible")
        check(
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) &&
                !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        ) {
            "Le réseau sélectionné n'est pas un réseau Wi-Fi/mobile validé"
        }

        val batchStartedAtEpochMs = System.currentTimeMillis()
        val results = ArrayList<RttProbeAttempt>(attemptCount)
        var resolvedAddresses = emptyList<java.net.InetAddress>()
        var dnsFailure = false

        try {
            resolvedAddresses = network.getAllByName(targetHost).toList()
            if (resolvedAddresses.isEmpty()) dnsFailure = true
        } catch (_: UnknownHostException) {
            dnsFailure = true
        }

        repeat(attemptCount) { sequence ->
            val started = SystemClock.elapsedRealtimeNanos()
            if (cancelled.get() || Thread.currentThread().isInterrupted) {
                results += failedAttempt(
                    sequence, started, RttAttemptFailure.CANCELLED
                )
                return@repeat
            }
            if (dnsFailure) {
                results += failedAttempt(sequence, started, RttAttemptFailure.DNS_FAILURE)
                return@repeat
            }

            var connected = false
            var lastFailure = RttAttemptFailure.SOCKET_ERROR
            for (address in resolvedAddresses) {
                if (cancelled.get() || Thread.currentThread().isInterrupted) {
                    lastFailure = RttAttemptFailure.CANCELLED
                    break
                }
                val socket = network.socketFactory.createSocket()
                try {
                    socket.connect(InetSocketAddress(address, targetPort), timeoutMs)
                    connected = true
                    break
                } catch (_: SocketTimeoutException) {
                    lastFailure = RttAttemptFailure.TIMEOUT
                } catch (_: IOException) {
                    lastFailure = RttAttemptFailure.SOCKET_ERROR
                } finally {
                    try {
                        socket.close()
                    } catch (_: IOException) {
                        // Closing a completed/failed probe must not alter its result.
                    }
                }
            }

            val completed = SystemClock.elapsedRealtimeNanos()
            val elapsed = (completed - started).coerceAtLeast(0L)
            results += if (connected) {
                RttProbeAttempt(
                    sequence = sequence,
                    kind = RttMeasurementKind.TCP_CONNECT_TIME,
                    startedAtElapsedNanos = started,
                    completedAtElapsedNanos = completed,
                    elapsedNanos = elapsed
                )
            } else {
                RttProbeAttempt(
                    sequence = sequence,
                    kind = RttMeasurementKind.TCP_CONNECT_TIME,
                    startedAtElapsedNanos = started,
                    completedAtElapsedNanos = completed,
                    elapsedNanos = null,
                    failure = lastFailure
                )
            }
        }

        return RttProbeBatch(
            targetLabel = targetLabel,
            kind = RttMeasurementKind.TCP_CONNECT_TIME,
            networkLabel = networkLabel,
            startedAtEpochMs = batchStartedAtEpochMs,
            attempts = results
        )
    }

    private fun failedAttempt(
        sequence: Int,
        startedAtNanos: Long,
        failure: RttAttemptFailure
    ): RttProbeAttempt {
        val completedAtNanos = SystemClock.elapsedRealtimeNanos()
        return RttProbeAttempt(
            sequence = sequence,
            kind = RttMeasurementKind.TCP_CONNECT_TIME,
            startedAtElapsedNanos = startedAtNanos,
            completedAtElapsedNanos = completedAtNanos,
            elapsedNanos = null,
            failure = failure
        )
    }

    companion object {
        const val DEFAULT_ATTEMPT_COUNT = 5
        const val DEFAULT_TIMEOUT_MS = 1_500
        const val MAX_ATTEMPTS = 20
        const val MAX_TIMEOUT_MS = 5_000
    }
}
