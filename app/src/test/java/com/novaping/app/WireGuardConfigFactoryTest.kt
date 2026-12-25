package com.novaping.app

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WireGuardConfigFactoryTest {
    private fun key(seed: Byte): String =
        Base64.getEncoder().encodeToString(ByteArray(32) { seed })

    private fun parameters(
        packageName: String = "com.activision.callofduty.shooter"
    ) = WireGuardRelayParameters(
        interfacePrivateKey = key(1),
        interfaceAddressesCidr = listOf("10.66.0.2/32"),
        dnsServers = listOf("1.1.1.1", "2606:4700:4700::1111"),
        peerPublicKey = key(2),
        endpointHost = "relay.example.net",
        endpointPort = 51820,
        selectedGamePackage = packageName
    )

    @Test
    fun buildsSingleAppFullTunnelConfig() {
        val config = WireGuardConfigFactory.build(parameters())

        assertTrue(config.contains("IncludedApplications = com.activision.callofduty.shooter"))
        assertTrue(config.contains("AllowedIPs = 0.0.0.0/0, ::/0"))
        assertTrue(config.contains("Endpoint = relay.example.net:51820"))
        assertFalse(config.contains("ExcludedApplications"))
    }

    @Test
    fun bracketsIpv6Endpoint() {
        val config = WireGuardConfigFactory.build(parameters().copy(endpointHost = "2001:db8::1"))
        assertTrue(config.contains("Endpoint = [2001:db8::1]:51820"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsMalformedPrivateKey() {
        WireGuardConfigFactory.build(parameters().copy(interfacePrivateKey = "not-a-key"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsMalformedPeerKey() {
        WireGuardConfigFactory.build(parameters().copy(peerPublicKey = "not-a-key"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsInvalidInterfaceCidr() {
        WireGuardConfigFactory.build(parameters().copy(interfaceAddressesCidr = listOf("10.999.0.2/32")))
    }


    @Test
    fun buildsDualStackInterfaceAddressConfig() {
        val config = WireGuardConfigFactory.build(
            parameters().copy(
                interfaceAddressesCidr = listOf("10.77.0.2/32", "fd77:77:77::2/128")
            )
        )
        assertTrue(config.contains("Address = 10.77.0.2/32, fd77:77:77::2/128"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsAnyInvalidAddressInDualStackList() {
        WireGuardConfigFactory.build(
            parameters().copy(
                interfaceAddressesCidr = listOf("10.77.0.2/32", "fd77:77:77::2/129")
            )
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsDuplicateInterfaceAddresses() {
        WireGuardConfigFactory.build(
            parameters().copy(
                interfaceAddressesCidr = listOf("10.77.0.2/32", "10.77.0.2/32")
            )
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsHostnameAsDns() {
        WireGuardConfigFactory.build(parameters().copy(dnsServers = listOf("dns.example.net")))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsInvalidPort() {
        WireGuardConfigFactory.build(parameters().copy(endpointPort = 70000))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNovaPingAsIncludedApp() {
        WireGuardConfigFactory.build(parameters(packageName = "com.novaping.app"))
    }

    @Test
    fun keepsKeepaliveConfigurable() {
        val config = WireGuardConfigFactory.build(
            parameters().copy(persistentKeepaliveSeconds = 15)
        )
        assertTrue(config.contains("PersistentKeepalive = 15"))
        assertEquals(1, Regex("\\[Interface]").findAll(config).count())
    }
}
