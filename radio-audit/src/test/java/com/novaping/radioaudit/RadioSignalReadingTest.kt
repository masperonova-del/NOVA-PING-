package com.novaping.radioaudit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RadioSignalReadingTest {
    @Test fun cachedValueHasUnknownAge() {
        val reading = RadioSignalReading.cached(3)
        assertEquals(3, reading.level)
        assertEquals(RadioSignalReading.Availability.AGE_UNKNOWN, reading.availability)
        assertNull(reading.receivedAtElapsedMs)
    }

    @Test fun nullCachedValueIsUnavailable() {
        assertEquals(RadioSignalReading.Availability.UNAVAILABLE, RadioSignalReading.cached(null).availability)
    }

    @Test fun callbackValueIsMarkedAsReceived() {
        val reading = RadioSignalReading.callback(2, 1234L)
        assertEquals(2, reading.level)
        assertEquals(1234L, reading.receivedAtElapsedMs)
        assertEquals(RadioSignalReading.Availability.AVAILABLE, reading.availability)
    }

    @Test fun invalidLevelIsRejected() {
        assertEquals(RadioSignalReading.Availability.INVALID, RadioSignalReading.callback(5, 1234L).availability)
    }

    @Test fun negativeTimestampIsRejected() {
        assertEquals(RadioSignalReading.Availability.INVALID, RadioSignalReading.callback(2, -1L).availability)
    }
}
