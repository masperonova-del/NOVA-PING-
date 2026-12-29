package com.novaping.app

import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Loopback SOCKS5 UDP relay for one authenticated TCP control connection.
 *
 * One protected upstream socket is retained for the lifetime of the association.
 * Requests are serialized while that socket is connected to each destination,
 * preserving its source port and letting the OS filter replies from other peers.
 */
internal class LocalSocks5UdpRelay(
    private val protectUpstreamDatagramSocket: (DatagramSocket) -> Boolean,
    private val bindAddress: InetAddress = InetAddress.getLoopbackAddress(),
    private val responseTimeoutMillis: Int = 3_000,
    private val protectedDnsResolver: ProtectedDnsResolver? = null
) : Closeable {
    private val running = AtomicBoolean(false)
    private val workers = Executors.newFixedThreadPool(8) { task ->
        Thread(task, "NovaSocks5UdpWorker").apply { isDaemon = true }
    }
    private val permits = Semaphore(16)
    private val endpointLock = Any()
    private val upstreamLock = Any()
    @Volatile private var relaySocket: DatagramSocket? = null
    @Volatile private var upstreamSocket: DatagramSocket? = null
    @Volatile private var allowedClientAddress: InetAddress? = null
    @Volatile private var expectedClientPort: Int? = null
    @Volatile private var clientEndpoint: InetSocketAddress? = null
    private val receiver = Thread(::receiveLoop, "NovaSocks5UdpReceiver").apply { isDaemon = true }

    val localAddress: InetAddress get() = relaySocket?.localAddress ?: bindAddress
    val localPort: Int get() = relaySocket?.localPort ?: -1
    val isRunning: Boolean get() = running.get()

    @Synchronized
    fun start(tcpPeerAddress: InetAddress, expectedClientPort: Int? = null): Int {
        require(expectedClientPort == null || expectedClientPort in 1..65535)
        check(running.compareAndSet(false, true)) { "UDP relay already started" }
        allowedClientAddress = tcpPeerAddress
        this.expectedClientPort = expectedClientPort
        try {
            // Protect once, before this socket can send traffic through the VPN.
            val upstream = DatagramSocket(null)
            upstream.reuseAddress = false
            upstream.bind(InetSocketAddress(bindAddress, 0))
            if (!protectUpstreamDatagramSocket(upstream)) {
                upstream.close()
                throw IllegalStateException("Impossible de protéger le socket UDP amont")
            }
            upstream.soTimeout = responseTimeoutMillis
            upstreamSocket = upstream

            val local = DatagramSocket(null)
            local.reuseAddress = false
            local.bind(InetSocketAddress(bindAddress, 0))
            relaySocket = local
            receiver.start()
            return local.localPort
        } catch (error: Exception) {
            running.set(false)
            relaySocket?.close()
            relaySocket = null
            upstreamSocket?.close()
            upstreamSocket = null
            throw error
        }
    }

    private fun receiveLoop() {
        val buffer = ByteArray(65_507)
        while (running.get()) {
            try {
                val packet = DatagramPacket(buffer, buffer.size)
                relaySocket?.receive(packet) ?: break
                if (packet.address != allowedClientAddress) continue

                val endpoint = synchronized(endpointLock) {
                    val current = clientEndpoint
                    if (current == null) {
                        if (expectedClientPort != null && packet.port != expectedClientPort) null
                        else InetSocketAddress(packet.address, packet.port).also { clientEndpoint = it }
                    } else if (current.address == packet.address && current.port == packet.port) {
                        current
                    } else {
                        null
                    }
                } ?: continue

                val frame = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
                val datagram = Socks5Codec.parseUdpDatagram(frame) ?: continue
                val destination = when (val address = datagram.destination.address) {
                    is Socks5Address.Ipv4 -> InetAddress.getByAddress(address.bytes)
                    is Socks5Address.Ipv6 -> InetAddress.getByAddress(address.bytes)
                    is Socks5Address.Domain -> protectedDnsResolver?.resolveAddress(address.asciiName) ?: continue
                }
                if (datagram.destination.port !in 1..65535 || !permits.tryAcquire()) continue
                workers.execute {
                    try {
                        forwardOne(datagram.payload, destination, datagram.destination.port, endpoint)
                    } finally {
                        permits.release()
                    }
                }
            } catch (_: SocketException) {
                if (running.get()) close()
            } catch (_: Exception) {
                // Malformed datagrams and transient socket errors are dropped.
            }
        }
    }

    private fun forwardOne(
        payload: ByteArray,
        destination: InetAddress,
        destinationPort: Int,
        client: InetSocketAddress
    ) {
        if (!running.get() || payload.isEmpty()) return
        synchronized(upstreamLock) {
            if (!running.get()) return
            val upstream = upstreamSocket ?: return
            try {
                // A single socket is reused; serialize connect/send/receive so replies
                // cannot be attributed to another in-flight destination.
                upstream.connect(destination, destinationPort)
                upstream.send(DatagramPacket(payload, payload.size))
                val responseBytes = ByteArray(65_507)
                val response = DatagramPacket(responseBytes, responseBytes.size)
                upstream.receive(response)
                if (!running.get()) return

                val sourceAddress = if (response.address.address.size == 4) {
                    Socks5Address.Ipv4(response.address.address)
                } else {
                    Socks5Address.Ipv6(response.address.address)
                }
                val encoded = Socks5Codec.encodeUdpDatagram(
                    Socks5UdpDatagram(
                        Socks5Endpoint(sourceAddress, response.port),
                        response.data.copyOfRange(response.offset, response.offset + response.length)
                    )
                )
                relaySocket?.send(DatagramPacket(encoded, encoded.size, client))
            } catch (_: Exception) {
                // UDP is best-effort; a failed request must not stop the relay.
            } finally {
                runCatching { upstream.disconnect() }
            }
        }
    }

    @Synchronized
    override fun close() {
        if (!running.getAndSet(false)) return
        relaySocket?.close()
        relaySocket = null
        upstreamSocket?.close()
        upstreamSocket = null
        workers.shutdownNow()
        try {
            workers.awaitTermination(1, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
