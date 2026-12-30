package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodmPingHudRegionTest {
    @Test
    fun mapsReferenceCropTo1600By720Frame() {
        val bounds = CodmPingHudRegion.boundsFor(1600, 720)!!
        assertEquals("bounds=$bounds", 1532, bounds.left)
        assertEquals("bounds=$bounds", 197, bounds.top)
        assertEquals("bounds=$bounds", 1595, bounds.right)
        assertEquals("bounds=$bounds", 226, bounds.bottom)
    }

    @Test
    fun scalesCropProportionally() {
        val bounds = CodmPingHudRegion.boundsFor(1280, 576)!!
        assertEquals("bounds=$bounds", 1226, bounds.left)
        assertEquals("bounds=$bounds", 158, bounds.top)
        assertEquals("bounds=$bounds", 1276, bounds.right)
        assertEquals("bounds=$bounds", 181, bounds.bottom)
    }

    @Test
    fun rejectsPortraitAndInvalidFrames() {
        assertNull(CodmPingHudRegion.boundsFor(720, 1600))
        assertNull(CodmPingHudRegion.boundsFor(0, 720))
        assertNull(CodmPingHudRegion.boundsFor(1600, 0))
    }
}
