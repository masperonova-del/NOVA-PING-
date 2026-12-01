package com.novaping.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnUnderlayConsistencyTest {
    @Test fun acceptsExactlyOneValidatedPhysicalNetworkCandidate() {
        assertTrue(VpnUnderlayConsistency.hasSingleValidatedPhysicalNetwork(1))
    }

    @Test fun rejectsNoValidatedPhysicalNetworkCandidate() {
        assertFalse(VpnUnderlayConsistency.hasSingleValidatedPhysicalNetwork(0))
    }

    @Test fun rejectsMultipleValidatedPhysicalNetworkCandidates() {
        assertFalse(VpnUnderlayConsistency.hasSingleValidatedPhysicalNetwork(2))
        assertFalse(VpnUnderlayConsistency.hasSingleValidatedPhysicalNetwork(3))
    }
}
