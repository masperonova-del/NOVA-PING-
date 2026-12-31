package com.novaping.app

import android.animation.ValueAnimator
import android.view.View
import android.view.ViewGroup

/**
 * Lightweight presentation-only motion.
 *
 * Animations are isolated from measurement code: they never schedule probes,
 * delay network work, or modify measured timestamps.
 */
internal object NovaMotion {
    private const val ENTRANCE_DURATION_MS = 200L
    private const val ENTRANCE_STAGGER_MS = 16L
    private const val ENTRANCE_OFFSET_PX = 10f
    private const val PULSE_UP_DURATION_MS = 100L
    private const val PULSE_DOWN_DURATION_MS = 120L
    private const val PULSE_SCALE = 1.02f

    private fun canAnimate(view: View): Boolean =
        ValueAnimator.areAnimatorsEnabled() &&
            view.isAttachedToWindow &&
            view.isShown &&
            view.windowVisibility == View.VISIBLE

    /**
     * Animate already-created children into view.
     *
     * Re-entry is safe: any in-flight property animation is cancelled first,
     * hidden/detached children are ignored, and the final translation is reset.
     */
    fun animateEntrance(container: ViewGroup) {
        if (!canAnimate(container)) return

        container.post {
            if (!canAnimate(container)) return@post

            val children = (0 until container.childCount).map { container.getChildAt(it) }
            children.forEachIndexed { index, view ->
                if (!canAnimate(view)) return@forEachIndexed

                view.animate().cancel()
                val startAlpha = view.alpha.coerceIn(0f, 1f)
                view.alpha = if (startAlpha < 0.01f) 0f else startAlpha
                view.translationY = ENTRANCE_OFFSET_PX
                view.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setStartDelay(index * ENTRANCE_STAGGER_MS)
                    .setDuration(ENTRANCE_DURATION_MS)
                    .withEndAction {
                        view.alpha = 1f
                        view.translationY = 0f
                    }
                    .start()
            }
        }
    }

    /** Reveal a page after its visibility has been switched on by navigation. */
    fun reveal(view: View, offsetPx: Float, durationMs: Long = 180L) {
        view.animate().cancel()
        if (!canAnimate(view)) {
            view.alpha = 1f
            view.translationY = 0f
            return
        }
        view.alpha = 0f
        view.translationY = offsetPx
        view.animate()
            .alpha(1f)
            .translationY(0f)
            .setStartDelay(0L)
            .setDuration(durationMs)
            .withEndAction {
                view.alpha = 1f
                view.translationY = 0f
            }
            .start()
    }

    /** A short tactile emphasis for an explicit UI interaction only. */
    fun pulse(view: View) {
        if (!canAnimate(view)) return

        view.animate().cancel()
        view.scaleX = 1f
        view.scaleY = 1f
        view.animate()
            .scaleX(PULSE_SCALE)
            .scaleY(PULSE_SCALE)
            .setDuration(PULSE_UP_DURATION_MS)
            .withEndAction {
                if (!canAnimate(view)) {
                    view.scaleX = 1f
                    view.scaleY = 1f
                    return@withEndAction
                }
                view.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(PULSE_DOWN_DURATION_MS)
                    .start()
            }
            .start()
    }
}
