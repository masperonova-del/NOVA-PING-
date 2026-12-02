package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiRadioIntelligenceTest {
    @Test
    fun classifiesRssiAtDocumentedBoundaries() {
        assertEquals(WifiRadioQuality.EXCELLENT, WifiRadioIntelligence.evaluate(-55, 300, 5180).quality)
        assertEquals(WifiRadioQuality.GOOD, WifiRadioIntelligence.evaluate(-67, 300, 5180).quality)
        assertEquals(WifiRadioQuality.FAIR, WifiRadioIntelligence.evaluate(-75, 72, 2412).quality)
        assertEquals(WifiRadioQuality.WEAK, WifiRadioIntelligence.evaluate(-76, 24, 2412).quality)
    }

    @Test
    fun classifiesWifiBandsWithoutGuessingUnknownFrequencies() {
        assertEquals(WifiRadioBand.GHZ_2_4, WifiRadioIntelligence.evaluate(-60, 100, 2412).band)
        assertEquals(WifiRadioBand.GHZ_5, WifiRadioIntelligence.evaluate(-60, 100, 5180).band)
        assertEquals(WifiRadioBand.GHZ_6, WifiRadioIntelligence.evaluate(-60, 100, 6115).band)
        assertEquals(WifiRadioBand.UNKNOWN, WifiRadioIntelligence.evaluate(-60, 100, null).band)
    }

    @Test
    fun rejectsInvalidRadioMetadataAndDoesNotInventQuality() {
        val result = WifiRadioIntelligence.evaluate(-200, 0, 99)
        assertEquals(WifiRadioQuality.NO_DATA, result.quality)
        assertNull(result.rssiDbm)
        assertNull(result.linkSpeedMbps)
        assertNull(result.frequencyMhz)
        assertEquals(WifiRadioBand.UNKNOWN, result.band)
    }

    @Test
    fun summaryExplicitlySeparatesRadioMetadataFromGameLatency() {
        val summary = WifiRadioIntelligence.evaluate(-80, 24, 2412).summary()
        assertTrue(summary.contains("Signal Wi-Fi : faible"))
        assertTrue(summary.contains("ni ping CODM"))
    }
}
