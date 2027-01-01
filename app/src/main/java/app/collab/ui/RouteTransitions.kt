package app.collab.ui

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import app.collab.NavDirection

private const val SLIDE_MS = 260
private const val FADE_MS = 200

/**
 * Route-level motion: pushed pages slide in over a parallaxed outgoing page, back reverses it
 * (incoming previous page underneath, current page sliding away), and in-place replacements
 * cross-fade.
 */
internal fun AnimatedContentTransitionScope<*>.routeTransition(
    direction: NavDirection,
): ContentTransform = when (direction) {
    NavDirection.Forward -> (
        slideInHorizontally(tween(SLIDE_MS, easing = FastOutSlowInEasing)) { width -> width }
        ).togetherWith(
        slideOutHorizontally(tween(SLIDE_MS, easing = FastOutSlowInEasing)) { width -> -width / 4 },
    ).apply { targetContentZIndex = 1f }

    NavDirection.Back -> (
        slideInHorizontally(tween(SLIDE_MS, easing = FastOutSlowInEasing)) { width -> -width / 4 }
        ).togetherWith(
        slideOutHorizontally(tween(SLIDE_MS, easing = FastOutSlowInEasing)) { width -> width },
    ).apply { targetContentZIndex = -1f }

    NavDirection.Replace -> fadeIn(tween(FADE_MS)).togetherWith(fadeOut(tween(FADE_MS)))
}
