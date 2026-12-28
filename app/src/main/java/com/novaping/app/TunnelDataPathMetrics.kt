package com.novaping.app

import java.util.concurrent.atomic.AtomicLong

/**
 * Process-local counters for SOCKS5 data-path evidence.
 *
 * These counters deliberately retain no remote address, port, payload, or packet tuple.
 * They describe relay-stage outcomes, not end-to-end game-server delivery.
 */
internal object TunnelDataPathMetrics {
    data class Snapshot(
        val tcpConnectAttempts: Long,
        val tcpConnectSuccesses: Long,
        val tcpConnectFailures: Long,
        val tcpClientToUpstreamBytes: Long,
        val tcpUpstreamToClientBytes: Long,
        val tcpCopyErrors: Long,
        val tcpHalfCloseSuccesses: Long,
        val udpClientDatagramsAdmitted: Long,
        val udpUpstreamSendSuccesses: Long,
        val udpUpstreamSendFailures: Long,
        val udpUpstreamDatagramsReceived: Long,
        val udpClientResponseForwards: Long,
        val udpClientResponseForwardFailures: Long
    )

    private val tcpConnectAttempts = AtomicLong()
    private val tcpConnectSuccesses = AtomicLong()
    private val tcpConnectFailures = AtomicLong()
    private val tcpClientToUpstreamBytes = AtomicLong()
    private val tcpUpstreamToClientBytes = AtomicLong()
    private val tcpCopyErrors = AtomicLong()
    private val tcpHalfCloseSuccesses = AtomicLong()
    private val udpClientDatagramsAdmitted = AtomicLong()
    private val udpUpstreamSendSuccesses = AtomicLong()
    private val udpUpstreamSendFailures = AtomicLong()
    private val udpUpstreamDatagramsReceived = AtomicLong()
    private val udpClientResponseForwards = AtomicLong()
    private val udpClientResponseForwardFailures = AtomicLong()

    fun snapshot() = Snapshot(
        tcpConnectAttempts.get(), tcpConnectSuccesses.get(), tcpConnectFailures.get(),
        tcpClientToUpstreamBytes.get(), tcpUpstreamToClientBytes.get(),
        tcpCopyErrors.get(), tcpHalfCloseSuccesses.get(), udpClientDatagramsAdmitted.get(),
        udpUpstreamSendSuccesses.get(), udpUpstreamSendFailures.get(),
        udpUpstreamDatagramsReceived.get(), udpClientResponseForwards.get(),
        udpClientResponseForwardFailures.get()
    )

    internal fun recordTcpConnectAttempt() { tcpConnectAttempts.incrementAndGet() }
    internal fun recordTcpConnectSuccess() { tcpConnectSuccesses.incrementAndGet() }
    internal fun recordTcpConnectFailure() { tcpConnectFailures.incrementAndGet() }
    internal fun recordTcpBytes(clientToUpstream: Boolean, count: Int) {
        if (count <= 0) return
        (if (clientToUpstream) tcpClientToUpstreamBytes else tcpUpstreamToClientBytes)
            .addAndGet(count.toLong())
    }
    internal fun recordTcpCopyError() { tcpCopyErrors.incrementAndGet() }
    internal fun recordTcpHalfCloseSuccess() { tcpHalfCloseSuccesses.incrementAndGet() }
    internal fun recordUdpClientDatagramAdmitted() { udpClientDatagramsAdmitted.incrementAndGet() }
    internal fun recordUdpUpstreamSendSuccess() { udpUpstreamSendSuccesses.incrementAndGet() }
    internal fun recordUdpUpstreamSendFailure() { udpUpstreamSendFailures.incrementAndGet() }
    internal fun recordUdpUpstreamReceive() { udpUpstreamDatagramsReceived.incrementAndGet() }
    internal fun recordUdpClientResponseForwarded() { udpClientResponseForwards.incrementAndGet() }
    internal fun recordUdpClientResponseForwardFailure() { udpClientResponseForwardFailures.incrementAndGet() }
}
