package ir.hojjat.aethervpn.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameMillis
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selectableGroup
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ir.hojjat.aethervpn.ui.icons.LigvanIcon
import ir.hojjat.aethervpn.ui.icons.LigvanIcons
import ir.hojjat.aethervpn.ui.theme.LigvanMotion
import ir.hojjat.aethervpn.ui.theme.LigvanTheme
import ir.hojjat.aethervpn.ui.theme.frostedGlass
import ir.hojjat.aethervpn.ui.theme.LigvanTokens
import ir.hojjat.aethervpn.ui.theme.LigvanType
import ir.hojjat.aethervpn.ui.theme.motionTween
import ir.hojjat.aethervpn.ui.theme.reducedMotion

@Composable
fun SoftCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    radius: androidx.compose.ui.unit.Dp = LigvanTokens.cardRadius,
    pressScale: Float = 1f,
    haptic: Boolean = false,
    elevated: Boolean = true,
    contentDescription: String? = null,
    role: Role? = null,
    content: @Composable () -> Unit,
) {
    val colors = LigvanTheme.colors
    val shape = RoundedCornerShape(radius)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val focused by interaction.collectIsFocusedAsState()
    val reduced = reducedMotion
    // HA-82: same press spring as the power button; HA-11: no
    // spring travel under Reduced Motion.
    val scale by animateFloatAsState(
        targetValue = if (pressed && onClick != null) pressScale else 1f,
        animationSpec = if (reduced) {
            tween(LigvanMotion.reducedMillis)
        } else {
            LigvanMotion.pressSpring()
        },
        label = "softCardPress",
    )
    val haptics = LocalHapticFeedback.current
    Box(
        modifier = modifier
            .graphicsLayer(scaleX = scale, scaleY = scale)
            .shadow(
                elevation = if (colors.isDark || !elevated) 0.dp else 6.dp,
                shape = shape,
                clip = false,
                ambientColor = colors.shadow,
                spotColor = colors.shadow,
            )
            .clip(shape)
            .background(colors.card)
            // HA-82: keyboard focus ring on actionable cards.
            .border(
                if (focused && onClick != null) 2.dp else 1.dp,
                if (focused && onClick != null) colors.accentIcon
                    else colors.cardBorder,
                shape,
            )
            .then(
                if (onClick != null) Modifier.clickable(
                    interactionSource = interaction,
                    indication = null,
                ) {
                    if (haptic) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onClick()
                } else Modifier
            )
            .then(
                if (contentDescription != null) Modifier.semantics {
                    this.contentDescription = contentDescription
                    if (role != null) this.role = role
                } else Modifier
            )
    ) { content() }
}

enum class StatKind { Download, Upload }

@Composable
fun StatCard(
    kind: StatKind,
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    samples: List<Float> = emptyList(),
    sharedScale: Float? = null,
    active: Boolean = true,
    contentDescription: String? = null,
) {
    val colors = LigvanTheme.colors
    val download = kind == StatKind.Download
    // HA-74/HA-80: line colours are tokens, one family per kind
    // in both themes.
    val accent = if (download) colors.downloadLine else colors.uploadLine
    // HA-09: badge icon uses the readable icon tokens; the
    // sparkline line color is unchanged (Phase 3 owns it).
    val iconColor = if (download) colors.accentIcon else colors.alertText
    // HA-41: one clean TalkBack sentence for the whole card.
    val desc = contentDescription?.takeIf { it.isNotBlank() }
        ?: (label + ": " + value.replace("\u2066", "").replace("\u2069", ""))
    val badgeBg = if (download) colors.downloadBadgeBg
        else colors.uploadBadgeBg
    val icon = if (download) LigvanIcons.Download else LigvanIcons.Upload
    // HA-35: strip any bidi isolate marks before splitting; the
    // number+unit group is rendered explicitly LTR below, so no
    // unpaired FSI/PDI can destabilise RTL layout.
    val cleanValue = value.replace("\u2066", "").replace("\u2069", "")
    val parts = cleanValue.trim().split(Regex("\\s+"), limit = 2)
    val number = parts.firstOrNull().orEmpty().ifEmpty { "—" }
    val unit = parts.getOrNull(1).orEmpty()
    // HA-17: minimum height, not fixed; large system fonts grow
    // the card instead of overlapping the sparkline.
    // HA-37: idle cards are visibly de-emphasised (no layout
    // change); connected cards carry full weight.
    val cardAlpha by animateFloatAsState(
        targetValue = if (active) 1f else 0.72f,
        animationSpec = motionTween(LigvanMotion.standardMillis),
        label = "speedCardAlpha",
    )
    SoftCard(
        modifier = modifier.heightIn(min = 112.dp)
            .graphicsLayer { alpha = cardAlpha },
        radius = LigvanTokens.cardRadius,
        elevated = active,
        contentDescription = desc,
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // HA-34: long numbers step down instead of clipping;
            // narrow cards and large fonts shrink earlier.
            val numberSize = when {
                number.length >= 8 -> 16f
                number.length >= 7 -> 18f
                number.length >= 6 -> 20f
                maxWidth < 150.dp -> 21f
                else -> 24f
            }
            // Smooth live sparkline along the bottom: real samples
            // only, interpolated between samples; idle is a gentle
            // flat baseline.
            SmoothSparkline(
                samples = samples,
                lineColor = accent,
                sharedScale = sharedScale,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(54.dp),
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 112.dp)
                    .padding(horizontal = 16.dp, vertical = 14.dp)
                    .clearAndSetSemantics { },
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        Modifier.size(32.dp).clip(CircleShape)
                            .background(badgeBg),
                        contentAlignment = Alignment.Center,
                    ) {
                        LigvanIcon(
                            icon, contentDescription = null, tint = iconColor,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                    Text(
                        label, color = colors.textSecondary,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.height(10.dp))
                // HA-35: number and unit are one LTR group; in RTL
                // the group sits at the start (right) edge intact.
                CompositionLocalProvider(
                    LocalLayoutDirection provides LayoutDirection.Ltr
                ) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            number,
                            color = colors.textPrimary,
                            style = LigvanType.speedNumber(numberSize),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (unit.isNotEmpty() && number != "—") {
                            Text(
                                unit,
                                color = colors.textSecondary,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(
                                    start = 4.dp, bottom = 3.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Continuous scrolling sparkline (v2.11 chart fix).
 *
 * - Internal activeFrom/activeTo buffers, swapped atomically
 *   with progress.snapTo(0f) inside LaunchedEffect, and Canvas
 *   reads only those buffers: no 1-frame forward-jump flicker
 *   when a new sample recomposes before the effect runs.
 * - LinearEasing over exactly the 500ms ticker interval:
 *   constant scroll speed, no brake/pause every tick.
 * - Monotone cubic Hermite (Fritsch-Carlson): smooth wave,
 *   no stair-stepping, no overshoot past peaks/baseline.
 * - Live dot anchored on the leading edge, Y evaluated on
 *   the cubic itself; never clipped or disappearing.
 * - Independent scale per chart with a floor ([minScale]) so
 *   upload is not flattened by download and idle keepalive
 *   noise does not peak. [sharedScale] kept for legacy caller.
 * - Flat solid line/fill; draw pass allocates nothing.
 *
 * [samples] is oldest-first, at most 17 entries (16 visible +
 * 1 entering). [sampleSeq] increments per real ticker sample
 * so constant-speed ticks still scroll.
 */
@Composable
fun SmoothSparkline(
    samples: List<Float>,
    lineColor: Color,
    modifier: Modifier = Modifier,
    sharedScale: Float? = null,
    sampleSeq: Long = 0L,
    minScale: Float = 16_384f,
    mirrorInRtl: Boolean = true,
    /** Overall chart opacity (Home average-speed chart is
     *  deliberately faint so numbers stay readable). */
    opacity: Float = 1f,
) {
    val reduced = reducedMotion
    val mirror = mirrorInRtl &&
        LocalLayoutDirection.current == LayoutDirection.Rtl
    val clean = remember(samples) {
        samples.filter { it.isFinite() && it >= 0f }.takeLast(17)
    }
    var activeFrom by remember { mutableStateOf<List<Float>>(emptyList()) }
    var activeTo by remember { mutableStateOf<List<Float>>(emptyList()) }
    val progress = remember { Animatable(1f) }

    val ownScale = remember(clean, minScale) {
        if (clean.isEmpty()) minScale else {
            val sorted = clean.sorted()
            val p85 = sorted[(sorted.size * 0.85f).toInt()
                .coerceIn(0, sorted.lastIndex)]
            maxOf(p85, sorted.last() * 0.45f, minScale) * 1.15f
        }
    }
    val targetScale = (sharedScale ?: ownScale).coerceAtLeast(minScale)
    // v2.16: direct scale; a 600ms 60fps scale animation on
    // every 500ms tick kept both charts redrawing constantly.
    val animatedScaleValue = targetScale

    LaunchedEffect(sampleSeq, clean, reduced) {
        if (reduced || clean.isEmpty()) {
            activeFrom = clean
            activeTo = clean
            progress.snapTo(1f)
            return@LaunchedEffect
        }
        val prev = activeTo
        if (prev.isEmpty() || clean.size < prev.size) {
            activeFrom = clean
            activeTo = clean
            progress.snapTo(1f)
            return@LaunchedEffect
        }
        if (sampleSeq == 0L && clean == prev) return@LaunchedEffect
        activeFrom = prev
        activeTo = clean
        progress.snapTo(0f)
        // v2.16: step at ~30fps instead of every vsync; the
        // 500ms scroll is indistinguishable and halves chart
        // redraws (two charts = the always-on Home cost).
        val startMs = withFrameMillis { it }
        var lastStep = startMs
        while (true) {
            val now = withFrameMillis { it }
            if (now - lastStep < 33L && now - startMs < LigvanMotion.sparklineMillis) continue
            lastStep = now
            val p = ((now - startMs).toFloat() /
                LigvanMotion.sparklineMillis).coerceIn(0f, 1f)
            progress.snapTo(p)
            if (p >= 1f) break
        }
        activeFrom = clean
    }

    val strokePath = remember { Path() }
    val fillPath = remember { Path() }
    val xs = remember { FloatArray(18) }
    val ys = remember { FloatArray(18) }
    val deltas = remember { FloatArray(18) }
    val tangents = remember { FloatArray(18) }

    Canvas(modifier = modifier) {
        if (size.width <= 0f || size.height <= 0f) return@Canvas
        val t = progress.value
        val from = activeFrom
        val to = activeTo
        val scrolling = t < 1f && from.isNotEmpty() && to.isNotEmpty()
        val baseCount: Int
        val baseStart: Int
        val hasEntering: Boolean
        if (scrolling) {
            baseCount = minOf(from.size, 16)
            baseStart = from.size - baseCount
            hasEntering = true
        } else {
            baseCount = minOf(to.size, 16)
            baseStart = to.size - baseCount
            hasEntering = false
        }
        val count = baseCount + if (hasEntering) 1 else 0
        val insetStart = 8.dp.toPx()
        val insetEnd = 12.dp.toPx()
        val topPad = 5.dp.toPx()
        val bottomPad = 4.dp.toPx()
        val baselineY = (size.height - bottomPad).coerceAtLeast(topPad)
        val usableHeight = (baselineY - topPad).coerceAtLeast(1f)
        val scale = animatedScaleValue.coerceAtLeast(1f)
        val startRawX = insetStart
        val endRawX = (size.width - insetEnd).coerceAtLeast(startRawX + 1f)
        val leftClip = if (mirror) size.width - endRawX else startRawX
        val rightClip = if (mirror) size.width - startRawX else endRawX
        val dotX = if (mirror) size.width - endRawX else endRawX

        if (count < 2) {
            drawLine(
                color = lineColor.copy(alpha = 0.16f * opacity),
                start = Offset(leftClip, baselineY),
                end = Offset(rightClip, baselineY),
                strokeWidth = 2.dp.toPx(),
                cap = StrokeCap.Round,
            )
            if (count == 1) {
                val firstVal = if (scrolling) from[baseStart] else to[baseStart]
                if (firstVal > 0f) {
                    val norm = kotlin.math.sqrt(
                        (firstVal / scale).coerceIn(0f, 1f))
                    val y0 = baselineY - norm * usableHeight
                    drawCircle(lineColor.copy(alpha = 0.22f * opacity),
                        5.5.dp.toPx(), Offset(dotX, y0))
                    drawCircle(lineColor.copy(alpha = opacity), 2.6.dp.toPx(), Offset(dotX, y0))
                }
            }
            return@Canvas
        }

        val slots = 15f
        val stepX = (endRawX - startRawX) / slots
        val shift = if (scrolling) 1f - t else 0f
        var allZero = true
        for (i in 0 until count) {
            val v = if (i < baseCount) {
                if (scrolling) from[baseStart + i] else to[baseStart + i]
            } else to[to.lastIndex]
            if (v > 0f) allZero = false
            val norm = kotlin.math.sqrt((v / scale).coerceIn(0f, 1f))
            val slot = slots - (count - 1 - i).toFloat() + shift
            val rawX = startRawX + slot * stepX
            xs[i] = if (mirror) size.width - rawX else rawX
            ys[i] = baselineY - norm * usableHeight
        }
        if (allZero) {
            drawLine(
                color = lineColor.copy(alpha = 0.16f * opacity),
                start = Offset(leftClip, baselineY),
                end = Offset(rightClip, baselineY),
                strokeWidth = 2.dp.toPx(),
                cap = StrokeCap.Round,
            )
            return@Canvas
        }

        for (i in 0 until count - 1) deltas[i] = ys[i + 1] - ys[i]
        tangents[0] = deltas[0]
        tangents[count - 1] = deltas[count - 2]
        for (i in 1 until count - 1) {
            val dPrev = deltas[i - 1]
            val dNext = deltas[i]
            tangents[i] = if (dPrev * dNext <= 0f) 0f
                else (2f * dPrev * dNext) / (dPrev + dNext)
        }
        strokePath.reset()
        strokePath.moveTo(xs[0], ys[0])
        for (i in 0 until count - 1) {
            val dx = xs[i + 1] - xs[i]
            strokePath.cubicTo(
                xs[i] + dx / 3f, ys[i] + tangents[i] / 3f,
                xs[i + 1] - dx / 3f, ys[i + 1] - tangents[i + 1] / 3f,
                xs[i + 1], ys[i + 1],
            )
        }
        fillPath.reset()
        fillPath.addPath(strokePath)
        fillPath.lineTo(xs[count - 1], size.height)
        fillPath.lineTo(xs[0], size.height)
        fillPath.close()

        clipRect(leftClip, 0f, rightClip, size.height) {
            drawPath(fillPath, lineColor.copy(alpha = 0.18f * opacity))
            drawPath(
                strokePath, lineColor.copy(alpha = opacity),
                style = Stroke(
                    width = 2.2.dp.toPx(),
                    cap = StrokeCap.Round, join = StrokeJoin.Round,
                ),
            )
        }
        val dotY = if (scrolling) {
            val k = count - 2
            val y0 = ys[k]
            val c1y = y0 + tangents[k] / 3f
            val c2y = ys[k + 1] - tangents[k + 1] / 3f
            val y1 = ys[k + 1]
            val inv = 1f - t
            inv * inv * inv * y0 + 3f * inv * inv * t * c1y +
                3f * inv * t * t * c2y + t * t * t * y1
        } else ys[count - 1]
        drawCircle(lineColor.copy(alpha = 0.22f * opacity),
            5.5.dp.toPx(), Offset(dotX, dotY))
        drawCircle(lineColor.copy(alpha = opacity), 2.6.dp.toPx(), Offset(dotX, dotY))
    }
}

enum class BadgeTint(
    val lightBg: Color, val darkBg: Color,
    val lightFg: Color, val darkFg: Color,
) {
    Brat(Color(0xFFDDF0EB), Color(0x262BD9B4),
        Color(0xFF075E52), Color(0xFF2BD9B4)),
    Alert(Color(0xFFFDECEA), Color(0x26FF3333),
        Color(0xFFC81E1E), Color(0xFFFF3333)),
    Neutral(Color(0xFFDDF0EB), Color(0xFF181818),
        Color(0xFF38514D), Color(0xFFE0E0E0)),
    BratSoft(Color(0xFFFFE7DC), Color(0x26FFB59E),
        Color(0xFF9A5B3C), Color(0xFFFFB59E)),
}

@Composable
fun IconBadge(
    @DrawableRes icon: Int,
    tint: BadgeTint,
    contentDescription: String? = null,
    modifier: Modifier = Modifier,
) {
    val colors = LigvanTheme.colors
    Box(
        modifier = modifier
            .size(LigvanTokens.badgeSize)
            .clip(RoundedCornerShape(LigvanTokens.badgeRadius))
            .background(if (colors.isDark) tint.darkBg else tint.lightBg),
        contentAlignment = Alignment.Center,
    ) {
        LigvanIcon(icon, contentDescription, tint = if (colors.isDark) tint.darkFg else tint.lightFg, modifier = Modifier.size(22.dp))
    }
}

@Composable
fun SegmentedPillControl(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LigvanTheme.colors
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    // HA-17: taller segment at large fonts (bounded height:
    // options use fillMaxHeight, so heightIn(min) is unsafe here).
    val segmentHeight = if (LocalDensity.current.fontScale >= 1.5f) 64.dp else 56.dp
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(segmentHeight)
            .frostedGlass(dark = colors.isDark, shape = CircleShape)
            .padding(4.dp)
    ) {
        if (options.isNotEmpty()) {
            val slot = maxWidth / options.size
            val visualIndex = if (rtl) options.lastIndex - selectedIndex else selectedIndex
            val indicatorOffset by animateDpAsState(
                targetValue = slot * visualIndex,
                animationSpec = if (reducedMotion) {
                    tween(LigvanMotion.reducedMillis)
                } else {
                    LigvanMotion.glideSpring()
                },
                label = "segmentedPill",
            )
            Box(
                Modifier
                    .offset(x = indicatorOffset)
                    .size(width = slot, height = segmentHeight - 8.dp)
                    .frostedGlass(
                        dark = colors.isDark, shape = CircleShape,
                        highlighted = true,
                    )
            )
            Row(
                Modifier.fillMaxWidth().semantics { selectableGroup() }
            ) {
                options.forEachIndexed { index, label ->
                    val selected = index == selectedIndex
                    val segInteraction =
                        remember(index) { MutableInteractionSource() }
                    val segFocused by
                        segInteraction.collectIsFocusedAsState()
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clip(CircleShape)
                            .then(
                                if (segFocused) Modifier.border(
                                    2.dp, colors.accentIcon, CircleShape,
                                ) else Modifier
                            )
                            // HA-82: small actions ripple.
                            .clickable(
                                interactionSource = segInteraction,
                                indication = androidx.compose.foundation
                                    .LocalIndication.current,
                            ) { onSelect(index) }
                            .semantics {
                                role = Role.Tab
                                this.selected = selected
                                contentDescription = label
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            label,
                            color = if (selected) colors.textPrimary else colors.textSecondary,
                            style = if (label.length > 10) {
                                MaterialTheme.typography.bodySmall
                                    .copy(fontWeight = FontWeight.Bold)
                            } else {
                                MaterialTheme.typography.labelLarge
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .padding(horizontal = 6.dp)
                                .clearAndSetSemantics { },
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun InlineNoticeBanner(
    text: String,
    modifier: Modifier = Modifier,
) {
    val colors = LigvanTheme.colors
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.errorSoftBg)
            .border(1.dp, colors.errorSoftBorder, shape)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        LigvanIcon(
            LigvanIcons.Info,
            contentDescription = null,
            tint = colors.errorText,
            modifier = Modifier.size(20.dp),
        )
        Text(text, color = colors.textPrimary,
            style = MaterialTheme.typography.bodySmall)
    }
}
