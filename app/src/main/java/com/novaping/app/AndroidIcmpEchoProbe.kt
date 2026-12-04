package com.novaping.app

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructTimeval
import java.io.FileDescriptor
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Sequential IPv4 ICMP Echo measurement against a configured reference host.
 * This is RTT to the reference host, never CODM match-server RTT.
 *
 * The socket is attached to one validated physical Android Network. Linux
 * ping sockets demultiplex replies by identifier; this runner additionally
 * validates Echo Reply type/code, identifier, sequence and a per-attempt nonce.
 * The connected socket restricts received traffic to the selected peer.
 */
internal class AndroidIcmpEchoProbe(
    private val connectivityManager: ConnectivityManager
) {
    data class Result(val batch: RttProbeBatch, val detail: String)

    fun measureBatch(
        network: Network,
        networkLabel: String,
        targetIpv4: String = DEFAULT_TARGET_IPV4,
        targetLabel: String = DEFAULT_TARGET_LABEL,
        attemptCount: Int = DEFAULT_ATTEMPT_COUNT,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
        cancelled: AtomicBoolean = AtomicBoolean(false)
    ): Result {
        require(networkLabel.isNotBlank() && targetLabel.isNotBlank())
        require(targetIpv4.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))) {
            "An explicit IPv4 literal is required; DNS is not used"
        }
        require(attemptCount in 1..MAX_ATTEMPTS)
        require(timeoutMs in 100..MAX_TIMEOUT_MS)
        check(!Looper.getMainLooper().isCurrentThread) {
            "ICMP measurements must run on a worker thread"
        }

        val batchStartedAt = System.currentTimeMillis()
        val attempts = ArrayList<RttProbeAttempt>(attemptCount)
        val target = try {
            InetAddress.getByName(targetIpv4).also {
                require(it.address.size == 4) { "IPv4 target required" }
            }
        } catch (_: Exception) {
            return failedResult(attempts, attemptCount, batchStartedAt, networkLabel,
                targetLabel, RttAttemptFailure.UNKNOWN, "Adresse de référence invalide")
        }

        var descriptor: FileDescriptor? = null
        var detail = "Échange ICMP Echo terminé"
        try {
            requireValidatedPhysicalNetwork(network)
            // android.system.Os.connect(FileDescriptor, SocketAddress) is API 29+.
            // Keep minSdk 26 compatible and report an explicit unsupported state
            // instead of invoking an unavailable platform method on API 26–28.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                return failedResult(
                    attempts, attemptCount, batchStartedAt, networkLabel, targetLabel,
                    RttAttemptFailure.UNSUPPORTED,
                    "Mesure ICMP Echo indisponible sur Android antérieur à 10 (API 29)"
                )
            }
            val socketFd = Os.socket(OsConstants.AF_INET, OsConstants.SOCK_DGRAM, OsConstants.IPPROTO_ICMP)
            descriptor = socketFd
            network.bindSocket(socketFd)
            Os.connect(socketFd, InetSocketAddress(target, 0))
            val local = Os.getsockname(socketFd) as? InetSocketAddress
                ?: throw IOException("Adresse locale du socket ICMP indisponible")
            val identifier = local.port and 0xFFFF
            if (identifier == 0) throw IOException("Identifiant ICMP local non attribué")

            for (index in 0 until attemptCount) {
                val sequence = index + 1
                val started = SystemClock.elapsedRealtimeNanos()
                if (cancelled.get() || Thread.currentThread().isInterrupted) {
                    attempts += failedAttempt(index, started, RttAttemptFailure.CANCELLED)
                    continue
                }

                try {
                    requireValidatedPhysicalNetwork(network)
                    val nonce = ByteArray(NONCE_SIZE).also(random::nextBytes)
                    val request = IcmpEchoPacketCodec.createEchoRequest(sequence, nonce)
                    val sent = Os.write(socketFd, request, 0, request.size)
                    if (sent != request.size) throw IOException("Envoi ICMP incomplet")

                    val deadline = started + timeoutMs.toLong() * NANOS_PER_MILLISECOND
                    val response = ByteArray(MAX_PACKET_SIZE)
                    var matched = false
                    var mismatch = false
                    while (!matched && SystemClock.elapsedRealtimeNanos() < deadline) {
                        if (cancelled.get() || Thread.currentThread().isInterrupted) break
                        val remaining = (deadline - SystemClock.elapsedRealtimeNanos()).coerceAtLeast(1L)
                        val remainingMs = ((remaining + NANOS_PER_MILLISECOND - 1L) /
                            NANOS_PER_MILLISECOND).coerceAtLeast(1L)
                        Os.setsockoptTimeval(socketFd, OsConstants.SOL_SOCKET,
                            OsConstants.SO_RCVTIMEO, StructTimeval.fromMillis(remainingMs))
                        val received = try {
                            Os.read(socketFd, response, 0, response.size)
                        } catch (error: ErrnoException) {
                            if (error.errno == OsConstants.EAGAIN) break
                            throw error
                        }
                        if (IcmpEchoPacketCodec.isMatchingEchoReply(
                                response, received, sequence, identifier, nonce
                            )
                        ) {
                            matched = true
                        } else {
                            mismatch = true
                        }
                    }

                    val completed = SystemClock.elapsedRealtimeNanos()
                    attempts += if (matched) {
                        RttProbeAttempt(index, RttMeasurementKind.ICMP_ECHO_RTT,
                            started, completed, completed - started)
                    } else {
                        val failure = when {
                            cancelled.get() || Thread.currentThread().isInterrupted ->
                                RttAttemptFailure.CANCELLED
                            mismatch -> RttAttemptFailure.RESPONSE_MISMATCH
                            else -> RttAttemptFailure.TIMEOUT
                        }
                        failedAttempt(index, started, failure, completed)
                    }
                } catch (error: ErrnoException) {
                    val failure = if (error.errno in UNSUPPORTED_ERRNOS)
                        RttAttemptFailure.UNSUPPORTED else RttAttemptFailure.SOCKET_ERROR
                    attempts += failedAttempt(index, started, failure)
                    if (failure == RttAttemptFailure.UNSUPPORTED) {
                        detail = "Accès ICMP refusé ou non pris en charge : " + error.message
                        for (missing in index + 1 until attemptCount) {
                            val missingStart = SystemClock.elapsedRealtimeNanos()
                            attempts += failedAttempt(missing, missingStart, failure)
                        }
                        break
                    }
                } catch (error: IllegalStateException) {
                    attempts += failedAttempt(index, started, RttAttemptFailure.NETWORK_UNAVAILABLE)
                    detail = error.message ?: "Réseau physique indisponible"
                } catch (error: IOException) {
                    attempts += failedAttempt(index, started, RttAttemptFailure.SOCKET_ERROR)
                    detail = "Erreur socket ICMP : " + (error.message ?: "inconnue")
                }

                if (index < attemptCount - 1 && !cancelled.get()) {
                    try {
                        Thread.sleep(INTER_ATTEMPT_DELAY_MS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }
            }
        } catch (error: ErrnoException) {
            val failure = if (error.errno in UNSUPPORTED_ERRNOS)
                RttAttemptFailure.UNSUPPORTED else RttAttemptFailure.SOCKET_ERROR
            detail = "Impossible d'ouvrir ou lier le socket ICMP : " + error.message
            fillMissing(attempts, attemptCount, failure)
        } catch (error: IllegalStateException) {
            detail = error.message ?: "Réseau physique indisponible"
            fillMissing(attempts, attemptCount, RttAttemptFailure.NETWORK_UNAVAILABLE)
        } catch (error: IOException) {
            detail = "Échec du socket ICMP : " + (error.message ?: "inconnu")
            fillMissing(attempts, attemptCount, RttAttemptFailure.SOCKET_ERROR)
        } finally {
            descriptor?.let {
                try { Os.close(it) } catch (_: ErrnoException) { /* best effort */ }
            }
        }

        fillMissing(attempts, attemptCount, RttAttemptFailure.UNKNOWN)
        return Result(
            RttProbeBatch(targetLabel, RttMeasurementKind.ICMP_ECHO_RTT,
                networkLabel, batchStartedAt, attempts.sortedBy { it.sequence }),
            detail
        )
    }

    private fun requireValidatedPhysicalNetwork(network: Network) {
        val caps = connectivityManager.getNetworkCapabilities(network)
            ?: throw IllegalStateException("Le réseau sélectionné n'est plus disponible")
        check(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            "Le réseau doit être un Wi-Fi ou réseau mobile validé, hors VPN"
        }
    }

    private fun failedAttempt(
        sequence: Int,
        started: Long,
        failure: RttAttemptFailure,
        completed: Long = SystemClock.elapsedRealtimeNanos()
    ) = RttProbeAttempt(sequence, RttMeasurementKind.ICMP_ECHO_RTT,
        started, completed.coerceAtLeast(started), null, failure)

    private fun fillMissing(
        attempts: MutableList<RttProbeAttempt>,
        count: Int,
        failure: RttAttemptFailure
    ) {
        val present = attempts.map { it.sequence }.toSet()
        for (index in 0 until count) {
            if (index !in present) {
                val now = SystemClock.elapsedRealtimeNanos()
                attempts += failedAttempt(index, now, failure)
            }
        }
    }

    private fun failedResult(
        attempts: MutableList<RttProbeAttempt>,
        count: Int,
        startedAt: Long,
        networkLabel: String,
        targetLabel: String,
        failure: RttAttemptFailure,
        detail: String
    ): Result {
        fillMissing(attempts, count, failure)
        return Result(RttProbeBatch(targetLabel, RttMeasurementKind.ICMP_ECHO_RTT,
            networkLabel, startedAt, attempts.sortedBy { it.sequence }), detail)
    }

    companion object {
        const val DEFAULT_TARGET_IPV4 = "1.1.1.1"
        const val DEFAULT_TARGET_LABEL = "Cloudflare — référence publique"
        const val DEFAULT_ATTEMPT_COUNT = 5
        const val DEFAULT_TIMEOUT_MS = 1_500
        const val MAX_ATTEMPTS = 10
        const val MAX_TIMEOUT_MS = 3_000
        private const val NONCE_SIZE = 16
        private const val MAX_PACKET_SIZE = 128
        private const val INTER_ATTEMPT_DELAY_MS = 250L
        private const val NANOS_PER_MILLISECOND = 1_000_000L
        private val random = SecureRandom()
        private val UNSUPPORTED_ERRNOS = setOf(OsConstants.EPERM, OsConstants.EACCES,
            OsConstants.EPROTONOSUPPORT, OsConstants.EAFNOSUPPORT, OsConstants.EPROTOTYPE)
    }
}
