package ir.hojjat.aethervpn.ui.theme

import android.provider.Settings
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext

/**
 * HA-11/HA-76 (Phase 3): one motion language for Home, and a real
 * Reduced Motion path through all of it.
 *
 * Reduced Motion source: the same signal the old Views power
 * button honoured — Animator Duration Scale == 0,
 * which is what Android's "Remove animations" accessibility
 * setting writes. Read once per composition root; toggling it
 * recreates the activity, so no live observer is needed.
 *
 * Rules when reduced: infinite motion (dome breathing, connecting
 * arc spin, status pulse) stops outright; page slide becomes a
 * short crossfade; every other tween collapses to [reducedMillis]
 * and springs lose overshoot. The default (full-motion) path is
 * the approved feel, only re-timed onto these shared tokens.
 */
val LocalReducedMotion = staticCompositionLocalOf { false }

@Composable
fun rememberReducedMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        try {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE, 1f,
            ) == 0f
        } catch (t: Throwable) {
            false
        }
    }
}

object LigvanMotion {
    // Shared durations (HA-76). tabMillis is HA-49: the approved
    // slide direction/feel is unchanged, 380ms of heaviness is not.
    const val exitMillis = 140
    const val fastMillis = 180
    const val standardMillis = 260
    const val tabMillis = 320
    const val heroMillis = 500
    const val reducedMillis = 80
    // Matches the 500ms speed ticker; with LinearEasing the
    // scroll is continuous, no brake/pause between ticks.
    const val sparklineMillis = 500
    const val arcMillis = 900
    const val breathMillis = 2600
    const val pulseMillis = 900

    val standardEasing: Easing = FastOutSlowInEasing
    val linearEasing: Easing = LinearEasing

    /** HA-81/HA-82: one press spring, barely-there overshoot. */
    fun <T> pressSpring(): SpringSpec<T> =
        spring(dampingRatio = 0.85f, stiffness = 420f)

    /** Indicator glide with no overshoot (segment, HA-52 family). */
    fun <T> glideSpring(): SpringSpec<T> =
        spring(dampingRatio = 1f, stiffness = 420f)
}

/**
 * Shared tween that collapses under Reduced Motion. Use for every
 * Home/dock/shell animation so HA-11 holds by construction.
 */
@Composable
fun <T> motionTween(
    durationMillis: Int,
    easing: Easing = LigvanMotion.standardEasing,
    delayMillis: Int = 0,
): FiniteAnimationSpec<T> {
    val reduced = LocalReducedMotion.current
    return tween(
        durationMillis = if (reduced) {
            minOf(durationMillis, LigvanMotion.reducedMillis)
        } else {
            durationMillis
        },
        delayMillis = if (reduced) 0 else delayMillis,
        easing = easing,
    )
}

val reducedMotion: Boolean
    @Composable @ReadOnlyComposable get() = LocalReducedMotion.current
