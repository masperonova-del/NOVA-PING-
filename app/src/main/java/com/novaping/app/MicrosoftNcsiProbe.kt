package com.novaping.app

import android.os.SystemClock
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.URL

enum class NcsiTransportFailure(val label: String) {
    DNS("DNS"),
    TIMEOUT("Délai dépassé"),
    CONNECTION("Connexion"),
    IO("Erreur réseau"),
    UNKNOWN("Cause indéterminée")
}

data class NcsiProbeOutcome(
    val elapsedMs: Long? = null,
    val httpStatus: Int? = null,
    val assessment: NcsiHttpAssessment? = null,
    val transportFailure: NcsiTransportFailure? = null
)

/**
 * Microsoft NCSI is an HTTP protocol check, not an HTTPS latency checkpoint.
 * Redirects are disabled and the response body is validated independently.
 */
object MicrosoftNcsiProbe {
    const val ENDPOINT = "http://www.msftconnecttest.com/connecttest.txt"
    private const val TIMEOUT_MS = 2500

    fun measureOnce(): NcsiProbeOutcome {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(ENDPOINT).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = false
                useCaches = false
                setRequestProperty("Connection", "close")
                setRequestProperty("Accept-Encoding", "identity")
            }
            val started = SystemClock.elapsedRealtime()
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val elapsed = SystemClock.elapsedRealtime() - started
            NcsiProbeOutcome(
                elapsedMs = elapsed,
                httpStatus = status,
                assessment = MicrosoftNcsiValidator.assess(status, body)
            )
        } catch (_: UnknownHostException) {
            NcsiProbeOutcome(transportFailure = NcsiTransportFailure.DNS)
        } catch (_: SocketTimeoutException) {
            NcsiProbeOutcome(transportFailure = NcsiTransportFailure.TIMEOUT)
        } catch (_: IOException) {
            NcsiProbeOutcome(transportFailure = NcsiTransportFailure.IO)
        } catch (_: Exception) {
            NcsiProbeOutcome(transportFailure = NcsiTransportFailure.UNKNOWN)
        } finally {
            connection?.disconnect()
        }
    }
}
