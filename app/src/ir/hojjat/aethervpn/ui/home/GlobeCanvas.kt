package ir.hojjat.aethervpn.ui.home

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import kotlin.math.acos
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.clearAndSetSemantics
import ir.hojjat.aethervpn.ui.theme.reducedMotion
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * v2.05: the Home globe, drawn and animated entirely in code —
 * no background photo. A dotted-earth orthographic projection
 * (land points in [GlobeLand]) with orbit rings, travelling
 * satellite nodes, a solid emerald route arc into the
 * apricot country hotspot, and a solid rim arc.
 *
 * When a country is known the globe smoothly rotates until that
 * country is centred horizontally and sits in the visible upper
 * globe (above the power button), then stops dead there — no
 * sway, no drift, no rotation at all once connected. While connecting the
 * target is the selected country; once connected MainActivity
 * passes only the verified exit country, so the hotspot never
 * claims a place the tunnel did not prove. Unknown country =
 * slow idle drift and no hotspot. Disconnected = dim slow drift,
 * error = muted red hotspot plus the red status light below,
 * Reduced Motion = one composed
 * frame already facing the country.
 *
 * Animation state is held in State objects and read ONLY inside
 * the Canvas draw block, so frames redraw this canvas without
 * recomposing Home. (v2.09 read elapsed/viewLat/centerLon as
 * drawGlobe arguments evaluated during composition, so every
 * animation frame recomposed the globe subtree at 60fps.)
 * Land projection uses precomputed unit vectors (GlobeLand)
 * and native drawPoints over reused FloatArray buckets — no
 * per-frame trig, no boxed Offset lists.
 */
@Composable
internal fun GlobeCanvas(
    dark: Boolean,
    status: Int,
    flagCode: String,
    alpha: State<Float>,
    modifier: Modifier = Modifier,
    // v2.23: true while the location sheet covers Home —
    // the frame loop stops entirely (last frame stays drawn)
    // and resumes from the same rotation/clock on dismiss,
    // instead of rendering at full vsync behind a 94% sheet.
    paused: Boolean = false,
) {
    val reduced = reducedMotion
    val home = remember(flagCode) { countryLatLon(flagCode) }
    val elapsedState = remember { mutableFloatStateOf(0f) }
    // Start facing Europe (reference composition); the first
    // known country then visibly rotates into place.
    val viewLatState = remember { mutableFloatStateOf(IDLE_VIEW_LAT) }
    val centerLonState = remember { mutableFloatStateOf(12f) }
    // v2.14: hand rotation. While dragging the auto-turn pauses;
    // on release a connected globe eases back to the verified
    // exit country, a disconnected one keeps the fling inertia
    // and then resumes its slow drift from there.
    val draggingState = remember { mutableStateOf(false) }
    // Connected zoom: radius scale eases to 1.28 only when a
    // verified country is known; unknown country stays 1.0.
    val zoomState = remember { mutableFloatStateOf(1f) }
    val velLonState = remember { mutableFloatStateOf(0f) }
    val velLatState = remember { mutableFloatStateOf(0f) }
    // v2.21/v2.25: light splash on the transition INTO a status
    // that carries one — green into connected (2), red into
    // error (3) — once per entry. splashStart is the elapsed
    // clock at that moment, -1 = no splash, and splashStatus
    // pins the splash to the state that triggered it so a stale
    // start time can never draw in the next state's colour.
    // prevStatus starts at the first status seen, so opening
    // Home already connected / already in error shows only the
    // settled glow, no splash replay. Idle (0) and connecting
    // (1) clear the light and look exactly as before.
    val splashStartState = remember { mutableFloatStateOf(-1f) }
    val splashStatusState = remember {
        mutableStateOf(GlobeLight.NONE)
    }
    val prevStatusState = remember { mutableStateOf(status) }
    LaunchedEffect(status, reduced) {
        val was = prevStatusState.value
        prevStatusState.value = status
        if (GlobeLight.shouldSplash(was, status, reduced)) {
            splashStatusState.value = status
            splashStartState.floatValue = elapsedState.floatValue
        } else if (reduced ||
            GlobeLight.glowStatus(status) == GlobeLight.NONE
        ) {
            splashStatusState.value = GlobeLight.NONE
            splashStartState.floatValue = -1f
        }
    }
    val highlightIdx = remember(flagCode) {
        GlobeLand.indexOfCountry(flagCode)
    }
    val highlightCount = remember(highlightIdx) {
        if (highlightIdx < 0) 0
        else GlobeLand.countryIndex.count {
            (it.toInt() and 0xFF) == highlightIdx
        }
    }

    // v2.28 globe colour by state: light theme land dots are
    // BLACK (#121407) while disconnected/connecting and turn
    // emerald GREEN (#0B7A6B,
    // readable on white) only once really connected, over the
    // exact emerald stepped glow; dark theme dots are WHITE
    // (#E0E0E0) and turn bright emerald (#2BD9B4) on connect. Error is red in both
    // (#DC2626 light / #FF3333 dark) with the red light, so it
    // never looks connected. The colour animates over ~450ms
    // with the splash; the animated value is read only inside
    // the Canvas draw blocks, so the static land layer repaints
    // during that short transition (like a rotation frame) and
    // never per frame once settled. Reduced Motion = instant.
    val landColorState = animateColorAsState(
        targetValue = landDotColor(dark, status),
        animationSpec = tween(if (reduced) 0 else 450),
        label = "globeLandColor",
    )

    LaunchedEffect(reduced, status, flagCode, paused) {
        if (paused) return@LaunchedEffect
        if (reduced) {
            elapsedState.floatValue = 0f
            zoomState.floatValue =
                if (status == 2 && home != null) CONNECTED_ZOOM else 1f
            if (home != null && status != 0) {
                viewLatState.floatValue = targetViewLat(home.first)
                centerLonState.floatValue = home.second
            } else {
                viewLatState.floatValue = IDLE_VIEW_LAT
                centerLonState.floatValue = 12f
            }
            return@LaunchedEffect
        }
        var lastNs = -1L
        while (true) {
            withFrameNanos { now ->
                if (lastNs < 0L) {
                    lastNs = now
                    return@withFrameNanos
                }
                // v2.20 root cause of the auto-rotation judder:
                // idle drift / fling / connecting were frame-
                // capped (100/40ms = 10-25fps) while a hand drag
                // writes rotation state on every touch event and
                // redraws at full vsync — same draw cost, very
                // different smoothness. So: full vsync whenever
                // the globe itself is moving (drift, fling, turn
                // to destination, return after drag), with a
                // nanosecond clock so dt is not quantised to
                // whole milliseconds. The cap now applies only
                // when the globe is perfectly still (connected
                // and centred): then rotation state does not
                // change, the static layer is not redrawn at
                // all, and only the cheap pulse/spark/orbit
                // overlay ticks at ~15fps.
                // v2.21/v2.25: the green/red splash also runs at
                // full vsync — at the settled ~15fps cap its
                // expanding light would step visibly. Once it
                // finishes the cap (and the cheap overlay-only
                // tick) resumes, in error exactly as connected,
                // so a settled red glow costs no full-rate work.
                val splashActive = splashStartState.floatValue >= 0f &&
                    splashStatusState.value == status &&
                    elapsedState.floatValue - splashStartState.floatValue <
                        GlobeLight.SPLASH_SECONDS
                val settled =
                    GlobeLight.glowStatus(status) != GlobeLight.NONE &&
                    home != null && !splashActive &&
                    abs(wrapDelta(home.second - centerLonState.floatValue)) < 0.05f &&
                    abs(targetViewLat(home.first) - viewLatState.floatValue) < 0.05f &&
                    abs(zoomState.floatValue - CONNECTED_ZOOM) < 0.002f
                val frameNs = if (settled) 66_000_000L else 0L
                if (now - lastNs < frameNs) {
                    return@withFrameNanos
                }
                val dt = ((now - lastNs) / 1_000_000_000f)
                    .coerceIn(0f, 0.12f)
                lastNs = now
                elapsedState.floatValue += dt
                var viewLat = viewLatState.floatValue
                var centerLon = centerLonState.floatValue
                val zoomTarget =
                    if (status == 2 && home != null) CONNECTED_ZOOM else 1f
                val zoom = zoomState.floatValue +
                    (zoomTarget - zoomState.floatValue) *
                        (1f - exp(-dt * 2.6f))
                zoomState.floatValue =
                    if (abs(zoomTarget - zoom) < 0.002f) zoomTarget else zoom
                if (draggingState.value) {
                    // Hand on the globe: it stays where the
                    // finger puts it (drag updates the states).
                } else if (home == null || status == 0) {
                    // Fling inertia after a hand spin, decaying
                    // into the idle drift below.
                    if (abs(velLonState.floatValue) > 1f ||
                        abs(velLatState.floatValue) > 1f
                    ) {
                        centerLon = wrapLon(
                            centerLon + velLonState.floatValue * dt)
                        viewLat = (viewLat +
                            velLatState.floatValue * dt)
                            .coerceIn(-65f, 65f)
                        val decay = exp(-dt * 1.6f)
                        velLonState.floatValue *= decay
                        velLatState.floatValue *= decay
                    } else {
                        centerLon = wrapLon(centerLon + dt * 2f)
                        viewLat += (IDLE_VIEW_LAT - viewLat) *
                            (1f - exp(-dt * 0.8f))
                    }
                } else if (home != null && status != 0) {
                    // Centre the country: longitude exact, latitude
                    // offset so the hotspot lands above the power
                    // button instead of hidden behind it. The turn
                    // is fast (well under a second even across the
                    // planet) and, once connected, the globe stops
                    // exactly on the country and never moves again.
                    val latTarget = targetViewLat(home.first)
                    val lonTarget = home.second
                    val maxSpeed = when (status) {
                        1 -> 300f
                        2 -> 380f
                        else -> 90f
                    }
                    val gain = when (status) {
                        1 -> 3.4f
                        2 -> 4.2f
                        else -> 1.4f
                    }
                    viewLat += approachStep(
                        latTarget - viewLat, dt, maxSpeed, gain)
                    centerLon = wrapLon(
                        centerLon + approachStep(
                            wrapDelta(lonTarget - centerLon),
                            dt, maxSpeed, gain))
                    // Snap the last fraction so connected/error
                    // means perfectly still, not asymptotically
                    // creeping (and the settled frame cap above
                    // can actually engage in both states).
                    if (GlobeLight.glowStatus(status) !=
                        GlobeLight.NONE &&
                        abs(wrapDelta(lonTarget - centerLon)) < 0.05f &&
                        abs(latTarget - viewLat) < 0.05f
                    ) {
                        centerLon = lonTarget
                        viewLat = latTarget
                    }
                }
                if (viewLat != viewLatState.floatValue) {
                    viewLatState.floatValue = viewLat
                }
                if (centerLon != centerLonState.floatValue) {
                    centerLonState.floatValue = centerLon
                }
            }
        }
    }
    // Depth buckets reused across frames as raw xy FloatArrays
    // for native drawPoints (ArrayList<Offset> boxed every point
    // every frame). Sized for the worst case: all points in one
    // bucket.
    val buckets = remember {
        Array(BUCKETS) { FloatArray(GlobeLand.count * 2) }
    }
    val bucketCounts = remember { IntArray(BUCKETS) }
    val highlightPts = remember { FloatArray(GlobeLand.count * 2) }
    val highlightN = remember { IntArray(1) }
    val dotPaint = remember {
        android.graphics.Paint().apply {
            style = android.graphics.Paint.Style.STROKE
            strokeCap = android.graphics.Paint.Cap.ROUND
            isAntiAlias = false
        }
    }

    // v2.17 light globe: three stacked canvases. The middle
    // (sphere, land dots, rim, route arc, hotspot core) reads
    // only rotation/status/alpha, so once the globe settles it
    // is drawn once and never redrawn per frame; only the two
    // thin orbit/pulse overlays read the clock. Before, one
    // canvas read elapsed and repainted all ~6k dots, glows
    // and arcs at 10-15fps forever, even perfectly still.
    Box(
        modifier.clearAndSetSemantics { }
            .pointerInput(status, flagCode, reduced) {
                val degPerPx = 180f / (size.width * 0.89f)
                detectDragGestures(
                    onDragStart = {
                        draggingState.value = true
                        velLonState.floatValue = 0f
                        velLatState.floatValue = 0f
                    },
                    onDragEnd = {
                        draggingState.value = false
                        if (reduced && home != null && status != 0) {
                            viewLatState.floatValue =
                                targetViewLat(home.first)
                            centerLonState.floatValue = home.second
                        }
                    },
                    onDragCancel = { draggingState.value = false },
                ) { change, dragAmount ->
                    change.consume()
                    val dLon = -dragAmount.x * degPerPx
                    val dLat = dragAmount.y * degPerPx * 0.8f
                    centerLonState.floatValue = wrapLon(
                        centerLonState.floatValue + dLon)
                    viewLatState.floatValue =
                        (viewLatState.floatValue + dLat)
                            .coerceIn(-65f, 65f)
                    velLonState.floatValue =
                        (dLon * 60f).coerceIn(-240f, 240f)
                    velLatState.floatValue =
                        (dLat * 60f).coerceIn(-120f, 120f)
                }
            }
    ) {
        Canvas(Modifier.matchParentSize()) {
            drawGlobeOverlay(
                dark, status, home, alpha.value,
                elapsedState.floatValue,
                viewLatState.floatValue, centerLonState.floatValue,
                behind = true, zoom = zoomState.floatValue)
        }
        Canvas(Modifier.matchParentSize()) {
            drawGlobeStatic(
                dark, status, home, alpha.value, landColorState.value,
                viewLatState.floatValue, centerLonState.floatValue,
                buckets, bucketCounts, dotPaint,
                highlightIdx, highlightCount < 4,
                highlightPts, highlightN, zoomState.floatValue)
        }
        Canvas(Modifier.matchParentSize()) {
            drawGlobeOverlay(
                dark, status, home, alpha.value,
                elapsedState.floatValue,
                viewLatState.floatValue, centerLonState.floatValue,
                behind = false,
                splashStart = splashStartState.floatValue,
                splashStatus = splashStatusState.value,
                reduced = reduced, zoom = zoomState.floatValue)
        }
    }
}

private const val BUCKETS = 6
private const val IDLE_VIEW_LAT = 20f
private const val CONNECTED_ZOOM = 1.28f

/** View latitude that puts [countryLat] in the upper globe. */
private fun targetViewLat(countryLat: Float): Float =
    (countryLat - 24f).coerceIn(-58f, 58f)

/** Shortest signed longitude delta, -180..180. */
private fun wrapDelta(deg: Float): Float {
    var d = deg % 360f
    if (d > 180f) d -= 360f
    if (d < -180f) d += 360f
    return d
}

private fun wrapLon(deg: Float): Float = wrapDelta(deg)

/**
 * Ease-out step toward a target: fast when far (capped), gentle
 * on arrival, never overshoots.
 */
private fun approachStep(
    delta: Float, dt: Float, maxSpeed: Float, gain: Float = 1.15f,
): Float {
    val dist = abs(delta)
    if (dist < 0.001f) return delta
    val speed = min(maxSpeed, 26f + dist * gain)
    val step = min(dist, speed * dt)
    return if (delta > 0f) step else -step
}

/** v2.28 land-dot colour per theme/state (see GlobeCanvas). */
private fun landDotColor(dark: Boolean, status: Int): Color =
    when (status) {
        2 -> if (dark) Color(0xFF2BD9B4) else Color(0xFF0B7A6B)
        3 -> if (dark) Color(0xFFFF3333) else Color(0xFFDC2626)
        else -> if (dark) Color(0xFFE0E0E0) else Color(0xFF10201D)
    }

private fun DrawScope.drawGlobeStatic(
    dark: Boolean,
    status: Int,
    home: Pair<Float, Float>?,
    alpha: Float,
    landColor: Color,
    viewLat: Float,
    centerLon: Float,
    buckets: Array<FloatArray>,
    bucketCounts: IntArray,
    dotPaint: android.graphics.Paint,
    highlightIdx: Int,
    highlightFallback: Boolean,
    highlightPts: FloatArray,
    highlightN: IntArray,
    zoom: Float = 1f,
) {
    val w = size.width
    val h = size.height
    val center = Offset(w / 2f, h * 0.515f)
    val radius = min(w * 0.445f, h * 0.475f) * zoom

    val lon0 = centerLon * DEG
    val tilt = viewLat * DEG
    val cosTilt = cos(tilt)
    val sinTilt = sin(tilt)

    fun project(latDeg: Float, lonDeg: Float): Triple<Float, Float, Float> {
        val la = latDeg * DEG
        val lo = lonDeg * DEG - lon0
        val x = cos(la) * sin(lo)
        val y0 = sin(la)
        val z0 = cos(la) * cos(lo)
        val y = y0 * cosTilt - z0 * sinTilt
        val z = y0 * sinTilt + z0 * cosTilt
        return Triple(center.x + x * radius, center.y - y * radius, z)
    }

    val hot = home?.let { project(it.first, it.second) }
    val hotVisible = hot != null && hot.third > 0.05f && status != 0
    val hotPoint = if (hot != null) Offset(hot.first, hot.second)
        else center

    drawSphereBase(dark, alpha, center, radius)
    drawLandDots(
        dark, status, alpha, landColor, center, radius, lon0, cosTilt, sinTilt,
        buckets, bucketCounts, dotPaint,
        if (status != 0) highlightIdx else -1,
        highlightFallback, home, highlightPts, highlightN)
    drawRim(dark, status, alpha, landColor, center, radius)
    // v2.14: the route arc, origin (Iran) to the exit country,
    // replacing the old decorative country line.
    if (status != 0 && home != null) {
        drawRouteArc(dark, status, alpha, 0f, center, radius,
            lon0, cosTilt, sinTilt, home, spark = false)
    }
    if (hotVisible && hot != null) {
        drawHotspot(dark, status, alpha, 0f, hotPoint, hot.third,
            radius, pulses = false)
    }
}

/** Clock-driven overlay: orbit rings/nodes, status light
 *  (green connected / red error), route spark and hotspot
 *  pulses only — a handful of
 *  strokes per frame. The static land layer below is untouched,
 *  so the glow never costs a dot repaint. */
private fun DrawScope.drawGlobeOverlay(
    dark: Boolean,
    status: Int,
    home: Pair<Float, Float>?,
    alpha: Float,
    t: Float,
    viewLat: Float,
    centerLon: Float,
    behind: Boolean,
    splashStart: Float = -1f,
    splashStatus: Int = GlobeLight.NONE,
    reduced: Boolean = false,
    zoom: Float = 1f,
) {
    val center = Offset(size.width / 2f, size.height * 0.515f)
    val radius = min(size.width * 0.445f, size.height * 0.475f) * zoom
    // v2.29: back orbit halves first (behind canvas, clipped
    // outside the sphere); front halves are drawn below, after
    // the status glow, so the ring crossing the globe face
    // stays crisp over the glow — still under the power button,
    // which is a separate composable above this canvas.
    if (behind) {
        drawOrbitRings(dark, status, alpha, t, center, radius,
            behind = true)
    }
    // Status light from the power button, over the globe but
    // under the route spark / destination pulses drawn below,
    // so the highlight stays crisp on top of the glow. Idle and
    // connecting draw nothing here — the normal look is unchanged.
    if (!behind &&
        GlobeLight.glowStatus(status) != GlobeLight.NONE
    ) {
        drawStatusGlow(dark, status, t,
            if (splashStatus == status) splashStart else -1f,
            reduced, center, radius)
    }
    if (!behind) {
        drawOrbitRings(dark, status, alpha, t, center, radius,
            behind = false)
    }
    if (behind || status == 0 || home == null) return
    val lon0 = centerLon * DEG
    val tilt = viewLat * DEG
    drawRouteArc(dark, status, alpha, t, center, radius,
        lon0, cos(tilt), sin(tilt), home, sparkOnly = true)
    val la = home.first * DEG
    val lo = home.second * DEG - lon0
    val x = cos(la) * sin(lo)
    val y0 = sin(la)
    val z0 = cos(la) * cos(lo)
    val y = y0 * cos(tilt) - z0 * sin(tilt)
    val z = y0 * sin(tilt) + z0 * cos(tilt)
    if (z > 0.05f) {
        drawHotspot(dark, status, alpha, t,
            Offset(center.x + x * radius, center.y - y * radius),
            z, radius, pulsesOnly = true)
    }
}

/**
 * Status light: connected splashes emerald from the
 * power button across the globe and settles into a breathing
 * green glow; error does the same in alert red; disconnected
 * and connecting show no coloured light (the normal globe).
 *
 * v2.27: stepped solid translucent circles only — outer,
 * mid and inner steps composite to the clearly-visible
 * centre alphas pinned in GlobeLight (~0.32 dark, ~0.24
 * light, identical for green and red), plus a solid core
 * halo around the button and two expanding rings. Screen
 * blend in dark so land dots shine through; SrcOver in
 * light. The origin is the power centre (52.5% of the
 * canvas height). The glow never inherits the globe alpha,
 * so the error state's dimmed globe cannot dim its own red
 * light. Reduced Motion: no splash, no breathing — just
 * the static settled steps, still clearly visible.
 * Light-theme glow is emerald #0B7A6B; red
 * stays red-600 family on light. Dark uses exact
 * #2BD9B4 / #FF3333.
 */
private val GLOW_STEP_RADII = floatArrayOf(1.05f, 0.78f, 0.52f)

private fun DrawScope.drawStatusGlow(
    dark: Boolean,
    status: Int,
    t: Float,
    splashStart: Float,
    reduced: Boolean,
    center: Offset,
    radius: Float,
) {
    val origin = Offset(center.x, size.height * 0.525f)
    val error = status == GlobeLight.ERROR
    val core = when {
        error && dark -> Color(0xFFFF3333)
        error -> Color(0xFFDC2626)
        dark -> Color(0xFF2BD9B4)
        else -> Color(0xFF0B7A6B)
    }
    val blend = if (dark) BlendMode.Screen else BlendMode.SrcOver
    val breathe = if (reduced) 0f
        else 0.04f * sin(t * (2f * PI.toFloat() / 3.4f))
    // Settled stepped solid circles, outer to inner.
    val steps = GlobeLight.settledStepAlphas(dark)
    for (i in steps.indices) {
        drawCircle(
            color = core.copy(
                alpha = (steps[i] + breathe * 0.5f)
                    .coerceIn(0f, 1f)),
            radius = radius * GLOW_STEP_RADII[i], center = origin,
            blendMode = blend,
        )
    }
    // Solid core halo hugging the power button, so the light
    // source reads even though the button covers the centre.
    drawCircle(
        color = core.copy(
            alpha = (if (dark) 0.30f else 0.26f) + breathe * 0.5f),
        radius = radius * 0.34f, center = origin,
        blendMode = blend,
    )
    if (reduced || splashStart < 0f) return
    val p = ((t - splashStart) / GlobeLight.SPLASH_SECONDS)
        .coerceIn(0f, 1f)
    if (p >= 1f) return
    val ease = 1f - (1f - p).pow(3)
    val fadeIn = min(1f, p * 5f)
    val fade = fadeIn * (1f - p).pow(1.1f)
    // Expanding solid wash, power button -> whole globe, with
    // a smaller brighter solid step inside it.
    val washR = radius * 1.18f * (0.35f + 0.70f * ease)
    drawCircle(
        color = core.copy(
            alpha = GlobeLight.splashDrawAlpha(dark) * fade),
        radius = washR, center = origin, blendMode = blend,
    )
    drawCircle(
        color = core.copy(alpha = 0.35f * fade),
        radius = washR * 0.55f, center = origin,
        blendMode = blend,
    )
    // The button halo flares with the splash, then settles.
    drawCircle(
        color = core.copy(
            alpha = (if (dark) 0.50f else 0.42f) * fade),
        radius = radius * 0.34f * (1f + 0.35f * ease),
        center = origin, blendMode = blend,
    )
    // Two radiating rings, staggered, thinning as they spread.
    for (i in 0..1) {
        val rp = ((p - i * 0.14f) / 0.86f).coerceIn(0f, 1f)
        if (rp <= 0f || rp >= 1f) continue
        val ringEase = 1f - (1f - rp).pow(3)
        drawCircle(
            color = core.copy(
                alpha = GlobeLight.ringAlpha(dark) *
                    fadeIn * (1f - rp).pow(1.3f)),
            radius = radius * (0.28f + 0.82f * ringEase),
            center = origin,
            style = Stroke(
                width = max(2.2f, radius * 0.012f) *
                    (1f - rp * 0.4f)),
            blendMode = blend,
        )
    }
}

/**
 * Great-circle route arc from the origin (Iran) to the exit
 * country, lifted off the surface, one solid colour following
 * the globe state (neutral connecting, green connected, red
 * error), with a spark
 * travelling it.
 * Rotates with the globe; the far side fades instead of
 * claiming a route through the planet.
 */
private fun DrawScope.drawRouteArc(
    dark: Boolean,
    status: Int,
    alpha: Float,
    t: Float,
    center: Offset,
    radius: Float,
    lon0: Float,
    cosTilt: Float,
    sinTilt: Float,
    dest: Pair<Float, Float>,
    spark: Boolean = true,
    sparkOnly: Boolean = false,
) {
    fun unit(lat: Float, lon: Float): FloatArray {
        val la = lat * DEG
        val lo = lon * DEG
        return floatArrayOf(
            cos(la) * sin(lo), sin(la), cos(la) * cos(lo))
    }
    val o = unit(ORIGIN_LAT, ORIGIN_LON)
    val d = unit(dest.first, dest.second)
    val dot = (o[0] * d[0] + o[1] * d[1] + o[2] * d[2])
        .coerceIn(-1f, 1f)
    val omega = acos(dot)
    if (omega < 0.05f) return // exit is the origin itself
    val sinOmega = sin(omega)
    val cosLon = cos(lon0)
    val sinLon = sin(lon0)
    fun arcPoint(u: Float): Triple<Float, Float, Float> {
        val a = sin((1f - u) * omega) / sinOmega
        val b = sin(u * omega) / sinOmega
        val lift = 1f + 0.17f * sin(u * PI.toFloat())
        val ux = (a * o[0] + b * d[0]) * lift
        val uy = (a * o[1] + b * d[1]) * lift
        val uz = (a * o[2] + b * d[2]) * lift
        val x = ux * cosLon - uz * sinLon
        val z0 = ux * sinLon + uz * cosLon
        val y = uy * cosTilt - z0 * sinTilt
        val z = uy * sinTilt + z0 * cosTilt
        return Triple(center.x + x * radius, center.y - y * radius, z)
    }
    val blend = if (dark) BlendMode.Screen else BlendMode.SrcOver
    val baseA = alpha * (if (status == 3) 0.5f else 0.95f)
    // v2.28: the arc follows the globe state — neutral
    // black/white while connecting, green only once connected,
    // red on error.
    val arc = landDotColor(dark, status)
    val steps = 14
    var prev = arcPoint(0f)
    if (!sparkOnly) {
    for (i in 1..steps) {
        val u = i / steps.toFloat()
        val pt = arcPoint(u)
        // Far side of the planet: fully hidden, no ghost line
        // across the lower globe (v2.15). Fade in only near the
        // limb as the arc comes around to the visible side.
        val zFade = ((min(prev.third, pt.third) + 0.05f) / 0.45f)
            .coerceIn(0f, 1f)
        if (zFade <= 0f) { prev = pt; continue }
        val col = arc
        drawLine(
            color = col.copy(alpha = baseA * 0.20f * zFade),
            start = Offset(prev.first, prev.second),
            end = Offset(pt.first, pt.second),
            strokeWidth = radius * 0.045f,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = col.copy(alpha = baseA * 0.9f * zFade),
            start = Offset(prev.first, prev.second),
            end = Offset(pt.first, pt.second),
            strokeWidth = max(1.6f, radius * 0.011f),
            cap = StrokeCap.Round,
        )
        prev = pt
    }
    }
    if (sparkOnly || spark) {
    // Travelling spark, origin to destination.
    val su = (t * 0.13f) % 1f
    val sp = arcPoint(su)
    if (sp.third > 0f) {
        val sparkA = baseA * sin(su * PI.toFloat())
        drawCircle(
            color = (if (dark) Color.White else arc)
                .copy(alpha = 0.9f * sparkA),
            radius = max(1.8f, radius * 0.013f),
            center = Offset(sp.first, sp.second),
        )
    }
    }
    if (sparkOnly) return
    // Origin node.
    val op = arcPoint(0f)
    if (op.third > 0.03f) {
        val fade = min(1f, (op.third - 0.03f) / 0.25f) * alpha
        drawCircle(
            color = arc.copy(alpha = 0.35f * fade),
            radius = radius * 0.045f,
            center = Offset(op.first, op.second),
        )
        drawCircle(
            color = (if (dark) Color.White else Color(0xFF10201D))
                .copy(alpha = fade),
            radius = max(2.2f, radius * 0.012f),
            center = Offset(op.first, op.second),
        )
        drawCircle(
            color = arc.copy(alpha = fade),
            radius = max(3.8f, radius * 0.022f),
            center = Offset(op.first, op.second),
            style = Stroke(width = 1.5f),
        )
    }
}

private const val ORIGIN_LAT = 32.4f
private const val ORIGIN_LON = 53.7f

/**
 * Two tilted orbit ellipses with travelling satellite nodes,
 * drawn in two depth passes so each ring reads as a true
 * orbit AROUND the globe:
 *  - back half (behind canvas): clipped to outside the sphere,
 *    dimmer — it passes behind the planet;
 *  - front half (front canvas, after the status glow, under
 *    the power button): NOT clipped — it crosses IN FRONT of
 *    the sphere body and land dots, with a contrasting solid
 *    underlay stroke so the line stays visible over both the
 *    pale sphere and the dense dot continents.
 * The node follows the same depth: front half = full node
 * (halo + core + outline ring) over the globe face; back half
 * = dimmed and occluded by the sphere inside its silhouette,
 * visible only outside the limb. It never vanishes for the
 * whole crossing.
 *
 * v2.29 root cause of "the orbit lines stayed behind the
 * globe": v2.21 clipped BOTH halves to outside the sphere
 * (to kill a faint line crossing the face), so the front arc
 * and its crossing segment never drew at all — only the side
 * arcs outside the silhouette remained. The fix keeps the
 * clip on the back half only and gives the front half a
 * deliberate, readable stroke instead of the old faint one.
 */
private fun DrawScope.drawOrbitRings(
    dark: Boolean,
    status: Int,
    alpha: Float,
    t: Float,
    center: Offset,
    radius: Float,
    behind: Boolean,
) {
    val pal = orbitPalette(dark, status)
    val ringAlpha = alpha * (if (behind) 0.42f else 1f)
    fun ringArc() {
        for (ring in RINGS) {
            val rx = radius * ring.rx
            val ry = radius * ring.ry
            rotate(ring.tiltDeg, center) {
                // Front half is the lower arc in ring space (sweep
                // 0..180 in canvas coords is the bottom half).
                val start = if (behind) 180f else 0f
                if (!behind) {
                    // Solid contrasting underlay: separates the
                    // ring from land dots of a similar tone.
                    drawArc(
                        color = pal.underlay.copy(
                            alpha = pal.underlayAlpha * alpha),
                        startAngle = start, sweepAngle = 180f,
                        useCenter = false,
                        topLeft = Offset(center.x - rx, center.y - ry),
                        size = Size(rx * 2f, ry * 2f),
                        style = Stroke(
                            width = max(3.2f, radius * 0.009f),
                            cap = StrokeCap.Round),
                    )
                }
                drawArc(
                    color = pal.ring.copy(
                        alpha = pal.ringAlpha * ringAlpha),
                    startAngle = start, sweepAngle = 180f,
                    useCenter = false,
                    topLeft = Offset(center.x - rx, center.y - ry),
                    size = Size(rx * 2f, ry * 2f),
                    style = Stroke(
                        width = if (behind) 1.1f
                            else max(1.5f, radius * 0.0042f),
                        cap = StrokeCap.Round),
                )
            }
        }
    }
    if (behind) {
        // Back half must not show through the translucent
        // sphere body: clip it to outside the disc.
        clipPath(outsideGlobePath(center, radius, size)) { ringArc() }
    } else {
        ringArc()
    }
    for (ring in RINGS) {
        val rx = radius * ring.rx
        val ry = radius * ring.ry
        rotate(ring.tiltDeg, center) {
            val ang = ((t / ring.period + ring.phase) % 1f) *
                2f * PI.toFloat()
            val nodeBehind = sin(ang) < 0f
            if (nodeBehind == behind) {
                val p = Offset(
                    center.x + rx * cos(ang),
                    center.y + ry * sin(ang),
                )
                val nodeAlpha = alpha * (if (behind) 0.55f else 1f)
                drawCircle(
                    color = pal.ring.copy(alpha = 0.20f * nodeAlpha),
                    radius = radius * 0.07f, center = p,
                )
                drawCircle(
                    color = pal.node,
                    radius = max(3.2f, radius * 0.016f),
                    center = p, alpha = nodeAlpha,
                )
                drawCircle(
                    color = pal.nodeRing.copy(
                        alpha = 0.9f * nodeAlpha),
                    radius = max(3.2f, radius * 0.016f),
                    center = p,
                    style = Stroke(width = 1.6f),
                )
            }
        }
    }
}

/**
 * Orbit colours per theme/state, chosen to contrast with the
 * land dots they cross: light disconnected/connecting dots
 * are black, so the ring is brat-olive with a brat node;
 * light connected dots are emerald over the emerald glow,
 * so the ring turns near-black over a brat underlay; dark
 * rings are white over a black underlay (visible on white
 * disconnected dots and on emerald connected dots alike);
 * error rings are deep red (light) / white (dark) so they
 * never read as connected. Flat solid colours only.
 */
private class OrbitPalette(
    val ring: Color, val ringAlpha: Float,
    val underlay: Color, val underlayAlpha: Float,
    val node: Color, val nodeRing: Color,
)

private fun orbitPalette(dark: Boolean, status: Int): OrbitPalette =
    if (dark) when (status) {
        2 -> OrbitPalette(Color(0xFF2BD9B4), 0.70f,
            Color.Black, 0.50f, Color(0xFFFFB59E), Color(0xFF0B100F))
        3 -> OrbitPalette(Color.White, 0.60f,
            Color.Black, 0.50f, Color(0xFFFF3333), Color.White)
        else -> OrbitPalette(Color(0xFFE0E0E0), 0.55f,
            Color.Black, 0.45f, Color.White, Color(0xFF5F7370))
    } else when (status) {
        2 -> OrbitPalette(Color(0xFF0B7A6B), 0.62f,
            Color.White, 0.45f,
            Color(0xFFFFB59E), Color(0xFF10201D))
        3 -> OrbitPalette(Color(0xFF7F1D1D), 0.75f,
            Color.White, 0.55f,
            Color(0xFFFF3333), Color(0xFF7F1D1D))
        else -> OrbitPalette(Color(0xFF0B7A6B), 0.78f,
            Color.White, 0.60f,
            Color(0xFFFFB59E), Color(0xFF0B7A6B))
    }

/** Canvas rect with the globe disc cut out (cached by geometry). */
private fun outsideGlobePath(
    center: Offset, radius: Float, size: Size,
): Path {
    val cache = orbitClipCache
    if (cache.cx != center.x || cache.cy != center.y ||
        cache.r != radius || cache.w != size.width ||
        cache.h != size.height || cache.path == null
    ) {
        cache.cx = center.x; cache.cy = center.y; cache.r = radius
        cache.w = size.width; cache.h = size.height
        // 1px inside the rim so the clipped ring ends just
        // clear of the rim stroke instead of touching it.
        val r = radius - 1f
        val disc = Path().apply {
            addOval(Rect(center.x - r, center.y - r,
                center.x + r, center.y + r))
        }
        cache.path = Path().apply {
            addRect(Rect(0f, 0f, size.width, size.height))
            op(this, disc, PathOperation.Difference)
        }
    }
    return cache.path!!
}

private class OrbitClipCache {
    var cx = 0f; var cy = 0f; var r = 0f; var w = 0f; var h = 0f
    var path: Path? = null
}
private val orbitClipCache = OrbitClipCache()

private val RINGS = arrayOf(
    Ring(tiltDeg = -17f, rx = 1.16f, ry = 0.40f, period = 26f, phase = 0.62f,
        node = Color(0xFF2BD9B4)),
    Ring(tiltDeg = 23f, rx = 1.10f, ry = 0.34f, period = 38f, phase = 0.08f,
        node = Color(0xFFFF3333)),
)

private data class Ring(
    val tiltDeg: Float,
    val rx: Float,
    val ry: Float,
    val period: Float,
    val phase: Float,
    val node: Color,
)

/** Flat solid sphere body: one translucent solid tone. */
private fun DrawScope.drawSphereBase(
    dark: Boolean,
    alpha: Float,
    center: Offset,
    radius: Float,
) {
    drawCircle(
        color = if (dark) Color(0xFF101816).copy(alpha = 0.88f)
            else Color(0xFFF2F7F7).copy(alpha = 0.85f),
        radius = radius, center = center, alpha = alpha,
    )
}

/** Dotted continents, batched into depth buckets. */
private fun DrawScope.drawLandDots(
    dark: Boolean,
    status: Int,
    alpha: Float,
    landColor: Color,
    center: Offset,
    radius: Float,
    lon0: Float,
    cosTilt: Float,
    sinTilt: Float,
    buckets: Array<FloatArray>,
    bucketCounts: IntArray,
    dotPaint: android.graphics.Paint,
    highlightIdx: Int,
    highlightFallback: Boolean,
    home: Pair<Float, Float>?,
    highlightPts: FloatArray,
    highlightN: IntArray,
    zoom: Float = 1f,
) {
    bucketCounts.fill(0)
    highlightN[0] = 0
    val countryIdx = GlobeLand.countryIndex
    // Tiny countries own almost no dots; a tight radius around
    // the centre stands in so the highlight still reads.
    var destUx = 0f; var destUy = 0f; var destUz = 0f
    if (highlightFallback && home != null) {
        val la = home.first * DEG
        val lo = home.second * DEG
        destUx = cos(la) * sin(lo)
        destUy = sin(la)
        destUz = cos(la) * cos(lo)
    }
    // Precomputed unit vectors: rotate by centre longitude, then
    // tilt. Pure arithmetic — no trig in the frame loop.
    val ux = GlobeLand.unitX
    val uy = GlobeLand.unitY
    val uz = GlobeLand.unitZ
    val cosLon = cos(lon0)
    val sinLon = sin(lon0)
    val cx = center.x
    val cy = center.y
    for (i in 0 until GlobeLand.count) {
        val px = ux[i]
        val pz = uz[i]
        val x = px * cosLon - pz * sinLon
        val z0 = px * sinLon + pz * cosLon
        val y0 = uy[i]
        // v2.22: the packed land data carries a stray full
        // longitude ring at lat -16.1 (68 country-less points
        // on top of that row's ~60 land points) — it drew as
        // the dotted smile line across the lower globe in both
        // themes. Skip exactly those ring points; the row's
        // real land dots (with a country) stay.
        if ((countryIdx[i].toInt() and 0xFF) == 0xFF &&
            abs(y0 + 0.2773f) < 0.001f) continue
        val z = y0 * sinTilt + z0 * cosTilt
        if (z <= 0.03f) continue
        val y = y0 * cosTilt - z0 * sinTilt
        if (highlightIdx >= 0 &&
            ((countryIdx[i].toInt() and 0xFF) == highlightIdx ||
                (highlightFallback &&
                    px * destUx + y0 * destUy + pz * destUz > 0.9981f))
        ) {
            val n = highlightN[0]
            highlightPts[n] = cx + x * radius
            highlightPts[n + 1] = cy - y * radius
            highlightN[0] = n + 2
            continue
        }
        val bucket = min(BUCKETS - 1, (z * BUCKETS).toInt())
        val arr = buckets[bucket]
        val n = bucketCounts[bucket]
        arr[n] = cx + x * radius
        arr[n + 1] = cy - y * radius
        bucketCounts[bucket] = n + 2
    }
    // v2.28: one solid land hue per theme/state (animated
    // black/white -> green on connect, red on error); depth
    // reads from dot alpha/size buckets only. Full strength in
    // every state so black/white really read black/white.
    val land = landColor
    val stateMul = 1f
    val maxDot = max(3.4f, radius * 0.022f)
    val canvas = drawContext.canvas.nativeCanvas
    for (b in 0 until BUCKETS) {
        val n = bucketCounts[b]
        if (n == 0) continue
        val zMid = (b + 0.5f) / BUCKETS
        val a = alpha * stateMul * (0.14f + 0.86f * zMid.pow(0.75f))
        dotPaint.color = land.copy(alpha = a).toArgb()
        dotPaint.strokeWidth = maxDot * (0.45f + 0.55f * zMid)
        canvas.drawPoints(buckets[b], 0, n, dotPaint)
    }
    // Destination country dots: low-opacity apricot wash;
    // on error the land itself is red, so the destination
    // flips to neutral black/white to stay readable.
    if (highlightN[0] > 0) {
        // Connected country: low-opacity apricot wash, never
        // a solid fill (error keeps neutral so red land reads).
        val warm = if (status == 3) {
            if (dark) Color(0xFFE0E0E0) else Color(0xFF10201D)
        } else Color(0xFFFFB59E)
        dotPaint.color = warm.copy(alpha = alpha * 0.20f).toArgb()
        dotPaint.strokeWidth = maxDot * 2.6f
        canvas.drawPoints(highlightPts, 0, highlightN[0], dotPaint)
        dotPaint.color = warm.copy(alpha = alpha * 0.48f).toArgb()
        dotPaint.strokeWidth = maxDot * 1.15f
        canvas.drawPoints(highlightPts, 0, highlightN[0], dotPaint)
    }
}

/** Rim: faint solid circle plus one solid arc, in the
 *  current land colour (black/white, green, or red). */
private fun DrawScope.drawRim(
    dark: Boolean,
    status: Int,
    alpha: Float,
    landColor: Color,
    center: Offset,
    radius: Float,
) {
    val rim = landColor
    drawCircle(
        color = rim.copy(
            alpha = (if (dark) 0.34f else 0.45f) * alpha),
        radius = radius, center = center,
        style = Stroke(width = 1.2f),
    )
    drawArc(
        color = rim.copy(
            alpha = (if (dark) 0.85f else 0.75f) * alpha),
        startAngle = 18f, sweepAngle = 144f, useCenter = false,
        topLeft = Offset(center.x - radius, center.y - radius),
        size = Size(radius * 2f, radius * 2f),
        style = Stroke(width = 2.2f, cap = StrokeCap.Round),
    )
}

/** Pulsing exit-country node where the arc lands. */
private fun DrawScope.drawHotspot(
    dark: Boolean,
    status: Int,
    alpha: Float,
    t: Float,
    point: Offset,
    z: Float,
    radius: Float,
    pulses: Boolean = true,
    pulsesOnly: Boolean = false,
) {
    val fade = min(1f, (z - 0.05f) / 0.25f) * alpha
    val core = if (dark) Color(0xFFFFB59E) else Color(0xFFC46A4A)
    if (!pulsesOnly) {
    drawCircle(
        color = core.copy(alpha = 0.16f * fade),
        radius = radius * 0.16f, center = point,
    )
    drawCircle(
        color = core.copy(alpha = 0.30f * fade),
        radius = radius * 0.085f, center = point,
    )
    }
    if (pulses || pulsesOnly) {
    // Two expanding pulse rings, phase-offset.
    for (phase in PULSE_PHASES) {
        val p = ((t * 0.45f + phase) % 1f)
        drawCircle(
            color = core.copy(alpha = (1f - p) * 0.55f * fade),
            radius = radius * (0.018f + 0.075f * p),
            center = point,
            style = Stroke(width = 1.4f),
        )
    }
    }
    if (pulsesOnly) return
    drawCircle(
        color = Color.White.copy(alpha = fade),
        radius = max(2.6f, radius * 0.015f), center = point,
    )
    drawCircle(
        color = core.copy(alpha = fade),
        radius = max(4.4f, radius * 0.026f), center = point,
        style = Stroke(width = 1.6f),
    )
}

private val PULSE_PHASES = floatArrayOf(0f, 0.5f)

private const val DEG = (PI / 180.0).toFloat()

/**
 * Country-centre coordinates for centring/hotspot. Unknown code
 * returns null: the globe then drifts without a hotspot rather
 * than pointing at a place it does not know.
 */
private fun countryLatLon(code: String): Pair<Float, Float>? =
    COUNTRY_LL[code.uppercase()]

private val COUNTRY_LL: Map<String, Pair<Float, Float>> = mapOf(
    "NL" to (52.2f to 5.3f), "DE" to (51.1f to 10.4f),
    "FR" to (46.6f to 2.5f), "GB" to (54.0f to -2.5f),
    "CH" to (46.8f to 8.2f), "SE" to (62.0f to 15.0f),
    "NO" to (64.5f to 11.5f), "FI" to (63.2f to 25.9f),
    "DK" to (56.2f to 9.5f), "PL" to (51.9f to 19.4f),
    "CZ" to (49.8f to 15.5f), "AT" to (47.6f to 14.1f),
    "ES" to (40.2f to -3.6f), "IT" to (42.8f to 12.8f),
    "PT" to (39.6f to -8.0f), "BE" to (50.5f to 4.5f),
    "IE" to (53.2f to -8.2f), "IS" to (65.0f to -18.7f),
    "EE" to (58.7f to 25.0f), "LV" to (56.9f to 24.6f),
    "LT" to (55.9f to 23.9f), "RO" to (45.9f to 25.0f),
    "BG" to (42.8f to 25.5f), "HU" to (47.2f to 19.5f),
    "GR" to (39.1f to 21.8f), "TR" to (38.9f to 35.2f),
    "UA" to (48.4f to 31.2f), "IR" to (32.4f to 53.7f),
    "AE" to (24.2f to 54.3f), "IL" to (31.0f to 34.9f),
    "US" to (39.8f to -98.6f), "CA" to (56.1f to -106.3f),
    "MX" to (23.9f to -102.6f), "BR" to (-10.8f to -52.9f),
    "AR" to (-38.4f to -63.6f), "CL" to (-33.4f to -70.7f),
    "CO" to (3.4f to -73.1f), "JP" to (36.2f to 138.3f),
    "KR" to (36.5f to 127.9f), "SG" to (1.35f to 103.8f),
    "HK" to (22.3f to 114.2f), "TW" to (23.7f to 121.0f),
    "AU" to (-25.3f to 133.8f), "NZ" to (-41.8f to 172.8f),
    "IN" to (21.1f to 78.9f), "ID" to (-2.2f to 118.0f),
    "MY" to (4.2f to 102.2f), "TH" to (15.9f to 101.0f),
    "VN" to (14.1f to 108.3f), "PH" to (12.9f to 121.8f),
    "ZA" to (-29.0f to 25.0f), "NG" to (9.1f to 8.7f),
    "EG" to (26.8f to 30.8f), "MA" to (31.8f to -6.0f),
    "RU" to (61.5f to 105.3f), "KZ" to (48.2f to 66.9f),
    "GE" to (42.3f to 43.7f), "AM" to (40.3f to 44.9f),
    "AZ" to (40.1f to 47.6f), "MD" to (47.4f to 28.4f),
    "RS" to (44.0f to 20.8f), "HR" to (45.3f to 16.4f),
    "SK" to (48.7f to 19.7f), "SI" to (46.1f to 14.8f),
    "LU" to (49.8f to 6.1f), "MT" to (35.9f to 14.4f),
    "CY" to (35.0f to 33.0f), "AL" to (41.2f to 20.2f),
    "ME" to (42.7f to 19.4f), "MK" to (41.6f to 21.7f),
    "BA" to (43.9f to 17.7f), "BY" to (53.7f to 27.9f),
    "EC" to (-1.8f to -78.2f), "GH" to (7.9f to -1.2f),
    "PE" to (-9.2f to -75.0f), "AF" to (33.9f to 67.7f),
    "PK" to (30.4f to 69.3f), "BD" to (23.7f to 90.4f),
    "LK" to (7.9f to 80.8f), "NP" to (28.4f to 84.1f),
    "MM" to (21.9f to 96.0f), "KH" to (12.7f to 105.0f),
    "LA" to (19.9f to 102.5f), "MN" to (46.9f to 103.8f),
    "UZ" to (41.4f to 64.6f), "TM" to (39.1f to 59.4f),
    "TJ" to (38.9f to 71.3f), "KG" to (41.2f to 74.8f),
    "IQ" to (33.2f to 43.7f), "SA" to (24.6f to 45.1f),
    "QA" to (25.4f to 51.2f), "KW" to (29.3f to 47.5f),
    "OM" to (21.5f to 57.0f), "JO" to (31.2f to 36.6f),
    "LB" to (33.9f to 35.9f), "SY" to (35.0f to 38.0f),
    "YE" to (15.6f to 47.6f), "DZ" to (28.0f to 1.7f),
    "TN" to (33.9f to 9.6f), "LY" to (26.3f to 17.2f),
    "KE" to (0.5f to 37.9f), "ET" to (9.1f to 40.5f),
    "TZ" to (-6.4f to 34.9f), "AO" to (-12.5f to 17.9f),
    "CI" to (7.6f to -5.6f), "CM" to (5.7f to 12.3f),
    "SN" to (14.4f to -14.5f), "UY" to (-32.5f to -55.8f),
    "PY" to (-23.4f to -58.4f), "BO" to (-17.1f to -64.9f),
    "VE" to (7.1f to -66.2f), "GT" to (15.5f to -90.3f),
    "CR" to (9.7f to -84.0f), "PA" to (8.4f to -80.8f),
    "DO" to (18.7f to -70.2f), "CU" to (21.5f to -78.7f),
    "JM" to (18.1f to -77.3f), "TT" to (10.4f to -61.3f),
    "BS" to (24.2f to -78.0f), "PR" to (18.2f to -66.5f),
    "AD" to (42.5f to 1.6f), "MC" to (43.7f to 7.4f),
    "LI" to (47.2f to 9.6f), "SM" to (43.9f to 12.5f),
    "VA" to (41.9f to 12.5f), "FO" to (62.0f to -6.8f),
    "GL" to (71.7f to -42.6f), "FJ" to (-17.7f to 178.1f),
    "PG" to (-6.3f to 145.0f), "BN" to (4.7f to 115.0f),
)
