package ir.hojjat.aethervpn.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * v2.39 "Designed as an Instrument" materials, from the
 * design piece Hojjat sent 2026-12-29 (values verbatim),
 * adapted to the real package. Hojjat explicitly lifted the
 * old design rules («همه قانونا رو زیر پا بذار»), so gradients
 * and frosted glass are back — brushes are cached in
 * top-level vals, never allocated per recomposition.
 */
object ApertureColors {
    val Obsidian = Color(0xFF0B100F)
    val MatteTitanium = Color(0xFF121917)
    val FrostedTop = Color(0xA61A2422)
    val FrostedBottom = Color(0xCC0B100F)
    val PearlPrimary = Color(0xFFF2F5F8)
    val PearlSecondary = Color(0xFF93A8A3)
    val MutedLabel = Color(0xFF5F7370)

    val CyanGlow = Color(0xFF2BD9B4)
    val MintGlow = Color(0xFF2BD9B4)
    val VioletGlint = Color(0x66FFB59E)
    val HairlineBorder = Color(0x1FFFFFFF)

    // Pearl-ceramic light counterparts.
    val PearlCanvas = Color(0xFFF2F7F7)
    val FrostedLightTop = Color(0xD9FFFFFF)
    val FrostedLightBottom = Color(0xBFE3EFEC)
    val FrostedLightHiTop = Color(0xF2FFFFFF)
    val FrostedLightHiBottom = Color(0xD9DDF0EB)
    val InkPrimary = Color(0xFF10201D)
    val InkSecondary = Color(0xFF38514D)
    val CyanInk = Color(0xFF075E52)
    val MintInk = Color(0xFF0B7A6B)
}

private val frostedFillDark = Brush.verticalGradient(
    listOf(ApertureColors.FrostedTop, ApertureColors.FrostedBottom),
)
private val frostedFillDarkHi = Brush.verticalGradient(
    listOf(Color(0xCC1A2422), Color(0xE60B100F)),
)
private val frostedFillLight = Brush.verticalGradient(
    listOf(
        ApertureColors.FrostedLightTop,
        ApertureColors.FrostedLightBottom,
    ),
)
private val frostedFillLightHi = Brush.verticalGradient(
    listOf(
        ApertureColors.FrostedLightHiTop,
        ApertureColors.FrostedLightHiBottom,
    ),
)
private val frostedBorderDark = Brush.verticalGradient(
    listOf(
        Color.White.copy(alpha = 0.16f),
        Color.White.copy(alpha = 0.04f),
    ),
)
private val frostedBorderDarkHi = Brush.verticalGradient(
    listOf(
        Color.White.copy(alpha = 0.28f),
        Color.White.copy(alpha = 0.04f),
    ),
)
private val frostedBorderLight = Brush.verticalGradient(
    listOf(
        Color.White.copy(alpha = 0.9f),
        Color(0xFF10201D).copy(alpha = 0.10f),
    ),
)
private val frostedBorderLightHi = Brush.verticalGradient(
    listOf(
        Color.White.copy(alpha = 1f),
        ApertureColors.CyanInk.copy(alpha = 0.35f),
    ),
)

/** Cached prismatic sweep for the outer aperture edge. */
val PrismaticSweepBrush: Brush = Brush.sweepGradient(
    0.0f to Color.Transparent,
    0.18f to ApertureColors.MintGlow.copy(alpha = 0.85f),
    0.35f to ApertureColors.CyanGlow.copy(alpha = 0.9f),
    0.52f to ApertureColors.PearlPrimary,
    0.68f to ApertureColors.VioletGlint,
    0.85f to Color.Transparent,
    1.0f to Color.Transparent,
)

/**
 * Frosted glass: vertical-gradient fill + gradient hairline
 * border whose top edge catches more light than the bottom.
 * [dark] picks the obsidian or pearl-ceramic material.
 */
fun Modifier.frostedGlass(
    dark: Boolean,
    shape: Shape = RoundedCornerShape(12.dp),
    borderWidth: Dp = 0.8.dp,
    highlighted: Boolean = false,
): Modifier {
    val fill = when {
        dark && highlighted -> frostedFillDarkHi
        dark -> frostedFillDark
        highlighted -> frostedFillLightHi
        else -> frostedFillLight
    }
    val borderBrush = when {
        dark && highlighted -> frostedBorderDarkHi
        dark -> frostedBorderDark
        highlighted -> frostedBorderLightHi
        else -> frostedBorderLight
    }
    return this
        .clip(shape)
        .background(fill)
        .border(borderWidth, borderBrush, shape)
}
