package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RadioSignalReadingTest {
    @Test fun acceptsFreshGenericSignalLevel() {
        val reading = RadioSignalReading.from(3, 1_000L, 2_000L, 30_000L)
        assertEquals(RadioSignalReading.Availability.AVAILABLE, reading.availability)
        assertEquals(3, reading.level)
    }

    @Test fun marksOldCachedReadingAsStale() {
        val reading = RadioSignalReading.from(2, 1_000L, 32_001L, 30_000L)
        assertEquals(RadioSignalReading.Availability.STALE, reading.availability)
        assertEquals(2, reading.level)
    }

    @Test fun reportsMissingSignalAsUnavailable() {
        val reading = RadioSignalReading.from(null, null, 2_000L, 30_000L)
        assertEquals(RadioSignalReading.Availability.UNAVAILABLE, reading.availability)
        assertNull(reading.level)
    }

    @Test fun rejectsOutOfRangeSignalLevel() {
        val reading = RadioSignalReading.from(5, 1_000L, 2_000L, 30_000L)
        assertEquals(RadioSignalReading.Availability.INVALID, reading.availability)
        assertNull(reading.level)
    }

    @Test fun rejectsFutureTimestamp() {
        val reading = RadioSignalReading.from(1, 3_000L, 2_000L, 30_000L)
        assertEquals(RadioSignalReading.Availability.INVALID, reading.availability)
        assertNull(reading.level)
    }

    @Test fun rejectsNegativeMaximumAge() {
        val reading = RadioSignalReading.from(1, 1_000L, 2_000L, -1L)
        assertEquals(RadioSignalReading.Availability.INVALID, reading.availability)
    }
}
