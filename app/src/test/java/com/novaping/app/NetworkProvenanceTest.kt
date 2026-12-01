package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkProvenanceTest {
    @Test fun directValidatedNetworkIsObserved() {
        val result = NetworkProvenance.assess(
            vpnActive = false,
            activeNetworkValidated = true,
            validatedPhysicalCandidateCount = 0
        )
        assertEquals(NetworkProvenanceLevel.OBSERVED_ACTIVE_NETWORK, result.level)
        assertTrue(result.isUsableForComparison)
    }

    @Test fun directUnvalidatedNetworkIsUnknown() {
        val result = NetworkProvenance.assess(false, false, 0)
        assertEquals(NetworkProvenanceLevel.UNKNOWN, result.level)
        assertFalse(result.isUsableForComparison)
    }

    @Test fun oneVisiblePhysicalNetworkUnderVpnIsOnlyAnInference() {
        val result = NetworkProvenance.assess(true, true, 1)
        assertEquals(NetworkProvenanceLevel.INFERRED_SINGLE_VISIBLE_UNDERLAY, result.level)
        assertTrue(result.isUsableForComparison)
        assertTrue(result.explanation.contains("sans confirmation"))
    }

    @Test fun noVisiblePhysicalNetworkUnderVpnIsUnknown() {
        val result = NetworkProvenance.assess(true, true, 0)
        assertEquals(NetworkProvenanceLevel.UNKNOWN, result.level)
        assertFalse(result.isUsableForComparison)
    }

    @Test fun multipleVisiblePhysicalNetworksUnderVpnAreAmbiguous() {
        val result = NetworkProvenance.assess(true, true, 2)
        assertEquals(NetworkProvenanceLevel.UNKNOWN, result.level)
        assertFalse(result.isUsableForComparison)
    }
}
