package com.novaping.app

import android.animation.ValueAnimator
import android.view.View
import android.view.ViewGroup

/**
 * Lightweight presentation-only motion.
 *
 * Animations are deliberately isolated from measurement code: they never
 * schedule probes, delay network work, or modify measured timestamps.
 */
internal object NovaMotion {
    fun animateAppEntrance(
        brandMark: View,
        brandTitle: View,
        brandTagline: View,
        firstPage: ViewGroup,
        navigation: View
    ) {
        if (!ValueAnimator.areAnimatorsEnabled()) return

        brandMark.alpha = 0f
        brandMark.scaleX = 0.82f
        brandMark.scaleY = 0.82f
        brandTitle.alpha = 0f
        brandTitle.translationY = 10f
        brandTagline.alpha = 0f
        brandTagline.translationY = 8f
        firstPage.alpha = 0f
        firstPage.translationY = 14f
        navigation.alpha = 0f
        navigation.translationY = 8f

        brandMark.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(420L)
            .start()
        brandTitle.animate()
            .alpha(1f)
            .translationY(0f)
            .setStartDelay(90L)
            .setDuration(320L)
            .start()
        brandTagline.animate()
            .alpha(1f)
            .translationY(0f)
            .setStartDelay(150L)
            .setDuration(300L)
            .start()
        firstPage.animate()
            .alpha(1f)
            .translationY(0f)
            .setStartDelay(210L)
            .setDuration(360L)
            .start()
        navigation.animate()
            .alpha(1f)
            .translationY(0f)
            .setStartDelay(250L)
            .setDuration(320L)
            .start()
    }

    fun pulse(view: View) {
        if (!ValueAnimator.areAnimatorsEnabled()) return
        view.animate().cancel()
        view.scaleX = 1f
        view.scaleY = 1f
        view.animate()
            .scaleX(1.025f)
            .scaleY(1.025f)
            .setDuration(110L)
            .withEndAction {
                view.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(130L)
                    .start()
            }
            .start()
    }
}
