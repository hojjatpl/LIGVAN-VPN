package ir.hojjat.aethervpn.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object LigvanTheme {
    val colors: LigvanColors
        @Composable @ReadOnlyComposable get() = LocalLigvanColors.current
}

/**
 * Vazirmatn everywhere (same embedded font as the Views UI).
 *
 * HA-70: only Regular and Bold files ship (the variable-font
 * subset available locally lacks ~200 glyphs of the full font, so
 * deriving Medium/SemiBold from it would mix fallback glyphs into
 * exactly the headings). Per the audit's second option, code
 * weights now tell the truth: what rendered as SemiBold (the Bold
 * file) is called Bold, what rendered as Medium (resolved to
 * Regular) is called Normal. Zero visual change, no fake weights.
 */
val VazirmatnFamily = FontFamily(
    Font(ir.hojjat.aethervpn.R.font.vazirmatn_regular, FontWeight.Normal),
    Font(ir.hojjat.aethervpn.R.font.vazirmatn_bold, FontWeight.Bold),
)

/**
 * Vazirmatn is the only UI font (Hojjat, 2027-01-01): Latin
 * labels and numbers included. The v2.39 Space Grotesk/Inter
 * display families are gone; letter-spacing still applies to
 * known-Latin strings only, never to joining Persian.
 */

/** Tabular numerals for timers and live speeds. */
val tabularStyle = TextStyle(
    fontFamily = VazirmatnFamily,
    fontFeatureSettings = "tnum",
)

/**
 * HA-71/HA-72: Home text roles live in the theme typography with
 * explicit lineHeight (~1.5x, close to Vazirmatn's natural 1.5625
 * metrics so approved spacing does not jump), and Home consumes
 * these roles instead of hardcoding sizes per call site.
 *
 * Role map (sizes are the approved ones):
 *  titleLarge 22 Bold   — status title
 *  titleMedium 18 Bold  — sheet title
 *  titleSmall 16 Bold   — wordmark, location title
 *  bodyLarge 15 Bold    — sheet row name (was 14.5, on-scale now)
 *  bodyMedium 14        — sheet action
 *  bodySmall 13         — helper, location sub, speed label/unit
 *  labelLarge 14 Bold   — segment option
 *  labelMedium 12       — tagline, provider label, row sub
 *  labelSmall 11 Bold   — pill
 */
private fun ligvanTypography(): Typography {
    fun style(
        size: Float,
        weight: FontWeight = FontWeight.Normal,
        tabular: Boolean = false,
    ) = TextStyle(
        fontFamily = VazirmatnFamily,
        fontWeight = weight,
        fontSize = size.sp,
        lineHeight = (size * 1.5f).sp,
        fontFeatureSettings = if (tabular) "tnum" else null,
    )
    return Typography(
        displaySmall = style(36f, FontWeight.Bold),
        headlineMedium = style(28f, FontWeight.Bold),
        headlineSmall = style(24f, FontWeight.Bold),
        titleLarge = style(22f, FontWeight.Bold),
        titleMedium = style(18f, FontWeight.Bold),
        titleSmall = style(16f, FontWeight.Bold),
        bodyLarge = style(15f, FontWeight.Bold),
        bodyMedium = style(14f),
        bodySmall = style(13f, tabular = true),
        labelLarge = style(14f, FontWeight.Bold),
        labelMedium = style(12f),
        labelSmall = style(11f, FontWeight.Bold),
    )
}

/** Named styles that do not fit a Material slot (HA-72). */
object LigvanType {
    // Dock label keeps its approved 13.5sp as a named token rather
    // than a magic number; the measurer and the text share it.
    val dockLabel = TextStyle(
        fontFamily = VazirmatnFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 13.5.sp,
        lineHeight = 18.sp,
    )
    val dockLabelSmall = TextStyle(
        fontFamily = VazirmatnFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 10.5.sp,
        lineHeight = 14.sp,
    )
    val sheetSubtitle = TextStyle(
        fontFamily = VazirmatnFamily,
        fontSize = 13.sp,
        lineHeight = 19.5.sp,
    )
    /** Live speed/volume number in Vazirmatn; size steps down
     *  for long values (HA-34). */
    fun speedNumber(sizeSp: Float) = TextStyle(
        fontFamily = VazirmatnFamily,
        fontWeight = FontWeight.Bold,
        fontSize = sizeSp.sp,
        lineHeight = (sizeSp * 1.25f).sp,
        fontFeatureSettings = "tnum",
    )
}

@Composable
fun LigvanTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val colors = if (darkTheme) LigvanDarkColors else LigvanLightColors
    val scheme = if (darkTheme) {
        darkColorScheme(
            primary = colors.accent,
            onPrimary = colors.onAccent,
            primaryContainer = colors.accentSoft,
            onPrimaryContainer = colors.accentText,
            secondary = colors.sheet,
            onSecondary = colors.textPrimary,
            tertiary = colors.alert,
            onTertiary = colors.onAlert,
            error = colors.errorText,
            onError = colors.onAlert,
            errorContainer = colors.errorSoftBg,
            onErrorContainer = colors.errorText,
            background = colors.canvas,
            surface = colors.card,
            surfaceVariant = colors.segmentTrack,
            onBackground = colors.textPrimary,
            onSurface = colors.textPrimary,
            onSurfaceVariant = colors.textSecondary,
            outline = colors.cardBorder,
            outlineVariant = colors.cardBorder,
        )
    } else {
        lightColorScheme(
            primary = colors.accent,
            onPrimary = colors.onAccent,
            primaryContainer = colors.accentSoft,
            onPrimaryContainer = colors.accentText,
            secondary = colors.sheet,
            onSecondary = colors.textPrimary,
            tertiary = colors.alert,
            onTertiary = colors.onAlert,
            error = colors.errorText,
            onError = androidx.compose.ui.graphics.Color.White,
            errorContainer = colors.errorSoftBg,
            onErrorContainer = colors.errorText,
            background = colors.canvas,
            surface = colors.card,
            surfaceVariant = colors.segmentTrack,
            onBackground = colors.textPrimary,
            onSurface = colors.textPrimary,
            onSurfaceVariant = colors.textSecondary,
            outline = colors.cardBorder,
            outlineVariant = colors.cardBorder,
        )
    }
    // HA-11: Reduced Motion is provided at the theme root so the
    // shell, dock and Home all read the same value.
    CompositionLocalProvider(
        LocalLigvanColors provides colors,
        LocalReducedMotion provides rememberReducedMotion(),
    ) {
        MaterialTheme(colorScheme = scheme, typography = ligvanTypography(), content = content)
    }
}

/**
 * Edge-to-edge inset preparation for Phase 2: backgrounds draw
 * behind the status bar, while foreground content applies these paddings.
 */
@Composable
fun statusBarsPaddingValues(): PaddingValues =
    WindowInsets.statusBars.asPaddingValues()

@Composable
fun navigationBarsPaddingValues(): PaddingValues =
    WindowInsets.navigationBars.asPaddingValues()

@Composable
fun Modifier.ligvanStatusBarsPadding(): Modifier =
    this.padding(statusBarsPaddingValues())

@Composable
fun Modifier.ligvanNavigationBarsPadding(): Modifier =
    this.padding(navigationBarsPaddingValues())
