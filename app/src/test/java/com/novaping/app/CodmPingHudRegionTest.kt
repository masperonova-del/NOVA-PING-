package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodmPingHudRegionTest {
    @Test
    fun mapsReferenceCropTo1600By720Frame() {
        val bounds = CodmPingHudRegion.boundsFor(1600, 720)!!
        assertEquals(1532, bounds.left)
        assertEquals(197, bounds.top)
        assertEquals(1595, bounds.right)
        assertEquals(226, bounds.bottom)
    }

    @Test
    fun scalesCropProportionally() {
        val bounds = CodmPingHudRegion.boundsFor(1280, 576)!!
        assertEquals(1226, bounds.left)
        assertEquals(158, bounds.top)
        assertEquals(1276, bounds.right)
        assertEquals(181, bounds.bottom)
    }

    @Test
    fun rejectsPortraitAndInvalidFrames() {
        assertNull(CodmPingHudRegion.boundsFor(720, 1600))
        assertNull(CodmPingHudRegion.boundsFor(0, 720))
        assertNull(CodmPingHudRegion.boundsFor(1600, 0))
    }
}
