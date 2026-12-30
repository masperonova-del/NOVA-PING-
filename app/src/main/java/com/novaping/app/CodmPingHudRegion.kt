package com.novaping.app

import android.graphics.Bitmap
import kotlin.math.roundToInt

/**
 * Pure Kotlin crop bounds so geometry tests run on the local JVM without Android
 * framework stubs. Coordinates are calibrated from the user's 1600x720 recording.
 */
data class CodmHudBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

/**
 * Landscape CODM HUD crop calibrated from the user's 1600x720 reference recording.
 * This is a starting calibration, not a universal CODM layout guarantee.
 */
object CodmPingHudRegion {
    private const val REFERENCE_WIDTH = 1600
    private const val REFERENCE_HEIGHT = 720
    private const val LEFT = 1532
    private const val TOP = 197
    private const val RIGHT = 1595
    private const val BOTTOM = 226
    private const val MIN_LANDSCAPE_RATIO = 1.70

    fun boundsFor(width: Int, height: Int): CodmHudBounds? {
        if (width <= 0 || height <= 0) return null
        if (width.toDouble() / height.toDouble() < MIN_LANDSCAPE_RATIO) return null

        val left = (width.toDouble() * LEFT / REFERENCE_WIDTH).roundToInt().coerceIn(0, width - 1)
        val top = (height.toDouble() * TOP / REFERENCE_HEIGHT).roundToInt().coerceIn(0, height - 1)
        val right = (width.toDouble() * RIGHT / REFERENCE_WIDTH).roundToInt().coerceIn(left + 1, width)
        val bottom = (height.toDouble() * BOTTOM / REFERENCE_HEIGHT).roundToInt().coerceIn(top + 1, height)
        return CodmHudBounds(left, top, right, bottom)
    }

    fun crop(frame: Bitmap): Bitmap? {
        val bounds = boundsFor(frame.width, frame.height) ?: return null
        return Bitmap.createBitmap(frame, bounds.left, bounds.top, bounds.width, bounds.height)
    }
}
