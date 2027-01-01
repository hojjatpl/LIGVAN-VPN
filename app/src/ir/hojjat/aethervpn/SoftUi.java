package ir.hojjat.aethervpn;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.animation.DecelerateInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.Switch;
import android.widget.TextView;

/**
 * Reusable flat primitives built only from native Views
 * (LinearLayout / FrameLayout / EditText / Dialog) styled with
 * the Cybersecurity Platform tokens in {@link DesignTokens};
 * no fragile custom widgets, no behaviour changes.
 */
final class SoftUi {
    private SoftUi() {}

    // ------------------------------------------------------------ motion

    /** Tactile press-scale 0.95 with a soft spring back. */
    static void pressScale(final View v) {
        v.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View view, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        view.animate().scaleX(DesignTokens.PRESS_SCALE)
                                .scaleY(DesignTokens.PRESS_SCALE)
                                .setDuration(DesignTokens.ANIM_FAST_MS)
                                .setInterpolator(new DecelerateInterpolator())
                                .start();
                        break;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        view.animate().scaleX(1f).scaleY(1f)
                                .setDuration(DesignTokens.ANIM_MS)
                                .setInterpolator(new DecelerateInterpolator())
                                .start();
                        break;
                    default:
                        break;
                }
                return false; // never consume: clicks/ripples still fire
            }
        });
    }

    /** Tabular numerals for timers and live speeds (no digit jitter). */
    static void tabular(TextView t) {
        try {
            t.setFontFeatureSettings("tnum");
        } catch (Throwable ignored) {}
    }

    // ------------------------------------------------------------ cards

    /**
     * SoftCard: white/elevated surface, 1dp border, 23dp radius,
     * ultra-soft diffused shadow (elevation + token shadow color).
     */
    static LinearLayout softCard(Context c) {
        LinearLayout card = new LinearLayout(c);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setLayoutDirection(I18n.dir());
        card.setBackground(Ui.ticketRounded(Ui.SURFACE, Ui.OUTLINE, c));
        DesignTokens.softShadow(card, Ui.dark(), false);
        Ui.pad(card, c, DesignTokens.CARD_PADDING, DesignTokens.CARD_PADDING,
                DesignTokens.CARD_PADDING, DesignTokens.CARD_PADDING);
        return card;
    }

    /**
     * Stat card with a flat solid tint (brat family =
     * download, alert family = upload), icon, muted label and
     * bold tabular value. The value TextView is tagged
     * "value" for live updates.
     */
    static LinearLayout statCard(Context c, int icon, String label,
                                     boolean warm) {
        LinearLayout card = new LinearLayout(c);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setLayoutDirection(I18n.dir());
        card.setBackground(DesignTokens.statCard(c, Ui.dark(), warm));
        DesignTokens.softShadow(card, Ui.dark(), false);
        Ui.pad(card, c, 18, 18, 18, 20);
        card.setMinimumHeight(Ui.dp(c, 118));

        ImageView iv = new ImageView(c);
        iv.setImageResource(icon);
        iv.setColorFilter(warm ? Ui.ALERT_TEXT : Ui.PRIMARY);
        card.addView(iv, new LinearLayout.LayoutParams(
                Ui.dp(c, 24), Ui.dp(c, 24)));

        TextView lab = Ui.text(c, label, 12.5f, Ui.MUTED, false);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        llp.topMargin = Ui.dp(c, 10);
        card.addView(lab, llp);

        // Concept stat tiles: large semibold tabular value with
        // breathing room; auto-size down only if a long speed string
        // would overflow the half-width card.
        TextView value = Ui.text(c, "—", 23, Ui.TEXT, true);
        tabular(value);
        value.setSingleLine(true);
        value.setAutoSizeTextTypeUniformWithConfiguration(
                16, 23, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
        value.setTag("value");
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        vlp.topMargin = Ui.dp(c, 6);
        card.addView(value, vlp);
        return card;
    }

    static TextView statValue(LinearLayout card) {
        View v = card.findViewWithTag("value");
        return v instanceof TextView ? (TextView) v : null;
    }

    // ------------------------------------------------------------ notice

    /**
     * InlineNoticeBanner: ONE shared flat warning style for
     * the "disconnect first" notice on Locations and Settings —
     * solid soft alert tint, solid border, 16dp radius,
     * Phosphor info icon, identical padding everywhere.
     */
    static LinearLayout inlineNoticeBanner(Context c, String message) {
        LinearLayout banner = new LinearLayout(c);
        banner.setOrientation(LinearLayout.HORIZONTAL);
        banner.setGravity(Gravity.CENTER_VERTICAL);
        banner.setLayoutDirection(I18n.dir());
        banner.setBackground(Ui.rounded(
                Ui.dark() ? 0x26FF3333 : DesignTokens.ALERT_SOFT_LIGHT,
                Ui.dark() ? 0x66FF3333
                        : Color.parseColor("#E8A49E"), 18, c));
        Ui.pad(banner, c, 14, 12, 14, 12);
        ImageView icon = new ImageView(c);
        icon.setImageResource(R.drawable.ic_info);
        icon.setColorFilter(Ui.ERROR);
        icon.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        banner.addView(icon, new LinearLayout.LayoutParams(
                Ui.dp(c, 20), Ui.dp(c, 20)));
        TextView t = Ui.text(c, message, 13, Ui.ERROR, false);
        t.setLineSpacing(0, 1.35f);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginStart(Ui.dp(c, 10));
        banner.addView(t, tlp);
        return banner;
    }

    // ------------------------------------------------------------ badge

    /**
     * Icon badge: 40dp flat squircle with a Phosphor icon in
     * the matching palette tint (brat/alert/neutral cycle).
     */
    static FrameLayout iconBadge(Context c, int icon, int index) {
        FrameLayout badge = new FrameLayout(c);
        badge.setBackground(Ui.rounded(
                DesignTokens.badgeTint(Ui.dark(), index), 0, 14, c));
        ImageView iv = new ImageView(c);
        iv.setImageResource(icon);
        iv.setColorFilter(DesignTokens.badgeIcon(Ui.dark(), index));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                Ui.dp(c, 22), Ui.dp(c, 22));
        lp.gravity = Gravity.CENTER;
        badge.addView(iv, lp);
        badge.setLayoutParams(new LinearLayout.LayoutParams(
                Ui.dp(c, 40), Ui.dp(c, 40)));
        return badge;
    }

    /** Badge for an official brand logo: same badge, but the
     *  logo keeps its own colours (no colour filter). */
    static FrameLayout brandIconBadge(Context c, int icon, int index) {
        FrameLayout badge = new FrameLayout(c);
        badge.setBackground(Ui.rounded(
                DesignTokens.badgeTint(Ui.dark(), index), 0, 14, c));
        ImageView iv = new ImageView(c);
        iv.setImageResource(icon);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                Ui.dp(c, 24), Ui.dp(c, 24));
        lp.gravity = Gravity.CENTER;
        badge.addView(iv, lp);
        badge.setLayoutParams(new LinearLayout.LayoutParams(
                Ui.dp(c, 40), Ui.dp(c, 40)));
        return badge;
    }

    // ------------------------------------------------------------ buttons

    /** PillButton: full-pill primary/tonal button with press-scale. */
    static TextView pillButton(Context c, String label, boolean primary,
                               View.OnClickListener click) {
        // Primary is the solid brat fill with on-primary
        // text in both themes (13.08:1).
        int fg = primary ? Ui.ON_PRIMARY : Ui.ON_TONAL;
        int bg = primary ? Ui.PRIMARY_FILL : Ui.TONAL;
        TextView b = Ui.text(c, label, 15, fg, true);
        Ui.center(b);
        // Ticket button: squircle, not a pill.
        b.setBackground(Ui.rounded(bg, 0, 16, c));
        Ui.pad(b, c, 22, 14, 22, 14);
        b.setMinimumHeight(Ui.dp(c, 52));
        b.setClickable(true);
        b.setFocusable(true);
        if (click != null) b.setOnClickListener(click);
        pressScale(b);
        return b;
    }

    // ------------------------------------------------------------ segmented

    interface SegmentListener {
        void onSegment(int index);
    }

    /**
     * SegmentedPillControl: unified sliding segmented pill. Native
     * LinearLayout track; the selected segment gets the flat pill and
     * animates in with a soft scale. Selection state is visual only —
     * the listener owns any behavior.
     */
    static LinearLayout segmentedPillControl(final Context c, String[] labels,
                                             int selected,
                                             final SegmentListener listener) {
        final LinearLayout track = new LinearLayout(c);
        track.setOrientation(LinearLayout.HORIZONTAL);
        track.setLayoutDirection(I18n.dir());
        track.setBackground(Ui.rounded(Ui.SURFACE_VARIANT, Ui.OUTLINE,
                18, c));
        Ui.pad(track, c, 4, 4, 4, 4);
        final int[] current = {selected};
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            final TextView seg = Ui.text(c, labels[i], 14,
                    i == selected ? DesignTokens.ON_BRAT : Ui.MUTED,
                    i == selected);
            Ui.center(seg);
            Ui.pad(seg, c, 14, 9, 14, 9);
            if (i == selected) {
                seg.setBackground(Ui.rounded(DesignTokens.BRAT, 0, 14, c));
                seg.setTextColor(DesignTokens.ON_BRAT);
            }
            seg.setClickable(true);
            seg.setFocusable(true);
            seg.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (current[0] == idx) return;
                    current[0] = idx;
                    for (int j = 0; j < track.getChildCount(); j++) {
                        TextView s = (TextView) track.getChildAt(j);
                        boolean sel = j == idx;
                        s.setBackground(sel
                                ? Ui.rounded(DesignTokens.BRAT, 0, 14, c)
                                : null);
                        s.setTextColor(sel
                                ? DesignTokens.ON_BRAT : Ui.MUTED);
                        s.setTypeface(Ui.font(c, sel));
                        if (sel) {
                            s.setScaleX(0.94f);
                            s.setScaleY(0.94f);
                            s.animate().scaleX(1f).scaleY(1f)
                                    .setDuration(DesignTokens.ANIM_MS)
                                    .setInterpolator(
                                            new DecelerateInterpolator())
                                    .start();
                        }
                    }
                    if (listener != null) listener.onSegment(idx);
                }
            });
            track.addView(seg, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        }
        return track;
    }

    // ---------------------------------------------------- switch/progress

    /** Pill switch: brat track when on, muted track when
     *  off (native Switch, tinted only — behavior intact). */
    static void stylePillSwitch(Switch sw) {
        // Colour alone carries the state (Hojjat: no On/Off
        // words): opaque emerald track when on; white/grey
        // track when off. Thumb white on emerald (light) /
        // ink on bright emerald (dark); off thumb grey on
        // the pale track (light) / light grey on the grey
        // track (dark), so the knob stays visible.
        sw.setThumbTintList(new android.content.res.ColorStateList(
                new int[][]{{android.R.attr.state_checked}, {}},
                new int[]{Ui.dark()
                        ? Color.parseColor("#06231D") : Color.WHITE,
                        Ui.dark() ? Color.parseColor("#C7D2CE")
                                : Color.parseColor("#5F7370")}));
        sw.setTrackTintList(new android.content.res.ColorStateList(
                new int[][]{{android.R.attr.state_checked}, {}},
                new int[]{Ui.dark()
                        ? Color.parseColor("#2BD9B4")
                        : Color.parseColor("#0B7A6B"),
                        Ui.dark() ? Color.parseColor("#3A4541")
                                : Color.parseColor("#E3E8E6")}));
        sw.setShowText(false);
        sw.setSwitchMinWidth(Ui.dp(sw.getContext(), 52));
    }

    /** Smooth rounded progress: flat fill on a muted track. */
    static void softProgress(ProgressBar bar, int fill) {
        bar.setProgressTintList(
                android.content.res.ColorStateList.valueOf(fill));
        bar.setIndeterminateTintList(
                android.content.res.ColorStateList.valueOf(fill));
        bar.setProgressBackgroundTintList(
                android.content.res.ColorStateList.valueOf(
                        Ui.SURFACE_VARIANT));
    }

    // ------------------------------------------------------------ fields

    /**
     * SoftTextField: native EditText with soft rounded surface, 1dp
     * border and Vazirmatn; focus ring swaps the border to brat.
     */
    static EditText softTextField(final Context c, String hint,
                                  boolean password) {
        final EditText et = new EditText(c);
        et.setHint(I18n.tr(hint));
        et.setHintTextColor(Ui.TEXT_MUTED);
        et.setTextColor(Ui.TEXT);
        et.setTextSize(15);
        et.setTypeface(Ui.font(c, false));
        et.setLayoutDirection(I18n.dir());
        et.setTextDirection(I18n.textDir());
        et.setSingleLine(true);
        if (password) {
            et.setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        et.setBackground(Ui.rounded(Ui.SURFACE, Ui.OUTLINE,
                DesignTokens.RADIUS_CONTROL, c));
        Ui.pad(et, c, 16, 13, 16, 13);
        et.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                et.setBackground(Ui.rounded(Ui.SURFACE,
                        hasFocus ? Ui.PRIMARY : Ui.OUTLINE,
                        DesignTokens.RADIUS_CONTROL, c));
            }
        });
        return et;
    }

    // ------------------------------------------------------------ sheet

    /**
     * StyledBottomSheet: native Dialog anchored to the bottom, 32dp
     * top corners, centered drag pill, soft scrim, drag-to-dismiss on
     * the header. Content is supplied by the caller; behavior (what
     * rows do) stays with the caller.
     */
    static Dialog styledBottomSheet(final Activity a, String title,
                                    View content) {
        final Dialog dialog = new Dialog(a);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout sheet = new LinearLayout(a);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setLayoutDirection(I18n.dir());
        sheet.setTag("softSheet");
        sheet.setBackground(Ui.topRounded(Ui.SURFACE, Ui.OUTLINE,
                DesignTokens.RADIUS_SHEET_TOP, a));
        Ui.pad(sheet, a, DesignTokens.SCREEN_PADDING, 10,
                DesignTokens.SCREEN_PADDING, 20);

        // Drag pill + title header (drag-to-dismiss surface).
        LinearLayout head = new LinearLayout(a);
        head.setOrientation(LinearLayout.VERTICAL);
        head.setGravity(Gravity.CENTER_HORIZONTAL);
        View pill = new View(a);
        pill.setBackground(Ui.rounded(Ui.OUTLINE, 0,
                DesignTokens.RADIUS_PILL, a));
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                Ui.dp(a, 40), Ui.dp(a, 5));
        plp.gravity = Gravity.CENTER_HORIZONTAL;
        head.addView(pill, plp);
        if (title != null && !title.isEmpty()) {
            TextView t = Ui.text(a, title, 17, Ui.TEXT, true);
            Ui.center(t);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            tlp.topMargin = Ui.dp(a, 12);
            tlp.bottomMargin = Ui.dp(a, 8);
            head.addView(t, tlp);
        }
        sheet.addView(head, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        if (content != null) {
            sheet.addView(content, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
        }

        final float[] downY = {0f};
        head.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downY[0] = e.getRawY();
                        sheet.animate().cancel();
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        float dy = e.getRawY() - downY[0];
                        sheet.setTranslationY(dy >= 0 ? dy : dy * 0.25f);
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (sheet.getTranslationY() > Ui.dp(a, 90)) {
                            sheet.animate()
                                    .translationY(sheet.getHeight())
                                    .alpha(0f)
                                    .setDuration(DesignTokens.ANIM_FAST_MS)
                                    .withEndAction(new Runnable() {
                                        @Override
                                        public void run() {
                                            dialog.dismiss();
                                        }
                                    }).start();
                        } else {
                            sheet.animate().translationY(0f).alpha(1f)
                                    .setDuration(DesignTokens.ANIM_MS)
                                    .setInterpolator(
                                            new DecelerateInterpolator())
                                    .start();
                        }
                        return true;
                    default:
                        return false;
                }
            }
        });

        dialog.setContentView(sheet);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.BOTTOM);
            w.setDimAmount(0.35f);
            // Keyboard-safe: sheet resizes above the IME instead of
            // hiding its footer fields/buttons behind it.
            w.setSoftInputMode(android.view.WindowManager.LayoutParams
                    .SOFT_INPUT_ADJUST_RESIZE);
        }
        Ui.fontTree(a, sheet);
        return dialog;
    }
}
