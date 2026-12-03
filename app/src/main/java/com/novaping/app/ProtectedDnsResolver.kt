package com.novaping.app

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom

/**
 * DNS A/AAAA resolver that uses only an explicitly supplied numeric resolver address.
 *
 * Every outbound socket is passed through its protection callback before connect/send.
 * It never calls the platform hostname resolver and never falls back to system DNS.
 */
internal class ProtectedDnsResolver(
    private val resolverAddress: InetAddress,
    private val protectDatagramSocket: (DatagramSocket) -> Boolean,
    private val protectTcpSocket: (Socket) -> Boolean,
    private val resolverPort: Int = 53,
    private val timeoutMillis: Int = 2_500,
    private val cache: DnsAnswerCache = DnsAnswerCache(),
    private val transactionIds: () -> Int = { secureRandom.nextInt(65_536) },
    private val verifyDatagramSocketLocalAddress: (InetAddress) -> Boolean = { true },
    private val verifyTcpSocketLocalAddress: (InetAddress) -> Boolean = { true }
) {
    init {
        require(resolverPort in 1..65_535)
        require(timeoutMillis in 1..30_000)
    }

    /**
     * Returns validated address answers, an empty list for a valid no-answer response,
     * or null for transport, protection, or validation failure.
     */
    fun resolve(hostname: String, type: DnsRecordType): List<DnsAnswer>? {
        VpnDiagnostics.tracker.recordDnsAttempt()
        val normalized = runCatching { DnsWireCodec.normalizeHostname(hostname) }.getOrNull()
            ?: run {
                VpnDiagnostics.tracker.recordDnsFailure("invalid_hostname")
                return null
            }
        cache.get(normalized, type)?.let {
            VpnDiagnostics.tracker.recordDnsSuccess()
            return it
        }

        val id = runCatching { transactionIds().also { require(it in 0..65_535) } }
            .getOrNull() ?: run {
                VpnDiagnostics.tracker.recordDnsFailure("invalid_transaction_id")
                return null
            }
        val query = runCatching { DnsWireCodec.encodeQuery(normalized, type, id) }.getOrNull()
            ?: run {
                VpnDiagnostics.tracker.recordDnsFailure("invalid_query")
                return null
            }

        val udpResult = queryUdp(query)
        val udpResponse = udpResult.response ?: run {
            VpnDiagnostics.tracker.recordDnsFailure(udpResult.failureCategory ?: "dns_udp_failed")
            return null
        }
        val response = if (DnsWireCodec.isTruncatedResponse(udpResponse, id)) {
            val tcpResult = queryTcp(query)
            tcpResult.response ?: run {
                VpnDiagnostics.tracker.recordDnsFailure(tcpResult.failureCategory ?: "dns_tcp_failed")
                return null
            }
        } else {
            udpResponse
        }
        val answers = DnsWireCodec.parseResponse(response, normalized, type, id) ?: run {
            VpnDiagnostics.tracker.recordDnsFailure("invalid_dns_response")
            return null
        }
        cache.put(normalized, type, answers)
        VpnDiagnostics.tracker.recordDnsSuccess()
        return answers
    }

    /** Resolves through validated A first, then AAAA; never uses the platform resolver. */
    fun resolveAddress(hostname: String): InetAddress? {
        val ipv4 = resolve(hostname, DnsRecordType.A)
            ?.firstOrNull { it.type == DnsRecordType.A }?.addressBytes
        if (ipv4 != null) return runCatching { InetAddress.getByAddress(ipv4) }.getOrNull()
        val ipv6 = resolve(hostname, DnsRecordType.AAAA)
            ?.firstOrNull { it.type == DnsRecordType.AAAA }?.addressBytes
        return ipv6?.let { runCatching { InetAddress.getByAddress(it) }.getOrNull() }
    }

    private data class DnsQueryResult(
        val response: ByteArray?,
        val failureCategory: String? = null
    )

    private fun queryUdp(query: ByteArray): DnsQueryResult = try {
        DatagramSocket(null).use { socket ->
            socket.reuseAddress = false
            if (!protectDatagramSocket(socket)) {
                DnsQueryResult(null, "protect_udp_rejected")
            } else {
                // The protector may bind this unconnected socket to the selected
                // physical network. Bind locally only after that routing decision.
                socket.bind(InetSocketAddress(0))
                socket.soTimeout = timeoutMillis
                socket.connect(InetSocketAddress(resolverAddress, resolverPort))
                if (!verifyDatagramSocketLocalAddress(socket.localAddress)) {
                    throw java.io.IOException("DNS UDP source address does not match selected network")
                }
                socket.send(DatagramPacket(query, query.size))
                val buffer = ByteArray(MAX_DNS_MESSAGE_SIZE)
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                DnsQueryResult(packet.data.copyOfRange(packet.offset, packet.offset + packet.length))
            }
        }
    } catch (_: java.net.SocketTimeoutException) {
        DnsQueryResult(null, "udp_timeout")
    } catch (_: Exception) {
        DnsQueryResult(null, "udp_io_error")
    }

    private fun queryTcp(query: ByteArray): DnsQueryResult = try {
        Socket().use { socket ->
            if (!protectTcpSocket(socket)) {
                DnsQueryResult(null, "protect_tcp_rejected")
            } else {
                socket.soTimeout = timeoutMillis
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(resolverAddress, resolverPort), timeoutMillis)
                if (!verifyTcpSocketLocalAddress(socket.localAddress)) {
                    throw java.io.IOException("DNS TCP source address does not match selected network")
                }
                val output = DataOutputStream(socket.getOutputStream())
                output.writeShort(query.size)
                output.write(query)
                output.flush()

                val input = DataInputStream(socket.getInputStream())
                val responseLength = input.readUnsignedShort()
                if (responseLength !in DNS_HEADER_SIZE..MAX_DNS_MESSAGE_SIZE) {
                    DnsQueryResult(null, "invalid_tcp_response_length")
                } else {
                    DnsQueryResult(ByteArray(responseLength).also(input::readFully))
                }
            }
        }
    } catch (_: java.net.SocketTimeoutException) {
        DnsQueryResult(null, "tcp_timeout")
    } catch (_: Exception) {
        DnsQueryResult(null, "tcp_io_error")
    }

    private companion object {
        const val DNS_HEADER_SIZE = 12
        const val MAX_DNS_MESSAGE_SIZE = 4_096
        val secureRandom = SecureRandom()
    }
}
