package com.novaping.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteExperimentGuardTest {
    private fun snapshot(
        transport: NetworkTransport = NetworkTransport.WIFI,
        fingerprint: String = "WIFI:network-1",
        vpnActive: Boolean = false
    ) = ComparisonNetworkSnapshot(transport, fingerprint, vpnActive)

    @Test fun acceptsAnUnchangedValidatedPhysicalNetwork() {
        val guard = RouteExperimentGuard(snapshot())
        assertTrue(guard.validate(snapshot()))
        assertTrue(guard.complete())
    }

    @Test fun abortsWhenPhysicalNetworkIdentityChanges() {
        val guard = RouteExperimentGuard(snapshot())
        assertFalse(guard.validate(snapshot(fingerprint = "WIFI:network-2")))
        assertTrue(guard.isAborted())
        assertFalse(guard.complete())
    }

    @Test fun abortsWhenPhysicalTransportChanges() {
        val guard = RouteExperimentGuard(snapshot())
        assertFalse(guard.validate(snapshot(
            transport = NetworkTransport.CELLULAR,
            fingerprint = "CELLULAR:network-1"
        )))
    }

    @Test fun abortsWhenVpnStateChanges() {
        val guard = RouteExperimentGuard(snapshot())
        assertFalse(guard.validate(snapshot(vpnActive = true)))
    }

    @Test fun abortsWhenNetworkCannotBeVerified() {
        val guard = RouteExperimentGuard(snapshot())
        assertFalse(guard.validate(null))
        assertTrue(guard.abortReason().contains("identifiable"))
    }

    @Test fun cannotResumeAfterAbortOrCompletion() {
        val aborted = RouteExperimentGuard(snapshot())
        aborted.validate(null)
        assertFalse(aborted.validate(snapshot()))

        val completed = RouteExperimentGuard(snapshot())
        assertTrue(completed.complete())
        assertFalse(completed.validate(snapshot()))
    }
}
