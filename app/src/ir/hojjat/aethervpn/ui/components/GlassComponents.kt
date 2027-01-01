package ir.hojjat.aethervpn.ui.components

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.selectableGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ir.hojjat.aethervpn.ui.theme.ApertureColors
import ir.hojjat.aethervpn.ui.theme.VazirmatnFamily
import ir.hojjat.aethervpn.ui.theme.LigvanMotion
import ir.hojjat.aethervpn.ui.theme.LigvanTheme
import ir.hojjat.aethervpn.ui.theme.frostedGlass
import ir.hojjat.aethervpn.ui.theme.reducedMotion

/**
 * v2.40 compact glass HUD pill: one line, small padding,
 * dot + label + inline sub-value. Concept badges float at
 * the tunnel rim; they must never become bulky cards.
 */
@Composable
fun HudBadge(
    text: String,
    english: Boolean,
    dotColor: Color,
    modifier: Modifier = Modifier,
    subText: String = "",
    highlighted: Boolean = false,
) {
    val colors = LigvanTheme.colors
    Row(
        modifier
            .frostedGlass(
                dark = colors.isDark,
                shape = CircleShape,
                highlighted = highlighted,
            )
            .padding(horizontal = 10.dp, vertical = 6.dp)
            .clearAndSetSemantics { },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(6.dp).clip(CircleShape)
                .background(dotColor)
                .border(
                    1.5.dp, dotColor.copy(alpha = 0.30f), CircleShape,
                ),
        )
        Spacer(Modifier.width(7.dp))
        Text(
            if (english) text.uppercase() else text,
            color = colors.textPrimary,
            style = TextStyle(
                fontFamily = if (english) {
                    VazirmatnFamily
                } else {
                    VazirmatnFamily
                },
                fontWeight = if (english) {
                    FontWeight.Light
                } else {
                    FontWeight.Bold
                },
                fontSize = if (english) 10.5.sp else 12.sp,
                letterSpacing = if (english) 1.6.sp else 0.sp,
                fontFeatureSettings = "tnum",
            ),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (subText.isNotEmpty()) {
            Spacer(Modifier.width(7.dp))
            CompositionLocalProvider(
                LocalLayoutDirection provides LayoutDirection.Ltr
            ) {
                Text(
                    subText,
                    color = colors.textSecondary,
                    style = TextStyle(
                        fontFamily = VazirmatnFamily,
                        fontWeight = FontWeight.Light,
                        fontSize = 10.5.sp,
                        fontFeatureSettings = "tnum",
                    ),
                    maxLines = 1, softWrap = false,
                )
            }
        }
    }
}

/**
 * Precision segmented control: frosted track, sliding frosted
 * thumb (prompt AUTO | WG | MASQUE shape), mapped by callers
 * onto real choices only.
 */
@Composable
fun PrecisionSegmented(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    english: Boolean = false,
) {
    val colors = LigvanTheme.colors
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    BoxWithConstraints(
        modifier.fillMaxWidth().height(48.dp)
            .frostedGlass(
                dark = colors.isDark, shape = CircleShape,
            )
            .padding(4.dp)
            .semantics { selectableGroup() },
    ) {
        if (options.isNotEmpty()) {
            val slot = maxWidth / options.size
            val visual = if (rtl) {
                options.lastIndex - selectedIndex
            } else {
                selectedIndex
            }
            val offset by animateDpAsState(
                targetValue = slot * visual,
                animationSpec = if (reducedMotion) {
                    androidx.compose.animation.core.tween(
                        LigvanMotion.reducedMillis,
                    )
                } else {
                    LigvanMotion.glideSpring()
                },
                label = "precisionSegment",
            )
            Box(
                Modifier.offset(x = offset)
                    .size(width = slot, height = 40.dp)
                    .frostedGlass(
                        dark = colors.isDark,
                        shape = CircleShape,
                        highlighted = true,
                    ),
            )
            Row(Modifier.fillMaxWidth()) {
                options.forEachIndexed { index, label ->
                    val selected = index == selectedIndex
                    Box(
                        Modifier.weight(1f).fillMaxHeight()
                            .clip(CircleShape)
                            .clickable(
                                interactionSource = remember(index) {
                                    MutableInteractionSource()
                                },
                                indication = null,
                            ) { onSelect(index) }
                            .semantics {
                                role = Role.Tab
                                this.selected = selected
                                contentDescription = label
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            if (english) label.uppercase() else label,
                            color = if (selected) {
                                colors.textPrimary
                            } else {
                                colors.textSecondary
                            },
                            style = TextStyle(
                                fontFamily = if (english) {
                                    VazirmatnFamily
                                } else {
                                    VazirmatnFamily
                                },
                                fontWeight = FontWeight.Medium,
                                fontSize = 12.sp,
                                letterSpacing = if (english) {
                                    1.6.sp
                                } else {
                                    0.sp
                                },
                            ),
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

/**
 * Matte-titanium / pearl precision switch (prompt shape).
 * Only wired to real settings by callers.
 */
@Composable
fun PrecisionSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    contentDescription: String,
    modifier: Modifier = Modifier,
) {
    val colors = LigvanTheme.colors
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) 22.dp else 2.dp,
        animationSpec = LigvanMotion.glideSpring(),
        label = "precisionSwitch",
    )
    Box(
        modifier.size(width = 52.dp, height = 32.dp)
            .clip(CircleShape)
            .background(
                if (checked) {
                    ApertureColors.CyanGlow.copy(alpha = 0.35f)
                } else {
                    colors.segmentTrack
                },
            )
            .border(
                0.8.dp,
                if (checked) {
                    ApertureColors.CyanGlow.copy(alpha = 0.6f)
                } else {
                    colors.cardBorder
                },
                CircleShape,
            )
            .clickable(
                interactionSource = remember {
                    MutableInteractionSource()
                },
                indication = null,
            ) { onCheckedChange(!checked) }
            .semantics {
                role = Role.Switch
                this.selected = checked
                this.contentDescription = contentDescription
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            Modifier.offset(x = thumbOffset).size(26.dp)
                .clip(CircleShape)
                .background(
                    if (checked) {
                        ApertureColors.PearlPrimary
                    } else {
                        colors.textSecondary
                    },
                )
                .border(
                    0.8.dp,
                    Color.White.copy(alpha = 0.35f),
                    CircleShape,
                ),
        )
    }
}
