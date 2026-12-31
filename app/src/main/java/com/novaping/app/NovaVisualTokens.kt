package com.novaping.app

import android.graphics.Color

/**
 * Shared visual tokens for the NOVA PING Android interface.
 *
 * Presentation-only values: these tokens must never influence network state,
 * measurement, routing, or VPN behavior.
 */
internal object NovaVisualTokens {
    // Core surfaces
    val background = Color.rgb(10, 15, 27)
    val panel = Color.rgb(21, 29, 47)
    val panelRaised = Color.rgb(13, 22, 38)
    val panelInset = Color.rgb(12, 20, 34)
    val panelAction = Color.rgb(17, 29, 47)

    // Text and accents
    val accent = Color.rgb(64, 160, 255)
    val accentBorder = Color.rgb(94, 157, 255)
    val textPrimary = Color.WHITE
    val textMuted = Color.rgb(160, 174, 195)

    // Semantic status colors for truthful UI state presentation.
    val statusInfo = Color.rgb(92, 177, 255)
    val statusSuccess = Color.rgb(100, 210, 150)
    val statusWarning = Color.rgb(255, 190, 110)
    val statusError = Color.rgb(255, 150, 130)
    val statusNeutral = Color.rgb(160, 174, 195)

    // Radar state colors: presentation mirrors supplied state; it never infers health.
    val radarRing = Color.argb(100, 45, 185, 235)
    val radarAxis = Color.argb(70, 70, 150, 190)
    val radarSweep = Color.rgb(35, 190, 245)
    val radarSweepLine = Color.argb(220, 85, 225, 255)
    val radarNodeActive = Color.rgb(93, 230, 255)
    val radarNodeObserved = Color.rgb(75, 170, 255)
    val radarNodeFailed = Color.rgb(255, 105, 105)
    val radarNodeUnknown = Color.rgb(155, 170, 185)

    // Borders
    val borderSubtle = Color.rgb(31, 46, 67)
    val borderDefault = Color.rgb(37, 53, 76)
    val borderStrong = Color.rgb(39, 58, 82)
    val borderAction = Color.rgb(53, 78, 108)

    // Geometry in density-independent pixels; convert with Resources.displayMetrics.
    const val radiusSmallDp = 10
    const val radiusMetricDp = 11
    const val radiusCardDp = 16
    const val radiusNavigationDp = 12
    const val cardInsetDp = 14
    const val cardBottomGapDp = 10
    const val sectionTopInsetDp = 22
    const val sectionBottomInsetDp = 10
}
