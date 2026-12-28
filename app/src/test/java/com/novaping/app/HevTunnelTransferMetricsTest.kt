package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Test

class HevTunnelTransferMetricsTest {
    @Test
    fun computesNonNegativeIntervalDeltas() {
        val previous = HevTunnelTransferMetrics(
            tunReadSuccess = 100,
            tunWriteSuccess = 80,
            tunWriteWouldBlock = 7,
            tunWriteError = 2
        )
        val current = HevTunnelTransferMetrics(
            tunReadSuccess = 125,
            tunWriteSuccess = 96,
            tunWriteWouldBlock = 9,
            tunWriteError = 3
        )

        val delta = current.deltaFrom(previous)

        assertEquals(25L, delta.tunReadSuccess)
        assertEquals(16L, delta.tunWriteSuccess)
        assertEquals(2L, delta.tunWriteWouldBlock)
        assertEquals(1L, delta.tunWriteError)
    }

    @Test
    fun treatsCounterResetAsNewIntervalContribution() {
        val previous = HevTunnelTransferMetrics(
            tunReadSuccess = 900,
            tunWriteSuccess = 700,
            tunWriteWouldBlock = 40,
            tunWriteError = 12
        )
        val current = HevTunnelTransferMetrics(
            tunReadSuccess = 4,
            tunWriteSuccess = 3,
            tunWriteWouldBlock = 1,
            tunWriteError = 0
        )

        val delta = current.deltaFrom(previous)

        assertEquals(4L, delta.tunReadSuccess)
        assertEquals(3L, delta.tunWriteSuccess)
        assertEquals(1L, delta.tunWriteWouldBlock)
        assertEquals(0L, delta.tunWriteError)
    }
}
