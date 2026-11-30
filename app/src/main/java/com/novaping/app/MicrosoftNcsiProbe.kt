package com.novaping.app

import android.os.SystemClock
import java.io.IOException
import java.io.Reader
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
 * Reads only enough response text to validate the expected NCSI body.
 * One extra character is read to detect an oversized or unexpected response.
 */
internal object NcsiResponseBodyReader {
    private const val MAX_ALLOWED_TRAILING_LINE_ENDING_CHARS = 2

    fun read(reader: Reader): String {
        val maximumAcceptedLength =
            MicrosoftNcsiValidator.EXPECTED_BODY.length + MAX_ALLOWED_TRAILING_LINE_ENDING_CHARS
        val maximumReadLength = maximumAcceptedLength + 1
        val result = StringBuilder(maximumReadLength)
        val buffer = CharArray(32)

        while (result.length < maximumReadLength) {
            val count = reader.read(
                buffer,
                0,
                minOf(buffer.size, maximumReadLength - result.length)
            )
            if (count < 0) break
            result.append(buffer, 0, count)
        }

        // A sentinel guarantees that the validator rejects any response
        // longer than the expected body plus one CRLF/LF/CR line ending.
        return if (result.length > maximumAcceptedLength) "\u0000" else result.toString()
    }
}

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
            val body = if (status == 200) {
                connection.inputStream.reader(Charsets.UTF_8).use(NcsiResponseBodyReader::read)
            } else {
                ""
            }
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
