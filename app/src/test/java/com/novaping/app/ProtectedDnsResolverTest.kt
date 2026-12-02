package com.novaping.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class ProtectedDnsResolverTest {
    private val loopback = InetAddress.getLoopbackAddress()

    private fun answer(query: ByteArray, address: ByteArray): ByteArray {
        val response = query.copyOf(query.size + 12 + address.size)
        response[2] = 0x81.toByte()
        response[3] = 0x80.toByte()
        response[6] = 0
        response[7] = 1
        response[8] = 0
        response[9] = 0
        response[10] = 0
        response[11] = 0
        var offset = query.size
        response[offset++] = 0xc0.toByte()
        response[offset++] = 0x0c
        response[offset++] = 0
        response[offset++] = 1
        response[offset++] = 0
        response[offset++] = 1
        response[offset++] = 0
        response[offset++] = 0
        response[offset++] = 0
        response[offset++] = 45
        response[offset++] = 0
        response[offset++] = address.size.toByte()
        address.copyInto(response, offset)
        return response
    }

    @Test
    fun resolvesOverProtectedUdpAndCachesValidatedAnswer() {
        DatagramSocket(null).use { server ->
            server.bind(InetSocketAddress(loopback, 0))
            val serverThread = thread(isDaemon = true) {
                val buffer = ByteArray(512)
                val packet = DatagramPacket(buffer, buffer.size)
                server.receive(packet)
                val query = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
                val response = answer(query, byteArrayOf(9, 9, 9, 9))
                server.send(DatagramPacket(response, response.size, packet.address, packet.port))
            }
            var protected = 0
            val cache = DnsAnswerCache()
            val resolver = ProtectedDnsResolver(
                resolverAddress = loopback,
                protectDatagramSocket = { protected++; true },
                protectTcpSocket = { false },
                resolverPort = server.localPort,
                cache = cache,
                transactionIds = { 0x2345 }
            )
            val result = resolver.resolve("Example.com.", DnsRecordType.A)
            assertNotNull(result)
            assertEquals(1, result!!.size)
            assertArrayEquals(byteArrayOf(9, 9, 9, 9), result[0].addressBytes)
            assertEquals(1, protected)
            assertEquals(1, cache.size())
            serverThread.join(2_000)
        }
    }

    @Test
    fun triesAdvertisedFallbackWhenPrimarySocketProtectionIsRejected() {
        DatagramSocket(null).use { fallbackServer ->
            fallbackServer.bind(InetSocketAddress(loopback, 0))
            val fallbackAddress = fallbackServer.localAddress
            val serverThread = thread(isDaemon = true) {
                val buffer = ByteArray(512)
                val packet = DatagramPacket(buffer, buffer.size)
                fallbackServer.receive(packet)
                val query = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
                val response = answer(query, byteArrayOf(8, 8, 4, 4))
                fallbackServer.send(
                    DatagramPacket(response, response.size, packet.address, packet.port)
                )
            }
            var protectionAttempts = 0
            val resolver = ProtectedDnsResolver(
                resolverAddress = InetAddress.getByName("192.0.2.1"),
                fallbackResolverAddresses = listOf(fallbackAddress),
                protectDatagramSocket = {
                    protectionAttempts++
                    protectionAttempts > 1
                },
                protectTcpSocket = { false },
                resolverPort = fallbackServer.localPort,
                timeoutMillis = 500,
                transactionIds = { 0x6789 }
            )

            val result = resolver.resolve("fallback-path.example", DnsRecordType.A)

            assertNotNull(result)
            assertEquals(1, result!!.size)
            assertArrayEquals(byteArrayOf(8, 8, 4, 4), result[0].addressBytes)
            assertEquals(2, protectionAttempts)
            serverThread.join(2_000)
        }
    }

    @Test
    fun retriesTruncatedUdpResponseOverProtectedTcp() {
        DatagramSocket(null).use { udp ->
            udp.bind(InetSocketAddress(loopback, 0))
            ServerSocket(udp.localPort, 1, loopback).use { tcp ->
                val udpThread = thread(isDaemon = true) {
                    val buffer = ByteArray(512)
                    val packet = DatagramPacket(buffer, buffer.size)
                    udp.receive(packet)
                    val query = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
                    val truncated = query.copyOf().apply {
                        this[2] = 0x83.toByte()
                        this[3] = 0x80.toByte()
                    }
                    udp.send(DatagramPacket(truncated, truncated.size, packet.address, packet.port))
                }
                val tcpThread = thread(isDaemon = true) {
                    tcp.accept().use { client ->
                        val input = DataInputStream(client.getInputStream())
                        val length = input.readUnsignedShort()
                        val query = ByteArray(length).also(input::readFully)
                        val response = answer(query, byteArrayOf(1, 2, 3, 4))
                        val output = DataOutputStream(client.getOutputStream())
                        output.writeShort(response.size)
                        output.write(response)
                        output.flush()
                    }
                }
                var udpProtected = 0
                var tcpProtected = 0
                val resolver = ProtectedDnsResolver(
                    resolverAddress = loopback,
                    protectDatagramSocket = { udpProtected++; true },
                    protectTcpSocket = { tcpProtected++; true },
                    resolverPort = udp.localPort,
                    transactionIds = { 0x4567 }
                )
                val result = resolver.resolve("fallback.example", DnsRecordType.A)
                assertNotNull(result)
                assertEquals(1, result!!.size)
                assertArrayEquals(byteArrayOf(1, 2, 3, 4), result[0].addressBytes)
                assertEquals(1, udpProtected)
                assertEquals(1, tcpProtected)
                udpThread.join(2_000)
                tcpThread.join(2_000)
            }
        }
    }

    @Test
    fun networkChangeReplacesDnsUpstreamsAndInvalidatesPreviousCache() {
        val primaryAddress = loopback
        val replacementAddress = InetAddress.getByName("127.0.0.2")
        DatagramSocket(null).use { primaryServer ->
            primaryServer.bind(InetSocketAddress(primaryAddress, 0))
            DatagramSocket(null).use { replacementServer ->
                replacementServer.bind(InetSocketAddress(replacementAddress, primaryServer.localPort))

                val primaryThread = thread(isDaemon = true) {
                    val packet = DatagramPacket(ByteArray(512), 512)
                    primaryServer.receive(packet)
                    val query = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
                    val response = answer(query, byteArrayOf(1, 1, 1, 1))
                    primaryServer.send(DatagramPacket(response, response.size, packet.address, packet.port))
                }
                val replacementThread = thread(isDaemon = true) {
                    val packet = DatagramPacket(ByteArray(512), 512)
                    replacementServer.receive(packet)
                    val query = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
                    val response = answer(query, byteArrayOf(2, 2, 2, 2))
                    replacementServer.send(DatagramPacket(response, response.size, packet.address, packet.port))
                }

                val cache = DnsAnswerCache()
                val resolver = ProtectedDnsResolver(
                    resolverAddress = primaryAddress,
                    protectDatagramSocket = { true },
                    protectTcpSocket = { false },
                    resolverPort = primaryServer.localPort,
                    timeoutMillis = 500,
                    cache = cache,
                    transactionIds = { 0x2468 }
                )

                val beforeChange = resolver.resolve("network-switch.example", DnsRecordType.A)
                assertNotNull(beforeChange)
                assertArrayEquals(byteArrayOf(1, 1, 1, 1), beforeChange!![0].addressBytes)
                assertEquals(1, cache.size())

                assertTrue(resolver.updateUpstreams(listOf(replacementAddress)))
                assertEquals(0, cache.size())

                val afterChange = resolver.resolve("network-switch.example", DnsRecordType.A)
                assertNotNull(afterChange)
                assertArrayEquals(byteArrayOf(2, 2, 2, 2), afterChange!![0].addressBytes)

                primaryThread.join(2_000)
                replacementThread.join(2_000)
                assertTrue(!primaryThread.isAlive)
                assertTrue(!replacementThread.isAlive)
            }
        }
    }

    @Test
    fun removingAllDnsUpstreamsDisablesResolutionAndClearsCaches() {
        val cache = DnsAnswerCache()
        val resolver = ProtectedDnsResolver(
            resolverAddress = loopback,
            protectDatagramSocket = { false },
            protectTcpSocket = { false },
            cache = cache,
            transactionIds = { 0x1357 }
        )
        cache.put(
            "cached-before-loss.example",
            DnsRecordType.A,
            listOf(DnsAnswer(DnsRecordType.A, byteArrayOf(8, 8, 8, 8), 60))
        )
        assertEquals(1, cache.size())

        assertTrue(!resolver.updateUpstreams(emptyList()))
        assertEquals(0, cache.size())
        assertNull(resolver.resolve("no-upstream.example", DnsRecordType.A))
    }

    @Test
    fun refusesToSendWhenUdpSocketProtectionFails() {
        DatagramSocket(null).use { server ->
            server.bind(InetSocketAddress(loopback, 0))
            server.soTimeout = 250
            val resolver = ProtectedDnsResolver(
                resolverAddress = loopback,
                protectDatagramSocket = { false },
                protectTcpSocket = { false },
                resolverPort = server.localPort,
                transactionIds = { 7 }
            )
            assertNull(resolver.resolve("blocked.example", DnsRecordType.A))
            try {
                server.receive(DatagramPacket(ByteArray(512), 512))
                throw AssertionError("Resolver must not send before socket protection succeeds")
            } catch (_: java.net.SocketTimeoutException) {
                assertTrue(true)
            }
        }
    }


    @Test
    fun triesAdvertisedFallbackWhenPrimaryDnsTimesOut() {
        DatagramSocket(null).use { fallbackServer ->
            fallbackServer.bind(InetSocketAddress(loopback, 0))
            val serverThread = thread(isDaemon = true) {
                val buffer = ByteArray(512)
                val packet = DatagramPacket(buffer, buffer.size)
                fallbackServer.receive(packet)
                val query = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
                val response = answer(query, byteArrayOf(4, 2, 4, 2))
                fallbackServer.send(
                    DatagramPacket(response, response.size, packet.address, packet.port)
                )
            }
            var protectionAttempts = 0
            val resolver = ProtectedDnsResolver(
                resolverAddress = InetAddress.getByName("192.0.2.1"),
                fallbackResolverAddresses = listOf(loopback),
                protectDatagramSocket = { protectionAttempts++; true },
                protectTcpSocket = { false },
                resolverPort = fallbackServer.localPort,
                timeoutMillis = 300,
                transactionIds = { 0x2468 }
            )

            val result = resolver.resolve("timeout-fallback.example", DnsRecordType.A)

            assertNotNull(result)
            assertEquals(1, result!!.size)
            assertArrayEquals(byteArrayOf(4, 2, 4, 2), result[0].addressBytes)
            assertEquals(2, protectionAttempts)
            serverThread.join(2_000)
            assertTrue(!serverThread.isAlive)
        }
    }


    @Test
    fun triesAdvertisedFallbackWhenPrimaryReturnsInvalidDnsResponse() {
        DatagramSocket(null).use { primaryServer ->
            primaryServer.bind(InetSocketAddress(loopback, 0))
            val port = primaryServer.localPort
            val alternateLoopback = InetAddress.getByName("127.0.0.2")
            DatagramSocket(null).use { fallbackServer ->
                fallbackServer.bind(InetSocketAddress(alternateLoopback, port))
                val primaryThread = thread(isDaemon = true) {
                    val packet = DatagramPacket(ByteArray(512), 512)
                    primaryServer.receive(packet)
                    val query = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
                    val invalid = answer(query, byteArrayOf(1, 1, 1, 1)).apply {
                        this[0] = (this[0].toInt() xor 0x01).toByte()
                    }
                    primaryServer.send(
                        DatagramPacket(invalid, invalid.size, packet.address, packet.port)
                    )
                }
                val fallbackThread = thread(isDaemon = true) {
                    val packet = DatagramPacket(ByteArray(512), 512)
                    fallbackServer.receive(packet)
                    val query = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
                    val valid = answer(query, byteArrayOf(7, 7, 7, 7))
                    fallbackServer.send(
                        DatagramPacket(valid, valid.size, packet.address, packet.port)
                    )
                }
                val resolver = ProtectedDnsResolver(
                    resolverAddress = loopback,
                    fallbackResolverAddresses = listOf(alternateLoopback),
                    protectDatagramSocket = { true },
                    protectTcpSocket = { false },
                    resolverPort = port,
                    timeoutMillis = 500,
                    transactionIds = { 0x3579 }
                )

                val result = resolver.resolve("invalid-primary.example", DnsRecordType.A)

                assertNotNull(result)
                assertEquals(1, result!!.size)
                assertArrayEquals(byteArrayOf(7, 7, 7, 7), result[0].addressBytes)
                primaryThread.join(2_000)
                fallbackThread.join(2_000)
                assertTrue(!primaryThread.isAlive)
                assertTrue(!fallbackThread.isAlive)
            }
        }
    }
}
