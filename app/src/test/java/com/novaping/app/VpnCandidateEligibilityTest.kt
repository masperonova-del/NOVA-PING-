package com.novaping.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnCandidateEligibilityTest {
    @Test fun acceptsExternalVpnWithOneValidatedPhysicalReference() {
        assertTrue(
            VpnCandidateEligibility.isReady(
                vpnTransportActive = true,
                ownNovaTunnelActive = false,
                hasUniqueValidatedPhysicalNetwork = true
            )
        )
    }

    @Test fun rejectsWhenNoVpnTransportIsActive() {
        assertFalse(
            VpnCandidateEligibility.isReady(
                vpnTransportActive = false,
                ownNovaTunnelActive = false,
                hasUniqueValidatedPhysicalNetwork = true
            )
        )
    }

    @Test fun rejectsNovaPingOwnTunnel() {
        assertFalse(
            VpnCandidateEligibility.isReady(
                vpnTransportActive = true,
                ownNovaTunnelActive = true,
                hasUniqueValidatedPhysicalNetwork = true
            )
        )
    }

    @Test fun rejectsMissingOrAmbiguousPhysicalReference() {
        assertFalse(
            VpnCandidateEligibility.isReady(
                vpnTransportActive = true,
                ownNovaTunnelActive = false,
                hasUniqueValidatedPhysicalNetwork = false
            )
        )
    }
}
