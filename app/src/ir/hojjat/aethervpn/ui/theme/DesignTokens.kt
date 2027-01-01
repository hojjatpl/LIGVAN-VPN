package ir.hojjat.aethervpn.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * Emerald-teal + apricot system (Hojjat-approved mockups
 * 2027-01-01): icy white light / soft near-black dark,
 * emerald #0B7A6B (brighter #2BD9B4 dark) primary, apricot
 * #FFB59E secondary/connecting, red only for error.
 * Mirror table: DesignTokens.java — keep both in sync.
 */
@Immutable
data class LigvanColors(
    val isDark: Boolean,
    val canvas: Color,
    val sheet: Color,
    val card: Color,
    val cardBorder: Color,
    val accent: Color,
    val onAccent: Color,
    val accentSoft: Color,
    val accentText: Color,
    val accentIcon: Color,
    val alert: Color,
    val onAlert: Color,
    val alertText: Color,
    val errorText: Color,
    val successIcon: Color,
    val statusDisconnected: Color,
    val heroTextSecondary: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val navActivePill: Color,
    val statDownload: Color,
    val statUpload: Color,
    val heroOff: Color,
    val heroConnecting: Color,
    val heroOn: Color,
    val heroError: Color,
    val glassSurface: Color,
    val glassBorder: Color,
    val powerSurface: Color,
    val powerHaloNeutral: Color,
    val powerHaloActive: Color,
    val powerHaloError: Color,
    val flagBadgeBg: Color,
    val flagBadgeBorder: Color,
    val chevronBg: Color,
    val pillBg: Color,
    val pillText: Color,
    val rowFlagBgSelected: Color,
    val segmentTrack: Color,
    val downloadBadgeBg: Color,
    val uploadBadgeBg: Color,
    val downloadLine: Color,
    val uploadLine: Color,
    val scrim: Color,
    val shadow: Color,
    val errorSoftBg: Color,
    val errorSoftBorder: Color,
    /** Amber route/connecting (text-safe per theme). */
    val connecting: Color,
    val connectingSoft: Color,
    /** Inverse ink strip (speed ticket / settings hero). */
    val inkStrip: Color,
    val onInkStrip: Color,
    val onInkStripMuted: Color,
)

val LigvanLightColors = LigvanColors(
    isDark = false,
    canvas = Color(0xFFF2F7F7),
    sheet = Color(0xFFF8FBFB),
    card = Color(0xFFFFFFFF),
    cardBorder = Color(0xFFC9DDD9),
    accent = Color(0xFF0B7A6B),
    onAccent = Color(0xFFFFFFFF),
    accentSoft = Color(0xFFDDF0EB),
    accentText = Color(0xFF075E52),
    accentIcon = Color(0xFF075E52),
    alert = Color(0xFFFF3333),
    onAlert = Color(0xFF000000),
    alertText = Color(0xFFA3302F),
    errorText = Color(0xFFA3302F),
    successIcon = Color(0xFF0B7A6B),
    statusDisconnected = Color(0xFF5F7370),
    heroTextSecondary = Color(0xFF38514D),
    textPrimary = Color(0xFF10201D),
    textSecondary = Color(0xFF38514D),
    textMuted = Color(0xFF5F7370),
    navActivePill = Color(0xFF0B7A6B),
    statDownload = Color(0xFFDDF0EB),
    statUpload = Color(0xFFFFE7DC),
    heroOff = Color(0xFFFFFFFF),
    heroConnecting = Color(0xFFFFE7DC),
    heroOn = Color(0xFFDDF0EB),
    heroError = Color(0xFFFDECEA),
    glassSurface = Color(0xFFFFFFFF),
    glassBorder = Color(0xFFC9DDD9),
    powerSurface = Color(0xFFFFFFFF),
    powerHaloNeutral = Color(0xFFC9DDD9),
    powerHaloActive = Color(0x590B7A6B),
    powerHaloError = Color(0x59FF3333),
    flagBadgeBg = Color(0xFFE8F1EF),
    flagBadgeBorder = Color(0xFFC9DDD9),
    chevronBg = Color(0xFFFFB59E),
    pillBg = Color(0xFFDDF0EB),
    pillText = Color(0xFF075E52),
    rowFlagBgSelected = Color(0xFFFFFFFF),
    segmentTrack = Color(0xFFE3EFEC),
    downloadBadgeBg = Color(0xFFDDF0EB),
    uploadBadgeBg = Color(0xFFFFE7DC),
    downloadLine = Color(0xFF0B7A6B),
    uploadLine = Color(0xFFC46A4A),
    scrim = Color(0x8C000000),
    shadow = Color(0x2E0B1F1B),
    errorSoftBg = Color(0xFFFDECEA),
    errorSoftBorder = Color(0xFFE8A49E),
    connecting = Color(0xFF9A5B3C), // 4.74:1 on paper
    connectingSoft = Color(0xFFFFE7DC),
    inkStrip = Color(0xFF0E1B18),
    onInkStrip = Color(0xFFF2F7F7),
    onInkStripMuted = Color(0xFFB9CFC9),
)

val LigvanDarkColors = LigvanColors(
    isDark = true,
    canvas = Color(0xFF0B100F),
    sheet = Color(0xFF121917),
    card = Color(0xFF121917),
    cardBorder = Color(0xFF2A3A36),
    accent = Color(0xFF2BD9B4),
    onAccent = Color(0xFF06231D),
    accentSoft = Color(0x1F2BD9B4),
    accentText = Color(0xFF2BD9B4),
    accentIcon = Color(0xFF2BD9B4),
    alert = Color(0xFFFF3333),
    onAlert = Color(0xFF101010),
    alertText = Color(0xFFFF8A7A),
    errorText = Color(0xFFFF8A7A),
    successIcon = Color(0xFF2BD9B4),
    statusDisconnected = Color(0xFF93A8A3),
    heroTextSecondary = Color(0xFFB9CFC9),
    textPrimary = Color(0xFFF2F7F7),
    textSecondary = Color(0xFFB9CFC9),
    textMuted = Color(0xFF93A8A3),
    navActivePill = Color(0xFF2BD9B4),
    statDownload = Color(0xFF121917),
    statUpload = Color(0xFF121917),
    heroOff = Color(0xFF0B100F),
    heroConnecting = Color(0xFF1A2422),
    heroOn = Color(0xFF121917),
    heroError = Color(0xFF1F0A0A),
    glassSurface = Color(0xA61A2422),
    glassBorder = Color(0xFF2A3A36),
    powerSurface = Color(0xFF1A2422),
    powerHaloNeutral = Color(0xFF2A3A36),
    powerHaloActive = Color(0x592BD9B4),
    powerHaloError = Color(0x59FF3333),
    flagBadgeBg = Color(0xFF1A2422),
    flagBadgeBorder = Color(0xFF2A3A36),
    chevronBg = Color(0xFFFFB59E),
    pillBg = Color(0x1F2BD9B4),
    pillText = Color(0xFF2BD9B4),
    rowFlagBgSelected = Color(0xFF1A2422),
    segmentTrack = Color(0xFF1A2422),
    downloadBadgeBg = Color(0x262BD9B4),
    uploadBadgeBg = Color(0x1F2BD9B4),
    downloadLine = Color(0xFF2BD9B4),
    uploadLine = Color(0xFFFFB59E),
    scrim = Color(0x8C000000),
    shadow = Color(0x66000000),
    errorSoftBg = Color(0x26FF3333),
    errorSoftBorder = Color(0x66FF3333),
    connecting = Color(0xFFFFB59E), // 9.05:1 on canvas
    connectingSoft = Color(0x26FFB59E),
    inkStrip = Color(0xFF1A2422),
    onInkStrip = Color(0xFFF2F7F7),
    onInkStripMuted = Color(0xFFB9CFC9),
)

val LocalLigvanColors = staticCompositionLocalOf { LigvanLightColors }

/**
 * HA-75: tokens carry the real, approved values and are actually
 * consumed; dead/conflicting tokens (old sectionSpacing 18,
 * badgeSize 40, sheetRadius 32, pressScale 0.95) are gone or
 * corrected to what the screen really uses.
 */
object LigvanTokens {
    val screenPadding = 20.dp
    val cardRadius = 24.dp // ticket card radius
    val ticketRadius = 26.dp
    val controlRadius = 16.dp
    val sheetRadius = 34.dp // the real curved-sheet radius
    val sheetTopRadius = 32.dp // modal sheet radius
    val badgeSize = 42.dp // HA-67: logo box = theme chip box
    val badgeRadius = 14.dp
    val navHorizontalMargin = 20.dp // HA-66: aligns with content padding
    val navBottomMargin = 16.dp
    val navHeight = 64.dp
    val navMaxWidth = 420.dp // HA-16
    val contentMaxWidth = 560.dp // HA-16
    const val pressScalePower = 0.94f
    const val pressScaleCard = 0.98f
}
