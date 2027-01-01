package ir.hojjat.aethervpn;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.PixelCopy;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Flat design system on the v2.27 Cybersecurity Platform
 * palette (brat green + alert red), light and dark.
 * Tokens live in {@link DesignTokens}; semantic status:
 * disconnected neutral, connecting brat-green ring/arc
 * with motion on a neutral surface, connected brat green,
 * error alert red. Vazirmatn everywhere, RTL/Bidi safe.
 * Palette lives in mutable statics reloaded by
 * {@link #initTheme}; toggling the theme recreates the
 * activity so every view is rebuilt with the new tokens.
 */
public final class Ui {
    // ---- M3 tokens (reloaded per theme) ----
    static int BG;              // background
    static int SURFACE;         // surface
    static int SURFACE_VARIANT; // surfaceVariant
    static int OUTLINE;         // outlineVariant
    static int TEXT;            // onSurface
    static int MUTED;           // onSurfaceVariant (text secondary)
    static int TEXT_MUTED;      // text muted
    static int PRIMARY;         // readable primary text/icon
    static int PRIMARY_CONTAINER;
    static int ON_PRIMARY_CONTAINER;
    static int TONAL;           // filled-tonal container
    static int ON_TONAL;
    static int PRIMARY_FILL;    // solid ice fill, both themes
    static int ON_PRIMARY;      // #0F172A on the primary fill
    static int ALERT;           // solid #FF3333 fill
    static int ALERT_TEXT;      // readable alert red text/icon

    // ---- semantic status colours (reloaded per theme) ----
    static int NEUTRAL;         // disconnected / neutral
    static int CONNECTING;      // connecting (brat green)
    static int SUCCESS;         // connected text/icon role
    static int ON_SOFT_GREEN;   // on soft-green container
    static int ERROR;           // readable error text/icon

    // ---- legacy names kept so untouched call sites follow the theme ----
    static int BG_TOP, BG_BOTTOM, CARD, CARD_STROKE, ACCENT, GREEN, GREEN_DEEP,
            GREEN_SOFT, DANGER, ROW_BG, ROW_SEL, ICON_BG, ICON_SEL;
    static final int ON_ACCENT = Color.parseColor("#FFFFFF");

    private static boolean dark;
    private static Typeface regular;
    private static Typeface bold;

    private Ui() {}

    // ------------------------------------------------------------ theme

    static boolean isDark(Context c) {
        SharedPreferences p = c.getSharedPreferences(
                AetherVpnService.PREFS, Context.MODE_PRIVATE);
        String mode = p.getString("ui_theme", "system");
        if ("dark".equals(mode)) return true;
        if ("light".equals(mode)) return false;
        int night = c.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK;
        return night == Configuration.UI_MODE_NIGHT_YES;
    }

    /** Load palette + edge-to-edge window. Call first in onCreate. */
    static void initTheme(Activity a) {
        I18n.init(a);
        dark = isDark(a);
        // v2.27 Cybersecurity Platform palette from DesignTokens.
        DesignTokens.Palette pal = DesignTokens.palette(dark);
        BG = pal.canvas;
        SURFACE = pal.surface;
        SURFACE_VARIANT = pal.surfaceVariant;
        OUTLINE = pal.border;
        TEXT = pal.text;
        MUTED = pal.textSecondary;
        TEXT_MUTED = pal.textMuted;
        PRIMARY = pal.accent;
        PRIMARY_CONTAINER = pal.accentContainer;
        ON_PRIMARY_CONTAINER = pal.onAccentContainer;
        TONAL = pal.tonal;
        ON_TONAL = pal.onTonal;
        PRIMARY_FILL = pal.accentLight;
        ON_PRIMARY = dark ? 0xFF06231D : DesignTokens.ON_BRAT;
        ALERT = pal.alert;
        ALERT_TEXT = pal.alertText;
        NEUTRAL = pal.textMuted;
        CONNECTING = pal.connecting;
        SUCCESS = pal.successText;
        ON_SOFT_GREEN = pal.onAccentContainer;
        ERROR = pal.errorText;
        BG_TOP = BG_BOTTOM = BG;
        CARD = SURFACE;
        CARD_STROKE = OUTLINE;
        ACCENT = PRIMARY;
        GREEN = SUCCESS;
        GREEN_DEEP = ON_SOFT_GREEN;
        GREEN_SOFT = PRIMARY_CONTAINER;
        DANGER = ERROR;
        ROW_BG = SURFACE;
        ROW_SEL = PRIMARY_CONTAINER;
        ICON_BG = SURFACE_VARIANT;
        ICON_SEL = PRIMARY_CONTAINER;
        applyWindow(a);
    }

    static boolean dark() { return dark; }

    /** Public i18n bridge for Compose surfaces. */
    public static String tr(String s) { return I18n.tr(s); }

    /** Status-bar height px, for hosted Views screens in the shell. */
    static int statusBarHeight(Activity a) {
        int id = a.getResources().getIdentifier(
                "status_bar_height", "dimen", "android");
        return id > 0 ? a.getResources().getDimensionPixelSize(id) : 0;
    }

    // ---- v2.29 animated theme transition (circular reveal) ----
    // Toggling recreates the activity (every Java view rebuilds
    // with the new palette), which used to jump abruptly. Now
    // the old frame is captured first (PixelCopy) and kept in
    // these statics across the recreate; AppShell draws it as
    // an overlay and clears an expanding circle from the theme
    // button, revealing the new theme underneath (~480ms).
    // Reduced Motion (animator scale 0) or a failed capture
    // falls back to the instant switch. Rapid double-taps are
    // coalesced by themeToggling; the overlay blocks touches
    // while it plays, so no stuck half-theme is possible.
    public static Bitmap revealBitmap;
    public static float revealCx = -1f;
    public static float revealCy = -1f;
    public static long revealAtMs;
    private static boolean themeToggling;

    /** Theme button centre in window px (set by Home/Settings). */
    public static void setThemeButtonCenter(float x, float y) {
        revealCx = x;
        revealCy = y;
    }

    public static void clearReveal() {
        if (revealBitmap != null && !revealBitmap.isRecycled()) {
            revealBitmap.recycle();
        }
        revealBitmap = null;
    }

    private static boolean reducedMotion(Context c) {
        try {
            return Settings.Global.getFloat(c.getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f;
        } catch (Throwable t) {
            return false;
        }
    }

    static void toggleTheme(final Activity a) {
        if (themeToggling) return;
        themeToggling = true;
        final Runnable flip = new Runnable() {
            @Override public void run() {
                SharedPreferences p = a.getSharedPreferences(
                        AetherVpnService.PREFS, Context.MODE_PRIVATE);
                p.edit().putString("ui_theme",
                        dark ? "light" : "dark").apply();
                themeToggling = false;
                a.recreate();
            }
        };
        View decor = a.getWindow() != null
                ? a.getWindow().getDecorView() : null;
        if (reducedMotion(a) || decor == null
                || decor.getWidth() <= 0 || decor.getHeight() <= 0
                || Build.VERSION.SDK_INT < 26) {
            clearReveal();
            flip.run();
            return;
        }
        try {
            final Bitmap bmp = Bitmap.createBitmap(decor.getWidth(),
                    decor.getHeight(), Bitmap.Config.ARGB_8888);
            PixelCopy.request(a.getWindow(), bmp,
                    new PixelCopy.OnPixelCopyFinishedListener() {
                        @Override public void onPixelCopyFinished(
                                int result) {
                            if (result == PixelCopy.SUCCESS) {
                                clearReveal();
                                revealBitmap = bmp;
                                if (revealCx < 0f) {
                                    revealCx = bmp.getWidth()
                                            - dp(a, 44);
                                    revealCy = dp(a, 64);
                                }
                                revealAtMs =
                                        System.currentTimeMillis();
                            } else if (!bmp.isRecycled()) {
                                bmp.recycle();
                            }
                            flip.run();
                        }
                    }, new Handler(Looper.getMainLooper()));
        } catch (Throwable t) {
            clearReveal();
            flip.run();
        }
    }

    /** Edge-to-edge with transparent bars; icon contrast follows theme. */
    private static void applyWindow(Activity a) {
        try {
            Window w = a.getWindow();
            // Window background = canvas, so nothing two-tone shows
            // behind/under the transparent status bar (purple arrow).
            w.setBackgroundDrawable(
                    new android.graphics.drawable.ColorDrawable(BG));
            w.setStatusBarColor(Color.TRANSPARENT);
            w.setNavigationBarColor(Color.TRANSPARENT);
            if (Build.VERSION.SDK_INT >= 30) {
                w.setDecorFitsSystemWindows(false);
                android.view.WindowInsetsController ctl = w.getInsetsController();
                if (ctl != null) {
                    int flags = android.view.WindowInsetsController
                            .APPEARANCE_LIGHT_STATUS_BARS
                            | android.view.WindowInsetsController
                                    .APPEARANCE_LIGHT_NAVIGATION_BARS;
                    ctl.setSystemBarsAppearance(dark ? 0 : flags, flags);
                }
            } else {
                int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
                if (!dark) {
                    flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                    if (Build.VERSION.SDK_INT >= 26) {
                        flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                    }
                }
                w.getDecorView().setSystemUiVisibility(flags);
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Edge-to-edge insets: root gets left/right/bottom (gesture bar,
     * cutout, IME); the top inset pads only {@code topTarget}'s own
     * top padding (base padding preserved), so backgrounds draw under
     * the status bar with no split while content stays clear of it.
     */
    static void applyInsets(final View root, final View topTarget) {
        final int baseTop = topTarget == null ? 0
                : topTarget.getPaddingTop();
        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                int top, bottom, left, right;
                if (Build.VERSION.SDK_INT >= 30) {
                    android.graphics.Insets bars = insets.getInsets(
                            WindowInsets.Type.systemBars()
                                    | WindowInsets.Type.displayCutout()
                                    | WindowInsets.Type.ime());
                    top = bars.top; bottom = bars.bottom;
                    left = bars.left; right = bars.right;
                } else {
                    top = insets.getSystemWindowInsetTop();
                    bottom = insets.getSystemWindowInsetBottom();
                    left = insets.getSystemWindowInsetLeft();
                    right = insets.getSystemWindowInsetRight();
                }
                if (topTarget == v) {
                    v.setPadding(left, baseTop + top, right, bottom);
                } else {
                    v.setPadding(left, 0, right, bottom);
                }
                if (topTarget != null && topTarget != v) {
                    topTarget.setPadding(topTarget.getPaddingLeft(),
                            baseTop + top, topTarget.getPaddingRight(),
                            topTarget.getPaddingBottom());
                }
                return insets;
            }
        });
        root.requestApplyInsets();
    }

    /** Insets with the root itself as top target (splash/verify). */
    static void applyInsets(final View root) {
        applyInsets(root, root);
    }

    // ------------------------------------------------------------ chrome

    /** Pinned M3 top app bar: title at start (right in RTL), actions end. */
    static LinearLayout topBar(Context a, String title, View... actions) {
        LinearLayout bar = new LinearLayout(a);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setLayoutDirection(I18n.dir());
        bar.setBackgroundColor(BG);
        pad(bar, a, DesignTokens.SCREEN_PADDING, 10,
                DesignTokens.SCREEN_PADDING, 6);
        TextView t = text(a, title, 24, TEXT, true);
        t.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        bar.addView(t, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        for (View action : actions) if (action != null) bar.addView(action);
        return bar;
    }

    /** Icon button in a flat outlined circle (theme toggle etc.). */
    static ImageView iconButton(final Activity a, int icon, int tint,
                                String desc, View.OnClickListener click) {
        ImageView iv = new ImageView(a);
        iv.setImageResource(icon);
        iv.setColorFilter(tint);
        iv.setBackground(rounded(SURFACE, OUTLINE, 999, a));
        pad(iv, a, 10, 10, 10, 10);
        iv.setContentDescription(I18n.tr(desc));
        iv.setLayoutParams(new LinearLayout.LayoutParams(dp(a, 40), dp(a, 40)));
        if (click != null) iv.setOnClickListener(click);
        SoftUi.pressScale(iv);
        return iv;
    }
    static ImageView themeToggle(final Activity a) {
        return iconButton(a, dark ? R.drawable.ic_sun : R.drawable.ic_moon,
                MUTED, dark ? "تم روشن" : "تم تاریک",
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        int[] loc = new int[2];
                        v.getLocationInWindow(loc);
                        setThemeButtonCenter(
                                loc[0] + v.getWidth() / 2f,
                                loc[1] + v.getHeight() / 2f);
                        toggleTheme(a);
                    }
                });
    }

    // ------------------------------------------------------------ font

    static Typeface font(Context c, boolean isBold) {
        try {
            if (isBold) {
                if (bold == null) bold = Typeface.createFromAsset(
                        c.getAssets(), "fonts/Vazirmatn-Bold.ttf");
                return bold;
            }
            if (regular == null) regular = Typeface.createFromAsset(
                    c.getAssets(), "fonts/Vazirmatn-Regular.ttf");
            return regular;
        } catch (Throwable t) {
            return isBold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT;
        }
    }

    static void fontTree(Context c, View root) {
        if (root instanceof TextView) {
            TextView t = (TextView) root;
            boolean b = t.getTypeface() != null && t.getTypeface().isBold();
            t.setTypeface(font(c, b));
        }
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) fontTree(c, g.getChildAt(i));
        }
    }

    /** Toast with Vazir text (system toasts ignore the app font). */
    static void toast(Context c, CharSequence msg, int duration) {
        TextView t = text(c, msg == null ? "" : msg.toString(), 14, Color.WHITE, false);
        t.setBackground(rounded(dark ? SURFACE_VARIANT : 0xFF0F172A, OUTLINE, 14, c));
        pad(t, c, 18, 10, 18, 10);
        center(t);
        Toast toast = new Toast(c);
        toast.setView(t);
        toast.setDuration(duration);
        toast.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL, 0, dp(c, 88));
        toast.show();
    }

    /** Apply Vazir to every text surface of a shown dialog. */
    static void fontDialog(Context c, android.app.Dialog d) {
        try {
            if (d != null && d.getWindow() != null) {
                fontTree(c, d.getWindow().getDecorView());
            }
        } catch (Throwable ignored) {}
    }

    /** Dialog surface + text colors follow the current theme. */
    static void styleDialog(Context c, android.app.Dialog d) {
        fontDialog(c, d);
        try {
            if (d == null || d.getWindow() == null) return;
            d.getWindow().setBackgroundDrawable(rounded(SURFACE, OUTLINE, 20, c));
            styleDialogTree(d.getWindow().getDecorView());
        } catch (Throwable ignored) {}
    }

    private static void styleDialogTree(View v) {
        if (v instanceof TextView && !(v instanceof Button)) {
            ((TextView) v).setTextColor(TEXT);
        }
        if (v instanceof Button) {
            ((Button) v).setTextColor(PRIMARY);
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) styleDialogTree(g.getChildAt(i));
        }
    }

    // ------------------------------------------------------------ shapes

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    static Drawable screenBg() {
        return new SolidShapeDrawable(BG, 0, 0f, false, null);
    }

    /** Flat outlined card: surface, 1dp border, card radius. */
    static Drawable cardBg(Context c) {
        return rounded(SURFACE, OUTLINE, DesignTokens.RADIUS_CARD, c);
    }

    /**
     * v2.48 selected surface: flat brat-soft solid (the old
     * frosted gradient is gone — flat, cheap, readable).
     * Name kept so call sites stay untouched.
     */
    static Drawable frostedRounded(boolean highlighted,
                                   float radiusDp, Context c) {
        int fill = highlighted ? PRIMARY_CONTAINER : SURFACE;
        return rounded(fill, highlighted ? PRIMARY : OUTLINE,
                radiusDp, c);
    }

    /** Ticket card: generous corners, one cut corner. */
    static Drawable ticketRounded(int fill, int stroke, Context c) {
        float r = dp(c, 24);
        float cut = dp(c, 9);
        boolean rtl = I18n.dir() == View.LAYOUT_DIRECTION_RTL;
        // radii order: TL, TR, BR, BL (pairs)
        float[] radii = rtl
                ? new float[]{r, r, r, r, r, r, cut, cut}
                : new float[]{r, r, r, r, cut, cut, r, r};
        return new SolidShapeDrawable(fill, stroke, 0f, false, radii);
    }

    static Drawable rounded(int fill, int stroke, float radiusDp,
                            Context c) {
        return new SolidShapeDrawable(fill, stroke, dp(c, radiusDp),
                false, null);
    }

    /** Sheet background: only the top corners rounded. */
    static Drawable topRounded(int fill, int stroke, float radiusDp,
                               Context c) {
        float r = dp(c, radiusDp);
        return new SolidShapeDrawable(fill, stroke, 0f, false,
                new float[]{r, r, r, r, 0f, 0f, 0f, 0f});
    }

    static Drawable oval(int fill, int stroke, Context c) {
        return new SolidShapeDrawable(fill, stroke, 0f, true, null);
    }

    /**
     * One flat solid shape (rounded rect or oval) with an
     * optional 1dp solid stroke. This is the only shape
     * drawable the Views UI uses: every fill is a single
     * solid colour, translucent where the token says so.
     */
    static final class SolidShapeDrawable extends Drawable {
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint strokePaint =
                new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final float radius;
        private final boolean oval;
        private final float[] radii;
        private final android.graphics.Path path =
                new android.graphics.Path();
        private int alpha = 255;

        SolidShapeDrawable(int fill, int stroke, float radiusPx,
                           boolean oval, float[] radii) {
            fillPaint.setStyle(Paint.Style.FILL);
            fillPaint.setColor(fill);
            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeWidth(1f);
            strokePaint.setColor(stroke);
            this.radius = radiusPx;
            this.oval = oval;
            this.radii = radii;
            if (stroke == 0) strokePaint.setAlpha(0);
        }

        void setStrokeWidthPx(float w) {
            strokePaint.setStrokeWidth(w);
        }

        @Override public void draw(Canvas canvas) {
            Rect b = getBounds();
            float inset = strokePaint.getAlpha() == 0
                    ? 0f : strokePaint.getStrokeWidth() / 2f;
            rect.set(b.left + inset, b.top + inset,
                    b.right - inset, b.bottom - inset);
            int fa = fillPaint.getAlpha();
            int sa = strokePaint.getAlpha();
            fillPaint.setAlpha(fa * alpha / 255);
            strokePaint.setAlpha(sa * alpha / 255);
            if (oval) {
                canvas.drawOval(rect, fillPaint);
                if (sa != 0) canvas.drawOval(rect, strokePaint);
            } else if (radii != null) {
                path.reset();
                path.addRoundRect(rect, radii,
                        android.graphics.Path.Direction.CW);
                canvas.drawPath(path, fillPaint);
                if (sa != 0) canvas.drawPath(path, strokePaint);
            } else {
                float r = Math.min(radius,
                        Math.min(rect.width(), rect.height()) / 2f);
                canvas.drawRoundRect(rect, r, r, fillPaint);
                if (sa != 0) {
                    canvas.drawRoundRect(rect, r, r, strokePaint);
                }
            }
            fillPaint.setAlpha(fa);
            strokePaint.setAlpha(sa);
        }

        @Override public void setAlpha(int a) {
            alpha = a;
            invalidateSelf();
        }

        @Override public void setColorFilter(
                android.graphics.ColorFilter cf) {
            fillPaint.setColorFilter(cf);
            strokePaint.setColorFilter(cf);
            invalidateSelf();
        }

        @Override public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    static View divider(Context c) {
        View v = new View(c);
        v.setBackgroundColor(OUTLINE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(c, 1)));
        lp.setMarginStart(dp(c, 66));
        v.setLayoutParams(lp);
        return v;
    }

    // ------------------------------------------------------------ text

    /**
     * RTL-first text: layout direction RTL, alignment at view start
     * (right in RTL) so English titles (MASQUE, WireGuard, Proton…)
     * align with Persian text instead of sticking to the left.
     */
    static TextView text(Context c, String s, float sp, int color, boolean isBold) {
        TextView t = new TextView(c);
        t.setText(I18n.tr(s));
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setTypeface(font(c, isBold));
        t.setLayoutDirection(I18n.dir());
        t.setTextDirection(I18n.textDir());
        t.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);
        t.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        t.setIncludeFontPadding(false);
        return t;
    }

    /** Truly center a text (textAlignment overrides gravity otherwise). */
    static void center(TextView t) {
        t.setGravity(Gravity.CENTER);
        t.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);
    }

    /** Bidi-isolate an LTR fragment inside Persian text. */
    static String iso(String s) {
        return I18n.english() ? s : "\u2066" + s + "\u2069";
    }

    static void pad(View v, Context c, int l, int t, int r, int b) {
        v.setPadding(dp(c, l), dp(c, t), dp(c, r), dp(c, b));
    }

    static String faNum(long n) {
        return faDigits(String.valueOf(n));
    }

    static String faDigits(String s) {
        if (s == null) return "";
        if (I18n.english()) return I18n.latinDigits(s);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            sb.append(ch >= '0' && ch <= '9' ? (char) ('۰' + (ch - '0')) : ch);
        }
        return sb.toString();
    }

    static void enterStaggered(View[] views, int startDelayMs) {
        for (int i = 0; i < views.length; i++) {
            View v = views[i];
            if (v == null) continue;
            v.setAlpha(0f);
            v.setTranslationY(18f);
            v.animate().alpha(1f).translationY(0f)
                    .setStartDelay(startDelayMs + i * 45L)
                    .setDuration(DesignTokens.ANIM_MS)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator())
                    .start();
        }
    }
}
