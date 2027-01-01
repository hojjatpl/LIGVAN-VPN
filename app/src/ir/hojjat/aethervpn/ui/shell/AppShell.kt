package ir.hojjat.aethervpn.ui.shell

import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import ir.hojjat.aethervpn.Ui
import kotlin.math.hypot
import kotlin.math.max
import ir.hojjat.aethervpn.ui.home.HomeCallbacks
import ir.hojjat.aethervpn.ui.home.HomeContent
import ir.hojjat.aethervpn.ui.home.HomeHost
import ir.hojjat.aethervpn.ui.theme.LigvanMotion
import ir.hojjat.aethervpn.ui.theme.LigvanTheme
import ir.hojjat.aethervpn.ui.theme.reducedMotion

/** Selected tab, owned by MainActivity so back handling can read it. */
class ShellHost {
    val tab = mutableStateOf(0)
}

interface ShellCallbacks {
    fun onTabSelected(index: Int)
    /** Existing Settings view tree (built once, state preserved). */
    fun settingsView(): View
}

/**
 * Single-activity shell (v1.67). Root cause of every previous tab
 * complaint: three separate Activities, each with its own dock
 * implementation. Frame inspection showed the pill gliding in the
 * source window, then a HARD CUT to the destination already settled
 * (page slide invisible), with nav labels overlapping mid-glide in
 * the Views dock. No crossfade existed; the cut + two docks was it.
 *
 * Now: ONE FloatingPillNavBar at the root, above AnimatedContent,
 * never recreated. Tab pages slide directionally in parallel with
 * the pill glide — slide only, no fade, no ghost overlap, no cut.
 * Home is Compose; Locations/Settings keep their existing Views
 * trees and logic, hosted via AndroidView.
 */
fun attachShell(
    activity: ComponentActivity,
    home: HomeHost,
    shell: ShellHost,
    homeCallbacks: HomeCallbacks,
    shellCallbacks: ShellCallbacks,
) {
    activity.setContent {
        // Derived reads only: the 500ms Home ticker push must
        // not recompose the shell/theme/dock. HomeContent reads
        // the full state itself.
        val dark by remember {
            derivedStateOf { home.state.value.dark }
        }
        val english by remember {
            derivedStateOf { home.state.value.english }
        }
        LigvanTheme(darkTheme = dark) {
            CompositionLocalProvider(
                LocalLayoutDirection provides
                    if (english) LayoutDirection.Ltr else LayoutDirection.Rtl
            ) {
                AppShell(home, shell, homeCallbacks, shellCallbacks)
            }
        }
    }
}

@Composable
private fun AppShell(
    home: HomeHost,
    shell: ShellHost,
    homeCallbacks: HomeCallbacks,
    shellCallbacks: ShellCallbacks,
) {
    val english by remember {
        derivedStateOf { home.state.value.english }
    }
    val tab = shell.tab.value
    val colors = LigvanTheme.colors
    val reduced = reducedMotion
    // HA-51: rapid taps coalesce to the latest tab instead of
    // stacking exiting pages (which could steal a hosted Views
    // tree from its exiting page and flicker). The dock pill
    // still answers the tap immediately; the page follows as soon
    // as the current slide finishes (at most one tabMillis).
    var shownTab by remember { mutableStateOf(tab) }
    val transition = updateTransition(shownTab, label = "tabSlide")
    LaunchedEffect(tab, transition.isRunning) {
        if (!transition.isRunning) shownTab = tab
    }
    Box(Modifier.fillMaxSize().background(colors.canvas)) {
        transition.AnimatedContent(
            transitionSpec = {
                if (reduced) {
                    // HA-11: short crossfade, no full-width slide.
                    fadeIn(tween(120)) togetherWith fadeOut(tween(120))
                } else {
                    // Directional slide only (approved feel and
                    // direction unchanged). HA-49: 320ms shared
                    // tab spec instead of a heavy 380ms; HA-50:
                    // the dock pill runs on this exact spec.
                    // Forward (higher index) enters from the end
                    // side: right in LTR, left in RTL.
                    val forward = targetState > initialState
                    val dir = (if (forward) 1 else -1) *
                        (if (english) 1 else -1)
                    val spec = tween<androidx.compose.ui.unit.IntOffset>(
                        durationMillis = LigvanMotion.tabMillis,
                        easing = LigvanMotion.standardEasing)
                    slideInHorizontally(spec) { width -> dir * width } togetherWith
                        slideOutHorizontally(spec) { width -> -dir * width }
                }
            },
        ) { page ->
            // HA-04: the outgoing page must not take touch, focus
            // or TalkBack while it slides away; only the target
            // page is interactive. Slide feel is unchanged.
            val active = page == shownTab
            val focusManager = LocalFocusManager.current
            LaunchedEffect(active) {
                if (!active) focusManager.clearFocus(force = true)
            }
            Box(
                Modifier.fillMaxSize().background(colors.canvas)
                    .then(
                        if (active) Modifier else Modifier
                            .semantics { invisibleToUser() }
                            .pointerInput(page) {
                                awaitPointerEventScope {
                                    while (true) {
                                        awaitPointerEvent(PointerEventPass.Initial)
                                            .changes.forEach { it.consume() }
                                    }
                                }
                            }
                    )
            ) {
                // v2.17: no bottom navigation and no Locations
                // tab (the Home location card/sheet covers it).
                // Page 0 = Home, page 2 = Settings (opened from
                // the Home top bar); any stale page value from
                // an older build lands on Home.
                if (page == 2) {
                    HostedView(active) { shellCallbacks.settingsView() }
                } else {
                    HomeContent(home, homeCallbacks)
                }
            }
        }
        ThemeRevealOverlay(reduced)
    }
}

/**
 * v2.29 circular theme reveal. Ui.toggleTheme captures the
 * old frame (PixelCopy) before recreating the activity and
 * keeps it in statics; here the captured frame is drawn over
 * the new theme and an expanding circle from the theme
 * button is cleared out of it (~480ms, FastOutSlowIn),
 * revealing the new theme underneath. Touches are blocked
 * while it plays so a rapid second tap cannot stack reveals
 * or leave a half-theme; the bitmap is recycled and the
 * holder cleared when it finishes. Reduced Motion never
 * captures (Ui checks), and a stale capture is dropped.
 */
@Composable
private fun ThemeRevealOverlay(reduced: Boolean) {
    val bitmap = remember { Ui.revealBitmap }
    var done by remember { mutableStateOf(bitmap == null) }
    if (done || bitmap == null || reduced) {
        if (bitmap != null && reduced) {
            LaunchedEffect(Unit) { Ui.clearReveal() }
        }
        return
    }
    val fresh = System.currentTimeMillis() - Ui.revealAtMs < 3000
    if (!fresh) {
        LaunchedEffect(Unit) { Ui.clearReveal(); done = true }
        return
    }
    val radius = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        val cx = Ui.revealCx
        val cy = Ui.revealCy
        val maxR = max(
            hypot(cx, cy),
            max(hypot(bitmap.width - cx, cy),
                max(hypot(cx, bitmap.height - cy),
                    hypot(bitmap.width - cx,
                        bitmap.height - cy))))
        radius.animateTo(
            maxR,
            tween(durationMillis = 480,
                easing = FastOutSlowInEasing))
        done = true
        Ui.clearReveal()
    }
    val image = remember(bitmap) { bitmap.asImageBitmap() }
    Canvas(
        Modifier.fillMaxSize()
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent(PointerEventPass.Initial)
                            .changes.forEach { it.consume() }
                    }
                }
            }
    ) {
        val r = radius.value
        with(drawContext.canvas) {
            saveLayer(
                Rect(Offset.Zero, size), Paint())
            drawImage(
                image,
                dstOffset = IntOffset.Zero,
                dstSize = IntSize(
                    size.width.toInt(), size.height.toInt()))
            if (r > 0f) {
                drawCircle(
                    color = Color.Black,
                    radius = r,
                    center = Offset(Ui.revealCx, Ui.revealCy),
                    blendMode = BlendMode.Clear)
            }
            restore()
        }
    }
}

/** Host a cached Views tree; detach first if a rapid re-switch left
 *  it parented to an exiting page. */
@Composable
private fun HostedView(active: Boolean, provider: () -> View) {
    AndroidView(
        factory = {
            val view = provider()
            (view.parent as? ViewGroup)?.removeView(view)
            view
        },
        update = { view ->
            // HA-04 (Views pages): hide from accessibility and
            // block descendant focus while sliding out.
            view.importantForAccessibility = if (active) {
                View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            } else {
                View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }
            if (view is ViewGroup) {
                view.descendantFocusability = if (active) {
                    ViewGroup.FOCUS_BEFORE_DESCENDANTS
                } else {
                    ViewGroup.FOCUS_BLOCK_DESCENDANTS
                }
            }
        },
        modifier = Modifier.fillMaxSize(),
    )
}
