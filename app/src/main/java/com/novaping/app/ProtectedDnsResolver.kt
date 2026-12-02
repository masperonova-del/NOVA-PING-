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
    private val fallbackResolverAddresses: List<InetAddress> = emptyList(),
    private val upstreamPolicy: DnsUpstreamFailoverPolicy = DnsUpstreamFailoverPolicy(resolverAddress, fallbackResolverAddresses),
    private val cache: DnsAnswerCache = DnsAnswerCache(),
    private val negativeCache: DnsNegativeCache = DnsNegativeCache(),
    private val transactionIds: () -> Int = { secureRandom.nextInt(65_536) }
) {
    init {
        require(resolverPort in 1..65_535)
        require(timeoutMillis in 1..30_000)
    }

    private data class UpstreamState(
        val addresses: List<InetAddress>,
        val policy: DnsUpstreamFailoverPolicy
    )

    @Volatile
    private var activeUpstreamState: UpstreamState? = UpstreamState(
        addresses = (listOf(resolverAddress) + fallbackResolverAddresses).distinct(),
        policy = upstreamPolicy
    )

    /**
     * Replaces the DNS servers when Android changes the physical default network.
     * An empty list disables resolution instead of silently reusing stale DNS servers.
     * Both caches are network-scoped and are cleared on every effective change.
     */
    @Synchronized
    fun updateUpstreams(servers: List<InetAddress>): Boolean {
        val normalizedServers = servers.distinct()
        val currentAddresses = activeUpstreamState?.addresses ?: emptyList()
        if (currentAddresses == normalizedServers) return activeUpstreamState != null

        activeUpstreamState = normalizedServers.firstOrNull()?.let { primary ->
            UpstreamState(
                addresses = normalizedServers.toList(),
                policy = DnsUpstreamFailoverPolicy(primary, normalizedServers.drop(1))
            )
        }
        cache.clear()
        negativeCache.clear()
        return activeUpstreamState != null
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
        val upstreamState = activeUpstreamState ?: run {
            VpnDiagnostics.tracker.recordDnsFailure("dns_upstreams_unavailable")
            return null
        }
        synchronized(this) {
            if (activeUpstreamState !== upstreamState) {
                VpnDiagnostics.tracker.recordDnsFailure("dns_network_changed")
                return null
            }
            if (negativeCache.get(normalized, type) != null) {
                VpnDiagnostics.tracker.recordDnsSuccess()
                return emptyList()
            }
            cache.get(normalized, type)?.let {
                VpnDiagnostics.tracker.recordDnsSuccess()
                return it
            }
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

        var lastFailure = "dns_upstreams_exhausted"
        for (server in upstreamState.policy.ordered()) {
            val startedAt = System.nanoTime()
            val udpResult = queryUdp(query, server)
            if (activeUpstreamState !== upstreamState) {
                VpnDiagnostics.tracker.recordDnsFailure("dns_network_changed")
                return null
            }
            val udpResponse = udpResult.response
            if (udpResponse == null) {
                lastFailure = udpResult.failureCategory ?: "dns_udp_failed"
                upstreamState.policy.recordFailure(server)
                continue
            }
            val response: ByteArray
            if (DnsWireCodec.isTruncatedResponse(udpResponse, id)) {
                val tcpResult = queryTcp(query, server)
                if (activeUpstreamState !== upstreamState) {
                    VpnDiagnostics.tracker.recordDnsFailure("dns_network_changed")
                    return null
                }
                val tcpResponse = tcpResult.response
                if (tcpResponse == null) {
                    lastFailure = tcpResult.failureCategory ?: "dns_tcp_failed"
                    upstreamState.policy.recordFailure(server)
                    continue
                }
                response = tcpResponse
            } else {
                response = udpResponse
            }
            val parsed = DnsWireCodec.parseResponseResult(response, normalized, type, id)
            if (activeUpstreamState !== upstreamState) {
                VpnDiagnostics.tracker.recordDnsFailure("dns_network_changed")
                return null
            }
            if (parsed == null) {
                lastFailure = "invalid_dns_response"
                upstreamState.policy.recordFailure(server)
                continue
            }
            val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000L
            val answers = when (parsed) {
                is DnsWireResult.Positive -> parsed.answers
                is DnsWireResult.NxDomain, is DnsWireResult.NoData -> emptyList()
            }
            synchronized(this) {
                // Serialize cache writes with updateUpstreams so an answer from the
                // previous network can never repopulate a freshly cleared cache.
                if (activeUpstreamState !== upstreamState) {
                    VpnDiagnostics.tracker.recordDnsFailure("dns_network_changed")
                    return null
                }
                upstreamState.policy.recordSuccess(server, elapsedMillis)
                VpnDiagnostics.tracker.recordDnsUpstreamHealth(upstreamState.policy.diagnosticsSnapshot())
                when (parsed) {
                    is DnsWireResult.Positive -> {
                        negativeCache.invalidateForPositive(normalized, type)
                        cache.put(normalized, type, answers)
                    }
                    is DnsWireResult.NxDomain -> {
                        cache.removeHostname(normalized)
                        negativeCache.putNxDomain(normalized, parsed.negativeTtlSeconds)
                    }
                    is DnsWireResult.NoData -> {
                        cache.remove(normalized, type)
                        negativeCache.putNoData(normalized, type, parsed.negativeTtlSeconds)
                    }
                }
                VpnDiagnostics.tracker.recordDnsSuccess()
            }
            return answers
        }
        if (activeUpstreamState !== upstreamState) {
            VpnDiagnostics.tracker.recordDnsFailure("dns_network_changed")
            return null
        }
        VpnDiagnostics.tracker.recordDnsUpstreamHealth(upstreamState.policy.diagnosticsSnapshot())
        VpnDiagnostics.tracker.recordDnsFailure(lastFailure)
        return null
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

    private fun queryUdp(query: ByteArray, server: InetAddress): DnsQueryResult = try {
        DatagramSocket(null).use { socket ->
            socket.reuseAddress = false
            if (!protectDatagramSocket(socket)) {
                DnsQueryResult(null, "protect_udp_rejected")
            } else {
                // The protector may bind this unconnected socket to the selected
                // physical network. Bind locally only after that routing decision.
                socket.bind(InetSocketAddress(0))
                socket.soTimeout = timeoutMillis
                socket.connect(InetSocketAddress(server, resolverPort))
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

    private fun queryTcp(query: ByteArray, server: InetAddress): DnsQueryResult = try {
        Socket().use { socket ->
            if (!protectTcpSocket(socket)) {
                DnsQueryResult(null, "protect_tcp_rejected")
            } else {
                socket.soTimeout = timeoutMillis
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(server, resolverPort), timeoutMillis)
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
