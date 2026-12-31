package com.novaping.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.SweepGradient
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.min

/**
 * Presentation-only radar for NOVA PING.
 *
 * Nodes are supplied by the existing UI state; this view never performs probes,
 * resolves hosts, changes routes, or infers network health.
 */
internal class NovaRadarView(context: Context) : View(context) {
    enum class NodeState { OBSERVED, ACTIVE, FAILED, UNKNOWN }

    data class Node(
        val id: String,
        /** Normalized horizontal position in the radar, from -1f to 1f. */
        val x: Float,
        /** Normalized vertical position in the radar, from -1f to 1f. */
        val y: Float,
        val state: NodeState = NodeState.OBSERVED
    )

    private val density = resources.displayMetrics.density
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.8f * density
    }
    private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val sweepLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val detailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {\n        style = Paint.Style.STROKE\n        strokeWidth = 1f * density\n        strokeCap = Paint.Cap.ROUND\n    }\n    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }\n    private val nodePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val nodeRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
    }

    private var nodes: List<Node> = emptyList()
    private var sweepAngle = 0f
    private var scanning = false
    private var animator: ValueAnimator? = null

    init {
        contentDescription = "Radar NOVA PING. Visualisation des destinations fournies par l'application."
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        isFocusable = false
    }

    /** Update only from verified application state; no synthetic nodes are generated. */
    fun submitNodes(value: List<Node>) {
        nodes = value.filter {
            it.id.isNotBlank() && it.x.isFinite() && it.y.isFinite()
        }.map {
            it.copy(x = it.x.coerceIn(-1f, 1f), y = it.y.coerceIn(-1f, 1f))
        }
        invalidate()
    }

    /** Controls the decorative sweep; it does not start or stop network measurement. */
    fun setScanning(enabled: Boolean) {
        if (scanning == enabled) return
        scanning = enabled
        syncAnimator()
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncAnimator()
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncAnimator()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        syncAnimator()
    }

    private fun syncAnimator() {
        val shouldAnimate = scanning &&
            isAttachedToWindow &&
            isShown &&
            windowVisibility == View.VISIBLE &&
            ValueAnimator.areAnimatorsEnabled()

        if (!shouldAnimate) {
            animator?.cancel()
            animator = null
            sweepAngle = 0f
            invalidate()
            return
        }
        if (animator != null) return

        animator = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 4200L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                sweepAngle = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val side = min(width, height).toFloat()
        if (side <= 0f) return

        val cx = width / 2f
        val cy = height / 2f
        val radius = side * 0.43f
        val save = canvas.save()
        canvas.translate(cx, cy)

        ringPaint.color = NovaVisualTokens.radarRing
        for (fraction in floatArrayOf(0.25f, 0.5f, 0.75f, 1f)) {
            canvas.drawCircle(0f, 0f, radius * fraction, ringPaint)
        }

        axisPaint.color = NovaVisualTokens.radarAxis
        canvas.drawLine(-radius, 0f, radius, 0f, axisPaint)
        canvas.drawLine(0f, -radius, 0f, radius, axisPaint)

        // Fine perimeter graduations and a restrained center reticle add depth
        // without implying that the decorative sweep is a network measurement.
        ringPaint.color = NovaVisualTokens.radarOuter
        ringPaint.strokeWidth = 1.25f * density
        canvas.drawCircle(0f, 0f, radius + 5f * density, ringPaint)
        detailPaint.color = NovaVisualTokens.radarReticle
        for (degree in 0 until 360 step 15) {
            val angle = Math.toRadians(degree.toDouble())
            val major = degree % 45 == 0
            val inner = radius + (if (major) 1f else 3f) * density
            val outer = radius + (if (major) 8f else 5f) * density
            canvas.drawLine(
                kotlin.math.cos(angle).toFloat() * inner,
                kotlin.math.sin(angle).toFloat() * inner,
                kotlin.math.cos(angle).toFloat() * outer,
                kotlin.math.sin(angle).toFloat() * outer,
                detailPaint
            )
        }
        corePaint.shader = RadialGradient(
            0f, 0f, radius * 0.34f,
            intArrayOf(Color.argb(34, 61, 185, 255), Color.TRANSPARENT),
            null, android.graphics.Shader.TileMode.CLAMP
        )
        canvas.drawCircle(0f, 0f, radius * 0.34f, corePaint)
        corePaint.shader = null
        detailPaint.color = NovaVisualTokens.radarReticle
        canvas.drawCircle(0f, 0f, 3.5f * density, detailPaint)
        canvas.drawLine(-7f * density, 0f, 7f * density, 0f, detailPaint)
        canvas.drawLine(0f, -7f * density, 0f, 7f * density, detailPaint)

        if (scanning && ValueAnimator.areAnimatorsEnabled()) {
            val colors = intArrayOf(
                Color.TRANSPARENT,
                Color.argb(0, Color.red(NovaVisualTokens.radarSweep), Color.green(NovaVisualTokens.radarSweep), Color.blue(NovaVisualTokens.radarSweep)),
                Color.argb(62, Color.red(NovaVisualTokens.radarSweep), Color.green(NovaVisualTokens.radarSweep), Color.blue(NovaVisualTokens.radarSweep)),
                Color.argb(0, Color.red(NovaVisualTokens.radarSweep), Color.green(NovaVisualTokens.radarSweep), Color.blue(NovaVisualTokens.radarSweep))
            )
            val positions = floatArrayOf(0f, 0.72f, 0.96f, 1f)
            sweepPaint.shader = SweepGradient(0f, 0f, colors, positions)
            val sweepSave = canvas.save()
            canvas.rotate(sweepAngle)
            canvas.drawCircle(0f, 0f, radius, sweepPaint)
            sweepPaint.shader = null
            sweepLinePaint.color = NovaVisualTokens.radarSweepLine
            canvas.drawLine(0f, 0f, radius, 0f, sweepLinePaint)
            canvas.restoreToCount(sweepSave)
        }

        nodes.forEach { node ->
            val nx = node.x * radius
            val ny = node.y * radius
            val color = when (node.state) {
                NodeState.ACTIVE -> NovaVisualTokens.radarNodeActive
                NodeState.OBSERVED -> NovaVisualTokens.radarNodeObserved
                NodeState.FAILED -> NovaVisualTokens.radarNodeFailed
                NodeState.UNKNOWN -> NovaVisualTokens.radarNodeUnknown
            }
            nodeRingPaint.color = Color.argb(115, Color.red(color), Color.green(color), Color.blue(color))
            nodePaint.color = color
            canvas.drawCircle(nx, ny, 6f * density, nodeRingPaint)
            canvas.drawCircle(nx, ny, 2.8f * density, nodePaint)
        }

        canvas.restoreToCount(save)
    }
}
