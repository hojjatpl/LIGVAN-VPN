package ir.hojjat.aethervpn;

import android.app.Activity;
import android.content.ContextWrapper;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.InputType;
import android.util.Base64;
import android.view.MotionEvent;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Settings, redesigned from scratch (v1.8): clean hierarchy, grouped cards
 * (connection / Proton / advanced / log / about), embedded icons, small
 * proportionate type, soft shadows, progressive disclosure for rarely
 * used options. All preference keys and handlers are unchanged; Proton
 * server choice is now country-only (the app auto-picks the least-loaded
 * server inside the chosen country).
 */
public class SettingsScreen extends ContextWrapper implements State.Listener {
    private final Activity hostActivity;
    private View rootView;
    private SharedPreferences prefs;
    private final List<View> lockable = new ArrayList<View>();
    private LinearLayout protocolBox;
    private LinearLayout scanBox;
    private TextView logText;
    private ScrollView logScroll;
    private LinearLayout lockBanner;
    private TextView countryValue;
    private TextView countryHint;
    private LinearLayout providerBox;
    private LinearLayout wsProtoBox;
    private TextView wsMethodHint;
    private TextView wsStatus;
    private TextView wsCountryValue;
    private LinearLayout wsListBox;
    private TextView wsAccountStatus;
    private android.app.Dialog wsLoginDialog;
    private LinearLayout wsLoginSheet;
    private Button wsLoginButton;
    private LinearLayout wsLoginProgress;
    private TextView wsLoginProgressText;
    private TextView wsLoginError;
    private EditText wsUserInput;
    private EditText wsPassInput;
    private EditText wsCodeInput;
    private boolean wsLoginBusy;

    private android.widget.ProgressBar wsUsageBar;
    private TextView wsUsageText;
    // v1.34: settings home is a categorized menu only; each section
    // opens its own dedicated page (Panir Market structure).
    private ScrollView pageScroll;
    private LinearLayout menuCol;
    private LinearLayout protocolPage;
    private LinearLayout changeIpPage;
    private LinearLayout windscribePage;
    private LinearLayout mozillaPage;
    private LinearLayout protonPage;
    private LinearLayout routingPage;
    private LinearLayout routingAppsPage;
    private LinearLayout routingSitesPage;
    private LinearLayout logPage;
    private LinearLayout aboutPage;
    private LinearLayout languagePage;
    private TextView menuHeroValue;
    private LinearLayout languageBox;
    private TextView menuLanguageValue;
    private LinearLayout currentPage;
    private TextView menuProtocolValue;
    private TextView menuChangeIpValue;
    private TextView menuWsValue;
    private TextView menuMozValue;
    private TextView menuProtonValue;
    private TextView protonAccountStatus;
    private EditText protonUserInput;
    private EditText protonPassInput;
    private EditText protonTotpInput;
    private Button protonLoginButton;
    private Button protonUseButton;
    private Button protonRemoveButton;
    private boolean protonLoginBusy;
    private TextView menuRoutingValue;
    // Routing page live parts (refreshed on open / after edits).
    private LinearLayout routingChipsBox;
    private TextView routingModeHint;
    private TextView routingAppsValue;
    private TextView routingSitesValue;
    private EditText routingAppsSearch;
    private LinearLayout routingAppsList;
    private EditText routingSitesInput;
    private final List<View> routingAppRows = new ArrayList<View>();
    private List<AppEntry> launchableApps; // cached after first load
    private boolean launchableAppsLoading;

    /** One launchable app in the routing picker. */
    private static final class AppEntry {
        final String pkg;
        final String label;
        final Drawable icon;
        AppEntry(String pkg, String label, Drawable icon) {
            this.pkg = pkg;
            this.label = label;
            this.icon = icon;
        }
    }
    private LinearLayout mozAccountBox;
    private TextView mozStatus;
    private boolean mozLoginBusy;
    private String guestErrorText = "";
    private Switch changeIpSwitch;
    private LinearLayout changeIpBody;
    private LinearLayout guestActionBox;
    private TextView guestErrorView;
    private TextView guestStageText;
    private boolean guestBusy;
    private boolean guestDeleting;
    private String guestStage = "";
    private boolean protonPathOpen;
    private LinearLayout protonPathBox;
    private LinearLayout wsProfilesBox;
    private Button wsAddButton;
    private boolean amneziaManualOpen;
    // v1.65 lag fix: subpages build lazily on first open instead
    // of all five (incl. Windscribe + Advanced log) synchronously
    // in onCreate, mid tab-transition.
    private final java.util.Set<LinearLayout> builtPages =
            java.util.Collections.newSetFromMap(
                    new java.util.IdentityHashMap<LinearLayout, Boolean>());
    private boolean amneziaScanning;
    private String amneziaScanStatus = "";
    // v1.65 (Alireza): per-preset scan results (letter -> "✓ 123ms"
    // / "✗") shown animated on the preset rows + twin-button badge,
    // so it is clear what was scanned and what got selected.
    private final java.util.Map<String, String> amneziaScanResults =
            new java.util.LinkedHashMap<String, String>();
    private TextView amneziaStatusView;
    private android.animation.ObjectAnimator amneziaPulse;
    private String amneziaBadgeKey = "";

    private static final String[][] PROTOCOLS = {
            {"auto", "خودکار", "بهترین پروتکل خودکار انتخاب می‌شود", "bolt"},
            {"wireguard", "WireGuard", "کلاسیک و سبک — روی این شبکه ثابت‌شده", "globe"},
            {"masque", "MASQUE", "تونل روی " + "HTTP/2" + " — روی بعضی شبکه‌ها وصل نمی‌شود", "bolt"},
            {"gool", "Gool", "WireGuard تو در تو — خروجی خارجی", "layers"},
    };
    private static final String[][] SCANS = {
            {"turbo", "سریع"}, {"balanced", "متعادل"}, {"thorough", "کامل"},
    };
    private static final Map<String, String> COUNTRY_FA = new HashMap<String, String>();
    static {
        String[][] c = {
                {"NL", "هلند"}, {"US", "آمریکا"}, {"JP", "ژاپن"}, {"RO", "رومانی"},
                {"PL", "لهستان"}, {"CA", "کانادا"}, {"CH", "سوئیس"}, {"DE", "آلمان"},
                {"FR", "فرانسه"}, {"GB", "انگلستان"}, {"SE", "سوئد"}, {"NO", "نروژ"},
                {"DK", "دانمارک"}, {"FI", "فنلاند"}, {"ES", "اسپانیا"}, {"IT", "ایتالیا"},
                {"AU", "استرالیا"}, {"NZ", "نیوزیلند"}, {"BR", "برزیل"}, {"MX", "مکزیک"},
                {"AR", "آرژانتین"}, {"CL", "شیلی"}, {"CO", "کلمبیا"}, {"PE", "پرو"},
                {"TR", "ترکیه"}, {"AE", "امارات"}, {"SG", "سنگاپور"}, {"HK", "هنگ‌کنگ"},
                {"KR", "کره جنوبی"}, {"IN", "هند"}, {"ZA", "آفریقای جنوبی"},
                {"IE", "ایرلند"}, {"BE", "بلژیک"}, {"AT", "اتریش"}, {"CZ", "چک"},
                {"PT", "پرتغال"}, {"GR", "یونان"}, {"HU", "مجارستان"}, {"IS", "ایسلند"},
                {"LT", "لیتوانی"}, {"LV", "لتونی"}, {"EE", "استونی"}, {"SK", "اسلواکی"},
                {"SI", "اسلوونی"}, {"HR", "کرواسی"}, {"BG", "بلغارستان"}, {"RS", "صربستان"},
                {"UA", "اوکراین"}, {"IL", "اسرائیل"}, {"EG", "مصر"}, {"NG", "نیجریه"},
                {"MY", "مالزی"}, {"PH", "فیلیپین"}, {"GH", "غنا"}, {"TH", "تایلند"},
        };
        for (String[] e : c) COUNTRY_FA.put(e[0], e[1]);
    }

    SettingsScreen(Activity host) {
        super(host);
        this.hostActivity = host;
        prefs = getSharedPreferences(AetherVpnService.PREFS, MODE_PRIVATE);
        if (!prefs.getBoolean("protocol_auto_default_v132", false)) {
            prefs.edit().putString("protocol", "auto")
                    .putBoolean("protocol_auto_default_v132", true).apply();
        }
    }

    /** Existing Settings view tree, hosted in the single shell. */
    View createView() {
        if (rootView != null) return rootView;
        ScrollView scroll = new ScrollView(SettingsScreen.this);
        scroll.setLayoutDirection(I18n.dir());
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout col = new LinearLayout(SettingsScreen.this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setLayoutDirection(I18n.dir());
        // v2.17: no floating dock; small bottom breathing room.
        Ui.pad(col, SettingsScreen.this, DesignTokens.SCREEN_PADDING, 4,
                DesignTokens.SCREEN_PADDING, 28);
        scroll.addView(col, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));

        pageScroll = scroll;
        buildLockBanner(col);
        menuCol = pageColumn(col, true);
        buildMenu(menuCol);
        // Empty shells only; content builds on first open.
        protocolPage = pageColumn(col, false);
        changeIpPage = pageColumn(col, false);
        windscribePage = pageColumn(col, false);
        mozillaPage = pageColumn(col, false);
        protonPage = pageColumn(col, false);
        routingPage = pageColumn(col, false);
        routingAppsPage = pageColumn(col, false);
        routingSitesPage = pageColumn(col, false);
        logPage = pageColumn(col, false);
        aboutPage = pageColumn(col, false);
        languagePage = pageColumn(col, false);

        LinearLayout top = Ui.topBar(SettingsScreen.this, "تنظیمات", Ui.themeToggle(hostActivity));
        top.setPadding(top.getPaddingLeft(),
                top.getPaddingTop() + Ui.statusBarHeight(hostActivity),
                top.getPaddingRight(), top.getPaddingBottom());
        LinearLayout root = new LinearLayout(SettingsScreen.this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutDirection(I18n.dir());
        root.setBackgroundColor(Ui.BG);
        root.addView(top, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        rootView = root;
        Ui.fontTree(SettingsScreen.this, root);
        refresh();
        return rootView;
    }

    void onShow() {
        State.addListener(SettingsScreen.this);
        refresh();
    }

    void onHide() { State.removeListener(SettingsScreen.this); }

    boolean handleBack() {
        if (currentPage == routingAppsPage
                || currentPage == routingSitesPage) {
            showPage(routingPage);
            return true;
        }
        if (currentPage != null) {
            showMenu();
            return true;
        }
        return false;
    }

    // ------------------------------------------------------------ sections

    private void buildLockBanner(LinearLayout col) {
        // Same shared soft InlineNoticeBanner as Locations (v1.59) —
        // no more harsh bright-red outlined box here.
        lockBanner = SoftUi.inlineNoticeBanner(SettingsScreen.this,
                "تغییرات تنظیمات در اتصال بعدی اعمال می‌شود");
        LinearLayout.LayoutParams lp = match();
        lp.topMargin = Ui.dp(SettingsScreen.this, 12);
        lockBanner.setLayoutParams(lp);
        col.addView(lockBanner);
    }

    private void buildConnectionSection(LinearLayout col) {
        LinearLayout card = section(col, R.drawable.ic_bolt, "پروتکل اتصال");
        protocolBox = new LinearLayout(SettingsScreen.this);
        protocolBox.setOrientation(LinearLayout.VERTICAL);
        card.addView(protocolBox);
        buildProtocols();
    }

    /**
     * «تغییر آیپی» (Proton): one clear toggle. The create button
     * and every Proton setting below it exist only while the
     * toggle is on (Hojjat, 2027-01-01 screenshot feedback).
     * Creating morphs the button into a non-clickable spinner
     * pill naming each real setup stage; success splits it into
     * re-create + delete, delete spins and returns to one big
     * create button. Path choice is a labelled dropdown, not
     * two stacked text rows.
     */
    private void buildChangeIpSection(LinearLayout col) {
        LinearLayout card = section(col, R.drawable.ic_shield, "تغییر آیپی");
        boolean on = "proton".equals(AetherVpnService.exitMode(prefs))
                || prefs.getBoolean("change_ip_on", false);
        changeIpSwitch = switchRow(card, R.drawable.ic_shield, "تغییر آیپی با پروتون",
                "",
                "change_ip_on", on);
        changeIpSwitch.setChecked(on);
        changeIpSwitch.setOnCheckedChangeListener(
                new android.widget.CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(
                            android.widget.CompoundButton b, boolean checked) {
                        prefs.edit().putBoolean("change_ip_on", checked).apply();
                        if (!checked) {
                            protonPathOpen = false;
                            if ("proton".equals(AetherVpnService.exitMode(prefs))) {
                                AetherVpnService.setExitMode(prefs, "off");
                            }
                        } else if (protonReady()) {
                            AetherVpnService.setExitMode(prefs, "proton");
                        }
                        refreshChangeIp();
                    }
                });

        changeIpBody = new LinearLayout(SettingsScreen.this);
        changeIpBody.setOrientation(LinearLayout.VERTICAL);
        changeIpBody.setLayoutTransition(smoothTransition());
        card.addView(changeIpBody, match());

        guestActionBox = new LinearLayout(SettingsScreen.this);
        guestActionBox.setOrientation(LinearLayout.VERTICAL);
        guestActionBox.setLayoutTransition(smoothTransition());
        LinearLayout.LayoutParams ablp = match();
        ablp.topMargin = Ui.dp(SettingsScreen.this, 12);
        changeIpBody.addView(guestActionBox, ablp);

        // Only a real creation error is shown here; the old
        // "guest account is ready — pick the country…" explainer
        // is gone (Hojjat: delete the description).
        guestErrorView = Ui.text(SettingsScreen.this, "", 12.5f, Ui.ERROR, false);
        guestErrorView.setLineSpacing(0, 1.35f);
        guestErrorView.setVisibility(View.GONE);
        LinearLayout.LayoutParams gelp = match();
        gelp.topMargin = Ui.dp(SettingsScreen.this, 10);
        changeIpBody.addView(guestErrorView, gelp);

        protonPathBox = new LinearLayout(SettingsScreen.this);
        protonPathBox.setOrientation(LinearLayout.VERTICAL);
        protonPathBox.setLayoutTransition(smoothTransition());
        changeIpBody.addView(protonPathBox);
        // Manual Proton config belongs with Change IP (Proton),
        // not in general Advanced settings — and, like the rest
        // of the body, only while the toggle is on.
        buildManualProtonSection(changeIpBody);
        refreshChangeIp();
    }

    private boolean protonReady() {
        return ProtonHelper.guestExists(SettingsScreen.this)
                || ProtonHelper.accountExists(SettingsScreen.this)
                || ProtonHelper.protonConfig(SettingsScreen.this)
                        .contains("PrivateKey");
    }

    private android.animation.LayoutTransition smoothTransition() {
        android.animation.LayoutTransition t =
                new android.animation.LayoutTransition();
        t.setDuration(260);
        t.enableTransitionType(
                android.animation.LayoutTransition.CHANGING);
        t.setAnimateParentHierarchy(false);
        return t;
    }

    private void animateIn(View v, long delayMs) {
        v.setAlpha(0f);
        v.setTranslationY(Ui.dp(SettingsScreen.this, 10));
        v.setScaleX(0.98f);
        v.setScaleY(0.98f);
        v.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
                .setDuration(280).setStartDelay(delayMs)
                .setInterpolator(
                        new android.view.animation.DecelerateInterpolator())
                .start();
    }

    private void refreshChangeIp() {
        refreshChangeIp(false);
    }

    private void refreshChangeIp(boolean animateActions) {
        if (changeIpSwitch == null || changeIpBody == null) return;
        boolean on = changeIpSwitch.isChecked();
        if (!on) {
            changeIpBody.setVisibility(View.GONE);
            return;
        }
        boolean wasGone = changeIpBody.getVisibility() != View.VISIBLE;
        changeIpBody.setVisibility(View.VISIBLE);
        if (wasGone) animateIn(changeIpBody, 0);
        rebuildGuestActions(animateActions);
        if (guestErrorView != null) {
            boolean showError = guestErrorText != null
                    && !guestErrorText.isEmpty() && !guestBusy;
            guestErrorView.setText(showError ? guestErrorText : "");
            guestErrorView.setVisibility(showError ? View.VISIBLE : View.GONE);
        }
        rebuildProtonPath();
        Ui.fontTree(SettingsScreen.this, changeIpBody);
    }

    /**
     * The morphing action area: busy spinner pill (not
     * clickable) -> re-create + delete pair when a guest
     * exists -> one big create button otherwise.
     */
    private void rebuildGuestActions(boolean animate) {
        if (guestActionBox == null) return;
        guestActionBox.removeAllViews();
        guestStageText = null;
        if (guestBusy) {
            LinearLayout pill = row();
            pill.setGravity(Gravity.CENTER);
            pill.setLayoutDirection(I18n.dir());
            pill.setBackground(Ui.rounded(Ui.PRIMARY_CONTAINER, 0, 999,
                    SettingsScreen.this));
            pill.setEnabled(false);
            pill.setClickable(false);
            pill.setFocusable(false);
            Ui.pad(pill, SettingsScreen.this, 16, 0, 16, 0);
            android.widget.ProgressBar spinner =
                    new android.widget.ProgressBar(SettingsScreen.this);
            SoftUi.softProgress(spinner, Ui.PRIMARY);
            pill.addView(spinner, new LinearLayout.LayoutParams(
                    Ui.dp(SettingsScreen.this, 22),
                    Ui.dp(SettingsScreen.this, 22)));
            guestStageText = Ui.text(SettingsScreen.this,
                    guestStageLabel(guestStage), 13.5f,
                    Ui.ON_PRIMARY_CONTAINER, true);
            guestStageText.setSingleLine(false);
            LinearLayout.LayoutParams stlp = wrap();
            stlp.setMarginStart(Ui.dp(SettingsScreen.this, 10));
            pill.addView(guestStageText, stlp);
            pill.setContentDescription(I18n.tr(guestStageLabel(guestStage)));
            LinearLayout.LayoutParams plp = match();
            plp.height = Ui.dp(SettingsScreen.this, 52);
            guestActionBox.addView(pill, plp);
            if (animate) animateIn(pill, 0);
            return;
        }
        if (ProtonHelper.guestExists(SettingsScreen.this)) {
            LinearLayout pair = row();
            Button recreate = filledButton("ساخت دوباره پروتون");
            Button delete = errorButton("حذف پروتون");
            for (Button b : new Button[]{recreate, delete}) {
                b.setTextSize(13.5f);
                b.setEllipsize(null);
                b.setMinHeight(Ui.dp(SettingsScreen.this, 52));
            }
            pair.addView(recreate, new LinearLayout.LayoutParams(
                    0, Ui.dp(SettingsScreen.this, 52), 1f));
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    0, Ui.dp(SettingsScreen.this, 52), 1f);
            dlp.setMarginStart(Ui.dp(SettingsScreen.this, 10));
            pair.addView(delete, dlp);
            guestActionBox.addView(pair, match());
            recreate.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { startGuestCreate(); }
            });
            delete.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { startGuestDelete(); }
            });
            if (animate) {
                animateIn(recreate, 0);
                animateIn(delete, 70);
            }
            return;
        }
        Button create = filledButton("ساخت پروتون");
        create.setTextSize(15f);
        create.setEllipsize(null);
        LinearLayout.LayoutParams clp = match();
        clp.height = Ui.dp(SettingsScreen.this, 52);
        guestActionBox.addView(create, clp);
        create.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startGuestCreate(); }
        });
        if (animate) animateIn(create, 0);
    }

    /** Real setup stages from the chain core, named one by one. */
    private String guestStageLabel(String stage) {
        if (guestDeleting) return "در حال حذف پروتون…";
        if ("preparing".equals(stage)) {
            return "در حال آماده‌سازی مسیر اتصال…";
        }
        if ("anonymous_session".equals(stage)) {
            return "در حال ساخت نشست امن…";
        }
        if ("credentialless".equals(stage)) {
            return "در حال ساخت حساب مهمان…";
        }
        if ("verification".equals(stage)) {
            return "در انتظار تأیید پازل…";
        }
        if ("client_config".equals(stage)) {
            return "در حال گرفتن تنظیمات پروتون…";
        }
        if ("server_directory".equals(stage)) {
            return "در حال گرفتن فهرست سرورها…";
        }
        if ("direct_retry".equals(stage)) {
            return "تلاش دوباره با مسیر مستقیم…";
        }
        if ("hv_restart".equals(stage)) {
            return "تلاش دوباره با نشست تازه…";
        }
        if ("ready".equals(stage)) return "پروتون ساخته شد";
        return "در حال ساخت پروتون…";
    }

    private void startGuestCreate() {
        if (locked() || guestBusy || changeIpSwitch == null
                || !changeIpSwitch.isChecked()) return;
        guestBusy = true;
        guestDeleting = false;
        guestStage = "preparing";
        guestErrorText = "";
        refreshChangeIp(true);
        new Thread(new Runnable() {
            @Override public void run() {
                final String error = ProtonHelper.runGuestSetup(
                        SettingsScreen.this,
                        new ProtonHelper.GuestStageListener() {
                            @Override public void onStage(final String stage) {
                                hostActivity.runOnUiThread(new Runnable() {
                                    @Override public void run() {
                                        guestStage = stage;
                                        if (guestStageText != null) {
                                            guestStageText.setText(I18n.tr(
                                                    guestStageLabel(stage)));
                                        }
                                    }
                                });
                            }
                        });
                hostActivity.runOnUiThread(new Runnable() {
                    @Override public void run() {
                        guestBusy = false;
                        guestStage = "";
                        if (error == null) {
                            guestErrorText = "";
                            prefs.edit().putString("proton_mode", "guest").apply();
                            if (!prefs.contains("proton_path")) {
                                prefs.edit().putString("proton_path", "warp").apply();
                            }
                            // Only claim the exit if the toggle is
                            // still on; never fake-enable Proton
                            // after the user switched it off.
                            AetherVpnService.setExitMode(prefs,
                                    changeIpSwitch != null
                                            && changeIpSwitch.isChecked()
                                            ? "proton" : "off");
                            Ui.toast(SettingsScreen.this,
                                    "پروتون ساخته شد", Toast.LENGTH_SHORT);
                        } else {
                            // Keep the exact error visible instead
                            // of erasing it on refresh.
                            guestErrorText = error;
                        }
                        refreshChangeIp(true);
                        refreshLocks();
                        refreshMenuValues();
                    }
                });
            }
        }, "proton-guest").start();
    }

    private void startGuestDelete() {
        if (locked() || guestBusy || ProtonHelper.guestSetupRunning()) return;
        guestBusy = true;
        guestDeleting = true;
        guestStage = "deleting";
        refreshChangeIp(true);
        new Thread(new Runnable() {
            @Override public void run() {
                final boolean ok = ProtonHelper.deleteGuest(SettingsScreen.this);
                hostActivity.runOnUiThread(new Runnable() {
                    @Override public void run() {
                        guestBusy = false;
                        guestDeleting = false;
                        guestStage = "";
                        if (ok && !ProtonHelper.protonConfig(SettingsScreen.this)
                                .contains("PrivateKey")) {
                            // The toggle stays on so the big
                            // create button returns in place;
                            // only the exit claim is dropped.
                            AetherVpnService.setExitMode(prefs, "off");
                        }
                        Ui.toast(SettingsScreen.this, ok
                                ? "حساب مهمان پروتون حذف شد"
                                : "حذف حساب مهمان پروتون نشد",
                                Toast.LENGTH_SHORT);
                        refreshChangeIp(true);
                        refreshLocks();
                        refreshMenuValues();
                    }
                });
            }
        }, "proton-guest-delete").start();
    }

    /**
     * «پروتون چجوری وصل شه» + redesigned dropdown: one field
     * showing the current path, tapping it opens the two
     * choices in a bordered panel below.
     */
    private void rebuildProtonPath() {
        if (protonPathBox == null) return;
        protonPathBox.removeAllViews();
        if (!protonReady()) {
            protonPathBox.setVisibility(View.GONE);
            return;
        }
        protonPathBox.setVisibility(View.VISIBLE);
        final boolean direct = AetherVpnService.protonDirect(prefs);
        final String[][] paths = {
                {"warp", "اول WARP، بعد پروتون"},
                {"direct", "پروتون مستقیم"},
        };
        TextView label = Ui.text(SettingsScreen.this,
                "پروتون چجوری وصل شه", 12.5f, Ui.MUTED, true);
        LinearLayout.LayoutParams llp = match();
        llp.topMargin = Ui.dp(SettingsScreen.this, 16);
        protonPathBox.addView(label, llp);

        LinearLayout field = row();
        field.setBackground(Ui.rounded(Ui.SURFACE,
                protonPathOpen ? Ui.PRIMARY : Ui.OUTLINE, 16,
                SettingsScreen.this));
        Ui.pad(field, SettingsScreen.this, 14, 0, 14, 0);
        field.setMinimumHeight(Ui.dp(SettingsScreen.this, 52));
        field.setFocusable(true);
        field.setContentDescription(I18n.tr("پروتون چجوری وصل شه") + ": "
                + I18n.tr(direct ? paths[1][1] : paths[0][1]));
        TextView value = Ui.text(SettingsScreen.this,
                direct ? paths[1][1] : paths[0][1], 14.5f, Ui.TEXT, true);
        value.setEllipsize(null);
        field.addView(value, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        final ImageView chev = new ImageView(SettingsScreen.this);
        chev.setImageResource(R.drawable.ic_chevron);
        chev.setColorFilter(Ui.PRIMARY);
        chev.setRotation(protonPathOpen ? 180f : 0f);
        field.addView(chev, new LinearLayout.LayoutParams(
                Ui.dp(SettingsScreen.this, 20), Ui.dp(SettingsScreen.this, 20)));
        LinearLayout.LayoutParams flp = match();
        flp.topMargin = Ui.dp(SettingsScreen.this, 8);
        flp.height = Ui.dp(SettingsScreen.this, 52);
        protonPathBox.addView(field, flp);
        SoftUi.pressScale(field);
        field.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (locked() || guestBusy) return;
                protonPathOpen = !protonPathOpen;
                rebuildProtonPath();
                Ui.fontTree(SettingsScreen.this, protonPathBox);
            }
        });

        if (!protonPathOpen) return;
        LinearLayout panel = new LinearLayout(SettingsScreen.this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(Ui.rounded(Ui.SURFACE, Ui.OUTLINE, 16,
                SettingsScreen.this));
        Ui.pad(panel, SettingsScreen.this, 6, 6, 6, 6);
        LinearLayout.LayoutParams pnlp = match();
        pnlp.topMargin = Ui.dp(SettingsScreen.this, 8);
        protonPathBox.addView(panel, pnlp);
        for (int i = 0; i < paths.length; i++) {
            final String[] pa = paths[i];
            final boolean sel = direct == "direct".equals(pa[0]);
            LinearLayout r = row();
            r.setBackground(Ui.rounded(sel ? Ui.PRIMARY_CONTAINER
                    : android.graphics.Color.TRANSPARENT, 0, 12,
                    SettingsScreen.this));
            Ui.pad(r, SettingsScreen.this, 12, 0, 12, 0);
            r.setMinimumHeight(Ui.dp(SettingsScreen.this, 52));
            r.setFocusable(true);
            r.setSelected(sel);
            r.setContentDescription(I18n.tr(pa[1]));
            TextView t = Ui.text(SettingsScreen.this, pa[1], 14.5f,
                    sel ? Ui.ON_PRIMARY_CONTAINER : Ui.TEXT, true);
            t.setEllipsize(null);
            r.addView(t, wrap());
            if ("warp".equals(pa[0])) {
                TextView badge = Ui.text(SettingsScreen.this, "پیشنهادی",
                        10.5f, Ui.ON_PRIMARY, true);
                Ui.center(badge);
                badge.setBackground(Ui.rounded(Ui.PRIMARY_FILL, 0, 999,
                        SettingsScreen.this));
                Ui.pad(badge, SettingsScreen.this, 8, 2, 8, 2);
                LinearLayout.LayoutParams blp = wrap();
                blp.setMarginStart(Ui.dp(SettingsScreen.this, 8));
                r.addView(badge, blp);
            }
            View spacer = new View(SettingsScreen.this);
            r.addView(spacer, new LinearLayout.LayoutParams(
                    0, Ui.dp(SettingsScreen.this, 1), 1f));
            if (sel) {
                ImageView check = new ImageView(SettingsScreen.this);
                check.setImageResource(R.drawable.ic_check);
                check.setColorFilter(Ui.PRIMARY);
                r.addView(check, new LinearLayout.LayoutParams(
                        Ui.dp(SettingsScreen.this, 20),
                        Ui.dp(SettingsScreen.this, 20)));
            }
            panel.addView(r, match());
            SoftUi.pressScale(r);
            r.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (locked() || guestBusy) return;
                    prefs.edit().putString("proton_path", pa[0]).apply();
                    AetherVpnService.setExitMode(prefs, "proton");
                    protonPathOpen = false;
                    refreshChangeIp();
                    refreshLocks();
                }
            });
            animateIn(r, i * 60L);
        }
    }

    /**
     * Windscribe: account profiles with remaining quota + plan
     * type, «افزودن حساب» reveals the login form; connection
     * method stays collapsed until tapped. No country choice
     * here (home screen owns location). Quota-exhausted active
     * profile auto-switches to the next one.
     */

    /** Windscribe protocol choice, in the redesigned card style:
     *  auto (IKEv2, then AmneziaWG auto-pick, TCP last), IKEv2 only, AmneziaWG
     *  anti-censorship (with official A-J preset picker), TCP only. */
    private void refreshWsProtocol() {
        if (wsMethodHint != null) {
            wsMethodHint.setText(I18n.tr(wsProtocolLabel()));
        }
        if (wsProtoBox == null) return;
        wsProtoBox.removeAllViews();
        String wsProto = AetherVpnService.windscribeProtocol(prefs);
        String[][] protos = {
                {"auto", "خودکار — اول " + Ui.iso("IKEv2"),
                        "اول IKEv2، بعد AmneziaWG خودکار، TCP فقط آخرین راه"},
                {"ikev2", "فقط " + Ui.iso("IKEv2"),
                        "IKEv2 داخلی اندروید روی UDP 500 و 4500؛ مسیریابی و پینگ سرور در این حالت نیست"},
                {"amnezia", "ضدسانسور " + Ui.iso("AmneziaWG"),
                        "برای اینترنت ایران؛ اگر نشد با TCP وصل می‌شود"},
                {"tcp", "فقط " + Ui.iso("TCP"),
                        "مسیر قبلی پروکسی؛ کندتر و بدون UDP"},
        };
        for (final String[] pa : protos) {
            boolean sel = pa[0].equals(wsProto);
            LinearLayout r = row();
            r.setBackground(Ui.rounded(sel ? Ui.PRIMARY_CONTAINER
                    : android.graphics.Color.TRANSPARENT, 0, 16, SettingsScreen.this));
            Ui.pad(r, SettingsScreen.this, 12, 11, 12, 11);
            LinearLayout.LayoutParams rlp = match();
            rlp.topMargin = Ui.dp(SettingsScreen.this, 8);
            wsProtoBox.addView(r, rlp);
            LinearLayout texts = new LinearLayout(SettingsScreen.this);
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.addView(Ui.text(SettingsScreen.this, pa[1], 14.5f,
                    sel ? Ui.ON_PRIMARY_CONTAINER : Ui.TEXT, true), match());
            texts.addView(Ui.text(SettingsScreen.this, pa[2], 11.5f, Ui.MUTED, false), match());
            r.addView(texts, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            if (sel) {
                ImageView check = new ImageView(SettingsScreen.this);
                check.setImageResource(R.drawable.ic_check);
                check.setColorFilter(Ui.PRIMARY);
                r.addView(check, new LinearLayout.LayoutParams(
                        Ui.dp(SettingsScreen.this, 20), Ui.dp(SettingsScreen.this, 20)));
            }
            r.setContentDescription(I18n.tr(pa[1]));
            r.setSelected(sel);
            r.setFocusable(true);
            SoftUi.pressScale(r);
            r.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (locked()) return;
                    prefs.edit().putString("windscribe_protocol", pa[0])
                            .putBoolean("windscribe_protocol_explicit_v219", true).apply();
                    refreshWsProtocol();
                    refreshWsList();
                    refreshLocks();
                }
            });
            lockable.add(r);
        }
        if ("amnezia".equals(wsProto)) refreshAmneziaPresets();
        Ui.fontTree(SettingsScreen.this, wsProtoBox);
    }

    /**
     * Equal-size twin-button wrapper (v1.65): the pill button fills
     * the frame; a small badge pill pops in at the top corner when
     * state changes (scanned ✓ + selected letter / manual letter),
     * so scanned vs selected reads instantly.
     */
    private android.widget.FrameLayout twinWrap(Button btn, String badge,
                                                boolean scanSide) {
        btn.setTextSize(13f);
        Ui.pad(btn, SettingsScreen.this, 8, 6, 8, 6);
        android.widget.FrameLayout wrap = new android.widget.FrameLayout(SettingsScreen.this);
        wrap.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        wrap.addView(btn, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        if (badge != null) {
            TextView b = Ui.text(SettingsScreen.this, badge, 10.5f,
                    Ui.ON_PRIMARY, true);
            Ui.center(b);
            b.setBackground(Ui.rounded(Ui.PRIMARY_FILL, 0, 999,
                    SettingsScreen.this));
            Ui.pad(b, SettingsScreen.this, 7, 2, 7, 2);
            android.widget.FrameLayout.LayoutParams blp =
                    new android.widget.FrameLayout.LayoutParams(
                            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT);
            blp.gravity = Gravity.TOP | Gravity.END;
            wrap.addView(b, blp);
            String key = (scanSide ? "scan:" : "manual:") + badge;
            if (!key.equals(amneziaBadgeKey)) {
                amneziaBadgeKey = key;
                b.setScaleX(0f); b.setScaleY(0f);
                b.animate().scaleX(1f).scaleY(1f).setDuration(380)
                        .setInterpolator(new android.view.animation
                                .OvershootInterpolator(2.2f))
                        .start();
            }
        }
        return wrap;
    }

    /** AmneziaWG presets A-J are too many to trial by hand: one
     *  «تست Amnezia» button scans them all in parallel (real
     *  handshakes, current country) and auto-selects the winner.
     *  Manual choice stays behind progressive disclosure. */
    private void refreshAmneziaPresets() {
        String current = AetherVpnService.windscribeAmneziaPresetHint(prefs);
        boolean autoPick = AetherVpnService.windscribeAmneziaAutoPick(prefs);
        // Auto-pick toggle (default ON): one connect tap tests the
        // profiles, picks the best and connects. OFF = manual.
        Switch autoSwitch = switchRow(wsProtoBox, R.drawable.ic_bolt,
                "انتخاب خودکار پروفایل ضدسانسور",
                "",
                "windscribe_amnezia_autopick", true);
        autoSwitch.setOnCheckedChangeListener(
                new android.widget.CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(
                            android.widget.CompoundButton b, boolean checked) {
                        prefs.edit().putBoolean(
                                "windscribe_amnezia_autopick", checked).apply();
                        refreshWsProtocol();
                        refreshWsList();
                        refreshLocks();
                    }
                });
        TextView head = Ui.text(SettingsScreen.this, autoPick
                ? "پروفایل ضدسانسور: خودکار"
                : "پروفایل ضدسانسور: " + Ui.iso(current.toUpperCase()),
                12.5f, Ui.MUTED, true);
        head.setLineSpacing(0, 1.35f);
        LinearLayout.LayoutParams hlp = match();
        hlp.topMargin = Ui.dp(SettingsScreen.this, 12);
        wsProtoBox.addView(head, hlp);

        // v1.65 (Alireza): twin buttons, exactly equal size/shape.
        // LEFT = choose profile manually (smaller than the old
        // full-width bar, same pill shape); RIGHT = anti-censorship
        // scan. Physical left/right in both languages (LTR row).
        // Badges + pulse show scanned vs selected at a glance.
        LinearLayout twin = new LinearLayout(SettingsScreen.this);
        twin.setOrientation(LinearLayout.HORIZONTAL);
        twin.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        LinearLayout.LayoutParams twp = match();
        twp.topMargin = Ui.dp(SettingsScreen.this, 10);
        wsProtoBox.addView(twin, twp);

        final Button manualBtn = tonalButton(amneziaManualOpen
                ? "بستن انتخاب" : "انتخاب دستی");
        manualBtn.setContentDescription(I18n.tr(amneziaManualOpen
                ? "بستن انتخاب دستی" : "انتخاب دستی پروفایل"));
        String manualBadge = amneziaManualOpen ? "▾"
                : (!autoPick ? current.toUpperCase(java.util.Locale.US)
                        : null);
        twin.addView(twinWrap(manualBtn, manualBadge, false),
                new LinearLayout.LayoutParams(0, Ui.dp(SettingsScreen.this, 52), 1f));
        manualBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                amneziaManualOpen = !amneziaManualOpen;
                refreshWsProtocol();
                refreshLocks();
            }
        });
        lockable.add(manualBtn);

        View twinGap = new View(SettingsScreen.this);
        twin.addView(twinGap, new LinearLayout.LayoutParams(
                Ui.dp(SettingsScreen.this, 8), 1));

        final Button scanBtn = filledButton(amneziaScanning
                ? "در حال اسکن…" : "اسکن ضدسانسور");
        scanBtn.setContentDescription(
                I18n.tr("تست دوباره پروفایل‌ها (اختیاری)"));
        String scanBadge = amneziaScanning ? "…"
                : (!amneziaScanResults.isEmpty()
                        ? "✓ " + current.toUpperCase(java.util.Locale.US)
                        : null);
        android.widget.FrameLayout scanWrap =
                twinWrap(scanBtn, scanBadge, true);
        twin.addView(scanWrap,
                new LinearLayout.LayoutParams(0, Ui.dp(SettingsScreen.this, 52), 1f));
        scanBtn.setEnabled(!amneziaScanning);
        scanBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startAmneziaScan(); }
        });
        lockable.add(scanBtn);
        if (amneziaPulse != null) { amneziaPulse.cancel(); amneziaPulse = null; }
        if (amneziaScanning) {
            // Breathing pulse while scanning: clearly "in progress",
            // distinct from the settled ✓ badge when done.
            amneziaPulse = android.animation.ObjectAnimator.ofFloat(
                    scanWrap, "scaleX", 1f, 1.035f);
            amneziaPulse.setDuration(520);
            amneziaPulse.setRepeatCount(
                    android.animation.ValueAnimator.INFINITE);
            amneziaPulse.setRepeatMode(
                    android.animation.ValueAnimator.REVERSE);
            amneziaPulse.setInterpolator(new android.view.animation
                    .AccelerateDecelerateInterpolator());
            amneziaPulse.start();
        }

        amneziaStatusView = null;
        if (!amneziaScanStatus.isEmpty()) {
            TextView st = Ui.text(SettingsScreen.this, amneziaScanStatus, 12.5f,
                    Ui.TEXT, false);
            st.setLineSpacing(0, 1.4f);
            LinearLayout.LayoutParams stp = match();
            stp.topMargin = Ui.dp(SettingsScreen.this, 8);
            wsProtoBox.addView(st, stp);
            amneziaStatusView = st;
        }
        if (!amneziaManualOpen) return;

        String[][] presets = {
                {"a", "A - No Junk Russia Primary"},
                {"b", "B - No Junk Russia Alt"},
                {"c", "C - With Junk Russia Primary"},
                {"d", "D - With Junk Russia Alt"},
                {"e", "E - Baseline No Junk"},
                {"f", "F - Baseline With Junk"},
                {"g", "G - Popular Russia Website with Junk"},
                {"h", "H - Iran 26 May 2026"},
                {"i", "I - UAE and Iran Legacy"},
                {"j", "J - Iran Junk Packets"},
        };
        int presetIndex = 0;
        for (final String[] pa : presets) {
            boolean sel = !autoPick && pa[0].equals(current);
            LinearLayout r = row();
            r.setBackground(Ui.rounded(sel ? Ui.PRIMARY_CONTAINER
                    : android.graphics.Color.TRANSPARENT, 0, 16, SettingsScreen.this));
            Ui.pad(r, SettingsScreen.this, 12, 9, 12, 9);
            LinearLayout.LayoutParams rlp = match();
            rlp.topMargin = Ui.dp(SettingsScreen.this, 6);
            wsProtoBox.addView(r, rlp);
            TextView presetName = Ui.text(SettingsScreen.this, Ui.iso(pa[1]), 13.5f,
                    sel ? Ui.ON_PRIMARY_CONTAINER : Ui.TEXT, sel);
            presetName.setSingleLine(true);
            presetName.setEllipsize(android.text.TextUtils.TruncateAt.END);
            r.addView(presetName, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            String scanRes = amneziaScanResults.get(pa[0]);
            if (scanRes != null) {
                boolean okRes = scanRes.startsWith("✓");
                TextView res = Ui.text(SettingsScreen.this, Ui.faDigits(scanRes), 11f,
                        okRes ? Ui.ON_SOFT_GREEN : Ui.ERROR, true);
                Ui.center(res);
                SoftUi.tabular(res);
                res.setBackground(Ui.rounded(okRes
                        ? Ui.PRIMARY_CONTAINER : Ui.SURFACE_VARIANT,
                        0, 999, SettingsScreen.this));
                Ui.pad(res, SettingsScreen.this, 8, 3, 8, 3);
                LinearLayout.LayoutParams rlp2 =
                        new LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT);
                rlp2.setMarginStart(Ui.dp(SettingsScreen.this, 8));
                r.addView(res, rlp2);
            }
            if (sel) {
                ImageView check = new ImageView(SettingsScreen.this);
                check.setImageResource(R.drawable.ic_check);
                check.setColorFilter(Ui.PRIMARY);
                r.addView(check, new LinearLayout.LayoutParams(
                        Ui.dp(SettingsScreen.this, 20), Ui.dp(SettingsScreen.this, 20)));
            }
            r.setContentDescription(Ui.iso(pa[1]));
            r.setSelected(sel);
            r.setFocusable(true);
            SoftUi.pressScale(r);
            r.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (locked()) return;
                    // Manual choice = auto-pick OFF until toggled back on.
                    prefs.edit().putString(
                            "windscribe_amnezia_preset", pa[0])
                            .putBoolean("windscribe_amnezia_autopick", false)
                            .apply();
                    refreshWsProtocol();
                    refreshWsList();
                    refreshLocks();
                }
            });
            lockable.add(r);
            // Staggered entrance so scanned/selected rows read as a
            // sequence, not a static dump.
            r.setAlpha(0f);
            r.setTranslationY(Ui.dp(SettingsScreen.this, 14));
            r.animate().alpha(1f).translationY(0f)
                    .setStartDelay(presetIndex * 35L)
                    .setDuration(300)
                    .setInterpolator(new android.view.animation
                            .DecelerateInterpolator())
                    .start();
            presetIndex++;
        }
    }

    /** Parallel preset scan in the chain core; progress lines
     *  stream back and the winner is saved automatically. */
    private void startAmneziaScan() {
        if (locked() || amneziaScanning) return;
        if (WindscribeStore.session(SettingsScreen.this).isEmpty()) {
            Ui.toast(SettingsScreen.this, "اول حساب Windscribe اضافه کن، بعد تست کن",
                    Toast.LENGTH_LONG);
            return;
        }
        amneziaScanning = true;
        amneziaScanResults.clear();
        amneziaBadgeKey = "";
        amneziaScanStatus = "در حال تست همه پروفایل‌ها…";
        refreshWsProtocol();
        refreshLocks();
        new Thread(new Runnable() {
            @Override public void run() {
                String winner = "";
                String winnerTitle = "";
                long winnerRtt = 0;
                String error = null;
                try {
                    JSONObject in = new JSONObject();
                    in.put("session", WindscribeStore.session(
                            SettingsScreen.this));
                    String country = prefs.getString("windscribe_country", "");
                    in.put("country", country == null ? "" : country);
                    in.put("wg_private_key", WindscribeStore.wgPrivateKey(
                            SettingsScreen.this));
                    in.put("device_id", WindscribeStore.deviceId(
                            SettingsScreen.this));
                    in.put("cache_file", WindscribeStore.cacheFile(SettingsScreen.this).getAbsolutePath());
                    final StringBuilder lines = new StringBuilder();
                    final String[] result = new String[3];
                    WindscribeHelper.Result res = WindscribeHelper.runCoreDirect(
                            SettingsScreen.this, "ws-amnezia-scan", in,
                            new WindscribeHelper.LineCallback() {
                                @Override public void onLine(String line) {
                                    try {
                                        if (line.startsWith("[ws-wg-key] ")) {
                                            JSONObject k = new JSONObject(
                                                    line.substring(12));
                                            WindscribeStore.saveWgKey(
                                                    SettingsScreen.this,
                                                    k.optString("private_key"),
                                                    k.optString("public_key"));
                                        } else if (line.startsWith(
                                                "[ws-amnezia-progress] ")) {
                                            JSONObject pr = new JSONObject(
                                                    line.substring(22));
                                            String letter = pr.optString("preset")
                                                    .toUpperCase();
                                            String resTxt = pr.optBoolean("ok")
                                                    ? "✓ " + pr.optLong("rtt_ms") + "ms"
                                                    : "✗";
                                            lines.append(letter).append(" ")
                                                    .append(resTxt).append("   ");
                                            final String txt = "در حال تست… "
                                                    + pr.optInt("done") + " از "
                                                    + pr.optInt("total") + "\n"
                                                    + lines.toString().trim();
                                            final String presetKey =
                                                    pr.optString("preset");
                                            hostActivity.runOnUiThread(new Runnable() {
                                                @Override public void run() {
                                                    amneziaScanStatus = txt;
                                                    amneziaScanResults.put(
                                                            presetKey, resTxt);
                                                    // Status line only:
                                                    // rebuilding the whole
                                                    // protocol box per
                                                    // profile killed the
                                                    // pulse + janked.
                                                    if (amneziaStatusView != null) {
                                                        amneziaStatusView.setText(
                                                                I18n.tr(txt));
                                                    }
                                                }
                                            });
                                        } else if (line.startsWith(
                                                "[ws-amnezia-result] ")) {
                                            JSONObject rr = new JSONObject(
                                                    line.substring(20));
                                            result[0] = rr.optString("winner");
                                            result[1] = rr.optString("title");
                                            result[2] = String.valueOf(
                                                    rr.optLong("rtt_ms"));
                                        }
                                    } catch (Throwable ignored) {}
                                }
                            });
                    if (result[0] != null) {
                        winner = result[0];
                        winnerTitle = result[1];
                        winnerRtt = Long.parseLong(result[2]);
                    } else {
                        error = res.error;
                    }
                } catch (Throwable t) {
                    error = "خطا: " + t.getMessage();
                }
                final String w = winner, wt = winnerTitle, err = error;
                final long wrtt = winnerRtt;
                hostActivity.runOnUiThread(new Runnable() {
                    @Override public void run() {
                        amneziaScanning = false;
                        if (w != null && !w.isEmpty()) {
                            prefs.edit()
                                    .putString("windscribe_amnezia_preset", w)
                                    .putString("windscribe_protocol", "amnezia")
                                    .putBoolean("windscribe_protocol_explicit_v219", true)
                                    .apply();
                            amneziaScanStatus = "بهترین پروفایل انتخاب شد: "
                                    + Ui.iso(wt) + " (" + wrtt + "ms)"
                                    + " — هنگام اتصال هم خودش بهترین را انتخاب می‌کند";
                            Ui.toast(SettingsScreen.this,
                                    "پروفایل " + w.toUpperCase()
                                    + " انتخاب شد", Toast.LENGTH_LONG);
                        } else if (err != null && !err.isEmpty()) {
                            amneziaScanStatus = "تست انجام نشد: " + err
                                    + " — پروفایل قبلی سر جایش ماند";
                        } else {
                            amneziaScanStatus = "هیچ پروفایلی روی این شبکه "
                                    + "جواب نداد — پروفایل قبلی سر جایش ماند. "
                                    + "با TCP وصل شو یا شبکه را عوض کن و دوباره تست کن";
                        }
                        refreshWsProtocol();
                        refreshWsList();
                        refreshLocks();
                    }
                });
            }
        }, "amnezia-scan").start();
    }


    /**
     * Proton account (paid or free) inside VPN Accounts. Login is
     * SRP: the password is never sent or stored. The account
     * session is separate from the guest session; using it flips
     * proton_mode to "account" and the paid-tier server directory
     * (MaxTier) drives locations. FIDO2-only accounts cannot sign
     * in here yet — said plainly, not faked.
     */
    /**
     * v2.31 creative compact intro: one short line + fact
     * chips, replacing the big paragraph blocks Hojjat
     * called ugly/cluttered. Flat palette, RTL-safe.
     */
    private void introChips(LinearLayout col, String line,
                            String... chips) {
        LinearLayout card = new LinearLayout(SettingsScreen.this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setLayoutDirection(I18n.dir());
        card.setBackground(Ui.rounded(Ui.SURFACE, Ui.OUTLINE, 18,
                SettingsScreen.this));
        Ui.pad(card, SettingsScreen.this, 14, 12, 14, 12);
        LinearLayout.LayoutParams clp0 = match();
        clp0.topMargin = Ui.dp(SettingsScreen.this, 12);
        col.addView(card, clp0);
        TextView t = Ui.text(SettingsScreen.this, line, 13.5f,
                Ui.TEXT, true);
        card.addView(t, match());
        // Chips wrap three per row so a fourth fact (Mozilla
        // web-only) never overflows a narrow screen.
        LinearLayout row = null;
        for (int i = 0; i < chips.length; i++) {
            if (i % 3 == 0) {
                row = new LinearLayout(SettingsScreen.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setLayoutDirection(I18n.dir());
                LinearLayout.LayoutParams rlp = match();
                rlp.topMargin = Ui.dp(SettingsScreen.this, 8);
                card.addView(row, rlp);
            }
            TextView c = Ui.text(SettingsScreen.this, chips[i], 11.5f,
                    Ui.ON_PRIMARY_CONTAINER, true);
            Ui.center(c);
            SoftUi.tabular(c);
            c.setBackground(Ui.rounded(Ui.PRIMARY_CONTAINER, 0, 999,
                    SettingsScreen.this));
            Ui.pad(c, SettingsScreen.this, 10, 4, 10, 4);
            LinearLayout.LayoutParams clp =
                    new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT);
            clp.setMarginEnd(Ui.dp(SettingsScreen.this, 6));
            row.addView(c, clp);
        }
    }

    private void buildProtonAccountSection(LinearLayout col) {
        introChips(col, "سرورهای پولی پروتون",
                "حساب مهمان می‌ماند", "پسورد ذخیره نمی‌شود");
        LinearLayout card = section(col, R.drawable.ic_shield,
                "حساب پروتون", true);
        protonAccountStatus = Ui.text(SettingsScreen.this, "", 12.5f, Ui.MUTED, false);
        protonAccountStatus.setLineSpacing(0, 1.35f);
        LinearLayout.LayoutParams slp = match();
        slp.topMargin = Ui.dp(SettingsScreen.this, 10);
        card.addView(protonAccountStatus, slp);

        protonUserInput = input("نام کاربری یا ایمیل Proton", 48);
        protonUserInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        protonUserInput.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        protonUserInput.setTextDirection(View.TEXT_DIRECTION_LTR);
        protonUserInput.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        card.addView(protonUserInput);
        protonPassInput = input("پسورد (ذخیره نمی‌شود)", 48);
        protonPassInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        protonPassInput.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        protonPassInput.setTextDirection(View.TEXT_DIRECTION_LTR);
        protonPassInput.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        card.addView(protonPassInput);
        protonTotpInput = input("کد دومرحله‌ای (اگر داری)", 48);
        protonTotpInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        protonTotpInput.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        protonTotpInput.setTextDirection(View.TEXT_DIRECTION_LTR);
        protonTotpInput.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        card.addView(protonTotpInput);

        protonLoginButton = filledButton("ورود و افزودن حساب");
        LinearLayout.LayoutParams blp = match();
        blp.topMargin = Ui.dp(SettingsScreen.this, 14);
        blp.height = Ui.dp(SettingsScreen.this, 48);
        card.addView(protonLoginButton, blp);
        lockable.add(protonLoginButton);
        protonLoginButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startProtonLogin(); }
        });

        protonUseButton = tonalButton("استفاده از این حساب");
        LinearLayout.LayoutParams ulp = match();
        ulp.topMargin = Ui.dp(SettingsScreen.this, 10);
        ulp.height = Ui.dp(SettingsScreen.this, 48);
        card.addView(protonUseButton, ulp);
        lockable.add(protonUseButton);
        protonUseButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (locked() || !ProtonHelper.accountExists(SettingsScreen.this)) return;
                useProtonAccount();
                refreshProtonAccount();
                refreshMenuValues();
            }
        });

        protonRemoveButton = errorButton("حذف حساب پروتون");
        LinearLayout.LayoutParams rlp = match();
        rlp.topMargin = Ui.dp(SettingsScreen.this, 10);
        rlp.height = Ui.dp(SettingsScreen.this, 48);
        card.addView(protonRemoveButton, rlp);
        lockable.add(protonRemoveButton);
        protonRemoveButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (locked() || protonLoginBusy) return;
                boolean ok = ProtonHelper.deleteAccount(SettingsScreen.this);
                if (ok && ProtonHelper.accountMode(SettingsScreen.this)) {
                    // Back to guest; guest session was never touched.
                    prefs.edit().putString("proton_mode", "guest").apply();
                }
                Ui.toast(SettingsScreen.this, ok
                        ? "حساب پروتون حذف شد" : "حذف حساب پروتون نشد",
                        Toast.LENGTH_SHORT);
                refreshProtonAccount();
                refreshMenuValues();
            }
        });
        refreshProtonAccount();
    }

    private void useProtonAccount() {
        prefs.edit().putString("proton_mode", "account")
                .putBoolean("change_ip_on", true).apply();
        if (!prefs.contains("proton_path")) {
            prefs.edit().putString("proton_path", "warp").apply();
        }
        AetherVpnService.setExitMode(prefs, "proton");
    }

    private void refreshProtonAccount() {
        if (protonAccountStatus == null) return;
        boolean exists = ProtonHelper.accountExists(SettingsScreen.this);
        boolean active = exists && ProtonHelper.accountMode(SettingsScreen.this);
        if (exists) {
            int tier = ProtonHelper.accountMaxTier(SettingsScreen.this);
            protonAccountStatus.setText(Ui.iso(
                    ProtonHelper.accountUsername(SettingsScreen.this))
                    + " — " + I18n.tr(tier > 0 ? "حساب پولی" : "حساب رایگان")
                    + (active ? " — " + I18n.tr("در حال استفاده") : ""));
        } else {
            protonAccountStatus.setText(I18n.tr("هنوز حسابی اضافه نشده"));
        }
        if (protonUseButton != null) {
            protonUseButton.setVisibility(exists && !active
                    ? View.VISIBLE : View.GONE);
        }
        if (protonRemoveButton != null) {
            protonRemoveButton.setVisibility(exists ? View.VISIBLE : View.GONE);
        }
        if (protonLoginButton != null && !protonLoginBusy) {
            protonLoginButton.setText(I18n.tr(exists
                    ? "ورود دوباره" : "ورود و افزودن حساب"));
        }
    }

    private void startProtonLogin() {
        if (locked() || protonLoginBusy) return;
        final String user = protonUserInput.getText().toString().trim();
        final String pass = protonPassInput.getText().toString();
        final String totp = protonTotpInput.getText().toString().trim();
        if (user.isEmpty() || pass.isEmpty()) {
            protonAccountStatus.setText(I18n.tr(
                    "نام کاربری و پسورد را وارد کن"));
            return;
        }
        protonLoginBusy = true;
        protonLoginButton.setEnabled(false);
        protonAccountStatus.setText(I18n.tr("در حال ورود به حساب پروتون…"));
        new Thread(new Runnable() {
            @Override public void run() {
                final String error = ProtonHelper.runAccountLogin(
                        SettingsScreen.this, user, pass, totp);
                hostActivity.runOnUiThread(new Runnable() {
                    @Override public void run() {
                        protonLoginBusy = false;
                        protonLoginButton.setEnabled(!locked());
                        if (error == null) {
                            protonPassInput.setText("");
                            protonTotpInput.setText("");
                            useProtonAccount();
                            Ui.toast(SettingsScreen.this,
                                    "حساب پروتون اضافه شد", Toast.LENGTH_SHORT);
                            refreshProtonAccount();
                        } else if (error.contains("proton-2fa-required")) {
                            protonAccountStatus.setText(I18n.tr(
                                    "کد دومرحله‌ای را وارد کن و دوباره بزن"));
                            protonTotpInput.requestFocus();
                        } else if (error.contains("proton-fido2-only")) {
                            protonAccountStatus.setText(I18n.tr(
                                    "این حساب فقط کلید امنیتی دارد و فعلاً اینجا وارد نمی‌شود"));
                        } else {
                            protonAccountStatus.setText(error);
                        }
                        refreshMenuValues();
                        refreshLocks();
                    }
                });
            }
        }, "proton-account-login").start();
    }

    private void buildWindscribeSection(LinearLayout col) {
        // Accounts first: profiles, quota, add-account.
        LinearLayout accounts = section(col, R.drawable.ic_user, "حساب‌ها", true);
        wsProfilesBox = new LinearLayout(SettingsScreen.this);
        wsProfilesBox.setOrientation(LinearLayout.VERTICAL);
        accounts.addView(wsProfilesBox);
        wsAccountStatus = Ui.text(SettingsScreen.this, "", 12.5f, Ui.MUTED, false);
        wsAccountStatus.setLineSpacing(0, 1.35f);
        LinearLayout.LayoutParams waslp = match();
        waslp.topMargin = Ui.dp(SettingsScreen.this, 10);
        accounts.addView(wsAccountStatus, waslp);
        boolean hasProfile = !WindscribeStore.profiles(SettingsScreen.this).isEmpty();
        wsAddButton = hasProfile ? tonalButton("افزودن حساب")
                : filledButton("افزودن حساب");
        LinearLayout.LayoutParams ablp = match();
        ablp.topMargin = Ui.dp(SettingsScreen.this, 12);
        ablp.height = Ui.dp(SettingsScreen.this, 48);
        accounts.addView(wsAddButton, ablp);
        lockable.add(wsAddButton);
        wsAddButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (locked() || wsLoginBusy) return;
                if (WindscribeStore.profiles(SettingsScreen.this).size()
                        >= WindscribeStore.MAX_ACCOUNTS) {
                    Ui.toast(SettingsScreen.this,
                            "حداکثر ۱۰ حساب Windscribe می‌شود اضافه کرد",
                            Toast.LENGTH_LONG);
                    return;
                }
                openWsLoginSheet();
            }
        });
        refreshWsProfiles();

        // Connection method second, collapsed by default: the
        // row shows the current method, tapping expands the
        // protocol choices (progressive disclosure).
        LinearLayout method = section(col, R.drawable.ic_route, "روش اتصال");
        wsProtoBox = new LinearLayout(SettingsScreen.this);
        wsProtoBox.setOrientation(LinearLayout.VERTICAL);
        wsProtoBox.setVisibility(View.GONE);
        TextView[] methodHint = new TextView[1];
        method.addView(disclosureRow(R.drawable.ic_route, "روش اتصال",
                wsProtocolLabel(), wsProtoBox, methodHint));
        wsMethodHint = methodHint[0];
        method.addView(wsProtoBox);
        refreshWsProtocol();

        // Manual config import belongs on the Windscribe page,
        // not in general Advanced settings.
        LinearLayout importCard = section(col, R.drawable.ic_layers,
                "ایمپورت کانفیگ Windscribe");
        buildWsImportSection(importCard);
    }

    private void refreshWsProfiles() {
        if (wsProfilesBox == null) return;
        String switched = WindscribeStore.ensureUsableProfile(SettingsScreen.this);
        if (switched != null) {
            Ui.toast(SettingsScreen.this, "حجم پروفایل قبلی تمام شد — سوییچ شد به " + switched,
                    Toast.LENGTH_LONG);
        }
        wsProfilesBox.removeAllViews();
        java.util.List<WindscribeStore.Profile> list = WindscribeStore.profiles(SettingsScreen.this);
        if (list.isEmpty()) {
            TextView empty = Ui.text(SettingsScreen.this, "هنوز حسابی اضافه نشده",
                    12.5f, Ui.MUTED, false);
            LinearLayout.LayoutParams elp = match();
            elp.topMargin = Ui.dp(SettingsScreen.this, 12);
            wsProfilesBox.addView(empty, elp);
            if (wsAddButton != null) wsAddButton.setVisibility(View.VISIBLE);
            return;
        }
        for (final WindscribeStore.Profile pr : list) {
            LinearLayout r = new LinearLayout(SettingsScreen.this);
            r.setOrientation(LinearLayout.VERTICAL);
            r.setLayoutDirection(I18n.dir());
            r.setBackground(Ui.rounded(pr.active ? Ui.PRIMARY_CONTAINER
                    : android.graphics.Color.TRANSPARENT, 0, 16, SettingsScreen.this));
            Ui.pad(r, SettingsScreen.this, 12, 10, 12, 10);
            LinearLayout.LayoutParams rlp = match();
            rlp.topMargin = Ui.dp(SettingsScreen.this, 8);
            wsProfilesBox.addView(r, rlp);
            LinearLayout head = row();
            r.addView(head, match());
            head.addView(iconBadge(R.drawable.ic_user,
                    pr.active ? Ui.SURFACE : Ui.ICON_BG, Ui.PRIMARY));
            TextView name = Ui.text(SettingsScreen.this, Ui.iso(pr.username), 15,
                    pr.active ? Ui.ON_PRIMARY_CONTAINER : Ui.TEXT, true);
            name.setSingleLine(true);
            name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams nlp2 = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            nlp2.setMarginStart(Ui.dp(SettingsScreen.this, 10));
            head.addView(name, nlp2);
            TextView planBadge = Ui.text(SettingsScreen.this, pr.premium() ? "Pro" : "رایگان",
                    11, pr.premium() ? Ui.ON_PRIMARY
                            : Ui.ON_PRIMARY_CONTAINER, true);
            Ui.center(planBadge);
            planBadge.setBackground(Ui.rounded(pr.premium()
                    ? Ui.PRIMARY_FILL
                    : Ui.PRIMARY_CONTAINER, 0, 999, SettingsScreen.this));
            Ui.pad(planBadge, SettingsScreen.this, 9, 3, 9, 3);
            head.addView(planBadge);
            if (pr.active) {
                ImageView check = new ImageView(SettingsScreen.this);
                check.setImageResource(R.drawable.ic_check);
                check.setColorFilter(Ui.PRIMARY);
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                        Ui.dp(SettingsScreen.this, 20), Ui.dp(SettingsScreen.this, 20));
                clp.setMarginStart(Ui.dp(SettingsScreen.this, 6));
                head.addView(check, clp);
            }
            // Remaining quota (real stored plan, never hardcoded).
            String quota;
            if (pr.premium()) {
                quota = "بدون سقف حجم";
            } else if (pr.max() > 0) {
                double leftGb = pr.remaining() / 1073741824.0;
                double maxGb = pr.max() / 1073741824.0;
                quota = Ui.faDigits(String.format(java.util.Locale.US,
                        "%.1f گیگ از %.0f گیگ مانده", leftGb, maxGb))
                        + (pr.exhausted() ? " — حجم تمام شده" : "");
            } else {
                quota = "حجم هنوز خوانده نشده — به‌روزرسانی را بزن";
            }
            TextView quotaTv = Ui.text(SettingsScreen.this, quota, 12.5f,
                    pr.exhausted() ? Ui.ERROR : Ui.MUTED, false);
            LinearLayout.LayoutParams qlp = match();
            qlp.topMargin = Ui.dp(SettingsScreen.this, 6);
            qlp.setMarginStart(Ui.dp(SettingsScreen.this, 52));
            SoftUi.tabular(quotaTv);
            r.addView(quotaTv, qlp);
            if (!pr.premium() && pr.max() > 0) {
                android.widget.ProgressBar bar = new android.widget.ProgressBar(
                        SettingsScreen.this, null, android.R.attr.progressBarStyleHorizontal);
                bar.setMax(1000);
                bar.setProgress((int) Math.min(1000, pr.used() * 1000 / pr.max()));
                SoftUi.softProgress(bar,
                        pr.exhausted() ? Ui.ERROR : Ui.PRIMARY);
                bar.setLayoutDirection(I18n.dir());
                LinearLayout.LayoutParams blp = match();
                blp.topMargin = Ui.dp(SettingsScreen.this, 6);
                blp.setMarginStart(Ui.dp(SettingsScreen.this, 52));
                r.addView(bar, blp);
            }
            LinearLayout actions = row();
            LinearLayout.LayoutParams alp = match();
            alp.topMargin = Ui.dp(SettingsScreen.this, 8);
            alp.setMarginStart(Ui.dp(SettingsScreen.this, 52));
            r.addView(actions, alp);
            Button refresh = tonalButton("به‌روزرسانی");
            refresh.setMinHeight(Ui.dp(SettingsScreen.this, 36));
            actions.addView(refresh, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            lockable.add(refresh);
            refresh.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (locked()) return;
                    WindscribeStore.setActiveProfile(SettingsScreen.this, pr.id);
                    refreshWsProfiles();
                    refreshWsAccount(true);
                }
            });
            Button remove = errorButton("حذف");
            remove.setMinHeight(Ui.dp(SettingsScreen.this, 36));
            LinearLayout.LayoutParams rmlp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            rmlp.setMarginStart(Ui.dp(SettingsScreen.this, 8));
            actions.addView(remove, rmlp);
            lockable.add(remove);
            remove.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (locked()) return;
                    WindscribeStore.removeProfile(SettingsScreen.this, pr.id);
                    if (WindscribeStore.profiles(SettingsScreen.this).isEmpty()
                            && "windscribe".equals(AetherVpnService.exitMode(prefs))) {
                        AetherVpnService.setExitMode(prefs, "off");
                    }
                    refreshWsProfiles();
                    refreshWsList();
                    Ui.toast(SettingsScreen.this, "پروفایل حذف شد",
                            Toast.LENGTH_SHORT);
                }
            });
            r.setContentDescription(Ui.iso(pr.username));
            r.setSelected(pr.active);
            r.setFocusable(true);
            SoftUi.pressScale(r);
            r.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (locked()) return;
                    WindscribeStore.setActiveProfile(SettingsScreen.this, pr.id);
                    AetherVpnService.setExitMode(prefs, "windscribe");
                    refreshWsProfiles();
                    refreshLocks();
                }
            });
            lockable.add(r);
        }
        if (wsAddButton != null) {
            boolean full = list.size() >= WindscribeStore.MAX_ACCOUNTS;
            wsAddButton.setVisibility(full ? View.GONE : View.VISIBLE);
            if (wsAccountStatus != null && full) {
                wsAccountStatus.setText(I18n.tr(
                        "به سقف ۱۰ حساب رسیدی — برای افزودن، اول یکی را حذف کن"));
            }
        }
        Ui.fontTree(SettingsScreen.this, wsProfilesBox);
    }

    private EditText input(String hint, int heightDp) {
        EditText e = new EditText(SettingsScreen.this);
        e.setHint(I18n.tr(hint));
        e.setLayoutDirection(I18n.dir());
        e.setTextDirection(I18n.textDir());
        e.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        e.setTextSize(14.5f);
        e.setTextColor(Ui.TEXT);
        e.setHintTextColor(Ui.MUTED);
        e.setTypeface(Ui.font(SettingsScreen.this, false));
        e.setBackground(Ui.rounded(Ui.SURFACE, Ui.OUTLINE,
                DesignTokens.RADIUS_CONTROL, SettingsScreen.this));
        Ui.pad(e, SettingsScreen.this, 16, 12, 16, 12);
        final EditText field = e;
        e.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override public void onFocusChange(View v, boolean hasFocus) {
                field.setBackground(Ui.rounded(Ui.SURFACE,
                        hasFocus ? Ui.PRIMARY : Ui.OUTLINE,
                        DesignTokens.RADIUS_CONTROL, SettingsScreen.this));
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(SettingsScreen.this, heightDp));
        lp.topMargin = Ui.dp(SettingsScreen.this, 8);
        e.setLayoutParams(lp);
        return e;
    }

    private String wsProtocolLabel() {
        String v = AetherVpnService.windscribeProtocol(prefs);
        if ("tcp".equals(v)) return "TCP";
        if ("amnezia".equals(v)) return AetherVpnService
                .windscribeAmneziaAutoPick(prefs)
                ? "AmneziaWG (خودکار)"
                : "AmneziaWG (" + AetherVpnService
                        .windscribeAmneziaPresetHint(prefs)
                        .toUpperCase(java.util.Locale.US) + ")";
        if ("ikev2".equals(v)) return "IKEv2";
        return "خودکار: IKEv2، بعد AmneziaWG، TCP آخرین راه";
    }

    private void refreshWsList() {
        if (wsListBox == null) return;
        wsListBox.removeAllViews();
        List<WindscribeStore.Entry> list = WindscribeStore.entries(SettingsScreen.this);
        Map<String, Integer> counts = new LinkedHashMap<String, Integer>();
        for (WindscribeStore.Entry e : list) {
            Integer n = counts.get(e.country);
            counts.put(e.country, n == null ? 1 : n + 1);
        }
        if (wsStatus != null) {
            String user = WindscribeStore.username(SettingsScreen.this);
            boolean hasSession = !WindscribeStore.session(SettingsScreen.this).isEmpty();
            wsStatus.setText(I18n.tr(list.isEmpty()
                    ? (hasSession ? "خروج Windscribe فعال است (" + wsProtocolLabel() + ")"
                            : "هنوز وارد نشده‌ای و کانفیگی هم وارد نشده")
                    : Ui.faNum(list.size()) + " کانفیگ فرعی در " + Ui.faNum(counts.size()) + " کشور ذخیره شده"
                            + (user.isEmpty() ? "" : " — حساب: " + user)));
        }
        for (final Map.Entry<String, Integer> en : counts.entrySet()) {
            LinearLayout r = row();
            r.setBackground(Ui.rounded(android.graphics.Color.TRANSPARENT, 0, 12, SettingsScreen.this));
            Ui.pad(r, SettingsScreen.this, 12, 9, 12, 9);
            LinearLayout.LayoutParams rlp = match();
            rlp.topMargin = Ui.dp(SettingsScreen.this, 8);
            wsListBox.addView(r, rlp);
            TextView label = Ui.text(SettingsScreen.this,
                    flagEmoji(en.getKey()) + "  " + countryName(en.getKey())
                            + " — " + Ui.faNum(en.getValue()) + " سرور",
                    13, Ui.TEXT, false);
            r.addView(label, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            ImageView trash = new ImageView(SettingsScreen.this);
            trash.setImageResource(R.drawable.ic_trash);
            trash.setColorFilter(Ui.DANGER);
            trash.setContentDescription(I18n.tr("حذف کشور"));
            trash.setFocusable(true);
            Ui.pad(trash, SettingsScreen.this, 9, 9, 9, 9);
            SoftUi.pressScale(trash);
            r.addView(trash, new LinearLayout.LayoutParams(Ui.dp(SettingsScreen.this, 38), Ui.dp(SettingsScreen.this, 38)));
            trash.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (locked()) return;
                    WindscribeStore.removeCountry(SettingsScreen.this, en.getKey());
                    refreshWsList();
                }
            });
            lockable.add(trash);
        }
    }

    // ------------------------------------------------ Windscribe account

    private String wsPlanText(JSONObject plan) {
        if (plan == null) return "";
        return plan.optBoolean("premium", false) ? "پلن Pro" : "پلن رایگان";
    }

    /**
     * Login bottom sheet (Panir Market style): handle + title header
     * drags down to dismiss (rubber-band up), fields scroll, footer
     * stays fixed. The login button takes exactly one click: it
     * disables at once and morphs into a spinner + progress bar so
     * the user sees the tap registered; failure morphs it back with
     * the honest error inside the sheet, success closes the sheet.
     * Login is never auto-retried; password is never stored/logged.
     */
    private void openWsLoginSheet() {
        if (wsLoginDialog != null && wsLoginDialog.isShowing()) return;
        final android.app.Dialog dialog = new android.app.Dialog(hostActivity);
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        wsLoginDialog = dialog;
        final LinearLayout sheet = new LinearLayout(SettingsScreen.this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setLayoutDirection(I18n.dir());
        sheet.setBackground(Ui.topRounded(Ui.SURFACE, Ui.OUTLINE,
                DesignTokens.RADIUS_SHEET_TOP, SettingsScreen.this));
        Ui.pad(sheet, SettingsScreen.this, DesignTokens.SCREEN_PADDING, 10,
                DesignTokens.SCREEN_PADDING, 20);
        wsLoginSheet = sheet;

        LinearLayout head = new LinearLayout(SettingsScreen.this);
        head.setOrientation(LinearLayout.VERTICAL);
        head.setLayoutDirection(I18n.dir());
        sheet.addView(head, match());
        View handle = new View(SettingsScreen.this);
        handle.setBackground(Ui.rounded(Ui.OUTLINE, 0, 999, SettingsScreen.this));
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                Ui.dp(SettingsScreen.this, 40), Ui.dp(SettingsScreen.this, 5));
        hlp.gravity = Gravity.CENTER_HORIZONTAL;
        hlp.bottomMargin = Ui.dp(SettingsScreen.this, 12);
        head.addView(handle, hlp);
        LinearLayout titleRow = row();
        head.addView(titleRow, match());
        titleRow.addView(SoftUi.iconBadge(SettingsScreen.this, R.drawable.ic_lock, 2));
        TextView title = Ui.text(SettingsScreen.this, "ورود به Windscribe", 16, Ui.TEXT, true);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginStart(Ui.dp(SettingsScreen.this, 10));
        titleRow.addView(title, tlp);
        head.setOnTouchListener(new View.OnTouchListener() {
            private float startY;
            @Override public boolean onTouch(View v, MotionEvent e) {
                if (wsLoginBusy) return true;
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        startY = e.getRawY();
                        sheet.animate().cancel();
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        float dy = e.getRawY() - startY;
                        sheet.setTranslationY(dy >= 0 ? dy : dy * 0.25f);
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (sheet.getTranslationY() > Ui.dp(SettingsScreen.this, 90)) {
                            sheet.animate().translationY(sheet.getHeight())
                                    .alpha(0.4f).setDuration(240)
                                    .setInterpolator(new android.view.animation
                                            .AccelerateInterpolator())
                                    .withEndAction(new Runnable() {
                                        @Override public void run() {
                                            dialog.dismiss();
                                        }
                                    }).start();
                        } else {
                            sheet.animate().translationY(0f).alpha(1f)
                                    .setDuration(320)
                                    .setInterpolator(new android.view.animation
                                            .DecelerateInterpolator())
                                    .start();
                        }
                        return true;
                    default:
                        return false;
                }
            }
        });

        ScrollView scroll = new ScrollView(SettingsScreen.this);
        scroll.setLayoutDirection(I18n.dir());
        LinearLayout body = new LinearLayout(SettingsScreen.this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setLayoutDirection(I18n.dir());
        scroll.addView(body, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT,
                ScrollView.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams sclp = match();
        sclp.topMargin = Ui.dp(SettingsScreen.this, 6);
        sheet.addView(scroll, sclp);

        TextView hint = Ui.text(SettingsScreen.this,
                "حساب رایگان هم قبول است؛ پسورد ذخیره نمی‌شود",
                12, Ui.MUTED, false);
        hint.setLineSpacing(0, 1.35f);
        LinearLayout.LayoutParams hintLp = match();
        hintLp.topMargin = Ui.dp(SettingsScreen.this, 8);
        body.addView(hint, hintLp);
        wsUserInput = input("نام کاربری Windscribe (نه ایمیل)", 48);
        wsUserInput.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        wsUserInput.setTextDirection(View.TEXT_DIRECTION_LTR);
        wsUserInput.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        body.addView(wsUserInput);
        wsPassInput = input("پسورد (ذخیره نمی‌شود)", 48);
        wsPassInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        wsPassInput.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        wsPassInput.setTextDirection(View.TEXT_DIRECTION_LTR);
        wsPassInput.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        body.addView(wsPassInput);
        wsCodeInput = input("کد دومرحله‌ای (اگر داری)", 48);
        wsCodeInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        wsCodeInput.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        wsCodeInput.setTextDirection(View.TEXT_DIRECTION_LTR);
        wsCodeInput.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        body.addView(wsCodeInput);
        wsLoginError = Ui.text(SettingsScreen.this, "", 12.5f, Ui.ERROR, false);
        wsLoginError.setLineSpacing(0, 1.35f);
        wsLoginError.setVisibility(View.GONE);
        LinearLayout.LayoutParams elp = match();
        elp.topMargin = Ui.dp(SettingsScreen.this, 10);
        body.addView(wsLoginError, elp);

        // Fixed footer: button morphs into spinner + progress bar.
        android.widget.FrameLayout morph = new android.widget.FrameLayout(SettingsScreen.this);
        LinearLayout.LayoutParams mlp = match();
        mlp.topMargin = Ui.dp(SettingsScreen.this, 14);
        mlp.height = Ui.dp(SettingsScreen.this, 52);
        sheet.addView(morph, mlp);
        wsLoginButton = filledButton("ورود و افزودن حساب");
        morph.addView(wsLoginButton, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        wsLoginProgress = new LinearLayout(SettingsScreen.this);
        wsLoginProgress.setOrientation(LinearLayout.VERTICAL);
        wsLoginProgress.setGravity(Gravity.CENTER);
        wsLoginProgress.setLayoutDirection(I18n.dir());
        wsLoginProgress.setBackground(Ui.rounded(Ui.PRIMARY_CONTAINER, 0, 999, SettingsScreen.this));
        wsLoginProgress.setVisibility(View.GONE);
        LinearLayout spinRow = row();
        spinRow.setGravity(Gravity.CENTER);
        android.widget.ProgressBar spinner = new android.widget.ProgressBar(SettingsScreen.this);
        SoftUi.softProgress(spinner, Ui.PRIMARY);
        spinRow.addView(spinner, new LinearLayout.LayoutParams(
                Ui.dp(SettingsScreen.this, 20), Ui.dp(SettingsScreen.this, 20)));
        wsLoginProgressText = Ui.text(SettingsScreen.this, "در حال ورود…", 13.5f,
                Ui.ON_PRIMARY_CONTAINER, true);
        LinearLayout.LayoutParams ptlp = wrap();
        ptlp.setMarginStart(Ui.dp(SettingsScreen.this, 10));
        spinRow.addView(wsLoginProgressText, ptlp);
        wsLoginProgress.addView(spinRow, match());
        android.widget.ProgressBar bar = new android.widget.ProgressBar(SettingsScreen.this, null,
                android.R.attr.progressBarStyleHorizontal);
        bar.setIndeterminate(true);
        SoftUi.softProgress(bar, Ui.PRIMARY);
        LinearLayout.LayoutParams barLp = match();
        barLp.topMargin = Ui.dp(SettingsScreen.this, 4);
        barLp.setMarginStart(Ui.dp(SettingsScreen.this, 28));
        barLp.setMarginEnd(Ui.dp(SettingsScreen.this, 28));
        wsLoginProgress.addView(bar, barLp);
        morph.addView(wsLoginProgress, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        wsLoginButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startWsLogin(); }
        });

        dialog.setContentView(sheet);
        android.view.Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(
                    android.graphics.Color.TRANSPARENT));
            w.setGravity(Gravity.BOTTOM);
            w.setLayout(android.view.WindowManager.LayoutParams.MATCH_PARENT,
                    android.view.WindowManager.LayoutParams.WRAP_CONTENT);
            w.setDimAmount(0.35f);
            w.setSoftInputMode(android.view.WindowManager.LayoutParams
                    .SOFT_INPUT_ADJUST_RESIZE);
            w.setWindowAnimations(android.R.style.Animation_InputMethod);
        }
        dialog.setOnDismissListener(new android.content.DialogInterface
                .OnDismissListener() {
            @Override public void onDismiss(android.content.DialogInterface d) {
                if (wsPassInput != null) wsPassInput.setText("");
                if (wsLoginDialog == dialog) wsLoginDialog = null;
            }
        });
        Ui.fontTree(SettingsScreen.this, sheet);
        dialog.show();
        sheet.setTranslationY(Ui.dp(SettingsScreen.this, 60));
        sheet.setAlpha(0.6f);
        sheet.animate().translationY(0f).alpha(1f).setDuration(340)
                .setInterpolator(new android.view.animation.DecelerateInterpolator())
                .start();
        wsUserInput.requestFocus();
    }

    /** Busy state: one click only, button morphs to progress. */
    private void setWsLoginBusy(boolean busy, String label) {
        wsLoginBusy = busy;
        if (wsLoginButton == null || wsLoginProgress == null) return;
        wsLoginButton.setEnabled(!busy);
        if (wsUserInput != null) wsUserInput.setEnabled(!busy);
        if (wsPassInput != null) wsPassInput.setEnabled(!busy);
        if (wsCodeInput != null) wsCodeInput.setEnabled(!busy);
        if (wsAddButton != null) wsAddButton.setEnabled(!busy && !locked());
        if (busy) {
            if (label != null && wsLoginProgressText != null) {
                wsLoginProgressText.setText(I18n.tr(label));
            }
            wsLoginButton.animate().alpha(0f).scaleX(0.96f).scaleY(0.9f)
                    .setDuration(220)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator())
                    .withEndAction(new Runnable() {
                        @Override public void run() {
                            if (wsLoginBusy) wsLoginButton.setVisibility(View.INVISIBLE);
                        }
                    }).start();
            wsLoginProgress.setVisibility(View.VISIBLE);
            wsLoginProgress.setAlpha(0f);
            wsLoginProgress.setScaleX(0.96f);
            wsLoginProgress.animate().alpha(1f).scaleX(1f).setDuration(300)
                    .setStartDelay(80)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator())
                    .start();
        } else {
            wsLoginProgress.animate().alpha(0f).setDuration(200)
                    .withEndAction(new Runnable() {
                        @Override public void run() {
                            if (!wsLoginBusy) wsLoginProgress.setVisibility(View.GONE);
                        }
                    }).start();
            wsLoginButton.setVisibility(View.VISIBLE);
            wsLoginButton.setAlpha(0f);
            wsLoginButton.animate().alpha(1f).scaleX(1f).scaleY(1f)
                    .setDuration(280)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator())
                    .start();
        }
    }

    private void wsLoginFailed(String error) {
        setWsLoginBusy(false, null);
        if (wsLoginError != null) {
            wsLoginError.setText(I18n.tr(error));
            wsLoginError.setVisibility(View.VISIBLE);
        }
        if (wsAccountStatus != null) wsAccountStatus.setText(I18n.tr(error));
    }

    private void startWsLogin() {
        if (locked() || wsLoginBusy) return;
        final String user = wsUserInput.getText().toString().trim();
        final String pass = wsPassInput.getText().toString();
        final String code = wsCodeInput.getText().toString().trim();
        if (user.isEmpty() || pass.isEmpty()) {
            if (wsLoginError != null) {
                wsLoginError.setText(I18n.tr("نام کاربری و پسورد لازم است"));
                wsLoginError.setVisibility(View.VISIBLE);
            }
            View target = user.isEmpty() ? wsUserInput : wsPassInput;
            target.requestFocus();
            target.animate().translationX(6f).setDuration(60)
                    .withEndAction(new Runnable() {
                        @Override public void run() {
                            target.animate().translationX(0f).setDuration(120).start();
                        }
                    }).start();
            return;
        }
        if (wsLoginError != null) wsLoginError.setVisibility(View.GONE);
        setWsLoginBusy(true, "در حال ورود…");
        if (wsAccountStatus != null) {
            wsAccountStatus.setText(I18n.tr("در حال ورود… (یک تلاش، بدون تکرار خودکار)"));
        }
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    JSONObject in = new JSONObject();
                    in.put("username", user);
                    in.put("password", pass);
                    final WindscribeHelper.Result r = WindscribeHelper.runCore(
                            SettingsScreen.this, "ws-login-begin", "ws-login", in);
                    hostActivity.runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (r.error != null) {
                                wsLoginFailed(r.error);
                                return;
                            }
                            String token = r.data.optString("token", "");
                            String route = r.data.optString("route", "");
                            String host = r.data.optString("host", "");
                            JSONObject captcha = r.data.optJSONObject("captcha");
                            if (captcha == null) {
                                finishWsLogin(user, pass, token, "",
                                        null, null, code, route, host);
                            } else {
                                if (wsLoginProgressText != null) {
                                    wsLoginProgressText.setText(
                                            I18n.tr("پازل را حل کن…"));
                                }
                                showWsCaptcha(user, pass, token, captcha, code, route, host);
                            }
                        }
                    });
                } catch (Throwable t) {
                    hostActivity.runOnUiThread(new Runnable() {
                        @Override public void run() { wsLoginFailed("خطا در ورود"); }
                    });
                }
            }
        }, "ws-login-begin").start();
    }

    private Bitmap decodeCaptchaImage(String b64) {
        try {
            if (b64 == null || b64.isEmpty()) return null;
            int comma = b64.indexOf(',');
            if (b64.startsWith("data:") && comma >= 0) b64 = b64.substring(comma + 1);
            byte[] raw = Base64.decode(b64, Base64.DEFAULT);
            return BitmapFactory.decodeByteArray(raw, 0, raw.length);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Slider puzzle the user solves by hand; releasing sends it once. */
    private void showWsCaptcha(final String user, final String pass,
                               final String token, JSONObject captcha,
                               final String code, final String route, final String host) {
        String kind = captcha.optString("kind", "slider");
        if ("ascii".equals(kind)) {
            final EditText answer = input("پاسخ پازل", 44);
            AlertDialog asciiDialog = new AlertDialog.Builder(hostActivity)
                    .setTitle(I18n.tr("پازل Windscribe"))
                    .setMessage(captcha.optString("art", ""))
                    .setView(answer)
                    .setPositiveButton(I18n.tr("ارسال"), new android.content.DialogInterface.OnClickListener() {
                        @Override public void onClick(android.content.DialogInterface d, int w) {
                            finishWsLogin(user, pass, token,
                                    answer.getText().toString().trim(), null, null, code, route, host);
                        }
                    })
                    .setNegativeButton(I18n.tr("لغو"),
                            new android.content.DialogInterface.OnClickListener() {
                        @Override public void onClick(
                                android.content.DialogInterface d, int w) {
                            wsLoginFailed("ورود لغو شد");
                        }
                    })
                    .create();
            asciiDialog.setOnCancelListener(new android.content.DialogInterface
                    .OnCancelListener() {
                @Override public void onCancel(android.content.DialogInterface d) {
                    wsLoginFailed("ورود لغو شد");
                }
            });
            asciiDialog.show();
            Ui.styleDialog(SettingsScreen.this, asciiDialog);
            return;
        }
        final Bitmap bg = decodeCaptchaImage(captcha.optString("background", ""));
        final Bitmap piece = decodeCaptchaImage(captcha.optString("slider", ""));
        final int top = captcha.optInt("top", 0);
        if (bg == null || piece == null) {
            wsLoginFailed("پازل درست نیامد — دوباره وارد شو");
            return;
        }
        final AlertDialog dialog = new AlertDialog.Builder(hostActivity)
                .setTitle(I18n.tr("پازل Windscribe"))
                .setMessage(I18n.tr("قطعه را بکش توی جای خالی و رها کن. یک تلاش؛ خودکار تکرار نمی‌شود."))
                .setNegativeButton(I18n.tr("لغو"),
                        new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(
                            android.content.DialogInterface d, int w) {
                        wsLoginFailed("ورود لغو شد");
                    }
                })
                .create();
        dialog.setOnCancelListener(new android.content.DialogInterface
                .OnCancelListener() {
            @Override public void onCancel(android.content.DialogInterface d) {
                wsLoginFailed("ورود لغو شد");
            }
        });
        View stage = new View(SettingsScreen.this) {
            private float leftPx = 0;
            private float lastX = 0;
            private boolean dragging = false;
            private boolean sent = false;
            private final List<Integer> trailX = new ArrayList<Integer>();
            private final List<Integer> trailY = new ArrayList<Integer>();
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

            private float scale() {
                return getWidth() / (float) bg.getWidth();
            }

            @Override
            protected void onMeasure(int wSpec, int hSpec) {
                int w = MeasureSpec.getSize(wSpec);
                int h = Math.round(bg.getHeight() * (w / (float) bg.getWidth()));
                setMeasuredDimension(w, h);
            }

            @Override
            protected void onDraw(Canvas canvas) {
                float sc = scale();
                canvas.drawBitmap(bg, null,
                        new android.graphics.RectF(0, 0, getWidth(), getHeight()), paint);
                float pw = piece.getWidth() * sc;
                float ph = piece.getHeight() * sc;
                canvas.drawBitmap(piece, null,
                        new android.graphics.RectF(leftPx, top * sc,
                                leftPx + pw, top * sc + ph), paint);
            }

            @Override
            public boolean onTouchEvent(MotionEvent e) {
                float sc = scale();
                float span = Math.max(0, getWidth() - piece.getWidth() * sc);
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        dragging = true;
                        lastX = e.getX();
                        trailX.clear();
                        trailY.clear();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        if (!dragging) return true;
                        leftPx = Math.max(0, Math.min(span, leftPx + (e.getX() - lastX)));
                        lastX = e.getX();
                        // Trail samples in display pixels, capped at
                        // 50 like the official extension; both axes
                        // from the same event so counts stay equal.
                        trailX.add(Math.round(leftPx));
                        trailY.add(Math.round(e.getY()));
                        while (trailX.size() > 50) {
                            trailX.remove(0);
                            trailY.remove(0);
                        }
                        invalidate();
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (!dragging || sent) return true;
                        dragging = false;
                        sent = true;
                        String solution = String.valueOf(Math.round(leftPx / sc));
                        dialog.dismiss();
                        finishWsLogin(user, pass, token, solution,
                                new ArrayList<Integer>(trailX),
                                new ArrayList<Integer>(trailY), code, route, host);
                        return true;
                }
                return super.onTouchEvent(e);
            }
        };
        stage.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        dialog.setView(stage);
        dialog.show();
        Ui.styleDialog(SettingsScreen.this, dialog);
    }

    private void finishWsLogin(final String user, final String pass,
                               final String token, final String solution,
                               final List<Integer> trailX, final List<Integer> trailY,
                               final String code, final String route, final String host) {
        if (!wsLoginBusy) setWsLoginBusy(true, "در حال بررسی ورود…");
        else if (wsLoginProgressText != null) {
            wsLoginProgressText.setText(I18n.tr("در حال بررسی ورود…"));
        }
        if (wsAccountStatus != null) wsAccountStatus.setText(I18n.tr("در حال بررسی ورود…"));
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    JSONObject in = new JSONObject();
                    in.put("username", user);
                    in.put("password", pass);
                    in.put("token", token);
                    in.put("solution", solution == null ? "" : solution);
                    JSONArray xs = new JSONArray();
                    JSONArray ys = new JSONArray();
                    if (trailX != null) for (Integer i : trailX) xs.put(i.intValue());
                    if (trailY != null) for (Integer i : trailY) ys.put(i.intValue());
                    in.put("trailX", xs);
                    in.put("trailY", ys);
                    in.put("code2fa", code == null ? "" : code);
                    in.put("route", route == null ? "" : route);
                    in.put("host", host == null ? "" : host);
                    final WindscribeHelper.Result r = WindscribeHelper.runCore(
                            SettingsScreen.this, "ws-login-finish", "ws-session", in);
                    hostActivity.runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (r.error != null) {
                                wsLoginFailed(r.error);
                                return;
                            }
                            String session = r.data.optString("session", "");
                            String name = r.data.optString("username", user);
                            JSONObject plan = r.data.optJSONObject("plan");
                            WindscribeStore.saveSession(SettingsScreen.this,
                                    name, session, plan);
                            AetherVpnService.setExitMode(prefs, "windscribe");
                            setWsLoginBusy(false, null);
                            if (wsLoginDialog != null) wsLoginDialog.dismiss();
                            refreshWsProfiles();
                            refreshWsList();
                            Ui.toast(SettingsScreen.this,
                                    "به Windscribe وارد شدی", Toast.LENGTH_SHORT);
                            refreshWsAccount(false);
                        }
                    });
                } catch (Throwable t) {
                    hostActivity.runOnUiThread(new Runnable() {
                        @Override public void run() { wsLoginFailed("خطا در ورود"); }
                    });
                }
            }
        }, "ws-login-finish").start();
    }

    private void refreshWsAccount(final boolean toast) {
        refreshWsAccount(toast, false);
    }

    private void refreshWsAccount(final boolean toast,
                                  final boolean silent) {
        final String session = WindscribeStore.session(SettingsScreen.this);
        if (session.isEmpty()) return;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    JSONObject in = new JSONObject();
                    in.put("session", session);
                    in.put("cache_file", WindscribeStore.cacheFile(SettingsScreen.this).getAbsolutePath());
                    final WindscribeHelper.Result r = WindscribeHelper.runCore(
                            SettingsScreen.this, "ws-account", "ws-account", in);
                    hostActivity.runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (r.error != null) {
                                if (!silent) wsLoginFailed(r.error);
                                return;
                            }
                            JSONObject plan = r.data.optJSONObject("plan");
                            if (plan != null) WindscribeStore.savePlan(
                                    SettingsScreen.this, plan);
                            JSONArray countries = r.data.optJSONArray("countries");
                            if (countries != null) {
                                WindscribeStore.saveCountries(
                                        SettingsScreen.this, countries);
                                prefs.edit().putString("ws_countries",
                                        countries.toString()).apply();
                            }
                            refreshWsProfiles();
                            refreshWsList();
                            if (toast) {
                                Ui.toast(SettingsScreen.this,
                                        "پلن و کشورها به‌روز شد",
                                        Toast.LENGTH_SHORT);
                            }
                        }
                    });
                } catch (Throwable ignored) {}
            }
        }, "ws-account").start();
    }

    // ------------------------------------------------- menu + pages

    private LinearLayout pageColumn(LinearLayout parent, boolean visible) {
        LinearLayout c = new LinearLayout(SettingsScreen.this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setLayoutDirection(I18n.dir());
        c.setVisibility(visible ? View.VISIBLE : View.GONE);
        parent.addView(c, match());
        return c;
    }

    /** Back row + page title (the page's only header, no duplication). */
    private void pageHeader(LinearLayout col, String title) {
        pageHeader(col, title, null);
    }

    /** Back to a parent page instead of the menu (routing subpages). */
    private void pageHeader(LinearLayout col, String title,
                            final LinearLayout backPage) {
        LinearLayout back = row();
        LinearLayout.LayoutParams blp = match();
        blp.topMargin = Ui.dp(SettingsScreen.this, 16);
        blp.bottomMargin = Ui.dp(SettingsScreen.this, 2);
        col.addView(back, blp);
        ImageView backIcon = new ImageView(SettingsScreen.this);
        backIcon.setImageResource(R.drawable.ic_back);
        backIcon.setColorFilter(Ui.PRIMARY);
        backIcon.setBackground(Ui.rounded(Ui.SURFACE, Ui.OUTLINE, 15, SettingsScreen.this));
        DesignTokens.softShadow(backIcon, Ui.dark(), false);
        Ui.pad(backIcon, SettingsScreen.this, 9, 9, 9, 9);
        backIcon.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        back.addView(backIcon, new LinearLayout.LayoutParams(
                Ui.dp(SettingsScreen.this, 44), Ui.dp(SettingsScreen.this, 44)));
        TextView t = Ui.text(SettingsScreen.this, Ui.iso(title), 26, Ui.TEXT, true);
        t.setLineSpacing(0, 1.3f);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginStart(Ui.dp(SettingsScreen.this, 10));
        back.addView(t, tlp);
        back.setContentDescription(I18n.tr(backPage == null
                ? "برگشت به تنظیمات"
                : "برگشت به مسیریابی"));
        back.setFocusable(true);
        SoftUi.pressScale(back);
        back.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (backPage != null) showPage(backPage);
                else showMenu();
            }
        });
    }

    /**
     * Settings home, redesigned from zero (v2.34, ui-ux-pro-max
     * + Astra consult): a flat control panel, not nested hubs.
     * One brat hero (WARP protocol, the connection decision),
     * then intent groups — Connection / Accounts / App /
     * Support — each a small label over one flat group card.
     * Every row shows its current value; providers open
     * directly, no intermediate hub pages. No descriptions.
     */
    private LinearLayout groupCard(LinearLayout col, String label) {
        TextView lab = Ui.text(SettingsScreen.this, label, 13.5f,
                Ui.PRIMARY, true);
        lab.setLetterSpacing(0.04f);
        LinearLayout.LayoutParams llp = match();
        llp.topMargin = Ui.dp(SettingsScreen.this, 22);
        llp.bottomMargin = Ui.dp(SettingsScreen.this, 8);
        llp.setMarginStart(Ui.dp(SettingsScreen.this, 4));
        col.addView(lab, llp);
        LinearLayout card = new LinearLayout(SettingsScreen.this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setLayoutDirection(I18n.dir());
        card.setBackground(Ui.ticketRounded(Ui.SURFACE, Ui.OUTLINE,
                SettingsScreen.this));
        DesignTokens.softShadow(card, Ui.dark(), false);
        Ui.pad(card, SettingsScreen.this, 8, 8, 8, 8);
        col.addView(card, match());
        return card;
    }

    private void buildMenu(LinearLayout col) {
        // Hero: the one connection decision, brat panel.
        LinearLayout hero = row();
        // v2.48 ink hero: the connection decision on the night
        // strip, value in earned brat, route node at the end.
        hero.setBackground(Ui.ticketRounded(DesignTokens.INK_STRIP, 0,
                SettingsScreen.this));
        Ui.pad(hero, SettingsScreen.this, 18, 18, 18, 18);
        hero.setMinimumHeight(Ui.dp(SettingsScreen.this, 96));
        LinearLayout.LayoutParams hlp = match();
        hlp.topMargin = Ui.dp(SettingsScreen.this, 14);
        col.addView(hero, hlp);
        ImageView heroIcon = new ImageView(SettingsScreen.this);
        heroIcon.setImageResource(R.drawable.ic_logo_cloudflare);
        heroIcon.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        hero.addView(heroIcon, new LinearLayout.LayoutParams(
                Ui.dp(SettingsScreen.this, 44),
                Ui.dp(SettingsScreen.this, 44)));
        LinearLayout heroTexts = new LinearLayout(SettingsScreen.this);
        heroTexts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams hxlp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        hxlp.setMarginStart(Ui.dp(SettingsScreen.this, 14));
        hero.addView(heroTexts, hxlp);
        heroTexts.addView(Ui.text(SettingsScreen.this,
                Ui.iso("WARP"), 13, DesignTokens.AMBER, true));
        menuHeroValue = Ui.text(SettingsScreen.this, "", 23,
                DesignTokens.EMERALD_BRIGHT, true);
        menuHeroValue.setLineSpacing(0, 1.25f);
        heroTexts.addView(menuHeroValue);
        ImageView heroChev = new ImageView(SettingsScreen.this);
        heroChev.setImageResource(R.drawable.ic_chevron);
        if (I18n.english()) heroChev.setScaleX(-1f);
        heroChev.setColorFilter(DesignTokens.ON_INK_STRIP);
        hero.addView(heroChev, new LinearLayout.LayoutParams(
                Ui.dp(SettingsScreen.this, 22),
                Ui.dp(SettingsScreen.this, 22)));
        hero.setContentDescription(I18n.tr("پروتکل اتصال"));
        hero.setFocusable(true);
        SoftUi.pressScale(hero);
        hero.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                showPage(protocolPage);
            }
        });

        LinearLayout conn = groupCard(col, "01 — اتصال");
        menuChangeIpValue = menuRow(conn, 1, R.drawable.ic_logo_proton,
                "تغییر آیپی",
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        showPage(changeIpPage);
                    }
                });
        conn.addView(Ui.divider(SettingsScreen.this));
        menuRoutingValue = menuRow(conn, 6, R.drawable.ic_route,
                "مسیریابی",
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        showPage(routingPage);
                    }
                });

        LinearLayout acc = groupCard(col, "02 — حساب‌ها");
        menuProtonValue = menuRow(acc, 1, R.drawable.ic_logo_proton,
                "Proton",
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        showPage(protonPage);
                    }
                });
        acc.addView(Ui.divider(SettingsScreen.this));
        menuWsValue = menuRow(acc, 2, R.drawable.ic_logo_windscribe,
                "Windscribe",
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        showPage(windscribePage);
                    }
                });
        acc.addView(Ui.divider(SettingsScreen.this));
        menuMozValue = menuRow(acc, 5, R.drawable.ic_logo_firefox,
                "Mozilla",
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        showPage(mozillaPage);
                    }
                });

        LinearLayout app = groupCard(col, "03 — برنامه");
        boolean notifDenied = android.os.Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(
                        android.Manifest.permission.POST_NOTIFICATIONS)
                        != android.content.pm.PackageManager
                                .PERMISSION_GRANTED;
        final Switch speedSwitch = switchRow(app,
                R.drawable.ic_bolt,
                "نمایش سرعت در نوار وضعیت",
                notifDenied ? "اجازهٔ اعلان داده نشده" : "",
                AetherVpnService.PREF_NOTIF_SPEED, false);
        speedSwitch.setOnCheckedChangeListener(
                new android.widget.CompoundButton
                        .OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(
                            android.widget.CompoundButton b,
                            boolean checked) {
                        prefs.edit().putBoolean(
                                AetherVpnService.PREF_NOTIF_SPEED,
                                checked).apply();
                        if (checked && hostActivity != null
                                && android.os.Build.VERSION.SDK_INT >= 33
                                && checkSelfPermission(android.Manifest
                                        .permission.POST_NOTIFICATIONS)
                                        != android.content.pm
                                                .PackageManager
                                                .PERMISSION_GRANTED) {
                            hostActivity.requestPermissions(
                                    new String[]{android.Manifest
                                            .permission
                                            .POST_NOTIFICATIONS},
                                    41);
                        }
                    }
                });
        app.addView(Ui.divider(SettingsScreen.this));
        menuLanguageValue = menuRow(app, 4, R.drawable.ic_language,
                "زبان",
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        showPage(languagePage);
                    }
                });

        LinearLayout sup = groupCard(col, "04 — پشتیبانی");
        TextView logValue = menuRow(sup, 3, R.drawable.ic_terminal,
                "لاگ تشخیصی",
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        showPage(logPage);
                    }
                });
        logValue.setVisibility(View.GONE);
        sup.addView(Ui.divider(SettingsScreen.this));
        TextView aboutValue = menuRow(sup, 3, R.drawable.ic_info,
                "درباره LIGVAN VPN",
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        showPage(aboutPage);
                    }
                });
        String version = "";
        try {
            version = getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable ignored) {}
        aboutValue.setText(Ui.iso("v" + version));
        refreshMenuValues();
    }

    private TextView menuRow(LinearLayout card, int badgeIndex, int icon,
                             String title,
                             View.OnClickListener click) {
        LinearLayout r = row();
        r.setBackground(Ui.rounded(android.graphics.Color.TRANSPARENT, 0, 16, SettingsScreen.this));
        Ui.pad(r, SettingsScreen.this, 8, 10, 8, 10);
        r.setMinimumHeight(Ui.dp(SettingsScreen.this, 68));
        card.addView(r, match());
        // Official provider logos keep brand colours; Phosphor
        // icons take the flat badge tint.
        boolean brand = icon == R.drawable.ic_logo_proton
                || icon == R.drawable.ic_logo_windscribe
                || icon == R.drawable.ic_logo_firefox
                || icon == R.drawable.ic_logo_cloudflare;
        r.addView(brand
                ? SoftUi.brandIconBadge(SettingsScreen.this, icon, badgeIndex)
                : SoftUi.iconBadge(SettingsScreen.this, icon, badgeIndex));
        LinearLayout texts = new LinearLayout(SettingsScreen.this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams xlp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        xlp.setMarginStart(Ui.dp(SettingsScreen.this, 12));
        r.addView(texts, xlp);
        TextView titleTv = Ui.text(SettingsScreen.this, Ui.iso(title), 16, Ui.TEXT, true);
        titleTv.setLineSpacing(0, 1.3f);
        texts.addView(titleTv);
        TextView value = Ui.text(SettingsScreen.this, "", 12.5f, Ui.MUTED, false);
        value.setLineSpacing(0, 1.3f);
        SoftUi.tabular(value);
        texts.addView(value);
        ImageView chev = new ImageView(SettingsScreen.this);
        chev.setImageResource(R.drawable.ic_chevron);
        if (I18n.english()) chev.setScaleX(-1f);
        chev.setColorFilter(Ui.MUTED);
        r.addView(chev, new LinearLayout.LayoutParams(Ui.dp(SettingsScreen.this, 20), Ui.dp(SettingsScreen.this, 20)));
        r.setContentDescription(I18n.tr(title));
        r.setFocusable(true);
        SoftUi.pressScale(r);
        r.setOnClickListener(click);
        return value;
    }

    /** Current values on the menu rows, refreshed on every return. */
    private void refreshMenuValues() {
        if (menuHeroValue == null && menuProtocolValue == null) return;
        String proto = prefs.getString("protocol", "auto");
        String label = "خودکار (پیشنهادی)";
        for (String[] pr : PROTOCOLS) {
            if (pr[0].equals(proto) && !"auto".equals(proto)) label = pr[1];
        }
        if (menuProtocolValue != null) menuProtocolValue.setText(I18n.tr(Ui.iso(label)));
        boolean on = "proton".equals(AetherVpnService.exitMode(prefs))
                || prefs.getBoolean("change_ip_on", false);
        boolean ready = ProtonHelper.guestExists(SettingsScreen.this)
                || ProtonHelper.accountExists(SettingsScreen.this)
                || ProtonHelper.protonConfig(SettingsScreen.this).contains("PrivateKey");
        if (menuChangeIpValue != null) menuChangeIpValue.setText(I18n.tr(!on ? "خاموش"
                : ready ? "روشن" : "روشن — ساخته نشده"));
        if (menuHeroValue != null) {
            menuHeroValue.setText(I18n.tr(Ui.iso(label)));
        }
        if (menuMozValue != null) {
            int mozN = MozillaHelper.accounts(SettingsScreen.this).size();
            menuMozValue.setText(I18n.tr(mozN == 0 ? "حسابی اضافه نشده"
                    : Ui.faNum(mozN) + " حساب"));
        }
        if (menuRoutingValue != null) {
            menuRoutingValue.setText(I18n.tr(routingModeLabel(
                    Routing.mode(prefs))));
        }
        int n = WindscribeStore.profiles(SettingsScreen.this).size();
        if (menuWsValue != null) {
            menuWsValue.setText(I18n.tr(n == 0 ? "حسابی اضافه نشده"
                    : Ui.faNum(n) + " پروفایل"));
        }
        if (menuProtonValue != null) {
            menuProtonValue.setText(ProtonHelper.accountExists(SettingsScreen.this)
                    ? Ui.iso(ProtonHelper.accountUsername(SettingsScreen.this))
                            + " — " + I18n.tr(ProtonHelper.accountMaxTier(
                                    SettingsScreen.this) > 0
                                    ? "حساب پولی" : "حساب رایگان")
                    : I18n.tr("حسابی اضافه نشده"));
        }
        if (menuLanguageValue != null) {
            menuLanguageValue.setText(I18n.tr(languageLabel()));
        }
    }

    private void ensurePageBuilt(LinearLayout page) {
        if (page == null || builtPages.contains(page)) return;
        builtPages.add(page);
        if (page == protocolPage) {
            pageHeader(page, "پروتکل اتصال");
            buildConnectionSection(page);
            LinearLayout adv = section(page, R.drawable.ic_sliders,
                    "گزینه‌های پیشرفته");
            buildAdvancedSection(adv);
        } else if (page == changeIpPage) {
            pageHeader(page, "تغییر آیپی");
            buildChangeIpSection(page);
        } else if (page == windscribePage) {
            pageHeader(page, "Windscribe");
            buildWindscribeSection(page);
        } else if (page == mozillaPage) {
            pageHeader(page, "Mozilla");
            buildMozillaSection(page);
        } else if (page == protonPage) {
            pageHeader(page, "Proton");
            buildProtonAccountSection(page);
        } else if (page == routingPage) {
            pageHeader(page, "مسیریابی");
            buildRoutingSection(page);
        } else if (page == routingAppsPage) {
            pageHeader(page, "برنامه‌ها", routingPage);
            buildRoutingAppsSection(page);
        } else if (page == routingSitesPage) {
            pageHeader(page, "سایت‌ها و آدرس‌ها", routingPage);
            buildRoutingSitesSection(page);
        } else if (page == logPage) {
            pageHeader(page, "لاگ تشخیصی");
            LinearLayout card = section(page, R.drawable.ic_terminal,
                    "لاگ تشخیصی");
            buildLogSection(card);
        } else if (page == aboutPage) {
            pageHeader(page, "درباره LIGVAN VPN");
            LinearLayout card = section(page, R.drawable.ic_info,
                    "درباره LIGVAN VPN");
            buildAboutSection(card);
        } else if (page == languagePage) {
            pageHeader(page, "زبان");
            buildLanguageSection(page);
        }
        Ui.fontTree(SettingsScreen.this, page);
        refreshLocks();
    }

    private void showPage(LinearLayout page) {
        if (page == null) return;
        ensurePageBuilt(page);
        // Routing subpages reflect current prefs on every open
        // (chosen apps first, editor text = saved entries).
        if (page == protocolPage) refreshMenuValues();
        else if (page == protonPage) refreshProtonAccount();
        else if (page == windscribePage) {
            refreshWsProfiles();
            // Fresh quota so an exhausted account auto-switches
            // before the next connect, not after a failed one.
            if (!WindscribeStore.session(SettingsScreen.this).isEmpty()) {
                refreshWsAccount(false, true);
            }
        } else if (page == mozillaPage) refreshMozilla();
        else if (page == routingPage) refreshRoutingSummary();
        else if (page == routingAppsPage) refreshRoutingApps();
        else if (page == routingSitesPage) refreshRoutingSites();
        currentPage = page;
        menuCol.setVisibility(View.GONE);
        for (LinearLayout pg : new LinearLayout[]{protocolPage, changeIpPage,
                windscribePage, mozillaPage, protonPage, routingPage,
                routingAppsPage,
                routingSitesPage, logPage, aboutPage, languagePage}) {
            if (pg != null) pg.setVisibility(pg == page ? View.VISIBLE : View.GONE);
        }
        if (pageScroll != null) pageScroll.scrollTo(0, 0);
        page.setAlpha(0f);
        page.setTranslationX(-Ui.dp(SettingsScreen.this, 28));
        page.animate().alpha(1f).translationX(0f).setDuration(340)
                .setInterpolator(new android.view.animation.DecelerateInterpolator())
                .start();
    }

    private void showMenu() {
        currentPage = null;
        for (LinearLayout pg : new LinearLayout[]{protocolPage, changeIpPage,
                windscribePage, mozillaPage, protonPage, routingPage,
                routingAppsPage,
                routingSitesPage, logPage, aboutPage, languagePage}) {
            if (pg != null) pg.setVisibility(View.GONE);
        }
        refreshMenuValues();
        menuCol.setVisibility(View.VISIBLE);
        if (pageScroll != null) pageScroll.scrollTo(0, 0);
        menuCol.setAlpha(0f);
        menuCol.setTranslationX(Ui.dp(SettingsScreen.this, 28));
        menuCol.animate().alpha(1f).translationX(0f).setDuration(340)
                .setInterpolator(new android.view.animation.DecelerateInterpolator())
                .start();
    }

    // ------------------------------------------------------------ routing

    private String routingModeLabel(String mode) {
        if (Routing.MODE_BYPASS.equals(mode)) return "به‌جز این‌ها";
        if (Routing.MODE_ONLY.equals(mode)) return "فقط این‌ها";
        return "خاموش";
    }

    private String routingModeHintText(String mode) {
        if (Routing.MODE_BYPASS.equals(mode)) {
            return "همه‌چیز از VPN رد می‌شود، به‌جز برنامه‌ها و سایت‌های انتخاب‌شده";
        }
        if (Routing.MODE_ONLY.equals(mode)) {
            return "فقط برنامه‌ها و سایت‌های انتخاب‌شده از VPN رد می‌شوند؛ بقیه مستقیم می‌رود";
        }
        return "همه ترافیک از VPN رد می‌شود";
    }

    /**
     * Routing (split tunnel): always-on shortcut, local-network
     * reach, the split mode chips, the Iran preset switch, and the
     * app/site pickers. Every control that changes the split is
     * lockable while connected (the service resolved its config at
     * connect); the always-on row only opens Android's own VPN
     * settings, so it stays tappable.
     */
    private void buildRoutingSection(LinearLayout col) {
        LinearLayout card = section(col, R.drawable.ic_route, "مسیریابی");

        // Always-on: Android owns this switch; we can only send the
        // user to the right screen and say exactly what to tap.
        LinearLayout always = row();
        LinearLayout.LayoutParams alp = match();
        alp.topMargin = Ui.dp(SettingsScreen.this, 12);
        card.addView(always, alp);
        always.addView(SoftUi.iconBadge(SettingsScreen.this,
                R.drawable.ic_lock, 6));
        LinearLayout alwaysTexts = new LinearLayout(SettingsScreen.this);
        alwaysTexts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams axlp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        axlp.setMarginStart(Ui.dp(SettingsScreen.this, 12));
        always.addView(alwaysTexts, axlp);
        alwaysTexts.addView(Ui.text(SettingsScreen.this, "همیشه روشن",
                14.5f, Ui.TEXT, false), match());

        ImageView alwaysChev = new ImageView(SettingsScreen.this);
        alwaysChev.setImageResource(R.drawable.ic_chevron);
        if (I18n.english()) alwaysChev.setScaleX(-1f);
        alwaysChev.setColorFilter(Ui.MUTED);
        alwaysChev.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        always.addView(alwaysChev, new LinearLayout.LayoutParams(
                Ui.dp(SettingsScreen.this, 20),
                Ui.dp(SettingsScreen.this, 20)));
        always.setContentDescription(I18n.tr("همیشه روشن"));
        always.setFocusable(true);
        SoftUi.pressScale(always);
        always.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    startActivity(new Intent(
                            Settings.ACTION_VPN_SETTINGS));
                } catch (Throwable t) {
                    Ui.toast(SettingsScreen.this,
                            "تنظیمات VPN باز نشد", Toast.LENGTH_SHORT);
                }
            }
        });

        Switch lanSwitch = switchRow(card, R.drawable.ic_home,
                "دسترسی به شبکه محلی",
                "",
                "routing_lan", true);
        lanSwitch.setOnCheckedChangeListener(
                new android.widget.CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(
                            android.widget.CompoundButton b, boolean checked) {
                        if (locked()) {
                            b.setChecked(prefs.getBoolean("routing_lan", true));
                            return;
                        }
                        prefs.edit().putBoolean("routing_lan", checked).apply();
                    }
                });

        card.addView(Ui.divider(SettingsScreen.this));

        TextView splitTitle = Ui.text(SettingsScreen.this,
                "تقسیم ترافیک", 14.5f, Ui.TEXT, true);
        LinearLayout.LayoutParams stlp = match();
        stlp.topMargin = Ui.dp(SettingsScreen.this, 14);
        card.addView(splitTitle, stlp);
        routingModeHint = null;
        routingChipsBox = new LinearLayout(SettingsScreen.this);
        routingChipsBox.setOrientation(LinearLayout.HORIZONTAL);
        routingChipsBox.setLayoutDirection(I18n.dir());
        LinearLayout.LayoutParams cblp = match();
        cblp.topMargin = Ui.dp(SettingsScreen.this, 10);
        card.addView(routingChipsBox, cblp);
        buildRoutingChips();

        Switch iranSwitch = switchRow(card, R.drawable.ic_earth,
                "سایت‌ها و برنامه‌های ایرانی",
                "",
                "routing_iran", true);
        iranSwitch.setOnCheckedChangeListener(
                new android.widget.CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(
                            android.widget.CompoundButton b, boolean checked) {
                        if (locked()) {
                            b.setChecked(prefs.getBoolean("routing_iran", true));
                            return;
                        }
                        prefs.edit().putBoolean("routing_iran", checked).apply();
                        refreshRoutingSummary();
                    }
                });

        card.addView(Ui.divider(SettingsScreen.this));
        routingAppsValue = routingNavRow(card, R.drawable.ic_layers,
                "برنامه‌ها", new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (locked()) return;
                        showPage(routingAppsPage);
                    }
                });
        routingSitesValue = routingNavRow(card, R.drawable.ic_globe,
                "سایت‌ها و آدرس‌ها", new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (locked()) return;
                        showPage(routingSitesPage);
                    }
                });
        refreshRoutingSummary();
    }

    /** Tappable row opening a routing subpage; returns its value view. */
    private TextView routingNavRow(LinearLayout card, int icon, String title,
                                   View.OnClickListener click) {
        LinearLayout r = row();
        Ui.pad(r, SettingsScreen.this, 2, 10, 2, 10);
        r.setMinimumHeight(Ui.dp(SettingsScreen.this, 56));
        LinearLayout.LayoutParams lp = match();
        lp.topMargin = Ui.dp(SettingsScreen.this, 6);
        card.addView(r, lp);
        r.addView(SoftUi.iconBadge(SettingsScreen.this, icon,
                Math.abs(title.hashCode())));
        LinearLayout texts = new LinearLayout(SettingsScreen.this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams xlp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        xlp.setMarginStart(Ui.dp(SettingsScreen.this, 12));
        r.addView(texts, xlp);
        texts.addView(Ui.text(SettingsScreen.this, title, 14.5f,
                Ui.TEXT, false), match());
        TextView value = Ui.text(SettingsScreen.this, "", 12,
                Ui.MUTED, false);
        texts.addView(value, match());
        ImageView chev = new ImageView(SettingsScreen.this);
        chev.setImageResource(R.drawable.ic_chevron);
        if (I18n.english()) chev.setScaleX(-1f);
        chev.setColorFilter(Ui.MUTED);
        chev.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        r.addView(chev, new LinearLayout.LayoutParams(
                Ui.dp(SettingsScreen.this, 20),
                Ui.dp(SettingsScreen.this, 20)));
        r.setContentDescription(I18n.tr(title));
        r.setFocusable(true);
        SoftUi.pressScale(r);
        r.setOnClickListener(click);
        lockable.add(r);
        return value;
    }

    private void buildRoutingChips() {
        if (routingChipsBox == null) return;
        for (int i = 0; i < routingChipsBox.getChildCount(); i++) {
            lockable.remove(routingChipsBox.getChildAt(i));
        }
        routingChipsBox.removeAllViews();
        String current = Routing.mode(prefs);
        String[][] items = {
                {Routing.MODE_OFF, "خاموش"},
                {Routing.MODE_BYPASS, "به‌جز این‌ها"},
                {Routing.MODE_ONLY, "فقط این‌ها"},
        };
        for (final String[] item : items) {
            boolean selected = item[0].equals(current);
            TextView chip = Ui.text(SettingsScreen.this, item[1], 13,
                    selected ? Ui.ON_PRIMARY_CONTAINER : Ui.MUTED, selected);
            Ui.center(chip);
            chip.setBackground(selected
                    ? Ui.frostedRounded(true, 999, SettingsScreen.this)
                    : Ui.rounded(Ui.SURFACE, Ui.OUTLINE, 999,
                            SettingsScreen.this));
            Ui.pad(chip, SettingsScreen.this, 6, 10, 6, 10);
            chip.setSingleLine(true);
            chip.setEllipsize(android.text.TextUtils.TruncateAt.END);
            chip.setContentDescription(I18n.tr(item[1]));
            chip.setSelected(selected);
            chip.setFocusable(true);
            SoftUi.pressScale(chip);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            lp.setMarginEnd(Ui.dp(SettingsScreen.this, 8));
            routingChipsBox.addView(chip, lp);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (locked()) return;
                    prefs.edit().putString("routing_mode", item[0]).apply();
                    buildRoutingChips();
                    refreshRoutingSummary();
                    refreshMenuValues();
                    refreshLocks();
                }
            });
            lockable.add(chip);
        }
    }

    private void refreshRoutingSummary() {
        if (routingModeHint != null) {
            routingModeHint.setText(I18n.tr(
                    routingModeHintText(Routing.mode(prefs))));
        }
        if (routingAppsValue != null) {
            int n = Routing.apps(prefs).size();
            routingAppsValue.setText(I18n.tr(n == 0
                    ? "برنامه‌ای انتخاب نشده"
                    : Ui.faNum(n) + " برنامه انتخاب شده"));
        }
        if (routingSitesValue != null) {
            int n = Routing.sites(prefs).size();
            routingSitesValue.setText(I18n.tr(n == 0
                    ? "سایتی وارد نشده"
                    : Ui.faNum(n) + " مورد وارد شده"));
        }
    }

    // ------------------------------------------------- routing: apps

    private void buildRoutingAppsSection(LinearLayout col) {
        LinearLayout card = section(col, R.drawable.ic_layers, "برنامه‌ها");
        routingAppsSearch = input("جستجوی برنامه…", 48);
        routingAppsSearch.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        routingAppsSearch.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s,
                    int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s,
                    int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                renderRoutingApps();
            }
        });
        card.addView(routingAppsSearch);
        lockable.add(routingAppsSearch);
        routingAppsList = new LinearLayout(SettingsScreen.this);
        routingAppsList.setOrientation(LinearLayout.VERTICAL);
        card.addView(routingAppsList, match());
    }

    private void refreshRoutingApps() {
        if (routingAppsList == null) return;
        if (launchableApps != null) {
            renderRoutingApps();
            return;
        }
        renderRoutingApps(); // shows the loading line
        if (launchableAppsLoading) return;
        launchableAppsLoading = true;
        new Thread(new Runnable() {
            @Override public void run() {
                final List<AppEntry> apps = loadLaunchableApps();
                hostActivity.runOnUiThread(new Runnable() {
                    @Override public void run() {
                        launchableApps = apps;
                        launchableAppsLoading = false;
                        if (currentPage == routingAppsPage) {
                            renderRoutingApps();
                        }
                    }
                });
            }
        }, "routing-apps").start();
    }

    /** Launchable apps (MAIN/LAUNCHER), de-duplicated by package,
     *  our own package excluded. Icons load here, off the UI thread. */
    private List<AppEntry> loadLaunchableApps() {
        List<AppEntry> out = new ArrayList<AppEntry>();
        try {
            Intent query = new Intent(Intent.ACTION_MAIN);
            query.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> found = getPackageManager()
                    .queryIntentActivities(query, 0);
            java.util.Set<String> seen =
                    new java.util.LinkedHashSet<String>();
            for (ResolveInfo ri : found) {
                if (ri.activityInfo == null) continue;
                String pkg = ri.activityInfo.packageName;
                if (pkg == null || pkg.equals(getPackageName())) continue;
                if (!seen.add(pkg)) continue;
                CharSequence label = ri.loadLabel(getPackageManager());
                Drawable icon = null;
                try {
                    icon = ri.loadIcon(getPackageManager());
                } catch (Throwable ignored) {}
                out.add(new AppEntry(pkg,
                        label == null ? pkg : label.toString(), icon));
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private void renderRoutingApps() {
        if (routingAppsList == null) return;
        for (View v : routingAppRows) lockable.remove(v);
        routingAppRows.clear();
        routingAppsList.removeAllViews();
        if (launchableApps == null) {
            TextView loading = Ui.text(SettingsScreen.this,
                    "در حال بارگذاری برنامه‌ها…", 13, Ui.MUTED, false);
            LinearLayout.LayoutParams llp = match();
            llp.topMargin = Ui.dp(SettingsScreen.this, 16);
            llp.bottomMargin = Ui.dp(SettingsScreen.this, 16);
            routingAppsList.addView(loading, llp);
            return;
        }
        final java.util.Set<String> chosen =
                new java.util.LinkedHashSet<String>(Routing.apps(prefs));
        String query = routingAppsSearch == null ? ""
                : routingAppsSearch.getText().toString().trim()
                        .toLowerCase(java.util.Locale.US);
        List<AppEntry> shown = new ArrayList<AppEntry>();
        for (AppEntry app : launchableApps) {
            if (query.isEmpty()
                    || app.label.toLowerCase(java.util.Locale.US)
                            .contains(query)
                    || app.pkg.toLowerCase(java.util.Locale.US)
                            .contains(query)) {
                shown.add(app);
            }
        }
        // Chosen first, then by name. Sorting happens on open /
        // search, never under the finger after a toggle.
        Collections.sort(shown, new Comparator<AppEntry>() {
            @Override public int compare(AppEntry a, AppEntry b) {
                boolean ca = chosen.contains(a.pkg);
                boolean cb = chosen.contains(b.pkg);
                if (ca != cb) return ca ? -1 : 1;
                return String.CASE_INSENSITIVE_ORDER.compare(
                        a.label, b.label);
            }
        });
        if (shown.isEmpty()) {
            TextView empty = Ui.text(SettingsScreen.this,
                    "برنامه‌ای پیدا نشد", 13, Ui.MUTED, false);
            LinearLayout.LayoutParams elp = match();
            elp.topMargin = Ui.dp(SettingsScreen.this, 16);
            elp.bottomMargin = Ui.dp(SettingsScreen.this, 16);
            routingAppsList.addView(empty, elp);
            return;
        }
        for (final AppEntry app : shown) {
            LinearLayout r = row();
            Ui.pad(r, SettingsScreen.this, 2, 8, 2, 8);
            r.setMinimumHeight(Ui.dp(SettingsScreen.this, 56));
            routingAppsList.addView(r, match());
            ImageView icon = new ImageView(SettingsScreen.this);
            if (app.icon != null) icon.setImageDrawable(app.icon);
            icon.setImportantForAccessibility(
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            r.addView(icon, new LinearLayout.LayoutParams(
                    Ui.dp(SettingsScreen.this, 40),
                    Ui.dp(SettingsScreen.this, 40)));
            LinearLayout texts = new LinearLayout(SettingsScreen.this);
            texts.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams xlp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            xlp.setMarginStart(Ui.dp(SettingsScreen.this, 12));
            r.addView(texts, xlp);
            LinearLayout titleRow = row();
            texts.addView(titleRow, match());
            TextView label = Ui.text(SettingsScreen.this,
                    Ui.iso(app.label), 14.5f, Ui.TEXT, false);
            label.setSingleLine(true);
            label.setEllipsize(android.text.TextUtils.TruncateAt.END);
            titleRow.addView(label, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
            if (Routing.isIranApp(app.pkg)) {
                TextView badge = Ui.text(SettingsScreen.this, "ایرانی",
                        10.5f, Ui.ON_PRIMARY_CONTAINER, true);
                Ui.center(badge);
                badge.setBackground(Ui.rounded(Ui.PRIMARY_CONTAINER, 0,
                        999, SettingsScreen.this));
                Ui.pad(badge, SettingsScreen.this, 8, 2, 8, 2);
                LinearLayout.LayoutParams blp = wrap();
                blp.setMarginStart(Ui.dp(SettingsScreen.this, 8));
                titleRow.addView(badge, blp);
            }
            TextView pkg = Ui.text(SettingsScreen.this, Ui.iso(app.pkg),
                    11.5f, Ui.MUTED, false);
            pkg.setSingleLine(true);
            pkg.setEllipsize(android.text.TextUtils.TruncateAt.END);
            texts.addView(pkg, match());
            final CheckBox box = new CheckBox(SettingsScreen.this);
            box.setChecked(chosen.contains(app.pkg));
            box.setButtonTintList(ColorStateList.valueOf(Ui.PRIMARY));
            box.setContentDescription(I18n.tr(app.label));
            box.setMinimumHeight(Ui.dp(SettingsScreen.this, 48));
            box.setMinimumWidth(Ui.dp(SettingsScreen.this, 48));
            r.addView(box);
            // The checkbox owns the save (its own tap toggles it
            // before any click listener runs); the row tap just
            // flips the checkbox, which fires the same listener.
            box.setOnCheckedChangeListener(
                    new android.widget.CompoundButton.OnCheckedChangeListener() {
                        @Override public void onCheckedChanged(
                                android.widget.CompoundButton b,
                                boolean checked) {
                            if (locked()) return;
                            List<String> apps = Routing.apps(prefs);
                            if (checked) {
                                if (!apps.contains(app.pkg)) {
                                    apps.add(app.pkg);
                                }
                            } else {
                                apps.remove(app.pkg);
                            }
                            prefs.edit().putString("routing_apps",
                                    Routing.joinLines(apps)).apply();
                            refreshRoutingSummary();
                        }
                    });
            r.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (locked()) return;
                    box.setChecked(!box.isChecked());
                }
            });
            r.setContentDescription(I18n.tr(app.label));
            r.setFocusable(true);
            SoftUi.pressScale(r);
            routingAppRows.add(r);
            routingAppRows.add(box);
            lockable.add(r);
            lockable.add(box);
        }
        Ui.fontTree(SettingsScreen.this, routingAppsList);
        refreshLocks();
    }

    // ------------------------------------------------ routing: sites

    private void buildRoutingSitesSection(LinearLayout col) {
        LinearLayout card = section(col, R.drawable.ic_globe,
                "سایت‌ها و آدرس‌ها");
        TextView hint = Ui.text(SettingsScreen.this,
                "هر خط یک مورد: دامنه، آیپی یا بازه",
                12, Ui.MUTED, false);
        hint.setLineSpacing(0, 1.35f);
        LinearLayout.LayoutParams hlp = match();
        hlp.topMargin = Ui.dp(SettingsScreen.this, 12);
        card.addView(hint, hlp);
        routingSitesInput = input("example.com", 220);
        // Entries are LTR even in the Persian UI.
        routingSitesInput.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        routingSitesInput.setTextDirection(View.TEXT_DIRECTION_LTR);
        routingSitesInput.setGravity(Gravity.TOP | Gravity.START);
        routingSitesInput.setSingleLine(false);
        routingSitesInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        card.addView(routingSitesInput);
        lockable.add(routingSitesInput);
        Button save = filledButton("ذخیره سایت‌ها");
        LinearLayout.LayoutParams slp = match();
        slp.topMargin = Ui.dp(SettingsScreen.this, 14);
        card.addView(save, slp);
        save.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (locked()) return;
                saveRoutingSites();
            }
        });
        lockable.add(save);
    }

    private void refreshRoutingSites() {
        if (routingSitesInput == null) return;
        routingSitesInput.setText(Routing.joinLines(Routing.sites(prefs)));
    }

    private void saveRoutingSites() {
        List<String> entries = new ArrayList<String>();
        java.util.Set<String> seen =
                new java.util.LinkedHashSet<String>();
        for (String line : routingSitesInput.getText().toString()
                .split("\n")) {
            String raw = line.trim();
            // Comments, exactly as the router's parser treats them.
            if (raw.isEmpty() || raw.startsWith("#")
                    || raw.startsWith(";")) continue;
            int comment = raw.indexOf(" #");
            if (comment >= 0) raw = raw.substring(0, comment).trim();
            if (raw.isEmpty()) continue;
            String normalized = Routing.normalizeSite(raw);
            if (normalized == null) {
                Ui.toast(SettingsScreen.this,
                        "این مورد معتبر نیست: " + Ui.iso(raw),
                        Toast.LENGTH_LONG);
                return;
            }
            if (seen.add(normalized)) entries.add(normalized);
        }
        if (entries.size() > 10000
                || Routing.joinLines(entries).length() > 1000000) {
            Ui.toast(SettingsScreen.this,
                    "تعداد موردها خیلی زیاد است", Toast.LENGTH_LONG);
            return;
        }
        prefs.edit().putString("routing_sites",
                Routing.joinLines(entries)).apply();
        Ui.toast(SettingsScreen.this, "ذخیره شد", Toast.LENGTH_SHORT);
        refreshRoutingSummary();
        showPage(routingPage);
    }

    // ------------------------------------------------------------ Mozilla

    /**
     * Mozilla (Firefox VPN): separate DIRECT provider, like
     * Windscribe — never through WARP. Sign-in only on Mozilla's
     * own page (WebView); country choice here and in Locations.
     */
    private void buildMozillaSection(LinearLayout col) {
        // v2.32 honest limit (Alireza's log): the Mozilla/Fastly
        // exit policy-refuses non-web ports (53/22/5222/5228 got
        // 502 Destination IP Prohibited) — say it as a chip,
        // not a paragraph.
        introChips(col, "اتصال مستقیم و جدا",
                "۵۰ گیگ/ماه", "تا ۱۰ اکانت", "تعویض خودکار",
                "فقط وب (۸۰/۴۴۳)");
        LinearLayout account = section(col, R.drawable.ic_user,
                "حساب‌های موزیلا", true);
        mozAccountBox = new LinearLayout(SettingsScreen.this);
        mozAccountBox.setOrientation(LinearLayout.VERTICAL);
        account.addView(mozAccountBox);
        mozStatus = Ui.text(SettingsScreen.this, "", 12.5f, Ui.MUTED, false);
        mozStatus.setLineSpacing(0, 1.35f);
        LinearLayout.LayoutParams mslp = match();
        mslp.topMargin = Ui.dp(SettingsScreen.this, 10);
        account.addView(mozStatus, mslp);
        refreshMozilla();
        if (!mozQuotaRefreshing) {
            mozQuotaRefreshing = true;
            MozillaHelper.refreshQuotas(SettingsScreen.this,
                    new Runnable() {
                        @Override public void run() {
                            hostActivity.runOnUiThread(new Runnable() {
                                @Override public void run() {
                                    mozQuotaRefreshing = false;
                                    refreshMozilla();
                                }
                            });
                        }
                    });
        }
        if (MozillaHelper.cachedServers(SettingsScreen.this).isEmpty()) {
            refreshMozillaServers(false);
        }
    }

    /** GB with one decimal, fa/en digits. */
    private String gbText(long bytes) {
        double gb = bytes / 1000000000.0;
        String n = String.format(java.util.Locale.US, "%.1f", gb);
        return Ui.faDigits(n) + " " + I18n.tr("گیگ");
    }

    private boolean mozQuotaRefreshing = false;
    private long mozQuotaLastRefresh = 0;

    private void refreshMozilla() {
        if (mozAccountBox == null) return;
        // Page-open quota refresh (max once per 10 minutes).
        if (!mozQuotaRefreshing
                && System.currentTimeMillis()
                        - mozQuotaLastRefresh > 600000
                && !MozillaHelper.accounts(SettingsScreen.this)
                        .isEmpty()) {
            mozQuotaRefreshing = true;
            mozQuotaLastRefresh = System.currentTimeMillis();
            MozillaHelper.refreshQuotas(SettingsScreen.this,
                    new Runnable() {
                        @Override public void run() {
                            hostActivity.runOnUiThread(new Runnable() {
                                @Override public void run() {
                                    mozQuotaRefreshing = false;
                                    refreshMozilla();
                                }
                            });
                        }
                    });
        }
        String switched = MozillaHelper.ensureUsableAccount(
                SettingsScreen.this);
        if (switched != null) {
            Ui.toast(SettingsScreen.this,
                    "حجم حساب قبلی موزیلا تمام شد — سوییچ شد به حساب بعدی",
                    Toast.LENGTH_LONG);
        }
        mozAccountBox.removeAllViews();
        java.util.List<MozillaHelper.Account> list =
                MozillaHelper.accounts(SettingsScreen.this);
        if (list.isEmpty()) {
            TextView empty = Ui.text(SettingsScreen.this,
                    "هنوز به موزیلا وارد نشده‌ای", 12.5f, Ui.MUTED, false);
            LinearLayout.LayoutParams elp = match();
            elp.topMargin = Ui.dp(SettingsScreen.this, 12);
            mozAccountBox.addView(empty, elp);
        }
        for (final MozillaHelper.Account acc : list) {
            LinearLayout r = new LinearLayout(SettingsScreen.this);
            r.setOrientation(LinearLayout.VERTICAL);
            r.setLayoutDirection(I18n.dir());
            r.setBackground(Ui.rounded(acc.active ? Ui.PRIMARY_CONTAINER
                    : android.graphics.Color.TRANSPARENT, 0, 16,
                    SettingsScreen.this));
            Ui.pad(r, SettingsScreen.this, 12, 10, 12, 10);
            LinearLayout.LayoutParams rlp = match();
            rlp.topMargin = Ui.dp(SettingsScreen.this, 8);
            mozAccountBox.addView(r, rlp);
            LinearLayout head = row();
            r.addView(head, match());
            head.addView(iconBadge(R.drawable.ic_user,
                    acc.active ? Ui.SURFACE : Ui.ICON_BG, Ui.PRIMARY));
            TextView name = Ui.text(SettingsScreen.this,
                    Ui.iso(acc.email == null || acc.email.isEmpty()
                            ? "Mozilla" : acc.email), 15,
                    acc.active ? Ui.ON_PRIMARY_CONTAINER : Ui.TEXT, true);
            name.setSingleLine(true);
            name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            nlp.setMarginStart(Ui.dp(SettingsScreen.this, 10));
            head.addView(name, nlp);
            if (acc.active) {
                ImageView check = new ImageView(SettingsScreen.this);
                check.setImageResource(R.drawable.ic_check);
                check.setColorFilter(Ui.PRIMARY);
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                        Ui.dp(SettingsScreen.this, 20),
                        Ui.dp(SettingsScreen.this, 20));
                clp.setMarginStart(Ui.dp(SettingsScreen.this, 6));
                head.addView(check, clp);
            }
            // v2.31 used/remaining from Guardian quota headers;
            // unknown stays honestly labelled, never faked.
            boolean known = acc.quotaMax > 0
                    && acc.quotaRemaining >= 0;
            String quotaText;
            if (acc.exhausted()) {
                quotaText = I18n.tr("حجم این ماه تمام شده");
            } else if (known) {
                long used = Math.max(0,
                        acc.quotaMax - acc.quotaRemaining);
                quotaText = I18n.tr("استفاده‌شده") + " "
                        + gbText(used) + "  \u2022  "
                        + I18n.tr("باقی‌مانده") + " "
                        + gbText(acc.quotaRemaining) + " "
                        + I18n.tr("از") + " " + gbText(acc.quotaMax);
                if (acc.quotaReset != null
                        && acc.quotaReset.length() >= 10) {
                    quotaText += "  \u2022  " + I18n.tr("ریست: ")
                            + Ui.faDigits(
                                    acc.quotaReset.substring(0, 10));
                }
            } else {
                quotaText = I18n.tr("حجم نامشخص — برای به‌روزرسانی باز کن")
                        + "  \u2022  " + I18n.tr("۵۰ گیگ/ماه");
            }
            TextView quota = Ui.text(SettingsScreen.this, quotaText,
                    12.5f, acc.exhausted() ? Ui.ERROR : Ui.MUTED,
                    false);
            SoftUi.tabular(quota);
            LinearLayout.LayoutParams qlp = match();
            qlp.topMargin = Ui.dp(SettingsScreen.this, 6);
            qlp.setMarginStart(Ui.dp(SettingsScreen.this, 52));
            r.addView(quota, qlp);
            if (known) {
                LinearLayout bar = new LinearLayout(
                        SettingsScreen.this);
                bar.setOrientation(LinearLayout.HORIZONTAL);
                bar.setLayoutDirection(I18n.dir());
                bar.setBackground(Ui.rounded(Ui.SURFACE_VARIANT, 0,
                        999, SettingsScreen.this));
                long usedB = Math.max(0,
                        acc.quotaMax - acc.quotaRemaining);
                float frac = acc.quotaMax > 0
                        ? Math.min(1f, (float) usedB
                                / (float) acc.quotaMax) : 0f;
                View fill = new View(SettingsScreen.this);
                fill.setBackground(Ui.rounded(
                        acc.exhausted() ? Ui.ERROR : Ui.PRIMARY, 0,
                        999, SettingsScreen.this));
                bar.addView(fill, new LinearLayout.LayoutParams(
                        0, Ui.dp(SettingsScreen.this, 6),
                        Math.max(0.001f, frac)));
                View rest = new View(SettingsScreen.this);
                bar.addView(rest, new LinearLayout.LayoutParams(
                        0, Ui.dp(SettingsScreen.this, 6),
                        Math.max(0.001f, 1f - frac)));
                LinearLayout.LayoutParams blp = match();
                blp.topMargin = Ui.dp(SettingsScreen.this, 6);
                blp.setMarginStart(Ui.dp(SettingsScreen.this, 52));
                r.addView(bar, blp);
            }
            Button remove = errorButton("حذف");
            remove.setMinHeight(Ui.dp(SettingsScreen.this, 36));
            LinearLayout.LayoutParams rmlp = match();
            rmlp.topMargin = Ui.dp(SettingsScreen.this, 8);
            rmlp.setMarginStart(Ui.dp(SettingsScreen.this, 52));
            r.addView(remove, rmlp);
            lockable.add(remove);
            remove.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (locked()) return;
                    boolean ok = MozillaHelper.removeAccount(
                            SettingsScreen.this, acc.id);
                    if (!ok) {
                        Ui.toast(SettingsScreen.this,
                                "حذف حساب ذخیره نشد — دوباره تلاش کن",
                                Toast.LENGTH_LONG);
                    }
                    if (MozillaHelper.accounts(SettingsScreen.this)
                            .isEmpty()
                            && "mozilla".equals(
                                    AetherVpnService.exitMode(prefs))) {
                        AetherVpnService.setExitMode(prefs, "off");
                    }
                    if (mozStatus != null) mozStatus.setText("");
                    refreshMozilla();
                    refreshMenuValues();
                    Ui.toast(SettingsScreen.this, "حساب موزیلا حذف شد",
                            Toast.LENGTH_SHORT);
                }
            });
            r.setContentDescription(Ui.iso(acc.email));
            r.setSelected(acc.active);
            r.setFocusable(true);
            SoftUi.pressScale(r);
            r.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (locked()) return;
                    MozillaHelper.setActiveAccount(
                            SettingsScreen.this, acc.id);
                    AetherVpnService.setExitMode(prefs, "mozilla");
                    refreshMozilla();
                    refreshMenuValues();
                    refreshLocks();
                }
            });
            lockable.add(r);
        }
        if (list.size() < MozillaHelper.MAX_ACCOUNTS) {
            Button in = list.isEmpty()
                    ? filledButton("ورود به موزیلا")
                    : tonalButton("افزودن حساب");
            LinearLayout.LayoutParams ilp = match();
            ilp.topMargin = Ui.dp(SettingsScreen.this, 12);
            ilp.height = Ui.dp(SettingsScreen.this, 48);
            mozAccountBox.addView(in, ilp);
            // Not lockable: sign-in may ride the live connection
            // (Relay lends it), so it must work while connected.
            in.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (mozLoginBusy) return;
                    startMozillaSignIn();
                }
            });
        } else if (mozStatus != null) {
            mozStatus.setText(I18n.tr(
                    "به سقف ۱۰ حساب رسیدی — برای افزودن، اول یکی را حذف کن"));
        }
        Ui.fontTree(SettingsScreen.this, mozAccountBox);
    }

    private String countryFa(String code) {
        String fa = COUNTRY_FA.get(code.toUpperCase(java.util.Locale.US));
        return fa != null ? fa : code.toUpperCase(java.util.Locale.US);
    }

    private static String flagEmoji(String code) {
        if (code == null || code.length() != 2) return "🌍";
        int a = 0x1F1E6 + (Character.toUpperCase(code.charAt(0)) - 'A');
        int b = 0x1F1E6 + (Character.toUpperCase(code.charAt(1)) - 'A');
        return new String(Character.toChars(a)) + new String(Character.toChars(b));
    }

    private void refreshMozillaServers(final boolean announce) {
        if (mozLoginBusy) return;
        mozLoginBusy = true;
        if (mozStatus != null) {
            mozStatus.setText(I18n.tr("در حال گرفتن لیست سرورهای موزیلا…"));
        }
        new Thread(new Runnable() {
            @Override public void run() {
                String error = null;
                int count = 0;
                try {
                    count = MozillaHelper.fetchServers(SettingsScreen.this).size();
                } catch (Throwable t) {
                    error = t.getMessage();
                }
                final String err = error;
                final int n = count;
                hostActivity.runOnUiThread(new Runnable() {
                    @Override public void run() {
                        mozLoginBusy = false;
                        if (mozStatus != null) {
                            mozStatus.setText(I18n.tr(err != null ? err
                                    : Ui.faNum(n) + " سرور موزیلا آماده است"));
                        }
                        if (announce && err != null) {
                            Ui.toast(SettingsScreen.this, err, Toast.LENGTH_LONG);
                        }
                    }
                });
            }
        }, "mozilla-servers").start();
    }

    /**
     * Minimal bridge for the FxA token fetch inside the sign-in
     * page. Only accepts the result for the pending request id;
     * the session token never enters JS, only the HAWK header.
     */
    private static class MozBridge {
        volatile String pendingId;
        volatile MozillaHelper.WebResult result;
        volatile java.util.concurrent.CountDownLatch latch;
        // WebChannel (account_updates) listener, set per sign-in
        // dialog; session/email only as code-exchange fallback.
        interface WcListener {
            void onMessage(String command, JSONObject data,
                           String messageId);
        }
        volatile WcListener wcListener;
        volatile String wcSession = "";
        volatile String wcEmail = "";

        @android.webkit.JavascriptInterface
        public void onMessage(String json) {
            try {
                JSONObject m = new JSONObject(json);
                String command = m.optString("command", "");
                JSONObject data = m.optJSONObject("data");
                if (data == null) data = new JSONObject();
                String messageId = m.has("messageId")
                        ? String.valueOf(m.opt("messageId")) : null;
                WcListener l = wcListener;
                if (l != null) l.onMessage(command, data, messageId);
            } catch (Throwable ignored) {}
        }

        volatile String lastHttp = "";
        // v1.96: FxA anti-abuse 406 on the OAuth page's own
        // account/login|create call. The dialog switches once to
        // the clean Relay-style page (bare /signin, no bridge).
        volatile Runnable onBlocked406;
        @android.webkit.JavascriptInterface
        public void ready() {
            State.log("[mozilla] wc bridge-ready");
        }
        @android.webkit.JavascriptInterface
        public void http(String method, String host, String path,
                         int status) {
            // Sanitized page XHR observer (180 patch suspect 3):
            // method+host+path+status only, firefox.com hosts.
            if (host == null || !host.endsWith(".firefox.com")
                    && !"firefox.com".equals(host)) return;
            String safePath = path == null ? "" : path;
            if (!safePath.matches("/[A-Za-z0-9/._-]{0,120}")) {
                safePath = "/?";
            }
            lastHttp = status + " " + host + safePath;
            State.log("[mozilla] page xhr " + method + " " + lastHttp);
            if (status == 406 && ("/v1/account/login".equals(safePath)
                    || "/v1/account/create".equals(safePath))) {
                Runnable r = onBlocked406;
                if (r != null) r.run();
            }
        }

        @android.webkit.JavascriptInterface
        public void result(String id, int status, String body) {
            if (id == null || !id.equals(pendingId)) return;
            MozillaHelper.WebResult w = new MozillaHelper.WebResult();
            w.status = status;
            w.body = body == null ? "" : body;
            result = w;
            java.util.concurrent.CountDownLatch l = latch;
            if (l != null) l.countDown();
        }

        @android.webkit.JavascriptInterface
        public void error(String id, String message) {
            if (id == null || !id.equals(pendingId)) return;
            MozillaHelper.WebResult w = new MozillaHelper.WebResult();
            w.status = 0;
            w.error = message == null ? "fetch failed" : message;
            result = w;
            java.util.concurrent.CountDownLatch l = latch;
            if (l != null) l.countDown();
        }
    }

    /** Blocking fetch() in the sign-in page; background thread only. */
    private MozillaHelper.WebFetch mozWebFetch(
            final android.webkit.WebView web, final MozBridge bridge) {
        return new MozillaHelper.WebFetch() {
            @Override public MozillaHelper.WebResult post(
                    final String url, final String authorization,
                    final String payload) {
                final String id = java.util.UUID.randomUUID().toString();
                bridge.pendingId = id;
                bridge.result = null;
                bridge.latch = new java.util.concurrent.CountDownLatch(1);
                // Cookie parity: credentials include, same route
                // and Fastly challenge state as the login page; no
                // custom headers beyond Content-Type (+HAWK when
                // the session path needs it).
                final String js = "(function(){var h={"
                        + "'Content-Type':'application/json'};"
                        + (authorization == null ? ""
                                : "h['Authorization']="
                                        + JSONObject.quote(authorization)
                                        + ";")
                        + "fetch(" + JSONObject.quote(url) + ",{method:'POST',"
                        + "credentials:'include',headers:h,"
                        + "body:" + JSONObject.quote(payload) + "})"
                        + ".then(function(r){return r.text().then("
                        + "function(t){LigvanFx.result("
                        + JSONObject.quote(id) + ",r.status,t);});})"
                        + ".catch(function(e){LigvanFx.error("
                        + JSONObject.quote(id) + ",String(e));});"
                        + "})()";
                hostActivity.runOnUiThread(new Runnable() {
                    @Override public void run() {
                        web.evaluateJavascript(js, null);
                    }
                });
                MozillaHelper.WebResult w;
                try {
                    if (!bridge.latch.await(25,
                            java.util.concurrent.TimeUnit.SECONDS)) {
                        w = new MozillaHelper.WebResult();
                        w.error = "webview fetch timeout";
                        return w;
                    }
                } catch (InterruptedException e) {
                    w = new MozillaHelper.WebResult();
                    w.error = "webview fetch interrupted";
                    return w;
                }
                w = bridge.result;
                if (w == null) {
                    w = new MozillaHelper.WebResult();
                    w.error = "webview fetch no result";
                }
                return w;
            }
        };
    }

    /**
     * Relay-style page lending (PageProxy.kt): our package bypasses
     * the TUN, so without this the sign-in page and its token
     * fetch leave on the bare line and Fastly answers 406. Points
     * every WebView at the loopback proxy onto the live exit for
     * as long as the sign-in window is open; cleared on dismiss.
     * Returns the proxy to close, or null when nothing is lent
     * (not connected / WebView cannot be redirected: page loads
     * direct, exactly as before).
     */
    private LoopbackProxy lendMozillaPageProxy(final Runnable then) {
        if (State.status() != State.Status.CONNECTED
                || !androidx.webkit.WebViewFeature.isFeatureSupported(
                        androidx.webkit.WebViewFeature.PROXY_OVERRIDE)) {
            then.run();
            return null;
        }
        final LoopbackProxy proxy = new LoopbackProxy(
                AetherVpnService.liveSocksPort());
        int port = proxy.start();
        if (port <= 0) {
            then.run();
            return null;
        }
        try {
            androidx.webkit.ProxyConfig config =
                    new androidx.webkit.ProxyConfig.Builder()
                            .addProxyRule("127.0.0.1:" + port)
                            .build();
            androidx.webkit.ProxyController.getInstance().setProxyOverride(
                    config,
                    new java.util.concurrent.Executor() {
                        @Override public void execute(Runnable r) { r.run(); }
                    },
                    new Runnable() {
                        @Override public void run() { then.run(); }
                    });
            return proxy;
        } catch (Throwable t) {
            proxy.close();
            then.run();
            return null;
        }
    }

    private void returnMozillaPageProxy(final LoopbackProxy proxy) {
        if (proxy == null) return;
        try {
            if (androidx.webkit.WebViewFeature.isFeatureSupported(
                    androidx.webkit.WebViewFeature.PROXY_OVERRIDE)) {
                androidx.webkit.ProxyController.getInstance()
                        .clearProxyOverride(
                                new java.util.concurrent.Executor() {
                                    @Override public void execute(Runnable r) {
                                        r.run();
                                    }
                                },
                                new Runnable() {
                                    @Override public void run() {
                                        proxy.close();
                                    }
                                });
                return;
            }
        } catch (Throwable ignored) {}
        proxy.close();
    }

    /**
     * Mozilla sign-in (v1.78, Alireza): tapping sign-in opens
     * Mozilla's page directly — no VPN auto-connect first. If a
     * tunnel is already connected its exit is still lent to the
     * page (openMozillaLogin); disconnected goes direct.
     */
    private void startMozillaSignIn() {
        openMozillaLogin();
    }

    /**
     * Mozilla's own sign-in page in a WebView. Email, password,
     * captcha and codes go into that page only; we read the session
     * it stores, trade it for VPN tokens, and wipe the WebView.
     */
    private void openMozillaLogin() {
        final android.app.Dialog dialog = new android.app.Dialog(hostActivity,
                android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        LinearLayout root = new LinearLayout(SettingsScreen.this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        LinearLayout bar = row();
        bar.setBackgroundColor(Ui.SURFACE);
        Ui.pad(bar, SettingsScreen.this, 6, 6, 6, 6);
        ImageView close = new ImageView(SettingsScreen.this);
        close.setImageResource(R.drawable.ic_x);
        close.setColorFilter(Ui.MUTED);
        Ui.pad(close, SettingsScreen.this, 10, 10, 10, 10);
        close.setContentDescription(I18n.tr("بستن"));
        SoftUi.pressScale(close);
        close.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { dialog.dismiss(); }
        });
        bar.addView(close, new LinearLayout.LayoutParams(
                Ui.dp(SettingsScreen.this, 44), Ui.dp(SettingsScreen.this, 44)));
        TextView title = Ui.text(SettingsScreen.this, "ورود به موزیلا",
                16, Ui.TEXT, true);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginStart(Ui.dp(SettingsScreen.this, 6));
        bar.addView(title, tlp);
        root.addView(bar, match());
        final android.widget.ProgressBar progress =
                new android.widget.ProgressBar(SettingsScreen.this, null,
                        android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        SoftUi.softProgress(progress, Ui.PRIMARY);
        root.addView(progress, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(SettingsScreen.this, 3)));
        final TextView error = Ui.text(SettingsScreen.this, "", 12.5f,
                Ui.ERROR, false);
        error.setVisibility(View.GONE);
        Ui.pad(error, SettingsScreen.this, 14, 8, 14, 8);
        root.addView(error, match());
        // Live sanitized stage line (v1.81): Alireza v1.80 reached
        // the password step then stalled with no error. Show the
        // last stage + last WebChannel command so a screenshot
        // says exactly where it stopped. Never email/password/
        // code/token. Copy button copies sanitized mozilla log.
        final TextView stage = Ui.text(SettingsScreen.this,
                I18n.tr("مرحله: باز کردن صفحه ورود"), 11, Ui.MUTED, false);
        Ui.pad(stage, SettingsScreen.this, 14, 4, 14, 4);
        LinearLayout stageRow = row();
        stageRow.setBackgroundColor(Ui.SURFACE);
        stageRow.addView(stage, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView copyLog = Ui.text(SettingsScreen.this,
                I18n.tr("کپی لاگ"), 11, Ui.ACCENT, true);
        Ui.pad(copyLog, SettingsScreen.this, 12, 8, 12, 8);
        SoftUi.pressScale(copyLog);
        copyLog.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                StringBuilder sb = new StringBuilder();
                for (String line : State.logText().split("\n")) {
                    if (line.contains("[mozilla]")) {
                        sb.append(line).append('\n');
                    }
                }
                android.content.ClipboardManager cm =
                        (android.content.ClipboardManager)
                        SettingsScreen.this.getSystemService(
                                android.content.Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(android.content.ClipData
                            .newPlainText("ligvan-mozilla-log",
                                    sb.toString()));
                }
                Ui.toast(SettingsScreen.this, "لاگ کپی شد",
                        Toast.LENGTH_SHORT);
            }
        });
        stageRow.addView(copyLog);
        root.addView(stageRow, match());
        final String[] lastStage = {"loading"};
        final String[] lastWc = {""};

        // Storage/cookies are wiped just before the page loads
        // (v1.95, one variable, Relay parity): Relay deletes all
        // WebStorage data and removes all cookies before its
        // sign-in page exists. We kept stale cookies/storage
        // across attempts (178 patch) and Hojjat still got 406
        // on account/login with ua=default (v1.94) while Relay
        // worked on the same IP — stale FxA/Fastly state from
        // earlier blocked attempts is the next suspect.
        android.webkit.CookieManager.getInstance()
                .setAcceptCookie(true);
        final android.webkit.WebView web =
                new android.webkit.WebView(hostActivity);
        android.webkit.CookieManager.getInstance()
                .setAcceptThirdPartyCookies(web, true);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.getSettings().setMixedContentMode(
                android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        // Sanitized page diagnostics (v1.78 stuck after email:
        // oauth_webchannel page waits for the fxa_status reply
        // the bridge now sends; log console/http errors with
        // emails redacted, never password/code/token).
        web.setWebChromeClient(new android.webkit.WebChromeClient() {
            @Override public boolean onConsoleMessage(
                    android.webkit.ConsoleMessage m) {
                if (m != null && m.messageLevel()
                        == android.webkit.ConsoleMessage
                                .MessageLevel.ERROR) {
                    String msg = m.message() == null ? ""
                            : m.message().replaceAll(
                                    "[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+",
                                    "<email>");
                    if (msg.length() > 200) {
                        msg = msg.substring(0, 200);
                    }
                    State.log("[mozilla] page console error: " + msg);
                }
                return true;
            }
        });
        // Default WebView UA, no override (v1.94, one variable):
        // Relay sends the stock Android WebView UA as-is and its
        // account creation worked on the same IP where our spoofed
        // Firefox/Gecko UA inside a Chromium WebView got
        // "blocked for security reasons" + 406 on
        // api.accounts.firefox.com/v1/account/create. The UA claimed
        // Gecko while TLS/engine/client hints said Chromium — an
        // identity mismatch FxA anti-abuse rejects at create time.
        // OAuth flow itself is unchanged (proven login v1.82).
        State.log("[mozilla] signin webview ua=default");
        final MozBridge bridge = new MozBridge();
        web.addJavascriptInterface(bridge, "LigvanFx");
        final boolean[] finishing = {false};
        // OAuth authorization-code + PKCE (v1.77): primary flow.
        // The registered redirect is a webchannel urn; intercept
        // its navigation and capture code+state before any load.
        final MozillaHelper.OAuthAttempt[] oauth = {null};
        // Attempt history by state (Alireza 181-stuck patch,
        // verified against the log): the watchdog fallback
        // replaced oauth[0] with a desktop attempt (new
        // state+verifier), then FxA completed the passwordless
        // flow and returned to /oauth with the ORIGINAL
        // android-client parameters/state, so oauth_login was
        // rejected on state mismatch and exchange never ran.
        // Every attempt is registered here and the code is
        // exchanged with the attempt matching the page's state.
        final java.util.Map<String, MozillaHelper.OAuthAttempt>
                attemptsByState =
                new java.util.concurrent.ConcurrentHashMap<String,
                        MozillaHelper.OAuthAttempt>();
        try {
            oauth[0] = MozillaHelper.newOAuthAttempt(true);
            if (oauth[0] != null) {
                attemptsByState.put(oauth[0].state, oauth[0]);
            }
        } catch (Throwable ignored) {}
        final boolean[] triedFallback = {false};
        final boolean[] triedPlain = {false};
        // v1.96 Relay fallback: OAuth stays primary (proven
        // v1.82 login). Only an FxA 406 on account/login|create
        // (Hojjat, same IP where Relay worked, after UA-default
        // v1.94 and storage-wipe v1.95) switches once to the
        // clean Relay-style page. Remaining Relay diffs are the
        // bare /signin URL and a WebView with NO JS interface,
        // NO injected WebChannel hook and NO fetch/XHR observer
        // wrapping the page's own calls.
        final boolean[] relayTried = {false};
        bridge.onBlocked406 = new Runnable() {
            @Override public void run() {
                hostActivity.runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (relayTried[0] || finishing[0]
                                || !dialog.isShowing()) return;
                        relayTried[0] = true;
                        State.log("[mozilla] oauth fallback"
                                + "=relay-signin reason=406");
                        dialog.dismiss();
                        // Let the old page-proxy clear finish
                        // before the Relay page lends its own,
                        // so the async clear cannot wipe the
                        // new override.
                        new android.os.Handler(
                                android.os.Looper.getMainLooper())
                                .postDelayed(new Runnable() {
                            @Override public void run() {
                                openMozillaRelayLogin();
                            }
                        }, 800);
                    }
                });
            }
        };
        final long[] passwordAt = {0};
        final long[] fallbackAt = {0};
        // v1.82: Alireza v1.81 reached the verification code and
        // the log showed oauth_login code=true session=true, then
        // only email_bounce_status polls — token exchange never
        // started. Two stacked causes: (1) state mismatch after
        // the watchdog swapped attempts mid-flow (attempt history
        // above; guard rejections are now logged and a captured
        // session falls back to completeSignIn instead of
        // banner-and-stay); (2) fxaccounts:oauth_login arrives on
        // the WebView JS-bridge thread, and finishMozillaOAuth
        // touched the ProgressBar there — View.requestLayout
        // throws CalledFromWrongThreadException, which the wc
        // handler swallowed, leaving finishing stuck true.
        // Fix: finish methods are UI-thread-safe, handler errors
        // are logged (class only) and reset finishing, and a
        // failed exchange resumes the watcher (with a scrape
        // cooldown) instead of freezing the dialog.
        final long[] lastFinishFailAt = {0};
        final String[] lastCodeAttempted = {""};
        final String[] lastSessionAttempted = {""};
        final android.os.Handler handler =
                new android.os.Handler(android.os.Looper.getMainLooper());
        final Runnable[] watch = new Runnable[1];
        final boolean[] watchScheduled = {false};
        final Runnable scheduleWatch = new Runnable() {
            @Override public void run() {
                if (watch[0] == null || watchScheduled[0]
                        || !dialog.isShowing()) return;
                watchScheduled[0] = true;
                handler.postDelayed(new Runnable() {
                    @Override public void run() {
                        watchScheduled[0] = false;
                        if (watch[0] != null) watch[0].run();
                    }
                }, 1000);
            }
        };
        // Runs on the UI thread after a failed exchange: unfreeze
        // the dialog, restart the watcher, and restart the stall
        // clock so the error is visible before any fallback
        // reloads the page.
        final Runnable resumeAfterFinishFailure = new Runnable() {
            @Override public void run() {
                finishing[0] = false;
                lastFinishFailAt[0] = System.currentTimeMillis();
                if (passwordAt[0] > 0) {
                    passwordAt[0] = lastFinishFailAt[0];
                }
                fallbackAt[0] = 0;
                lastStage[0] = "page";
                scheduleWatch.run();
            }
        };
        // WebChannel emulation (v1.79): oauth_webchannel_v1
        // delivers the code via fxaccounts:oauth_login, NOT a
        // redirect navigation. Hook document-start (and page
        // start) on the Mozilla origin only.
        web.addJavascriptInterface(bridge, "LigvanFxA");
        // FxA detail shape (180 patch suspect 1, verified vs
        // Firefox iOS host): detail is a JSON STRING, not an
        // object. Accept both on receive; replies below send
        // the string form exactly as FxA expects.
        final String wcHook = "(function(){if(window.__ligvanFxA)return;"
                + "window.__ligvanFxA=1;"
                + "var f=function(e){try{var d=e.detail;"
                + "if(typeof d==='string')d=JSON.parse(d);"
                + "if(!d||d.id!=='account_updates')return;"
                + "LigvanFxA.onMessage(JSON.stringify(d.message));"
                + "}catch(_){}};"
                + "window.addEventListener("
                + "'WebChannelMessageToChrome',f,true);"
                + "document.addEventListener("
                + "'WebChannelMessageToChrome',f,true);"
                + "try{LigvanFxA.ready();}catch(_){}"
                // Page XHR observer: method+host+path+status only.
                + "try{var of=window.fetch;"
                + "window.fetch=function(u,o){var m=(o&&o.method)||'GET';"
                + "return of.apply(this,arguments).then(function(r){"
                + "try{var x=new URL(u,location.href);"
                + "LigvanFxA.http(m,x.hostname,x.pathname,r.status);"
                + "}catch(_){}return r;});};}catch(_){}"
                + "try{var xo=XMLHttpRequest.prototype.open;"
                + "XMLHttpRequest.prototype.open=function(m,u){"
                + "this.__lm=m;this.__lu=u;"
                + "return xo.apply(this,arguments);};"
                + "var xs=XMLHttpRequest.prototype.send;"
                + "XMLHttpRequest.prototype.send=function(){"
                + "var t=this;t.addEventListener('loadend',function(){"
                + "try{var x=new URL(t.__lu,location.href);"
                + "LigvanFxA.http(t.__lm||'GET',x.hostname,"
                + "x.pathname,t.status);}catch(_){}});"
                + "return xs.apply(this,arguments);};}catch(_){}"
                + "})();";
        try {
            if (androidx.webkit.WebViewFeature.isFeatureSupported(
                    androidx.webkit.WebViewFeature
                            .DOCUMENT_START_SCRIPT)) {
                androidx.webkit.WebViewCompat
                        .addDocumentStartJavaScript(web, wcHook,
                                java.util.Collections.singleton(
                                        "https://accounts.firefox.com"));
            }
        } catch (Throwable ignored) {}
        bridge.wcListener = new MozBridge.WcListener() {
            private void reply(final String command,
                               final String messageId,
                               final JSONObject data) {
                if (messageId == null) return;
                // Reply detail = JSON string, messageId string
                // (180 patch suspect 1): object detail / numeric
                // id replies were ignored by the page, which
                // then waited at email/password.
                State.log("[mozilla] wc reply=" + command);
                final String js = "(function(){var d=JSON.stringify({id:"
                        + "'account_updates',message:{command:"
                        + JSONObject.quote(command)
                        + ",messageId:"
                        + JSONObject.quote(messageId)
                        + ",data:" + data.toString() + "}});"
                        + "window.dispatchEvent(new CustomEvent("
                        + "'WebChannelMessageToContent',{detail:d}));"
                        + "document.dispatchEvent(new CustomEvent("
                        + "'WebChannelMessageToContent',{detail:d}));"
                        + "})();";
                hostActivity.runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (!finishing[0]) {
                            web.evaluateJavascript(js, null);
                        }
                    }
                });
            }
            public void onMessage(String command,
                    JSONObject data, String messageId) {
                lastWc[0] = command == null ? "" : command;
                lastStage[0] = "webchannel";
                State.log("[mozilla] wc command=" + lastWc[0]);
                try {
                    if ("fxaccounts:fxa_status".equals(command)) {
                        JSONObject caps = new JSONObject();
                        caps.put("keys_optional", true);
                        caps.put("choose_what_to_sync", false);
                        caps.put("multiService", true);
                        caps.put("pairing", false);
                        caps.put("engines", new org.json.JSONArray());
                        JSONObject vpn = new JSONObject();
                        vpn.put("scope", new org.json.JSONArray()
                                .put("https://identity.mozilla.com"
                                        + "/apps/vpn")
                                .put("profile"));
                        caps.put("services",
                                new JSONObject().put("vpn", vpn));
                        JSONObject d = new JSONObject();
                        d.put("capabilities", caps);
                        d.put("signedInUser", JSONObject.NULL);
                        // FxA spec: status reply also carries
                        // clientId (Firefox getFxaStatus); page
                        // may use it for the oauth code request
                        // after password. Match attempt client.
                        if (oauth[0] != null) {
                            d.put("clientId", oauth[0].clientId);
                        }
                        reply(command, messageId, d);
                    } else if ("fxaccounts:can_link_account"
                            .equals(command)) {
                        reply(command, messageId,
                                new JSONObject().put("ok", true));
                    } else if ("fxaccounts:oauth_login"
                            .equals(command)) {
                        String session = data.optString(
                                "sessionToken", "");
                        if (session.isEmpty()) {
                            session = data.optString("token", "");
                        }
                        if (session.matches("[0-9a-f]{64}")) {
                            bridge.wcSession = session;
                        }
                        String mail = data.optString("email", "");
                        if (!mail.isEmpty()) bridge.wcEmail = mail;
                        reply(command, messageId,
                                new JSONObject().put("ok", true));
                        final String code = data.optString("code", "");
                        final String state =
                                data.optString("state", "");
                        State.log("[mozilla] oauth stage=webchannel"
                                + " code=" + !code.isEmpty()
                                + " session="
                                + !bridge.wcSession.isEmpty());
                        // Every guard rejection is logged with a
                        // reason only (181 patch rule 3); silent
                        // returns hid the v1.81 stall.
                        if (finishing[0]) {
                            State.log("[mozilla] oauth rejected"
                                    + " reason=finishing");
                            return;
                        }
                        if (code.equals(lastCodeAttempted[0])
                                && !code.isEmpty()) {
                            // Single-use code already attempted;
                            // a repeat oauth_login must not spend
                            // it again or loop the exchange.
                            State.log("[mozilla] oauth rejected"
                                    + " reason=duplicate-code");
                            return;
                        }
                        // Look the attempt up BY the page's state
                        // (181 patch rule 2): after a watchdog
                        // fallback the page may complete with the
                        // original android attempt, not oauth[0].
                        MozillaHelper.OAuthAttempt attempt =
                                state.isEmpty() ? null
                                        : attemptsByState.get(state);
                        if (code.isEmpty() || attempt == null) {
                            State.log("[mozilla] oauth rejected reason="
                                    + (code.isEmpty() ? "empty-code"
                                            : attemptsByState.isEmpty()
                                                    ? "no-attempt"
                                                    : "state"));
                            // Dead-end removal (rule 4): a valid
                            // captured session alone is enough for
                            // fxa-credentials; use it instead of
                            // banner-and-stay on the polling page.
                            if (bridge.wcSession.matches("[0-9a-f]{64}")
                                    && !bridge.wcSession.equals(
                                            lastSessionAttempted[0])) {
                                finishing[0] = true;
                                lastSessionAttempted[0] =
                                        bridge.wcSession;
                                lastStage[0] = "code-received";
                                State.log("[mozilla] oauth accepted"
                                        + " client=session-fallback");
                                finishMozillaLogin(dialog, progress,
                                        error, stage, web, bridge,
                                        bridge.wcSession,
                                        bridge.wcEmail,
                                        resumeAfterFinishFailure);
                                return;
                            }
                            if (!code.isEmpty()) {
                                hostActivity.runOnUiThread(new Runnable() {
                                    @Override public void run() {
                                        error.setText(I18n.tr(
                                                "ورود موزیلا کامل نشد — دوباره تلاش کن")
                                                + " (oauth state)");
                                        error.setVisibility(View.VISIBLE);
                                    }
                                });
                            }
                            return;
                        }
                        State.log("[mozilla] oauth accepted client="
                                + (attempt.androidClient
                                        ? "android" : "desktop"));
                        finishing[0] = true;
                        lastCodeAttempted[0] = code;
                        lastStage[0] = "code-received";
                        try {
                            finishMozillaOAuth(dialog, progress, error,
                                    stage, web, bridge, code, attempt,
                                    bridge.wcSession, bridge.wcEmail,
                                    resumeAfterFinishFailure);
                        } catch (Throwable t) {
                            // Never leave finishing stuck true with
                            // no exchange running (v1.81 stall).
                            State.log("[mozilla] oauth"
                                    + " stage=exchange-start-failed error="
                                    + t.getClass().getSimpleName());
                            hostActivity.runOnUiThread(
                                    resumeAfterFinishFailure);
                        }
                    } else if ("fxaccounts:login".equals(command)) {
                        // Session only as fallback; never scrape-
                        // finish here, the OAuth code is primary.
                        String session = data.optString(
                                "sessionToken", "");
                        if (session.isEmpty()) {
                            session = data.optString("token", "");
                        }
                        if (session.matches("[0-9a-f]{64}")) {
                            bridge.wcSession = session;
                        }
                        String mail = data.optString("email", "");
                        if (!mail.isEmpty()) bridge.wcEmail = mail;
                        reply(command, messageId,
                                new JSONObject().put("ok", true));
                    } else if ("fxaccounts:oauth_error"
                            .equals(command)) {
                        // Surface, never swallow (178 patch); log
                        // only a sanitized error code, no data.
                        String err = data.optString("error", "");
                        if (!err.matches("[A-Za-z0-9_.-]{1,64}")) {
                            err = "oauth_error";
                        }
                        State.log("[mozilla] oauth stage=oauth_error"
                                + " error=" + err);
                        lastStage[0] = "oauth_error:" + err;
                        if (fallbackAt[0] == 0) {
                            fallbackAt[0] = System.currentTimeMillis();
                        }
                        final String shown = err;
                        hostActivity.runOnUiThread(new Runnable() {
                            @Override public void run() {
                                error.setText(I18n.tr(
                                        "ورود موزیلا کامل نشد — دوباره تلاش کن")
                                        + " (" + shown + ")");
                                error.setVisibility(View.VISIBLE);
                            }
                        });
                        reply(command, messageId,
                                new JSONObject().put("ok", true));
                    } else if ("fxaccounts:change_password"
                            .equals(command)) {
                        State.log("[mozilla] oauth"
                                + " stage=change_password");
                        reply(command, messageId,
                                new JSONObject().put("ok", true));
                    } else if (messageId != null) {
                        reply(command, messageId,
                                new JSONObject().put("ok", true));
                    }
                } catch (Throwable t) {
                    // Sanitized: class name only, never message
                    // data. Swallowing this hid the v1.81 stall.
                    State.log("[mozilla] wc handler error="
                            + t.getClass().getSimpleName()
                            + " command=" + lastWc[0]);
                }
            }
        };
        web.setWebViewClient(new android.webkit.WebViewClient() {
            private boolean captureOAuth(String url) {
                if (url == null) return false;
                boolean redirect = url.startsWith(
                        MozillaHelper.OAUTH_REDIRECT)
                        || url.contains("/oauth/success/")
                        || url.contains("oauth-redirect-webchannel");
                if (!redirect) return false;
                if (finishing[0]) {
                    State.log("[mozilla] oauth rejected"
                            + " reason=finishing");
                    return true;
                }
                try {
                    android.net.Uri uri = android.net.Uri.parse(url);
                    String code = uri.getQueryParameter("code");
                    String state = uri.getQueryParameter("state");
                    String err = uri.getQueryParameter("error");
                    // Sanitized diagnostic only: host/path, no query.
                    State.log("[mozilla] oauth redirect "
                            + uri.getScheme() + "://" + uri.getHost()
                            + uri.getPath() + " code="
                            + (code != null && !code.isEmpty())
                            + " error=" + (err == null ? "" : err));
                    if (err != null && !err.isEmpty()) {
                        error.setText(I18n.tr(
                                "ورود موزیلا کامل نشد — دوباره تلاش کن")
                                + " (oauth " + err + ")");
                        error.setVisibility(View.VISIBLE);
                        return true;
                    }
                    if (code == null || code.isEmpty()) {
                        State.log("[mozilla] oauth rejected"
                                + " reason=empty-code");
                        return true;
                    }
                    if (code.equals(lastCodeAttempted[0])) {
                        State.log("[mozilla] oauth rejected"
                                + " reason=duplicate-code");
                        return true;
                    }
                    // Attempt lookup by page state (181 patch
                    // rule 2), same as the WebChannel path.
                    MozillaHelper.OAuthAttempt attempt = state == null
                            ? null : attemptsByState.get(state);
                    if (attempt == null) {
                        State.log("[mozilla] oauth rejected reason="
                                + (attemptsByState.isEmpty()
                                        ? "no-attempt" : "state"));
                        if (bridge.wcSession.matches("[0-9a-f]{64}")
                                && !bridge.wcSession.equals(
                                        lastSessionAttempted[0])) {
                            finishing[0] = true;
                            lastSessionAttempted[0] = bridge.wcSession;
                            lastStage[0] = "code-received";
                            State.log("[mozilla] oauth accepted"
                                    + " client=session-fallback");
                            finishMozillaLogin(dialog, progress, error,
                                    stage, web, bridge,
                                    bridge.wcSession, bridge.wcEmail,
                                    resumeAfterFinishFailure);
                            return true;
                        }
                        error.setText(I18n.tr(
                                "ورود موزیلا کامل نشد — دوباره تلاش کن")
                                + " (oauth state)");
                        error.setVisibility(View.VISIBLE);
                        return true;
                    }
                    State.log("[mozilla] oauth accepted client="
                            + (attempt.androidClient
                                    ? "android" : "desktop"));
                    finishing[0] = true;
                    lastCodeAttempted[0] = code;
                    lastStage[0] = "code-received";
                    finishMozillaOAuth(dialog, progress, error, stage,
                            web, bridge, code, attempt,
                            bridge.wcSession, bridge.wcEmail,
                            resumeAfterFinishFailure);
                    return true;
                } catch (Throwable t) {
                    return true;
                }
            }
            @Override public boolean shouldOverrideUrlLoading(
                    android.webkit.WebView v,
                    android.webkit.WebResourceRequest req) {
                return req != null && req.getUrl() != null
                        && captureOAuth(req.getUrl().toString());
            }
            @Override public boolean shouldOverrideUrlLoading(
                    android.webkit.WebView v, String url) {
                return captureOAuth(url);
            }
            @Override public void onPageStarted(android.webkit.WebView v,
                    String url, android.graphics.Bitmap favicon) {
                progress.setVisibility(View.VISIBLE);
                lastStage[0] = "loading";
                // Page-start fallback hook: document-start script
                // is unsupported on older WebViews, and without the
                // bridge the page waits host-less past email.
                // Mozilla origin only; hook is idempotent.
                if (url != null && url.startsWith(
                        "https://accounts.firefox.com/")) {
                    v.evaluateJavascript(wcHook, null);
                }
            }
            public void onPageFinished(android.webkit.WebView v,
                    String url) {
                progress.setVisibility(View.GONE);
                lastStage[0] = "page";
                State.log("[mozilla] page finished path="
                        + (url == null ? "?"
                                : android.net.Uri.parse(url).getPath()));
                android.webkit.CookieManager.getInstance().flush();
                if (url != null && url.startsWith(
                        "https://accounts.firefox.com/")) {
                    v.evaluateJavascript(wcHook, null);
                }
                if (finishing[0] || oauth[0] == null) return;
                v.evaluateJavascript(
                        "(function(){return document.body?"
                        + "document.body.innerText.slice(0,300):'';})()",
                        new android.webkit.ValueCallback<String>() {
                            @Override public void onReceiveValue(String raw) {
                                if (finishing[0] || raw == null) return;
                                if (raw.contains("Invalid Query Parameters")
                                        || raw.contains("Bad Request")) {
                                    State.log("[mozilla] oauth bad-request"
                                            + " params="
                                            + oauth[0].paramNames
                                            + " android="
                                            + oauth[0].androidClient);
                                    // Fix A rejected: retry once
                                    // with the desktop client done
                                    // right (Fix B), fresh PKCE.
                                    if (oauth[0].androidClient
                                            && !triedFallback[0]) {
                                        triedFallback[0] = true;
                                        try {
                                            oauth[0] = MozillaHelper
                                                    .newOAuthAttempt(false);
                                            attemptsByState.put(
                                                    oauth[0].state,
                                                    oauth[0]);
                                            web.loadUrl(
                                                    oauth[0].authorizeUrl);
                                            return;
                                        } catch (Throwable ignored) {}
                                    }
                                    error.setText(I18n.tr(
                                            "صفحه ورود موزیلا درخواست را رد کرد — دوباره تلاش کن")
                                            + " (oauth params: "
                                            + oauth[0].paramNames + ")");
                                    error.setVisibility(View.VISIBLE);
                                }
                            }
                        });
            }
            @Override public void onReceivedHttpError(
                    android.webkit.WebView v,
                    android.webkit.WebResourceRequest req,
                    android.webkit.WebResourceResponse resp) {
                if (req != null && resp != null
                        && resp.getStatusCode() >= 400) {
                    android.net.Uri u = req.getUrl();
                    State.log("[mozilla] page http "
                            + resp.getStatusCode() + " "
                            + (u == null ? "?" : u.getHost() + u.getPath())
                            + " main=" + req.isForMainFrame());
                }
            }
            @Override public void onReceivedError(android.webkit.WebView v,
                    android.webkit.WebResourceRequest req,
                    android.webkit.WebResourceError err) {
                if (req != null && err != null) {
                    android.net.Uri u = req.getUrl();
                    State.log("[mozilla] page error " + err.getErrorCode()
                            + " " + (u == null ? "?"
                                    : u.getHost() + u.getPath())
                            + " main=" + req.isForMainFrame());
                }
                if (req != null && req.isForMainFrame()) {
                    progress.setVisibility(View.GONE);
                    error.setText(I18n.tr(
                            "صفحه موزیلا روی این شبکه باز نشد — شبکه را عوض کن و دوباره تلاش کن"));
                    error.setVisibility(View.VISIBLE);
                }
            }
        });
        root.addView(web, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        dialog.setContentView(root);
        Ui.fontTree(SettingsScreen.this, root);
        final LoopbackProxy[] pageProxy = {null};
        dialog.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
            @Override public void onDismiss(android.content.DialogInterface d) {
                finishing[0] = true;
                try { web.removeJavascriptInterface("LigvanFx"); }
                catch (Throwable ignored) {}
                try { web.removeJavascriptInterface("LigvanFxA"); }
                catch (Throwable ignored) {}
                try { web.destroy(); } catch (Throwable ignored) {}
                returnMozillaPageProxy(pageProxy[0]);
                pageProxy[0] = null;
                android.webkit.WebStorage.getInstance().deleteAllData();
                // Cookies kept for Fastly parity; sign-out clears.
            }
        });
        dialog.show();
        // Wipe WebView storage/cookies before loading (v1.95,
        // Relay FirefoxLogin.kt: deleteAllData + removeAllCookies
        // before the page exists), then lend the live exit to
        // the page (Relay PageProxy) and load; direct when
        // nothing is connected. Load waits for the cookie wipe
        // callback so no stale cookie rides the first request.
        android.webkit.WebStorage.getInstance().deleteAllData();
        android.webkit.CookieManager.getInstance().removeAllCookies(
                new android.webkit.ValueCallback<Boolean>() {
            @Override public void onReceiveValue(Boolean removed) {
                State.log("[mozilla] signin storage=wiped");
                if (!dialog.isShowing()) return;
                pageProxy[0] = lendMozillaPageProxy(new Runnable() {
                    @Override public void run() {
                        if (dialog.isShowing()) {
                            web.loadUrl(oauth[0] != null
                                    ? oauth[0].authorizeUrl
                                    : "https://accounts.firefox.com/signin");
                        }
                    }
                });
            }
        });

        final long startedAt = System.currentTimeMillis();
        watch[0] = new Runnable() {
            public void run() {
                if (finishing[0] || !dialog.isShowing()) return;
                // Render live stage (fa/en via I18n strings below).
                String stageFa;
                if ("loading".equals(lastStage[0])) {
                    stageFa = "مرحله: باز کردن صفحه ورود";
                } else if ("page".equals(lastStage[0])) {
                    stageFa = "مرحله: صفحه ورود باز شد";
                } else if ("email".equals(lastStage[0])) {
                    stageFa = "مرحله: ایمیل";
                } else if ("password".equals(lastStage[0])) {
                    stageFa = "مرحله: رمز عبور";
                } else if ("webchannel".equals(lastStage[0])) {
                    stageFa = "مرحله: پاسخ مرورگر موزیلا";
                } else if ("code-received".equals(lastStage[0])) {
                    stageFa = "مرحله: کد ورود رسید — گرفتن توکن";
                } else if ("fallback".equals(lastStage[0])) {
                    stageFa = "مرحله: تلاش با روش دوم ورود";
                } else if ("plain".equals(lastStage[0])) {
                    stageFa = "مرحله: تلاش با ورود ساده موزیلا";
                } else {
                    stageFa = "مرحله: " + lastStage[0];
                }
                stage.setText(I18n.tr(stageFa)
                        + (lastWc[0].isEmpty() ? ""
                                : "  •  " + lastWc[0])
                        + (bridge.lastHttp.startsWith("406")
                                ? "  •  " + bridge.lastHttp : ""));
                // Detect email/password step from the page itself
                // (presence only, never values).
                web.evaluateJavascript(
                        "(function(){"
                        + "if(document.querySelector("
                        + "'input[type=password]'))return 'password';"
                        + "if(document.querySelector("
                        + "'input[type=email]'))return 'email';"
                        + "return '';})()",
                        new android.webkit.ValueCallback<String>() {
                            @Override public void onReceiveValue(
                                    String raw) {
                                if (finishing[0] || raw == null) return;
                                if (raw.contains("password")) {
                                    if (passwordAt[0] == 0) {
                                        passwordAt[0] =
                                                System.currentTimeMillis();
                                        State.log("[mozilla] stage"
                                                + "=password-step");
                                    }
                                    if (!"webchannel".equals(lastStage[0])
                                            && !"code-received"
                                                    .equals(lastStage[0])) {
                                        lastStage[0] = "password";
                                    }
                                } else if (raw.contains("email")
                                        && passwordAt[0] == 0) {
                                    lastStage[0] = "email";
                                }
                            }
                        });
                // Automatic fallback, narrowed in v1.82 (181
                // patch rule 5): swapping the attempt after the
                // password/code step is what caused the state
                // mismatch — account/login 406 alone must not
                // swap mid-flow, and once a session is captured
                // or a code was sent the page is progressing.
                // Desktop Fix B now fires only on an explicit
                // oauth_error; plain /signin only after the
                // desktop attempt itself stalls at password.
                // Attempt history above keeps every attempt
                // exchangeable either way.
                long nowMs = System.currentTimeMillis();
                boolean errorStalled = fallbackAt[0] > 0
                        && nowMs - fallbackAt[0] > 3000;
                boolean passwordStalled = passwordAt[0] > 0
                        && nowMs - passwordAt[0] > 45000;
                boolean midFlow = !bridge.wcSession.isEmpty()
                        || bridge.lastHttp.contains("send_code")
                        || bridge.lastHttp.contains("verify_code")
                        || "code-received".equals(lastStage[0]);
                if (errorStalled && !midFlow && oauth[0] != null
                        && oauth[0].androidClient
                        && !triedFallback[0]) {
                    triedFallback[0] = true;
                    passwordAt[0] = 0;
                    fallbackAt[0] = 0;
                    lastStage[0] = "fallback";
                    State.log("[mozilla] oauth fallback=desktop"
                            + " reason=oauth-error");
                    try {
                        oauth[0] = MozillaHelper.newOAuthAttempt(false);
                        attemptsByState.put(oauth[0].state, oauth[0]);
                        web.loadUrl(oauth[0].authorizeUrl);
                    } catch (Throwable ignored) {}
                } else if ((passwordStalled || errorStalled)
                        && !midFlow && triedFallback[0]
                        && !triedPlain[0]) {
                    triedPlain[0] = true;
                    passwordAt[0] = 0;
                    fallbackAt[0] = 0;
                    lastStage[0] = "plain";
                    State.log("[mozilla] oauth fallback=plain-signin"
                            + " reason=stall");
                    web.loadUrl("https://accounts.firefox.com/signin");
                }
                // Scrape fallback, with a 60s cooldown after a
                // failed exchange so a persistent 406 cannot loop
                // completeSignIn every watcher tick (v1.82).
                if (System.currentTimeMillis() - startedAt > 60000
                        && System.currentTimeMillis()
                                - lastFinishFailAt[0] > 60000) {
                    web.evaluateJavascript(
                            "(function(){var v=localStorage.getItem("
                            + "'__fxa_storage.accounts');"
                            + "if(v&&v.indexOf('sessionToken')>=0)return v;"
                            + "for(var i=0;i<localStorage.length;i++){"
                            + "var w=localStorage.getItem(localStorage.key(i))||'';"
                            + "if(w.indexOf('\"sessionToken\"')>=0)return w;}"
                            + "return null;})()",
                            new android.webkit.ValueCallback<String>() {
                                @Override public void onReceiveValue(String raw) {
                                    if (finishing[0] || raw == null
                                            || "null".equals(raw)) return;
                                    try {
                                        Object parsed = new org.json.JSONTokener(raw)
                                                .nextValue();
                                        if (!(parsed instanceof String)) return;
                                        JSONObject accounts =
                                                new JSONObject((String) parsed);
                                        // Relay parses accounts in
                                        // sorted-UID order; match it so
                                        // the same session is picked.
                                        java.util.List<String> keys =
                                                new java.util.ArrayList<String>();
                                        java.util.Iterator<String> kit =
                                                accounts.keys();
                                        while (kit.hasNext()) {
                                            keys.add(kit.next());
                                        }
                                        java.util.Collections.sort(keys);
                                        for (String key : keys) {
                                            JSONObject entry =
                                                    accounts.optJSONObject(key);
                                            if (entry == null) continue;
                                            String session = entry.optString(
                                                    "sessionToken", "");
                                            if (!session.matches("[0-9a-f]{64}")) {
                                                continue;
                                            }
                                            boolean verified = entry.optBoolean(
                                                    "verified", true);
                                            String url = web.getUrl();
                                            if (!verified && (url == null
                                                    || !url.contains("/settings"))) {
                                                return;
                                            }
                                            finishing[0] = true;
                                            finishMozillaLogin(dialog, progress,
                                                    error, stage, web, bridge,
                                                    session,
                                                    entry.optString("email", ""),
                                                    resumeAfterFinishFailure);
                                            return;
                                        }
                                    } catch (Throwable ignored) {}
                                }
                            });
                }
                if (!finishing[0]) scheduleWatch.run();
            }
        };
        scheduleWatch.run();
    }

    /**
     * Relay-style Mozilla sign-in (v1.96), fallback only after
     * FxA 406s the OAuth page's account/login|create. Mirrors
     * Relay FirefoxLogin.kt exactly where it matters: bare
     * accounts.firefox.com/signin, stock WebView UA, JS + DOM
     * storage only, NO JS interface / injected hook / observer,
     * storage+cookies wiped before the page exists, live exit
     * lent to the page, session read from the page's own
     * localStorage once a second (after 3s), verified-or-
     * /settings gate, then the session is traded over platform
     * HTTPS (completeSignIn with no in-page fetch) and spent.
     * Email/password/code go into Mozilla's page only.
     */
    private void openMozillaRelayLogin() {
        State.log("[mozilla] relay-signin open ua=default"
                + " bridge=none");
        final android.app.Dialog dialog = new android.app.Dialog(
                hostActivity,
                android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        LinearLayout root = new LinearLayout(SettingsScreen.this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        LinearLayout bar = row();
        bar.setBackgroundColor(Ui.SURFACE);
        Ui.pad(bar, SettingsScreen.this, 6, 6, 6, 6);
        ImageView close = new ImageView(SettingsScreen.this);
        close.setImageResource(R.drawable.ic_x);
        close.setColorFilter(Ui.MUTED);
        Ui.pad(close, SettingsScreen.this, 10, 10, 10, 10);
        close.setContentDescription(I18n.tr("بستن"));
        SoftUi.pressScale(close);
        close.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { dialog.dismiss(); }
        });
        bar.addView(close, new LinearLayout.LayoutParams(
                Ui.dp(SettingsScreen.this, 44),
                Ui.dp(SettingsScreen.this, 44)));
        TextView title = Ui.text(SettingsScreen.this,
                "ورود به موزیلا", 16, Ui.TEXT, true);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginStart(Ui.dp(SettingsScreen.this, 6));
        bar.addView(title, tlp);
        root.addView(bar, match());
        final android.widget.ProgressBar progress =
                new android.widget.ProgressBar(SettingsScreen.this,
                        null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        SoftUi.softProgress(progress, Ui.PRIMARY);
        root.addView(progress, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                Ui.dp(SettingsScreen.this, 3)));
        final TextView error = Ui.text(SettingsScreen.this, "",
                12.5f, Ui.ERROR, false);
        error.setVisibility(View.GONE);
        Ui.pad(error, SettingsScreen.this, 14, 8, 14, 8);
        root.addView(error, match());
        final TextView stage = Ui.text(SettingsScreen.this,
                I18n.tr("مرحله: تلاش با ورود ساده موزیلا"),
                11, Ui.MUTED, false);
        Ui.pad(stage, SettingsScreen.this, 14, 4, 14, 4);
        LinearLayout stageRow = row();
        stageRow.setBackgroundColor(Ui.SURFACE);
        stageRow.addView(stage, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(stageRow, match());

        final android.webkit.WebView web =
                new android.webkit.WebView(hostActivity);
        // Relay parity: JS + DOM storage, nothing else. No
        // third-party-cookie or mixed-content overrides, no UA
        // override, no JavascriptInterface.
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.setWebViewClient(new android.webkit.WebViewClient() {
            @Override public void onPageStarted(
                    android.webkit.WebView v, String url,
                    android.graphics.Bitmap favicon) {
                progress.setVisibility(View.VISIBLE);
            }
            @Override public void onPageFinished(
                    android.webkit.WebView v, String url) {
                progress.setVisibility(View.GONE);
                State.log("[mozilla] relay-signin page path="
                        + (url == null ? "?"
                                : android.net.Uri.parse(url)
                                        .getPath()));
            }
            @Override public void onReceivedError(
                    android.webkit.WebView v,
                    android.webkit.WebResourceRequest req,
                    android.webkit.WebResourceError err) {
                if (req != null && req.isForMainFrame()) {
                    progress.setVisibility(View.GONE);
                    error.setText(I18n.tr(
                            "صفحه موزیلا روی این شبکه باز نشد — شبکه را عوض کن و دوباره تلاش کن"));
                    error.setVisibility(View.VISIBLE);
                }
            }
        });
        root.addView(web, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        dialog.setContentView(root);
        Ui.fontTree(SettingsScreen.this, root);
        final LoopbackProxy[] pageProxy = {null};
        final boolean[] finishing = {false};
        final String[] sessionAttempted = {""};
        final android.os.Handler handler = new android.os.Handler(
                android.os.Looper.getMainLooper());
        final Runnable[] watch = new Runnable[1];
        dialog.setOnDismissListener(
                new android.content.DialogInterface
                        .OnDismissListener() {
            @Override public void onDismiss(
                    android.content.DialogInterface d) {
                finishing[0] = true;
                handler.removeCallbacksAndMessages(null);
                try { web.destroy(); } catch (Throwable ignored) {}
                returnMozillaPageProxy(pageProxy[0]);
                pageProxy[0] = null;
                android.webkit.WebStorage.getInstance()
                        .deleteAllData();
                android.webkit.CookieManager.getInstance()
                        .removeAllCookies(null);
            }
        });
        dialog.show();
        // Wipe before the page exists (Relay), then lend the
        // live exit and load the bare sign-in page.
        android.webkit.WebStorage.getInstance().deleteAllData();
        android.webkit.CookieManager.getInstance()
                .removeAllCookies(
                        new android.webkit.ValueCallback<Boolean>() {
            @Override public void onReceiveValue(Boolean removed) {
                State.log("[mozilla] relay-signin storage=wiped");
                if (!dialog.isShowing()) return;
                pageProxy[0] = lendMozillaPageProxy(new Runnable() {
                    @Override public void run() {
                        if (dialog.isShowing()) {
                            web.loadUrl("https://accounts"
                                    + ".firefox.com/signin");
                        }
                    }
                });
            }
        });
        // Watch: read the account the page stores, once a
        // second after a 3s settle (Relay). Origin-pinned;
        // verified-or-/settings gate; one trade per session.
        final long startedAt = System.currentTimeMillis();
        watch[0] = new Runnable() {
            @Override public void run() {
                if (finishing[0] || !dialog.isShowing()) return;
                String url = web.getUrl();
                if (System.currentTimeMillis() - startedAt > 3000
                        && url != null && url.startsWith(
                                "https://accounts.firefox.com/")) {
                    web.evaluateJavascript(
                            "(function(){var v=localStorage"
                            + ".getItem('__fxa_storage.accounts');"
                            + "if(v&&v.indexOf('sessionToken')>=0)"
                            + "return v;"
                            + "for(var i=0;i<localStorage.length;i++){"
                            + "var w=localStorage.getItem("
                            + "localStorage.key(i))||'';"
                            + "if(w.indexOf('\"sessionToken\"')>=0)"
                            + "return w;}"
                            + "return null;})()",
                            new android.webkit
                                    .ValueCallback<String>() {
                        @Override public void onReceiveValue(
                                String raw) {
                            if (finishing[0] || raw == null
                                    || "null".equals(raw)) return;
                            try {
                                Object parsed = new org.json
                                        .JSONTokener(raw).nextValue();
                                if (!(parsed instanceof String)) {
                                    return;
                                }
                                JSONObject accounts = new JSONObject(
                                        (String) parsed);
                                java.util.List<String> keys =
                                        new java.util.ArrayList<String>();
                                java.util.Iterator<String> kit =
                                        accounts.keys();
                                while (kit.hasNext()) {
                                    keys.add(kit.next());
                                }
                                java.util.Collections.sort(keys);
                                for (String key : keys) {
                                    JSONObject entry = accounts
                                            .optJSONObject(key);
                                    if (entry == null) continue;
                                    String session = entry.optString(
                                            "sessionToken", "");
                                    if (!session.matches(
                                            "[0-9a-f]{64}")
                                            || session.equals(
                                                    sessionAttempted[0])) {
                                        continue;
                                    }
                                    boolean verified = entry
                                            .optBoolean("verified",
                                                    false);
                                    String u = web.getUrl();
                                    if (!verified && (u == null
                                            || !u.contains(
                                                    "/settings"))) {
                                        return;
                                    }
                                    finishing[0] = true;
                                    sessionAttempted[0] = session;
                                    final String mail = entry
                                            .optString("email", "");
                                    State.log("[mozilla] relay-signin"
                                            + " session=captured"
                                            + " verified=" + verified);
                                    finishMozillaExchange(dialog,
                                            progress, error, stage,
                                            new MozExchange() {
                                        @Override public void run()
                                                throws Exception {
                                            MozillaHelper
                                                    .completeSignIn(
                                                    SettingsScreen.this,
                                                    session, mail, null);
                                        }
                                    }, "mozilla-relay-login",
                                            new Runnable() {
                                        @Override public void run() {
                                            // Trade failed: stay on
                                            // the page, do not loop
                                            // the same session.
                                            finishing[0] = false;
                                            handler.postDelayed(
                                                    watch[0], 1000);
                                        }
                                    });
                                    return;
                                }
                            } catch (Throwable ignored) {}
                        }
                    });
                }
                if (!finishing[0]) {
                    handler.postDelayed(watch[0], 1000);
                }
            }
        };
        handler.postDelayed(watch[0], 1000);
    }

    /** One Mozilla token exchange (OAuth code or session). */
    private interface MozExchange {
        void run() throws Exception;
    }

    /**
     * Shared Mozilla finish (v1.82). MUST be callable from any
     * thread: the WebChannel oauth_login message arrives on the
     * WebView JS-bridge thread, and touching Views there threw
     * CalledFromWrongThreadException before the exchange thread
     * ever started (v1.81 stall: code captured, page left polling
     * email_bounce_status). All View work is posted to the UI
     * thread here. On token success the dialog closes FIRST and
     * the server list is fetched afterwards in the background, so
     * a slow server-list call can no longer look like a sign-in
     * stall. On failure onFailure (UI thread) unfreezes the
     * dialog and resumes the watcher.
     */
    private void finishMozillaExchange(
            final android.app.Dialog dialog,
            final android.widget.ProgressBar progress,
            final TextView error, final TextView stage,
            final MozExchange exchange, final String threadName,
            final Runnable onFailure) {
        State.log("[mozilla] oauth stage=exchange-start");
        mozLoginBusy = true;
        hostActivity.runOnUiThread(new Runnable() {
            @Override public void run() {
                progress.setVisibility(View.VISIBLE);
                error.setVisibility(View.GONE);
                if (stage != null) {
                    stage.setText(I18n.tr(
                            "مرحله: کد ورود رسید — گرفتن توکن"));
                }
            }
        });
        new Thread(new Runnable() {
            @Override public void run() {
                String err = null;
                try {
                    exchange.run();
                } catch (Throwable t) {
                    err = t.getMessage() == null
                            ? t.getClass().getSimpleName()
                            : t.getMessage();
                }
                final String failure = err;
                if (failure == null) {
                    State.log("[mozilla] oauth stage=exchange-ok");
                } else {
                    State.log("[mozilla] oauth stage=exchange-failed");
                }
                hostActivity.runOnUiThread(new Runnable() {
                    @Override public void run() {
                        mozLoginBusy = false;
                        progress.setVisibility(View.GONE);
                        if (failure == null) {
                            // Next connect is Mozilla (separate
                            // direct); the borrowed live tunnel
                            // keeps its own snapshot until cut.
                            AetherVpnService.setExitMode(prefs, "mozilla");
                            dialog.dismiss();
                            if (mozStatus != null) {
                                mozStatus.setText(I18n.tr(
                                        "وارد موزیلا شدی — مستقیم وصل می‌شود"));
                            }
                            refreshMozilla();
                            refreshMenuValues();
                            Ui.toast(SettingsScreen.this,
                                    "وارد موزیلا شدی", Toast.LENGTH_SHORT);
                        } else {
                            error.setText(I18n.tr(failure));
                            error.setVisibility(View.VISIBLE);
                            if (onFailure != null) onFailure.run();
                        }
                    }
                });
                if (failure == null) {
                    // Server list after the dialog is gone; a slow
                    // or failed fetch never blocks sign-in.
                    try {
                        MozillaHelper.fetchServers(SettingsScreen.this);
                    } catch (Throwable ignored) {}
                    hostActivity.runOnUiThread(new Runnable() {
                        @Override public void run() {
                            refreshMozilla();
                            refreshMenuValues();
                        }
                    });
                }
            }
        }, threadName).start();
    }

    /** Exchange the captured OAuth code; same success handling. */
    private void finishMozillaOAuth(final android.app.Dialog dialog,
            final android.widget.ProgressBar progress,
            final TextView error, final TextView stage,
            final android.webkit.WebView web,
            final MozBridge bridge, final String code,
            final MozillaHelper.OAuthAttempt attempt,
            final String sessionFallback, final String email,
            final Runnable onFailure) {
        finishMozillaExchange(dialog, progress, error, stage,
                new MozExchange() {
                    @Override public void run() throws Exception {
                        MozillaHelper.exchangeOAuthCode(
                                SettingsScreen.this, code,
                                attempt.verifier, attempt.clientId,
                                mozWebFetch(web, bridge),
                                sessionFallback, email);
                    }
                }, "mozilla-oauth", onFailure);
    }

    private void finishMozillaLogin(final android.app.Dialog dialog,
            final android.widget.ProgressBar progress, final TextView error,
            final TextView stage, final android.webkit.WebView web,
            final MozBridge bridge, final String session,
            final String email, final Runnable onFailure) {
        finishMozillaExchange(dialog, progress, error, stage,
                new MozExchange() {
                    @Override public void run() throws Exception {
                        MozillaHelper.completeSignIn(
                                SettingsScreen.this, session, email,
                                mozWebFetch(web, bridge));
                    }
                }, "mozilla-login", onFailure);
    }

    private String languageLabel() {
        String v = prefs.getString("ui_language", "system");
        if ("fa".equals(v)) return "فارسی";
        if ("en".equals(v)) return "انگلیسی";
        return "خودکار با سیستم";
    }

    /** Language picker: last settings option. Auto / Persian / English. */
    private void buildLanguageSection(LinearLayout col) {
        LinearLayout card = section(col, R.drawable.ic_language, "زبان");
        languageBox = new LinearLayout(SettingsScreen.this);
        languageBox.setOrientation(LinearLayout.VERTICAL);
        card.addView(languageBox);
        buildLanguageOptions();
    }

    private void buildLanguageOptions() {
        if (languageBox == null) return;
        languageBox.removeAllViews();
        String current = prefs.getString("ui_language", "system");
        final String[][] options = {
                {"system", "خودکار با سیستم", "با زبان گوشی هماهنگ می‌شود"},
                {"fa", "فارسی", "همیشه فارسی"},
                {"en", "انگلیسی", "همیشه انگلیسی"},
        };
        for (final String[] o : options) {
            boolean selected = o[0].equals(current);
            LinearLayout r = row();
            r.setBackground(Ui.rounded(selected ? Ui.PRIMARY_CONTAINER
                    : android.graphics.Color.TRANSPARENT, 0, 16, SettingsScreen.this));
            Ui.pad(r, SettingsScreen.this, 12, 11, 12, 11);
            LinearLayout.LayoutParams rlp = match();
            rlp.topMargin = Ui.dp(SettingsScreen.this, 10);
            languageBox.addView(r, rlp);
            r.addView(iconBadge(R.drawable.ic_language,
                    selected ? Ui.ICON_SEL : Ui.ICON_BG,
                    selected ? Ui.ACCENT : Ui.MUTED));
            LinearLayout texts = new LinearLayout(SettingsScreen.this);
            texts.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams xlp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            xlp.setMarginStart(Ui.dp(SettingsScreen.this, 10));
            r.addView(texts, xlp);
            texts.addView(Ui.text(SettingsScreen.this, o[1], 15,
                    selected ? Ui.ON_PRIMARY_CONTAINER : Ui.TEXT, true));
            texts.addView(Ui.text(SettingsScreen.this, o[2], 11.5f, Ui.MUTED, false));
            if (selected) {
                ImageView check = new ImageView(SettingsScreen.this);
                check.setImageResource(R.drawable.ic_check);
                check.setColorFilter(Ui.ACCENT);
                r.addView(check, new LinearLayout.LayoutParams(
                        Ui.dp(SettingsScreen.this, 20), Ui.dp(SettingsScreen.this, 20)));
            }
            r.setContentDescription(I18n.tr(o[1]));
            r.setSelected(selected);
            r.setFocusable(true);
            SoftUi.pressScale(r);
            r.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (o[0].equals(prefs.getString("ui_language", "system"))) return;
                    prefs.edit().putString("ui_language", o[0]).apply();
                    I18n.init(SettingsScreen.this);
                    hostActivity.recreate();
                }
            });
        }
        Ui.fontTree(SettingsScreen.this, languageBox);
    }

    private void buildManualProtonSection(LinearLayout card) {
        final LinearLayout manualBox = new LinearLayout(SettingsScreen.this);
        manualBox.setOrientation(LinearLayout.VERTICAL);
        manualBox.setVisibility(View.GONE);
        card.addView(disclosureRow(R.drawable.ic_key, "کانفیگ دستی پروتون",
                "", manualBox));
        card.addView(manualBox);
        final EditText protonInput = new EditText(SettingsScreen.this);
        protonInput.setHint("[Interface]\nPrivateKey = ...");
        protonInput.setTextSize(11);
        protonInput.setTextColor(Ui.TEXT);
        protonInput.setHintTextColor(Ui.MUTED);
        protonInput.setContentDescription(I18n.tr("کانفیگ دستی پروتون"));
        protonInput.setTypeface(Ui.font(SettingsScreen.this, false));
        protonInput.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        protonInput.setTextDirection(View.TEXT_DIRECTION_LTR);
        protonInput.setGravity(Gravity.TOP | Gravity.LEFT);
        protonInput.setBackground(Ui.rounded(Ui.SURFACE, Ui.OUTLINE,
                DesignTokens.RADIUS_CONTROL, SettingsScreen.this));
        Ui.pad(protonInput, SettingsScreen.this, 14, 12, 14, 12);
        LinearLayout.LayoutParams pilp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(SettingsScreen.this, 100));
        pilp.topMargin = Ui.dp(SettingsScreen.this, 8);
        manualBox.addView(protonInput, pilp);
        lockable.add(protonInput);
        Button protonSave = pillButton("ذخیره کانفیگ دستی", false);
        protonSave.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String text = protonInput.getText().toString().trim();
                if (!text.contains("PrivateKey") || !text.contains("Endpoint")) {
                    Ui.toast(SettingsScreen.this,
                            "کانفیگ کامل نیست — PrivateKey و Endpoint لازم است",
                            Toast.LENGTH_LONG);
                    return;
                }
                if (!ProtonHelper.saveProtonConfig(SettingsScreen.this, text)) {
                    Ui.toast(SettingsScreen.this,
                            "ذخیره رمزنگاری‌شده نشد", Toast.LENGTH_LONG);
                    return;
                }
                prefs.edit().putString("proton_mode", "manual")
                        .putBoolean("change_ip_on", true)
                        .apply();
                AetherVpnService.setExitMode(prefs, "proton");
                protonInput.setText("");
                refreshChangeIp();
                Ui.toast(SettingsScreen.this, "ذخیره شد", Toast.LENGTH_SHORT);
                refreshLocks();
            }
        });
        LinearLayout.LayoutParams pblp = match();
        pblp.topMargin = Ui.dp(SettingsScreen.this, 8);
        manualBox.addView(protonSave, pblp);
        lockable.add(protonSave);
    }

    private void buildWsImportSection(LinearLayout card) {
        final LinearLayout importBox = new LinearLayout(SettingsScreen.this);
        importBox.setOrientation(LinearLayout.VERTICAL);
        importBox.setVisibility(View.GONE);
        card.addView(disclosureRow(R.drawable.ic_layers, "ایمپورت کانفیگ Windscribe",
                "", importBox));
        card.addView(importBox);
        wsStatus = Ui.text(SettingsScreen.this, "", 12, Ui.MUTED, false);
        LinearLayout.LayoutParams wslp = match();
        wslp.topMargin = Ui.dp(SettingsScreen.this, 10);
        importBox.addView(wsStatus, wslp);
        wsListBox = new LinearLayout(SettingsScreen.this);
        wsListBox.setOrientation(LinearLayout.VERTICAL);
        importBox.addView(wsListBox);
        final EditText userInput = input("نام کاربری Windscribe (اختیاری، فقط روی گوشی)", 44);
        importBox.addView(userInput);
        lockable.add(userInput);
        final EditText ccInput = input("کد کشور دو حرفی — مثل CA یا NL", 44);
        importBox.addView(ccInput);
        lockable.add(ccInput);
        final EditText cfgInput = input("[Interface]\nPrivateKey = ...", 110);
        cfgInput.setTypeface(Ui.font(SettingsScreen.this, false));
        cfgInput.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        cfgInput.setTextDirection(View.TEXT_DIRECTION_LTR);
        cfgInput.setGravity(Gravity.TOP | Gravity.LEFT);
        importBox.addView(cfgInput);
        lockable.add(cfgInput);
        Button save = pillButton("ذخیره رمزنگاری‌شده و انتخاب Windscribe", true);
        save.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String err = WindscribeStore.add(SettingsScreen.this,
                        userInput.getText().toString(),
                        ccInput.getText().toString(),
                        cfgInput.getText().toString());
                if (err != null) {
                    Ui.toast(SettingsScreen.this, err, Toast.LENGTH_LONG);
                    return;
                }
                AetherVpnService.setExitMode(prefs, "windscribe");
                prefs.edit().putString("windscribe_country",
                                ccInput.getText().toString().trim().toUpperCase())
                        .apply();
                cfgInput.setText("");
                refreshWsList();
                Ui.toast(SettingsScreen.this, "کانفیگ Windscribe ذخیره شد",
                        Toast.LENGTH_SHORT);
                refreshLocks();
            }
        });
        LinearLayout.LayoutParams sblp = match();
        sblp.topMargin = Ui.dp(SettingsScreen.this, 8);
        importBox.addView(save, sblp);
        lockable.add(save);
        Button clear = pillButton("حذف همه کانفیگ‌های Windscribe", false);
        clear.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (locked()) return;
                WindscribeStore.clearConfigs(SettingsScreen.this);
                prefs.edit().remove("windscribe_country").apply();
                refreshWsProfiles();
                refreshWsList();
                Ui.toast(SettingsScreen.this, "حذف شد", Toast.LENGTH_SHORT);
            }
        });
        LinearLayout.LayoutParams cblp = match();
        cblp.topMargin = Ui.dp(SettingsScreen.this, 8);
        importBox.addView(clear, cblp);
        lockable.add(clear);
        refreshWsList();
    }

    private void buildAdvancedSection(LinearLayout card) {
        final LinearLayout box = new LinearLayout(SettingsScreen.this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setVisibility(View.GONE);
        card.addView(disclosureRow(R.drawable.ic_sliders, "گزینه‌های پیشرفته",
                "", box));
        card.addView(box);

        TextView scanTitle = Ui.text(SettingsScreen.this, "حالت اسکن سرور", 13, Ui.TEXT, true);
        LinearLayout.LayoutParams stlp = wrap();
        stlp.topMargin = Ui.dp(SettingsScreen.this, 12);
        stlp.bottomMargin = Ui.dp(SettingsScreen.this, 2);
        box.addView(scanTitle, stlp);
        scanBox = new LinearLayout(SettingsScreen.this);
        scanBox.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams sblp = match();
        sblp.topMargin = Ui.dp(SettingsScreen.this, 6);
        box.addView(scanBox, sblp);
        buildChips(scanBox, SCANS, "scan_mode", "turbo");

        switchRow(box, R.drawable.ic_globe, "HTTP/2 به‌جای HTTP/3",
                "", "h2", true);
        switchRow(box, R.drawable.ic_layers, "تکه‌تکه‌کردن ClientHello",
                "", "fragment", true);
        Button fastest = pillButton("پیدا کردن سریع‌ترین مسیر در اتصال بعدی", false);
        LinearLayout.LayoutParams fblp = match();
        fblp.topMargin = Ui.dp(SettingsScreen.this, 8);
        box.addView(fastest, fblp);
        fastest.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                prefs.edit().putBoolean("fastest_route_once", true).apply();
                Ui.toast(SettingsScreen.this,
                        "ثبت شد — دفعه بعد که وصل شوی اسکن سریع‌ترین مسیر انجام می‌شود",
                        Toast.LENGTH_LONG);
            }
        });
    }

    private void buildLogSection(LinearLayout card) {
        final LinearLayout box = new LinearLayout(SettingsScreen.this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setVisibility(View.GONE);
        card.addView(disclosureRow(R.drawable.ic_terminal, "مشاهده لاگ عیب‌یابی",
                "", box));
        card.addView(box);

        LinearLayout btnRow = row();
        LinearLayout.LayoutParams brlp = match();
        brlp.topMargin = Ui.dp(SettingsScreen.this, 10);
        box.addView(btnRow, brlp);
        Button copy = pillButton("کپی لاگ", false);
        copy.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("log", State.logText()));
                Ui.toast(SettingsScreen.this,
                        "کپی شد — لاگ ممکن است آی‌پی خروجی داشته باشد، با احتیاط بفرست",
                        Toast.LENGTH_LONG);
            }
        });
        btnRow.addView(copy, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        Button clear = pillButton("پاک‌کردن", false);
        clear.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { State.clearLog(); }
        });
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        clp.setMarginStart(Ui.dp(SettingsScreen.this, 8));
        btnRow.addView(clear, clp);

        logScroll = new ScrollView(SettingsScreen.this);
        logScroll.setBackground(Ui.rounded(Ui.SURFACE_VARIANT, Ui.OUTLINE,
                DesignTokens.RADIUS_CONTROL, SettingsScreen.this));
        logScroll.setNestedScrollingEnabled(true);
        logText = new TextView(SettingsScreen.this);
        logText.setTextSize(11);
        logText.setTextColor(ColorStateList.valueOf(Ui.MUTED));
        logText.setTypeface(Ui.font(SettingsScreen.this, false));
        logText.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        logText.setTextDirection(View.TEXT_DIRECTION_LTR);
        Ui.pad(logText, SettingsScreen.this, 12, 12, 12, 12);
        SoftUi.tabular(logText);
        logScroll.addView(logText);
        LinearLayout.LayoutParams lslp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(SettingsScreen.this, 220));
        lslp.topMargin = Ui.dp(SettingsScreen.this, 10);
        box.addView(logScroll, lslp);
    }

    private void buildAboutSection(LinearLayout card) {
        final LinearLayout box = new LinearLayout(SettingsScreen.this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setVisibility(View.GONE);
        card.addView(disclosureRow(R.drawable.ic_info, "درباره LIGVAN VPN",
                "", box));
        card.addView(box);

        LinearLayout verRow = row();
        LinearLayout.LayoutParams vrlp = match();
        vrlp.topMargin = Ui.dp(SettingsScreen.this, 10);
        box.addView(verRow, vrlp);
        TextView name = Ui.text(SettingsScreen.this, Ui.iso("LIGVAN VPN"), 15, Ui.TEXT, true);
        verRow.addView(name, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        String version = "";
        try {
            version = getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable ignored) {}
        TextView badge = Ui.text(SettingsScreen.this, Ui.iso("v" + version), 11.5f,
                Ui.ON_PRIMARY_CONTAINER, true);
        Ui.center(badge);
        badge.setBackground(Ui.rounded(Ui.PRIMARY_CONTAINER, 0, 999, SettingsScreen.this));
        Ui.pad(badge, SettingsScreen.this, 10, 3, 10, 3);
        verRow.addView(badge);

        aboutLine(box, "ساخته‌شده توسط حجت و علیرضا");
        aboutLine(box, "هسته: " + Ui.iso("Aether 2.5.0") + " از "
                + Ui.iso("CluvexStudio") + " (" + Ui.iso("WARP — MASQUE / WireGuard / Gool")
                + ") — مجوز " + Ui.iso("AGPL-3.0"));
        aboutLink(box, "github.com/CluvexStudio/Aether",
                "https://github.com/CluvexStudio/Aether");
        aboutLine(box, "پل " + Ui.iso("TUN") + ": " + Ui.iso("hev-socks5-tunnel")
                + " از " + Ui.iso("heiher") + " — مجوز " + Ui.iso("MIT"));
        aboutLink(box, "github.com/heiher/hev-socks5-tunnel",
                "https://github.com/heiher/hev-socks5-tunnel");
        aboutLine(box, "روش حساب مهمان پروتون با الهام از مستندات "
                + Ui.iso("GeorgeXie2333/usque-app") + " (" + Ui.iso("MIT")
                + ") پیاده شده؛ زنجیره " + Ui.iso("WireGuard") + " با "
                + Ui.iso("wireguard-go") + " (" + Ui.iso("MIT") + ").");
        aboutLine(box, "متن کامل مجوزها داخل اپ (" + Ui.iso("assets/licenses")
                + ") همراه است.");
    }

    private void aboutLine(LinearLayout box, String text) {
        TextView t = Ui.text(SettingsScreen.this, text, 12.5f, Ui.MUTED, false);
        t.setLineSpacing(0, 1.35f);
        LinearLayout.LayoutParams lp = match();
        lp.topMargin = Ui.dp(SettingsScreen.this, 8);
        box.addView(t, lp);
    }

    private void aboutLink(LinearLayout box, String label, final String url) {
        TextView t = Ui.text(SettingsScreen.this, Ui.iso(label), 12.5f, Ui.PRIMARY, false);
        t.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        t.setTextDirection(View.TEXT_DIRECTION_LTR);
        t.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp = match();
        lp.topMargin = Ui.dp(SettingsScreen.this, 2);
        box.addView(t, lp);
        t.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    startActivity(new android.content.Intent(
                            android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse(url)));
                } catch (Throwable ignored) {}
            }
        });
    }

    /** Real stored plan usage (never hardcoded). */
    private void updateWsUsage(JSONObject plan) {
        if (wsUsageBar == null || wsUsageText == null) return;
        if (plan == null) {
            wsUsageBar.setVisibility(View.GONE);
            wsUsageText.setVisibility(View.GONE);
            return;
        }
        if (plan.optBoolean("premium", false)) {
            wsUsageText.setText(I18n.tr("پلن Pro — بدون سقف حجم"));
            wsUsageText.setVisibility(View.VISIBLE);
            wsUsageBar.setVisibility(View.GONE);
            return;
        }
        long used = plan.optLong("used", 0);
        long max = plan.optLong("max", -1);
        if (max <= 0) {
            wsUsageBar.setVisibility(View.GONE);
            wsUsageText.setVisibility(View.GONE);
            return;
        }
        double usedGb = used / 1073741824.0;
        double maxGb = max / 1073741824.0;
        double leftGb = Math.max(0, maxGb - usedGb);
        wsUsageText.setText(I18n.tr(Ui.faDigits(String.format(java.util.Locale.US,
                "%.1f از %.0f گیگ مصرف شده • %.1f گیگ مانده",
                usedGb, maxGb, leftGb))));
        wsUsageText.setVisibility(View.VISIBLE);
        wsUsageBar.setVisibility(View.VISIBLE);
        wsUsageBar.setProgress((int) Math.min(1000, used * 1000 / max));
    }

    private static String countryName(String code) {
        String fa = COUNTRY_FA.get(code);
        return fa != null ? fa + " (" + code + ")" : code;
    }

    // ------------------------------------------------------------- builders

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(SettingsScreen.this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        return r;
    }

    private LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams match() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    /** M3 section: simple header + one flat outlined group card. */
    private LinearLayout section(LinearLayout parent, int icon, String title) {
        return section(parent, icon, title, false);
    }

    private LinearLayout section(LinearLayout parent, int icon, String title,
                                 boolean withHeader) {
        if (!withHeader) {
            LinearLayout c = new LinearLayout(SettingsScreen.this);
            c.setOrientation(LinearLayout.VERTICAL);
            c.setLayoutDirection(I18n.dir());
            c.setBackground(Ui.ticketRounded(Ui.SURFACE, Ui.OUTLINE, SettingsScreen.this));
            DesignTokens.softShadow(c, Ui.dark(), false);
            Ui.pad(c, SettingsScreen.this, 18, 10, 18, 18);
            LinearLayout.LayoutParams clp = match();
            clp.topMargin = Ui.dp(SettingsScreen.this, 12);
            parent.addView(c, clp);
            return c;
        }
        LinearLayout head = row();
        LinearLayout.LayoutParams hlp = match();
        hlp.topMargin = Ui.dp(SettingsScreen.this, 20);
        hlp.bottomMargin = Ui.dp(SettingsScreen.this, 8);
        parent.addView(head, hlp);
        head.addView(SoftUi.iconBadge(SettingsScreen.this, icon,
                Math.abs(title.hashCode())));
        TextView t = Ui.text(SettingsScreen.this, title, 17, Ui.TEXT, true);
        t.setLineSpacing(0, 1.3f);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginStart(Ui.dp(SettingsScreen.this, 12));
        head.addView(t, tlp);

        LinearLayout c = new LinearLayout(SettingsScreen.this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setLayoutDirection(I18n.dir());
        c.setBackground(Ui.ticketRounded(Ui.SURFACE, Ui.OUTLINE, SettingsScreen.this));
        DesignTokens.softShadow(c, Ui.dark(), false);
        Ui.pad(c, SettingsScreen.this, 18, 10, 18, 18);
        parent.addView(c, match());
        return c;
    }

    private View iconBadge(int icon, int bg, int tint) {
        ImageView iv = new ImageView(SettingsScreen.this);
        iv.setImageResource(icon);
        iv.setColorFilter(tint);
        iv.setBackground(Ui.rounded(bg, 0, 14, SettingsScreen.this));
        Ui.pad(iv, SettingsScreen.this, 9, 9, 9, 9);
        iv.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        iv.setLayoutParams(new LinearLayout.LayoutParams(Ui.dp(SettingsScreen.this, 40), Ui.dp(SettingsScreen.this, 40)));
        return iv;
    }

    /** Y of a view inside the settings scroll content. */
    private int topInScroll(View v) {
        int y = 0;
        View cur = v;
        while (cur != null && pageScroll != null
                && cur != pageScroll.getChildAt(0)) {
            y += cur.getTop();
            Object parent = cur.getParent();
            cur = parent instanceof View ? (View) parent : null;
        }
        return y;
    }

    /** Tappable row that expands/collapses its box (progressive disclosure). */
    private View disclosureRow(int icon, String title, String hint, final View box) {
        return disclosureRow(icon, title, hint, box, null);
    }

    /** Same, handing back the hint view so callers can keep it
     *  current (e.g. the selected connection method). */
    private View disclosureRow(int icon, String title, String hint,
                               final View box, TextView[] hintOut) {
        LinearLayout r = row();
        Ui.pad(r, SettingsScreen.this, 2, 12, 2, 6);
        r.setMinimumHeight(Ui.dp(SettingsScreen.this, 60));
        LinearLayout.LayoutParams lp = match();
        lp.topMargin = Ui.dp(SettingsScreen.this, 6);
        r.setLayoutParams(lp);
        r.addView(SoftUi.iconBadge(SettingsScreen.this, icon,
                Math.abs(title.hashCode())));
        LinearLayout texts = new LinearLayout(SettingsScreen.this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams xlp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        xlp.setMarginStart(Ui.dp(SettingsScreen.this, 12));
        r.addView(texts, xlp);
        TextView dt = Ui.text(SettingsScreen.this, title, 15, Ui.TEXT, true);
        dt.setLineSpacing(0, 1.3f);
        texts.addView(dt);
        TextView dh = Ui.text(SettingsScreen.this, hint, 12, Ui.MUTED, false);
        dh.setLineSpacing(0, 1.3f);
        dh.setVisibility(hint == null || hint.isEmpty()
                ? View.GONE : View.VISIBLE);
        texts.addView(dh);
        if (hintOut != null) hintOut[0] = dh;
        final ImageView expand = new ImageView(SettingsScreen.this);
        expand.setImageResource(R.drawable.ic_expand);
        expand.setColorFilter(Ui.MUTED);
        expand.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        r.addView(expand, new LinearLayout.LayoutParams(Ui.dp(SettingsScreen.this, 20), Ui.dp(SettingsScreen.this, 20)));
        r.setContentDescription(I18n.tr(title));
        r.setFocusable(true);
        SoftUi.pressScale(r);
        final boolean[] open = {box.getVisibility() == View.VISIBLE};
        final android.animation.ValueAnimator[] anim =
                new android.animation.ValueAnimator[1];
        r.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                open[0] = !open[0];
                final boolean show = open[0];
                r.setSelected(show);
                expand.animate().rotation(show ? 180f : 0f)
                        .setDuration(260).start();
                if (anim[0] != null) anim[0].cancel();
                // Measure the box at its natural height so the
                // height animation and the scroll target are exact:
                // expanding scrolls the row to the top, collapsing
                // scrolls back up with the shrinking content, so
                // the page never jumps.
                int parentW = 0;
                if (box.getParent() instanceof View) {
                    View par = (View) box.getParent();
                    parentW = par.getWidth() - par.getPaddingLeft()
                            - par.getPaddingRight();
                }
                if (parentW <= 0) parentW = r.getWidth();
                box.measure(
                        View.MeasureSpec.makeMeasureSpec(
                                Math.max(0, parentW),
                                View.MeasureSpec.AT_MOST),
                        View.MeasureSpec.makeMeasureSpec(
                                0, View.MeasureSpec.UNSPECIFIED));
                final int targetH = box.getMeasuredHeight();
                final int fromH = box.getVisibility() == View.VISIBLE
                        ? box.getHeight() : 0;
                final int toH = show ? targetH : 0;
                if (show) {
                    box.setVisibility(View.VISIBLE);
                    box.setAlpha(0f);
                }
                final ViewGroup.LayoutParams lp = box.getLayoutParams();
                lp.height = fromH;
                box.setLayoutParams(lp);
                final int rowTop = topInScroll(r);
                final int contentDelta = toH - fromH;
                // Scroll destination after the height change lands.
                box.post(new Runnable() {
                    @Override public void run() {
                        if (pageScroll == null) return;
                        View content = pageScroll.getChildAt(0);
                        int maxScroll = Math.max(0,
                                content.getHeight() + contentDelta
                                        - pageScroll.getHeight());
                        int dest = Math.max(0, Math.min(maxScroll,
                                rowTop - Ui.dp(SettingsScreen.this, 12)));
                        pageScroll.smoothScrollTo(0, dest);
                    }
                });
                android.animation.ValueAnimator a =
                        android.animation.ValueAnimator.ofInt(fromH, toH);
                anim[0] = a;
                a.setDuration(320);
                a.setInterpolator(
                        new android.view.animation.DecelerateInterpolator());
                a.addUpdateListener(
                        new android.animation.ValueAnimator
                                .AnimatorUpdateListener() {
                    @Override public void onAnimationUpdate(
                            android.animation.ValueAnimator va) {
                        lp.height = (Integer) va.getAnimatedValue();
                        box.setLayoutParams(lp);
                        float f = va.getAnimatedFraction();
                        box.setAlpha(show ? f : 1f - f);
                    }
                });
                a.addListener(new android.animation.AnimatorListenerAdapter() {
                    @Override public void onAnimationEnd(
                            android.animation.Animator animation) {
                        lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                        box.setLayoutParams(lp);
                        box.setAlpha(1f);
                        if (!show) box.setVisibility(View.GONE);
                        anim[0] = null;
                    }
                    @Override public void onAnimationCancel(
                            android.animation.Animator animation) {
                        lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                        box.setLayoutParams(lp);
                        box.setAlpha(1f);
                        box.setVisibility(show ? View.VISIBLE : View.GONE);
                        anim[0] = null;
                    }
                });
                a.start();
            }
        });
        return r;
    }

    private int protocolIcon(String key) {
        if ("bolt".equals(key)) return R.drawable.ic_bolt;
        if ("globe".equals(key)) return R.drawable.ic_globe;
        return R.drawable.ic_layers;
    }

    private void buildProtocols() {
        protocolBox.removeAllViews();
        String current = prefs.getString("protocol", "auto");
        for (final String[] p : PROTOCOLS) {
            boolean selected = p[0].equals(current);
            LinearLayout r = row();
            r.setBackground(selected ? Ui.frostedRounded(true, 16, SettingsScreen.this) : Ui.rounded(android.graphics.Color.TRANSPARENT, Ui.OUTLINE, 16, SettingsScreen.this));
            Ui.pad(r, SettingsScreen.this, 12, 11, 12, 11);
            LinearLayout.LayoutParams rlp = match();
            rlp.topMargin = Ui.dp(SettingsScreen.this, 10);
            protocolBox.addView(r, rlp);
            r.addView(iconBadge(protocolIcon(p[3]), selected ? Ui.ICON_SEL : Ui.ICON_BG,
                    selected ? Ui.ACCENT : Ui.MUTED));
            LinearLayout texts = new LinearLayout(SettingsScreen.this);
            texts.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams xlp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            xlp.setMarginStart(Ui.dp(SettingsScreen.this, 10));
            r.addView(texts, xlp);
            LinearLayout titleRow = row();
            TextView protoTitle = Ui.text(SettingsScreen.this, Ui.iso(p[1]), 15,
                    selected ? Ui.ON_PRIMARY_CONTAINER : Ui.TEXT, true);
            titleRow.addView(protoTitle, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
            if ("auto".equals(p[0])) {
                TextView badge = Ui.text(SettingsScreen.this, "پیشنهادی", 10.5f,
                        Ui.ON_PRIMARY_CONTAINER, true);
                Ui.center(badge);
                badge.setBackground(Ui.rounded(Ui.PRIMARY_CONTAINER, 0, 999, SettingsScreen.this));
                Ui.pad(badge, SettingsScreen.this, 8, 2, 8, 2);
                LinearLayout.LayoutParams blp = wrap();
                blp.setMarginStart(Ui.dp(SettingsScreen.this, 8));
                titleRow.addView(badge, blp);
            }
            texts.addView(titleRow, match());
            if (selected) {
                ImageView check = new ImageView(SettingsScreen.this);
                check.setImageResource(R.drawable.ic_check);
                check.setColorFilter(Ui.ACCENT);
                r.addView(check, new LinearLayout.LayoutParams(Ui.dp(SettingsScreen.this, 20), Ui.dp(SettingsScreen.this, 20)));
            }
            r.setContentDescription(I18n.tr(Ui.iso(p[1])));
            r.setSelected(selected);
            r.setFocusable(true);
            SoftUi.pressScale(r);
            r.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (locked()) return;
                    prefs.edit().putString("protocol", p[0]).apply();
                    buildProtocols();
                    refreshLocks();
                }
            });
            lockable.add(r);
        }
    }

    private void buildChips(final LinearLayout box, final String[][] items,
                            final String key, final String def) {
        box.removeAllViews();
        String current = prefs.getString(key, def);
        for (final String[] item : items) {
            boolean selected = item[0].equals(current);
            TextView chip = Ui.text(SettingsScreen.this, item[1], 13,
                    selected ? Ui.ON_PRIMARY_CONTAINER : Ui.MUTED, selected);
            Ui.center(chip);
            chip.setBackground(selected
                    ? Ui.frostedRounded(true, 999, SettingsScreen.this)
                    : Ui.rounded(Ui.SURFACE, Ui.OUTLINE, 999,
                            SettingsScreen.this));
            Ui.pad(chip, SettingsScreen.this, 6, 10, 6, 10);
            chip.setSingleLine(true);
            chip.setEllipsize(android.text.TextUtils.TruncateAt.END);
            chip.setContentDescription(I18n.tr(item[1]));
            chip.setSelected(selected);
            chip.setFocusable(true);
            SoftUi.pressScale(chip);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            lp.setMarginEnd(Ui.dp(SettingsScreen.this, 8));
            box.addView(chip, lp);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (locked()) return;
                    prefs.edit().putString(key, item[0]).apply();
                    buildChips(box, items, key, def);
                    refreshLocks();
                }
            });
            lockable.add(chip);
        }
    }

    private Switch switchRow(LinearLayout parent, int icon, String title, String hint,
                             final String key, boolean def) {
        LinearLayout r = row();
        LinearLayout.LayoutParams rlp = match();
        rlp.topMargin = Ui.dp(SettingsScreen.this, 12);
        parent.addView(r, rlp);
        r.addView(SoftUi.iconBadge(SettingsScreen.this, icon,
                Math.abs(title.hashCode())));
        LinearLayout texts = new LinearLayout(SettingsScreen.this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams xlp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        xlp.setMarginStart(Ui.dp(SettingsScreen.this, 12));
        r.addView(texts, xlp);
        TextView st = Ui.text(SettingsScreen.this, title, 14.5f, Ui.TEXT, false);
        st.setLineSpacing(0, 1.3f);
        texts.addView(st);
        // v2.31: subtitle only when it carries an essential
        // value/warning; explanatory paragraphs under every
        // option made Settings cluttered (Hojjat).
        if (hint != null && !hint.isEmpty()) {
            TextView sh = Ui.text(SettingsScreen.this, hint, 12,
                    Ui.MUTED, false);
            sh.setLineSpacing(0, 1.35f);
            texts.addView(sh);
        }

        // No On/Off word chip (Hojjat): state reads from the
        // switch colour alone — emerald track when on,
        // white/grey when off (SoftUi.stylePillSwitch, used
        // by every switch in the app via this row).
        final Switch sw = new Switch(SettingsScreen.this);
        sw.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        sw.setChecked(prefs.getBoolean(key, def));
        SoftUi.stylePillSwitch(sw);
        sw.setContentDescription(I18n.tr(title));
        sw.setMinimumHeight(Ui.dp(SettingsScreen.this, 48));
        sw.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(android.widget.CompoundButton b, boolean checked) {
                prefs.edit().putBoolean(key, checked).apply();
            }
        });
        LinearLayout.LayoutParams swlp = wrap();
        swlp.setMarginStart(Ui.dp(SettingsScreen.this, 8));
        r.addView(sw, swlp);
        lockable.add(sw);
        return sw;
    }

    private Button pillButton(String label, boolean primary) {
        return primary ? filledButton(label) : outlinedButton(label);
    }

    private Button baseButton(String label, int textColor, int fill, int stroke) {
        Button b = new Button(SettingsScreen.this);
        b.setText(I18n.tr(label));
        b.setTextSize(14);
        b.setSingleLine(true);
        b.setEllipsize(android.text.TextUtils.TruncateAt.END);
        // v2.31: explicit text colour for EVERY state. The
        // framework Button theme state list could swap the
        // label to a same-as-fill/invisible colour on press
        // or when disabled (Hojjat: "button texts disappear
        // when tapped", empty outlined pill in screenshot).
        b.setTextColor(new android.content.res.ColorStateList(
                new int[][]{
                        {android.R.attr.state_pressed},
                        {android.R.attr.state_focused},
                        {android.R.attr.state_selected},
                        {-android.R.attr.state_enabled},
                        {}},
                new int[]{textColor, textColor, textColor,
                        textColor, textColor}));
        b.setAllCaps(false);
        b.setTypeface(Ui.font(SettingsScreen.this, true));
        // Pressed background: same flat fill family, one step
        // deeper; text colour above never changes, so the
        // label can never vanish into the fill.
        int pressedFill = fill == android.graphics.Color.TRANSPARENT
                ? Ui.PRIMARY_CONTAINER : fill;
        android.graphics.drawable.StateListDrawable bg =
                new android.graphics.drawable.StateListDrawable();
        bg.addState(new int[]{android.R.attr.state_pressed},
                Ui.rounded(pressedFill, stroke, 999,
                        SettingsScreen.this));
        bg.addState(new int[]{},
                Ui.rounded(fill, stroke, 999, SettingsScreen.this));
        b.setBackground(bg);
        b.setForeground(null);
        b.setElevation(0);
        b.setStateListAnimator(null);
        Ui.pad(b, SettingsScreen.this, 20, 10, 20, 10);
        b.setMinHeight(Ui.dp(SettingsScreen.this, 48));
        SoftUi.pressScale(b);
        return b;
    }

    private Button filledButton(String label) {
        // Solid brat fill, on-primary text, both themes.
        return baseButton(label, Ui.ON_PRIMARY, Ui.PRIMARY_FILL, 0);
    }

    private Button tonalButton(String label) {
        return baseButton(label, Ui.ON_TONAL, Ui.TONAL, 0);
    }

    private Button outlinedButton(String label) {
        return baseButton(label, Ui.PRIMARY, android.graphics.Color.TRANSPARENT,
                Ui.OUTLINE);
    }

    private Button errorButton(String label) {
        return baseButton(label, Ui.ERROR, android.graphics.Color.TRANSPARENT,
                Ui.ERROR);
    }

    // ---------------------------------------------------------------- state

    private boolean locked() {
        return State.status() != State.Status.DISCONNECTED;
    }

    private void refreshLocks() {
        // v2.45: settings stay editable while connected; prefs
        // are read at connect time, so changes apply on the
        // next connection (banner says so). No dead controls.
        boolean lock = locked();
        if (lockBanner != null) lockBanner.setVisibility(lock ? View.VISIBLE : View.GONE);
        for (View v : lockable) {
            v.setEnabled(true);
            v.setAlpha(1f);
        }
    }

    private void refresh() {
        refreshLocks();
        refreshMenuValues();
        if (logText == null) return;
        String text = State.logText();
        if (!text.equals(logText.getText().toString())) {
            logText.setText(text.isEmpty() ? "—" : text);
            logScroll.post(new Runnable() {
                @Override public void run() { logScroll.fullScroll(View.FOCUS_DOWN); }
            });
        }
    }

    @Override public void onStateChanged() {
        hostActivity.runOnUiThread(new Runnable() {
            @Override public void run() { refresh(); }
        });
    }
}
