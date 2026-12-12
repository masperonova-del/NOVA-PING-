package com.novaping.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticHistoryPolicyTest {
    @Test fun doesNotPersistRunWithNoProbeAttempts() {
        assertFalse(DiagnosticHistoryPolicy.shouldPersist(0))
    }

    @Test fun persistsRunWhenAtLeastOneProbeAttemptCompleted() {
        assertTrue(DiagnosticHistoryPolicy.shouldPersist(1))
        assertTrue(DiagnosticHistoryPolicy.shouldPersist(25))
    }
}
