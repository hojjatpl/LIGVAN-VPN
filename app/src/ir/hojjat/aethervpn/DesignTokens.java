package ir.hojjat.aethervpn;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.Drawable;

/**
 * Emerald-teal + apricot palette (Hojjat-approved 2027-01-01),
 * mirror of ui/theme/DesignTokens.kt: icy white light, soft
 * near-black dark, emerald primary, apricot secondary,
 * red only for error.
 */
final class DesignTokens {
    private DesignTokens() {}

    // ---- geometry / spacing (dp) ----
    static final float RADIUS_CARD = 24f;
    static final float RADIUS_SHEET_TOP = 32f;
    static final float RADIUS_PILL = 999f;
    static final float RADIUS_CONTROL = 16f;
    static final int SCREEN_PADDING = 20;
    static final int SECTION_SPACING = 18;
    static final int CARD_PADDING = 18;

    // ---- floating pill navigation dock ----
    static final int NAV_MARGIN_H = 22;
    static final int NAV_MARGIN_BOTTOM = 16;
    static final int NAV_DOCK_HEIGHT = 64;
    static final int NAV_DOCK_PADDING = 6;

    /** Active nav pill: solid emerald in both themes. */
    static int navActiveBg(boolean dark) {
        return BRAT;
    }

    /** Active nav icon/label: white on emerald. */
    static int navActiveFg(boolean dark) {
        return ON_BRAT;
    }

    // ---- animation ----
    static final int ANIM_MS = 300;
    static final int ANIM_FAST_MS = 250;
    static final float PRESS_SCALE = 0.95f;

    // ---- shadow ----
    static final int SHADOW_COLOR = 0x2E121407;
    static final float SHADOW_BLUR_DP = 20f;
    static final float SHADOW_OFFSET_Y_DP = 6f;

    // ---- fixed palette colours (both themes) ----
    static final int BRAT = Color.parseColor("#0B7A6B"); // emerald primary (legacy name)
    static final int EMERALD_BRIGHT = Color.parseColor("#2BD9B4");
    static final int APRICOT = Color.parseColor("#FFB59E");
    static final int AMBER = Color.parseColor("#FFB59E");
    static final int AMBER_TEXT_LIGHT = Color.parseColor("#9A5B3C");
    static final int INK_STRIP = Color.parseColor("#0E1B18");
    static final int ON_INK_STRIP = Color.parseColor("#F2F7F7");
    static final int ON_INK_STRIP_MUTED = Color.parseColor("#B9CFC9");
    static final int ON_BRAT = Color.parseColor("#0B100F");
    static final int ALERT = Color.parseColor("#FF3333");
    static final int ON_ALERT = Color.parseColor("#000000");
    static final int DESTRUCTIVE = Color.parseColor("#EF4444");
    static final int BRAT_SOFT_LIGHT = Color.parseColor("#DDF0EB");
    static final int ALERT_SOFT_LIGHT = Color.parseColor("#FDECEA");
    static final int NEUTRAL_SOFT_LIGHT = Color.parseColor("#E3EFEC");
    static final int BORDER_LIGHT = Color.parseColor("#C9DDD9");

    /** Flat badge tints for settings icon badges (light). */
    static final int[] BADGE_TINTS_LIGHT = {
            BRAT_SOFT_LIGHT,
            ALERT_SOFT_LIGHT,
            Color.parseColor("#FFE7DC"),
            BRAT_SOFT_LIGHT,
    };
    static final int[] BADGE_ICONS_LIGHT = {
            Color.parseColor("#075E52"),
            Color.parseColor("#C81E1E"),
            AMBER_TEXT_LIGHT,
            Color.parseColor("#075E52"),
    };
    static final int[] BADGE_TINTS_DARK = {
            0x1F2BD9B4,
            0x26FF3333,
            0x26FFB59E,
            0x1F2BD9B4,
    };
    static final int[] BADGE_ICONS_DARK = {
            BRAT,
            ALERT,
            AMBER,
            BRAT,
    };

    static int badgeTint(boolean dark, int index) {
        int[] t = dark ? BADGE_TINTS_DARK : BADGE_TINTS_LIGHT;
        return t[Math.abs(index) % t.length];
    }

    static int badgeIcon(boolean dark, int index) {
        int[] t = dark ? BADGE_ICONS_DARK : BADGE_ICONS_LIGHT;
        return t[Math.abs(index) % t.length];
    }

    // ---- palettes ----

    static final class Palette {
        final int canvas, surface, surfaceVariant, border;
        final int text, textSecondary, textMuted;
        final int accent, accentLight, accentContainer, onAccentContainer;
        final int tonal, onTonal;
        final int alert, alertText, errorText, successText, connecting;

        Palette(int canvas, int surface, int surfaceVariant, int border,
                int text, int textSecondary, int textMuted,
                int accent, int accentLight, int accentContainer,
                int onAccentContainer, int tonal, int onTonal,
                int alert, int alertText, int errorText,
                int successText, int connecting) {
            this.canvas = canvas;
            this.surface = surface;
            this.surfaceVariant = surfaceVariant;
            this.border = border;
            this.text = text;
            this.textSecondary = textSecondary;
            this.textMuted = textMuted;
            this.accent = accent;
            this.accentLight = accentLight;
            this.accentContainer = accentContainer;
            this.onAccentContainer = onAccentContainer;
            this.tonal = tonal;
            this.onTonal = onTonal;
            this.alert = alert;
            this.alertText = alertText;
            this.errorText = errorText;
            this.successText = successText;
            this.connecting = connecting;
        }
    }

    static Palette light() {
        return new Palette(
                Color.parseColor("#F2F7F7"),
                Color.parseColor("#FFFFFF"),
                Color.parseColor("#E3EFEC"),
                BORDER_LIGHT,
                Color.parseColor("#10201D"),
                Color.parseColor("#38514D"),
                Color.parseColor("#5F7370"),
                Color.parseColor("#075E52"), BRAT,
                BRAT_SOFT_LIGHT,
                Color.parseColor("#075E52"),
                BRAT_SOFT_LIGHT, Color.parseColor("#075E52"),
                ALERT, Color.parseColor("#C81E1E"),
                Color.parseColor("#B42318"),
                Color.parseColor("#0B7A6B"),
                AMBER_TEXT_LIGHT);
    }

    static Palette dark() {
        return new Palette(
                Color.parseColor("#0B100F"),
                Color.parseColor("#121917"),
                Color.parseColor("#1A2422"),
                Color.parseColor("#2A3A36"),
                Color.parseColor("#F2F7F7"),
                Color.parseColor("#B9CFC9"),
                Color.parseColor("#93A8A3"),
                Color.parseColor("#2BD9B4"),
                Color.parseColor("#2BD9B4"),
                0x1F2BD9B4,
                Color.parseColor("#2BD9B4"),
                Color.parseColor("#1A2422"),
                Color.parseColor("#F2F7F7"),
                ALERT, ALERT, DESTRUCTIVE,
                Color.parseColor("#2BD9B4"), AMBER);
    }

    static Palette palette(boolean dark) {
        return dark ? dark() : light();
    }

    /**
     * Flat stat card: solid soft tint (emerald family for
     * download, apricot family for upload), one solid border.
     */
    static Drawable statCard(Context c, boolean dark, boolean warm) {
        return statCard(c, dark, warm, RADIUS_CARD);
    }

    static Drawable statCard(Context c, boolean dark, boolean warm,
                             float radiusDp) {
        Palette p = palette(dark);
        int fill = dark
                ? (warm ? Color.parseColor("#1A2422")
                        : Color.parseColor("#0E1B18"))
                : (warm ? Color.parseColor("#FFE7DC") : BRAT_SOFT_LIGHT);
        return Ui.rounded(fill, p.border, radiusDp, c);
    }

    /** Soft diffused card shadow via elevation-friendly outline color. */
    static int shadowColor(boolean dark) {
        return dark ? 0x40000000 : SHADOW_COLOR;
    }

    /**
     * Polish: Android elevation shadows render as a
     * hard grey band under cards on this device, whatever the outline
     * shadow color alpha. Cards/sheets/search/chips therefore sit flat
     * (elevation 0) and get their separation from the 1dp border +
     * flat tint. Only truly floating
     * elements (nav dock) keep a small elevation with a very light
     * shadow color, so there is no dark offset edge anywhere.
     */
    static void softShadow(android.view.View v, boolean dark,
                           boolean floating) {
        if (!floating) {
            v.setElevation(0f);
            return;
        }
        v.setElevation(Ui.dp(v.getContext(), 5));
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            int c = dark ? 0x33000000 : 0x14121407;
            v.setOutlineSpotShadowColor(c);
            v.setOutlineAmbientShadowColor(c);
        }
    }
}
