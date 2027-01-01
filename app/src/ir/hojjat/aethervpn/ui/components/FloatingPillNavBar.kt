package ir.hojjat.aethervpn.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selectableGroup
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ir.hojjat.aethervpn.ui.icons.LigvanIcon
import ir.hojjat.aethervpn.ui.icons.LigvanIcons
import ir.hojjat.aethervpn.ui.theme.LigvanMotion
import ir.hojjat.aethervpn.ui.theme.LigvanTheme
import ir.hojjat.aethervpn.ui.theme.LigvanTokens
import ir.hojjat.aethervpn.ui.theme.LigvanType
import ir.hojjat.aethervpn.ui.theme.motionTween

data class LigvanNavItem(
    val label: String,
    @DrawableRes val duotoneIcon: Int,
    @DrawableRes val regularIcon: Int,
)

/** Default items; callers pass localized labels (fa/en) in Phase 2+. */
fun defaultNavItems(
    home: String = "Home",
    locations: String = "Locations",
    settings: String = "Settings",
) = listOf(
    LigvanNavItem(home, LigvanIcons.Home, LigvanIcons.HomeRegular),
    LigvanNavItem(locations, LigvanIcons.Locations, LigvanIcons.LocationsRegular),
    LigvanNavItem(settings, LigvanIcons.Settings, LigvanIcons.SettingsRegular),
)

/**
 * Floating pill dock with ONE gliding active pill. Rendered ONCE at
 * the shell root above AnimatedContent (v1.67 single-activity
 * shell), so the pill glides in parallel with the page slide and
 * geometry/labels are identical on every tab. Equal fixed slots,
 * IntOffset pill, no per-item background, no layout shift.
 */
@Composable
fun FloatingPillNavBar(
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    items: List<LigvanNavItem> = defaultNavItems(),
    @Suppress("UNUSED_PARAMETER") initialIndex: Int = selectedIndex,
) {
    val colors = LigvanTheme.colors
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val haptics = LocalHapticFeedback.current
    // HA-16: dock caps at 420dp and centres on tablet/fold/
    // landscape; on a normal phone this is exactly as before.
    Box(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(
                start = LigvanTokens.navHorizontalMargin,
                end = LigvanTokens.navHorizontalMargin,
                bottom = LigvanTokens.navBottomMargin,
            ),
        contentAlignment = Alignment.BottomCenter,
    ) {
        val fontScale = LocalDensity.current.fontScale
        // HA-17/HA-53: dock grows with large system fonts.
        val dockHeight = if (fontScale >= 1.35f) 76.dp
            else LigvanTokens.navHeight
        BoxWithConstraints(
            modifier = Modifier
                .widthIn(max = LigvanTokens.navMaxWidth)
                .fillMaxWidth()
                .height(dockHeight) // bounded: slots use fillMaxHeight
                .shadow(
                    elevation = if (colors.isDark) 8.dp else 10.dp,
                    shape = CircleShape,
                    clip = false,
                    ambientColor = colors.shadow,
                    spotColor = colors.shadow,
                )
                .clip(CircleShape)
                .background(colors.glassSurface)
                .border(1.dp, colors.cardBorder, CircleShape)
                .padding(6.dp)
        ) {
            if (items.isNotEmpty()) {
                val slotWidth = maxWidth / items.size
                val density = LocalDensity.current
                // Physical slot: in RTL slot 0 is rightmost.
                val visualIndex =
                    if (rtl) items.lastIndex - selectedIndex else selectedIndex
                // HA-50/HA-52: pill glides on the exact same spec
                // as the page slide (one shared tab duration and
                // easing), with no spring overshoot to clip at
                // the dock edges; offset is clamped inside.
                val pillOffsetX by animateDpAsState(
                    targetValue = (slotWidth * visualIndex).coerceIn(
                        0.dp, slotWidth * (items.size - 1)),
                    animationSpec = motionTween(LigvanMotion.tabMillis),
                    label = "navPillGlide",
                )
                // ONE single gliding pill behind all tabs.
                Box(
                    modifier = Modifier
                        .offset {
                            IntOffset(
                                with(density) { pillOffsetX.roundToPx() }, 0)
                        }
                        .size(width = slotWidth, height = dockHeight - 12.dp)
                        .clip(CircleShape)
                        .background(colors.accent)
                )
                // Reference dot centred under the gliding pill.
                Box(
                    modifier = Modifier
                        .offset {
                            IntOffset(
                                with(density) {
                                    (pillOffsetX + slotWidth / 2 - 3.dp)
                                        .roundToPx()
                                },
                                with(density) {
                                    (dockHeight - 17.dp).roundToPx()
                                },
                            )
                        }
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(colors.onAccent.copy(alpha = 0.9f))
                        .clearAndSetSemantics { }
                )
                // Fixed-position slots (never jump or shift layout).
                Row(
                    Modifier.fillMaxWidth()
                        .semantics { selectableGroup() }
                ) {
                    items.forEachIndexed { index, item ->
                        val selected = index == selectedIndex
                        // HA-05: readable active icon/text in light.
                        val contentColor by animateColorAsState(
                            targetValue = if (selected) colors.onAccent
                                else colors.textSecondary,
                            animationSpec = motionTween(
                                LigvanMotion.tabMillis),
                            label = "tabColor_$index",
                        )
                        val iconScale by animateFloatAsState(
                            targetValue = if (selected) 1.08f else 1.0f,
                            animationSpec = motionTween(
                                LigvanMotion.tabMillis),
                            label = "tabScale_$index",
                        )
                        // HA-53: label width is measured up front
                        // with the text measurer, so the icon does
                        // not jump on the first frame or after a
                        // language change. HA-54: every tab shows
                        // its label; inactive ones are dimmer, so
                        // the icon always sits beside its label and
                        // the slot layout never changes.
                        val measurer = rememberTextMeasurer()
                        // HA-72: named dock-label token, shared by
                        // measurer and text.
                        val labelStyle = LigvanType.dockLabel
                        val measuredLabelWidth = remember(
                            item.label, density.fontScale) {
                            with(density) {
                                measurer.measure(item.label, labelStyle)
                                    .size.width.toDp()
                            }
                        }
                        val labelWidth = minOf(
                            measuredLabelWidth,
                            (slotWidth - 44.dp).coerceAtLeast(24.dp),
                        )
                        val dir = if (rtl) -1f else 1f
                        val verticalMode = fontScale >= 1.35f ||
                            slotWidth < 92.dp
                        val iconOffset by animateDpAsState(
                            targetValue = if (verticalMode) 0.dp
                                else (labelWidth / 2 + 3.dp) * -dir,
                            animationSpec = motionTween(
                                LigvanMotion.tabMillis),
                            label = "navIconOffset",
                        )
                        // HA-54: every label stays fully readable
                        // (full alpha keeps 4.5:1 contrast); HA-50:
                        // colour/scale run on the shared tab spec,
                        // no extra delay phase to fall out of sync.
                        val labelColor by animateColorAsState(
                            targetValue = if (selected) colors.onAccent
                                else colors.textSecondary,
                            animationSpec = motionTween(
                                LigvanMotion.tabMillis),
                            label = "navLabelColor_$index",
                        )
                        val labelScale by animateFloatAsState(
                            targetValue = if (selected) 1f else 0.94f,
                            animationSpec = motionTween(
                                LigvanMotion.tabMillis),
                            label = "navLabelScale",
                        )
                        val tabInteraction =
                            remember(index) { MutableInteractionSource() }
                        val tabFocused by
                            tabInteraction.collectIsFocusedAsState()
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clip(CircleShape)
                                .then(
                                    if (tabFocused) Modifier.border(
                                        2.dp, colors.accentIcon, CircleShape,
                                    ) else Modifier
                                )
                                // HA-82: ripple like other small
                                // actions; re-tapping the active tab
                                // is forwarded (shell scrolls Home
                                // to top) instead of doing nothing.
                                .clickable(
                                    interactionSource = tabInteraction,
                                    indication = androidx.compose
                                        .foundation.LocalIndication.current,
                                ) {
                                    haptics.performHapticFeedback(
                                        HapticFeedbackType.TextHandleMove)
                                    onSelect(index)
                                }
                                .semantics {
                                    role = Role.Tab
                                    this.selected = selected
                                    contentDescription = item.label
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            if (verticalMode) {
                                // HA-53: large font / narrow slot:
                                // icon over a small ellipsised label
                                // for every tab, nothing clips.
                                Column(
                                    horizontalAlignment =
                                        Alignment.CenterHorizontally,
                                ) {
                                    LigvanIcon(
                                        icon = if (selected)
                                            item.duotoneIcon
                                            else item.regularIcon,
                                        contentDescription = null,
                                        tint = contentColor,
                                        modifier = Modifier.size(22.dp),
                                    )
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        item.label,
                                        color = labelColor,
                                        style = LigvanType.dockLabelSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier
                                            .widthIn(max = slotWidth - 8.dp)
                                            .clearAndSetSemantics { },
                                    )
                                }
                            } else {
                                LigvanIcon(
                                    icon = if (selected) item.duotoneIcon
                                        else item.regularIcon,
                                    contentDescription = null,
                                    tint = contentColor,
                                    modifier = Modifier
                                        .offset(x = iconOffset)
                                        .size(24.dp)
                                        .graphicsLayer(
                                            scaleX = iconScale,
                                            scaleY = iconScale,
                                        ),
                                )
                                Text(
                                    item.label,
                                    color = labelColor,
                                    style = labelStyle,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .widthIn(max = labelWidth)
                                        .clearAndSetSemantics { }
                                        .offset(x = 15.dp * dir)
                                        .graphicsLayer(
                                            scaleX = labelScale,
                                            scaleY = labelScale,
                                        ),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
