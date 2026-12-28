package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Test

class TunnelDataPathMetricsTest {
    @Test
    fun recordsTransferStagesWithoutEndpointIdentifiers() {
        val before = TunnelDataPathMetrics.snapshot()

        TunnelDataPathMetrics.recordTcpConnectAttempt()
        TunnelDataPathMetrics.recordTcpConnectSuccess()
        TunnelDataPathMetrics.recordTcpBytes(clientToUpstream = true, count = 128)
        TunnelDataPathMetrics.recordTcpBytes(clientToUpstream = false, count = 64)
        TunnelDataPathMetrics.recordTcpBytes(clientToUpstream = true, count = 0)
        TunnelDataPathMetrics.recordTcpCopyError()
        TunnelDataPathMetrics.recordTcpHalfCloseSuccess()
        TunnelDataPathMetrics.recordUdpClientDatagramAdmitted()
        TunnelDataPathMetrics.recordUdpUpstreamSendSuccess()
        TunnelDataPathMetrics.recordUdpUpstreamSendFailure()
        TunnelDataPathMetrics.recordUdpUpstreamReceive()
        TunnelDataPathMetrics.recordUdpClientResponseForwarded()
        TunnelDataPathMetrics.recordUdpClientResponseForwardFailure()

        val after = TunnelDataPathMetrics.snapshot()
        assertEquals(1L, after.tcpConnectAttempts - before.tcpConnectAttempts)
        assertEquals(1L, after.tcpConnectSuccesses - before.tcpConnectSuccesses)
        assertEquals(0L, after.tcpConnectFailures - before.tcpConnectFailures)
        assertEquals(128L, after.tcpClientToUpstreamBytes - before.tcpClientToUpstreamBytes)
        assertEquals(64L, after.tcpUpstreamToClientBytes - before.tcpUpstreamToClientBytes)
        assertEquals(1L, after.tcpCopyErrors - before.tcpCopyErrors)
        assertEquals(1L, after.tcpHalfCloseSuccesses - before.tcpHalfCloseSuccesses)
        assertEquals(1L, after.udpClientDatagramsAdmitted - before.udpClientDatagramsAdmitted)
        assertEquals(1L, after.udpUpstreamSendSuccesses - before.udpUpstreamSendSuccesses)
        assertEquals(1L, after.udpUpstreamSendFailures - before.udpUpstreamSendFailures)
        assertEquals(1L, after.udpUpstreamDatagramsReceived - before.udpUpstreamDatagramsReceived)
        assertEquals(1L, after.udpClientResponseForwards - before.udpClientResponseForwards)
        assertEquals(1L, after.udpClientResponseForwardFailures - before.udpClientResponseForwardFailures)
    }
}
