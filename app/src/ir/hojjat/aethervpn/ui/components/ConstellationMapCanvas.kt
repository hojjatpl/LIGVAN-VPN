package ir.hojjat.aethervpn.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ir.hojjat.aethervpn.ui.theme.ApertureColors
import ir.hojjat.aethervpn.ui.theme.VazirmatnFamily
import ir.hojjat.aethervpn.ui.theme.LigvanTheme
import ir.hojjat.aethervpn.ui.theme.frostedGlass
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** One real location node on the orbital constellation. */
data class ConstellationNode(
    val id: String,
    val name: String,
    /** Measured ping text; "—" when never measured. */
    val pingText: String,
    val selected: Boolean,
    val description: String,
)

/**
 * v2.39 orbital constellation header for the location sheet:
 * tilted perspective ellipses, crosshairs, glowing centre
 * slit, real country nodes with measured ping tags, selected
 * node highlighted with a beam to the centre. Static/cheap
 * by design (no animation loop) so sheet-open performance
 * (v2.23 guard) is untouched; nodes come only from data the
 * sheet already loaded. Tapping a node selects through the
 * existing selection path.
 */
@Composable
fun ConstellationMap(
    nodes: List<ConstellationNode>,
    english: Boolean,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LigvanTheme.colors
    val dark = colors.isDark
    val pearl = if (dark) ApertureColors.PearlPrimary
        else ApertureColors.InkPrimary
    val cyan = if (dark) ApertureColors.CyanGlow
        else ApertureColors.CyanInk
    // Fixed orbital slots (fractions of width/height), chosen
    // like the concept: selected upper-left, then spread.
    val slots = remember {
        listOf(
            0.30f to 0.16f,
            0.78f to 0.34f,
            0.16f to 0.72f,
            0.72f to 0.82f,
            0.88f to 0.62f,
        )
    }
    val shown = nodes.take(slots.size)
    val density = LocalDensity.current

    Box(modifier) {
        Canvas(
            Modifier.matchParentSize()
                .clearAndSetSemantics { }
                .pointerInput(shown) {
                    detectTapGestures { tap ->
                        var best: ConstellationNode? = null
                        var bestDist = Float.MAX_VALUE
                        shown.forEachIndexed { i, node ->
                            val (fx, fy) = slots[i]
                            val d = hypot(
                                tap.x - size.width * fx,
                                tap.y - size.height * fy,
                            )
                            if (d < bestDist) {
                                bestDist = d
                                best = node
                            }
                        }
                        val threshold = with(density) { 44.dp.toPx() }
                        if (best != null && bestDist <= threshold) {
                            onSelect(best!!.id)
                        }
                    }
                },
        ) {
            val cx = size.width / 2f
            val cy = size.height * 0.52f
            // Tilted orbital ellipses.
            for (i in 1..4) {
                val rx = size.width * 0.11f * i
                val ry = rx * 0.34f
                drawOval(
                    color = pearl.copy(
                        alpha = if (dark) 0.16f else 0.20f,
                    ),
                    topLeft = Offset(cx - rx, cy - ry),
                    size = Size(rx * 2f, ry * 2f),
                    style = Stroke(width = 0.8.dp.toPx()),
                )
            }
            // Crosshairs.
            val arm = 5.dp.toPx()
            for ((fx, fy) in listOf(
                0.08f to 0.30f, 0.92f to 0.18f,
                0.60f to 0.08f, 0.36f to 0.92f,
            )) {
                val x = size.width * fx
                val y = size.height * fy
                drawLine(
                    pearl.copy(alpha = 0.35f),
                    Offset(x - arm, y), Offset(x + arm, y),
                    strokeWidth = 0.8.dp.toPx(),
                )
                drawLine(
                    pearl.copy(alpha = 0.35f),
                    Offset(x, y - arm), Offset(x, y + arm),
                    strokeWidth = 0.8.dp.toPx(),
                )
            }
            // Beams + node dots.
            shown.forEachIndexed { i, node ->
                val (fx, fy) = slots[i]
                val nx = size.width * fx
                val ny = size.height * fy
                if (node.selected) {
                    drawLine(
                        cyan.copy(alpha = 0.75f),
                        Offset(cx, cy), Offset(nx, ny),
                        strokeWidth = 1.2.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                } else {
                    drawLine(
                        pearl.copy(alpha = 0.14f),
                        Offset(cx, cy), Offset(nx, ny),
                        strokeWidth = 0.7.dp.toPx(),
                    )
                }
                drawCircle(
                    color = if (node.selected) cyan
                        else pearl.copy(alpha = 0.55f),
                    radius = if (node.selected) {
                        3.5.dp.toPx()
                    } else {
                        2.2.dp.toPx()
                    },
                    center = Offset(nx, ny),
                )
                if (node.selected) {
                    drawCircle(
                        color = cyan.copy(alpha = 0.25f),
                        radius = 8.dp.toPx(),
                        center = Offset(nx, ny),
                    )
                }
            }
            // Glowing centre slit.
            drawLine(
                cyan.copy(alpha = 0.30f),
                Offset(cx, cy - 16.dp.toPx()),
                Offset(cx, cy + 16.dp.toPx()),
                strokeWidth = 6.dp.toPx(),
                cap = StrokeCap.Round,
            )
            drawLine(
                pearl,
                Offset(cx, cy - 16.dp.toPx()),
                Offset(cx, cy + 16.dp.toPx()),
                strokeWidth = 1.6.dp.toPx(),
                cap = StrokeCap.Round,
            )
            drawCircle(
                color = pearl, radius = 2.6.dp.toPx(),
                center = Offset(cx, cy),
            )
            // Orbit sparkle points.
            for (i in 0 until 14) {
                val a = i * (Math.PI * 2.0 / 14.0) + 0.4
                val rx = size.width * (0.20f + (i % 3) * 0.11f)
                drawCircle(
                    color = pearl.copy(alpha = 0.30f),
                    radius = 1.1.dp.toPx(),
                    center = Offset(
                        cx + (cos(a) * rx).toFloat(),
                        cy + (sin(a) * rx * 0.34f).toFloat(),
                    ),
                )
            }
        }
        // Node tags (real name + measured ping), positioned
        // over the canvas; each is its own 44dp tap target.
        shown.forEachIndexed { i, node ->
            val (fx, fy) = slots[i]
            NodeTag(
                node = node,
                english = english,
                fx = fx,
                fy = fy,
                onSelect = { onSelect(node.id) },
            )
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.BoxScope.NodeTag(
    node: ConstellationNode,
    english: Boolean,
    fx: Float,
    fy: Float,
    onSelect: () -> Unit,
) {
    val colors = LigvanTheme.colors
    val cyan = if (colors.isDark) ApertureColors.CyanGlow
        else ApertureColors.CyanInk
    // Fractional placement via alignment bias: fx/fy in 0..1
    // map to BiasAlignment -1..1.
    val align = androidx.compose.ui.BiasAlignment(
        horizontalBias = fx * 2f - 1f,
        verticalBias = fy * 2f - 1f,
    )
    Box(
        Modifier.align(align)
            .size(width = 132.dp, height = 44.dp)
            .semantics {
                role = Role.RadioButton
                selected = node.selected
                contentDescription = node.description
            },
        contentAlignment = androidx.compose.ui.Alignment.Center,
    ) {
        androidx.compose.foundation.layout.Row(
            Modifier
                .frostedGlass(
                    dark = colors.isDark,
                    shape = RoundedCornerShape(999.dp),
                    highlighted = node.selected,
                )
                .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = androidx.compose.ui.Alignment
                .CenterVertically,
        ) {
            Box(
                Modifier.size(6.dp)
                    .background(
                        if (node.selected) cyan
                        else colors.textMuted,
                        androidx.compose.foundation.shape.CircleShape,
                    ),
            )
            Spacer(Modifier.size(6.dp))
            Text(
                if (english) node.name.uppercase() else node.name,
                color = colors.textPrimary,
                style = TextStyle(
                    fontFamily = if (english) {
                        VazirmatnFamily
                    } else {
                        VazirmatnFamily
                    },
                    fontWeight = FontWeight.Medium,
                    fontSize = 10.5.sp,
                    letterSpacing = if (english) 1.2.sp else 0.sp,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
                    .clearAndSetSemantics { },
            )
            Spacer(Modifier.size(6.dp))
            CompositionLocalProvider(
                LocalLayoutDirection provides LayoutDirection.Ltr
            ) {
                Text(
                    node.pingText,
                    color = cyan,
                    style = TextStyle(
                        fontFamily = VazirmatnFamily,
                        fontWeight = FontWeight.Light,
                        fontSize = 11.sp,
                        fontFeatureSettings = "tnum",
                    ),
                    maxLines = 1,
                    modifier = Modifier.clearAndSetSemantics { },
                )
            }
        }
    }
    // Tap handling lives on the canvas (nearest node); the
    // tag box above carries semantics for TalkBack. A
    // transparent click layer keeps the tag itself tappable.
    Box(
        Modifier.align(align)
            .size(width = 132.dp, height = 44.dp)
            .clickable(
                interactionSource = remember {
                    MutableInteractionSource()
                },
                indication = null,
            ) { onSelect() }
            .clearAndSetSemantics { },
    )
}
