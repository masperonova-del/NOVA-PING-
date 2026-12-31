package com.novaping.app

import android.graphics.Color

/**
 * NOVA PING Visual System V4.
 * Presentation-only tokens. Never use these values in network, measurement,
 * decision, routing, VPN, or persistence logic.
 */
internal object NovaVisualTokens {
    // Deep-space surfaces: layered, restrained, and readable.
    val background = Color.rgb(7, 12, 23)
    val panel = Color.rgb(13, 22, 38)
    val panelRaised = Color.rgb(19, 32, 52)
    val panelInset = Color.rgb(8, 16, 29)
    val panelAction = Color.rgb(19, 34, 54)
    val panelGlass = Color.argb(232, 16, 29, 48)

    // Electric-blue / ice-cyan identity with silver typography.
    val accent = Color.rgb(63, 157, 247)
    val accentBorder = Color.rgb(104, 190, 255)
    val accentCyan = Color.rgb(112, 215, 247)
    val accentSoft = Color.rgb(30, 73, 108)
    val accentSilver = Color.rgb(205, 221, 239)

    // Navigation selection: restrained cyan-to-blue emphasis with readable text.
    val navigationSelectedTop = Color.rgb(42, 132, 205)
    val navigationSelectedBottom = Color.rgb(20, 67, 119)
    val navigationSelectedText = Color.rgb(250, 253, 255)
    val textPrimary = Color.rgb(242, 247, 255)
    val textMuted = Color.rgb(145, 165, 190)
    val textQuiet = Color.rgb(103, 126, 154)

    // Semantic status colors reflect supplied application state only.
    val statusInfo = Color.rgb(100, 190, 255)
    val statusSuccess = Color.rgb(105, 220, 166)
    val statusWarning = Color.rgb(255, 194, 112)
    val statusError = Color.rgb(255, 126, 126)
    val statusNeutral = Color.rgb(145, 165, 190)

    // Radar layers. These are decorative and do not represent live probes.
    val radarRing = Color.argb(76, 73, 178, 225)
    val radarAxis = Color.argb(42, 104, 157, 196)
    val radarSweep = Color.rgb(48, 190, 244)
    val radarSweepLine = Color.argb(235, 112, 230, 255)
    val radarNodeActive = Color.rgb(120, 239, 255)
    val radarNodeObserved = Color.rgb(82, 174, 255)
    val radarNodeFailed = Color.rgb(255, 126, 126)
    val radarNodeUnknown = Color.rgb(145, 165, 190)
    val radarReticle = Color.argb(125, 119, 210, 245)
    val radarOuter = Color.argb(115, 75, 146, 194)

    // Borders and depth.
    val borderSubtle = Color.rgb(27, 45, 67)
    val borderDefault = Color.rgb(35, 59, 86)
    val borderStrong = Color.rgb(47, 78, 109)
    val borderAction = Color.rgb(57, 101, 139)
    val glowBlue = Color.argb(52, 55, 157, 255)

    // Geometry in density-independent pixels.
    const val radiusSmallDp = 10
    const val radiusMetricDp = 12
    const val radiusCardDp = 20
    const val radiusNavigationDp = 13
    const val cardInsetDp = 17
    const val cardBottomGapDp = 12
    const val sectionTopInsetDp = 24
    const val sectionBottomInsetDp = 11
}