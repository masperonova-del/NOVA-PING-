package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class RelayActivationGateTest {
    private fun candidate(
        security: RelayTransportSecurity = RelayTransportSecurity.ENCRYPTED_AND_AUTHENTICATED,
        identityVerified: Boolean = true,
        udp: Boolean = true,
        healthy: Boolean = true
    ) = RelayCandidate(
        id = "relay-test-1",
        host = "relay.example.net",
        port = 51820,
        transportSecurity = security,
        udpSupported = udp,
        serverIdentityVerified = identityVerified,
        healthCheckPassed = healthy
    )

    private fun context(
        approved: Boolean = true,
        vpnConsent: Boolean = true,
        currentNetwork: String = "wifi-a",
        measuredNetwork: String = "wifi-a"
    ) = RelayActivationContext(
        userApproved = approved,
        vpnConsentPresent = vpnConsent,
        physicalNetworkFingerprint = currentNetwork,
        comparisonNetworkFingerprint = measuredNetwork
    )

    @Test fun missingCandidateRequiresConfiguration() {
        val result = RelayActivationGate.evaluate(null, context())
        assertEquals(RelayGateAction.COLLECT_CONFIGURATION, result.action)
        assertFalse(result.canStartTunnel)
    }

    @Test fun rejectsUnencryptedRemoteSocksCredentials() {
        val result = RelayActivationGate.evaluate(
            candidate(RelayTransportSecurity.UNENCRYPTED), context()
        )
        assertEquals(RelayGateAction.REJECT_INSECURE_CANDIDATE, result.action)
        assertFalse(result.canStartTunnel)
    }

    @Test fun rejectsMalformedHostAndPort() {
        val badHost = candidate().copy(host = "https://relay.example.net/path")
        val badPort = candidate().copy(port = 70_000)
        assertEquals(
            RelayGateAction.COLLECT_CONFIGURATION,
            RelayActivationGate.evaluate(badHost, context()).action
        )
        assertEquals(
            RelayGateAction.COLLECT_CONFIGURATION,
            RelayActivationGate.evaluate(badPort, context()).action
        )
    }

    @Test fun requiresCryptographicServerIdentity() {
        val result = RelayActivationGate.evaluate(
            candidate(identityVerified = false), context()
        )
        assertEquals(RelayGateAction.VERIFY_SERVER_IDENTITY, result.action)
        assertFalse(result.canStartTunnel)
    }

    @Test fun requiresUdpSupportForGamingScope() {
        val result = RelayActivationGate.evaluate(candidate(udp = false), context())
        assertEquals(RelayGateAction.REJECT_INSECURE_CANDIDATE, result.action)
        assertFalse(result.canStartTunnel)
    }

    @Test fun requiresSuccessfulHealthCheck() {
        val result = RelayActivationGate.evaluate(candidate(healthy = false), context())
        assertEquals(RelayGateAction.RUN_HEALTH_CHECK, result.action)
        assertFalse(result.canStartTunnel)
    }

    @Test fun invalidatesEvidenceWhenPhysicalNetworkChanges() {
        val result = RelayActivationGate.evaluate(
            candidate(), context(currentNetwork = "cellular-b")
        )
        assertEquals(RelayGateAction.HOLD_NETWORK_CHANGED, result.action)
        assertFalse(result.canStartTunnel)
    }

    @Test fun requiresAndroidVpnConsent() {
        val result = RelayActivationGate.evaluate(
            candidate(), context(vpnConsent = false)
        )
        assertEquals(RelayGateAction.REQUEST_USER_APPROVAL, result.action)
        assertFalse(result.canStartTunnel)
    }

    @Test fun requiresExplicitUserApproval() {
        val result = RelayActivationGate.evaluate(
            candidate(), context(approved = false)
        )
        assertEquals(RelayGateAction.REQUEST_USER_APPROVAL, result.action)
        assertFalse(result.canStartTunnel)
    }

    @Test fun evenFullyValidatedCandidateCannotStartUntilConnectorExists() {
        val result = RelayActivationGate.evaluate(candidate(), context())
        assertEquals(
            RelayGateAction.READY_FOR_SEPARATE_TUNNEL_IMPLEMENTATION,
            result.action
        )
        assertFalse(result.canStartTunnel)
    }
}
