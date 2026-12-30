package com.novaping.app

import android.graphics.Bitmap
import android.graphics.Rect
import kotlin.math.roundToInt

/**
 * Landscape CODM HUD crop calibrated from the user's 1600x720 reference recording.
 *
 * Coordinates are normalized against the captured game-content frame. This is a
 * starting calibration, not a universal CODM layout guarantee.
 */
object CodmPingHudRegion {
    private const val LEFT = 1532f / 1600f
    private const val TOP = 197f / 720f
    private const val RIGHT = 1595f / 1600f
    private const val BOTTOM = 226f / 720f
    private const val MIN_LANDSCAPE_RATIO = 1.70f

    fun boundsFor(width: Int, height: Int): Rect? {
        if (width <= 0 || height <= 0) return null
        if (width.toFloat() / height.toFloat() < MIN_LANDSCAPE_RATIO) return null

        val left = (width * LEFT).roundToInt().coerceIn(0, width - 1)
        val top = (height * TOP).roundToInt().coerceIn(0, height - 1)
        val right = (width * RIGHT).roundToInt().coerceIn(left + 1, width)
        val bottom = (height * BOTTOM).roundToInt().coerceIn(top + 1, height)
        return Rect(left, top, right, bottom)
    }

    fun crop(frame: Bitmap): Bitmap? {
        val bounds = boundsFor(frame.width, frame.height) ?: return null
        return Bitmap.createBitmap(frame, bounds.left, bounds.top, bounds.width(), bounds.height())
    }
}
