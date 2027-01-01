package ir.hojjat.aethervpn;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Locations screen, soft-minimalist redesign Phase 4 (v1.56): airy
 * header + circular theme toggle, pill search with focus ring and
 * clear button, horizontally scrollable filter chips (همه / پروتون /
 * Windscribe / WARP), grouped 22dp soft cards under section headers
 * with inset hairline dividers, flag badge, radio/check indicator.
 * UI only: search behavior, filter state, selection routes and the
 * preference keys written are exactly as before.
 */
public class LocationsScreen extends ContextWrapper {
    private final Activity hostActivity;
    private View rootView;
    private SharedPreferences prefs;
    private LinearLayout col;
    private String query = "";
    private String filter; // proton | windscribe | mozilla | warp (tab)
    private View chipsView;
    private TextView testResultView;
    private TextView testButton;
    private boolean testing;
    private String testingProvider;
    private final java.util.Map<String, String> testResults =
            new java.util.HashMap<String, String>();
    // v2.00 (Alireza): measured ping per provider -> location key
    // -> ms (-1 = tested, no answer). Persisted; untested rows
    // show no number, never a fake one.
    private final java.util.Map<String, java.util.Map<String, Long>> pingResults =
            new java.util.HashMap<String, java.util.Map<String, Long>>();
    private String lastBuildSig;
    // v2.21 tree: expanded "provider:CC" countries in this view.
    private final java.util.Set<String> expanded =
            new java.util.HashSet<String>();

    private static final String[][] PROTON_COUNTRIES = {
            {"", "خودکار"},
            {"NL", "هلند"}, {"DE", "آلمان"}, {"CH", "سوئیس"}, {"US", "آمریکا"},
            {"CA", "کانادا"}, {"JP", "ژاپن"}, {"RO", "رومانی"}, {"PL", "لهستان"},
            {"GB", "انگلستان"}, {"FR", "فرانسه"}, {"SE", "سوئد"}, {"NO", "نروژ"},
    };

    /** Proton countries from the active session directory (paid
     *  account = paid countries); static list only as fallback. */
    private List<String[]> protonCountries() {
        List<String[]> dir = ProtonHelper.activeCountries(
                LocationsScreen.this);
        List<String[]> out = new ArrayList<String[]>();
        out.add(new String[]{"", "خودکار"});
        if (dir.isEmpty()) {
            for (int i = 1; i < PROTON_COUNTRIES.length; i++) {
                out.add(PROTON_COUNTRIES[i]);
            }
        } else {
            for (String[] c : dir) {
                out.add(new String[]{c[0], countryFa(c[0])});
            }
        }
        return out;
    }

    // ------------------------------------------------ v2.21 tree
    // Country -> servers. One identity format everywhere (sheet
    // callback id, ping-store key, selection pref):
    //   serverKey   proton: server name (e.g. NL-FREE#12, id as
    //               fallback) · windscribe: hostname ·
    //               mozilla: host
    //   callback id "provider:CC|serverKey" (country stays
    //               "provider:CC", auto "provider:")
    //   ping key    "CC|serverKey" inside the existing
    //               location_pings_<provider> JSON (country key
    //               stays "CC"; ms, -1 = tested, no answer)
    //   prefs       proton_server = serverKey (existing key; a
    //               bare name/id the core already accepts, vs
    //               "country:CC"/"auto" for country/auto),
    //               windscribe_server / mozilla_server =
    //               serverKey, "" = country-best/auto; plus
    //               <provider>_server_label for display.
    // Selecting a country/auto always clears the server pref so
    // a stale server can never hijack a later country choice.

    static String serverPingKey(String country, String serverKey) {
        return country + "|" + serverKey;
    }

    /** All cached servers of a provider, grouped by country:
     *  CC -> {serverKey, displayName, subFa, loadRank} (lower
     *  rank = less loaded/healthier, 999 unknown). Parsed once
     *  per call — callers building a whole list must call this
     *  once, not per country. Empty map when no server list is
     *  cached yet: countries then have no arrow, and no
     *  server/ping is invented. Never exposes keys/endpoints
     *  beyond the public hostname/name the user picks. */
    static java.util.Map<String, List<String[]>> allServerRows(
            Context ctx, String provider) {
        java.util.Map<String, List<String[]>> out =
                new java.util.LinkedHashMap<String, List<String[]>>();
        java.util.Set<String> seen = new java.util.HashSet<String>();
        try {
            if ("proton".equals(provider)) {
                java.io.File f = new java.io.File(
                        ProtonHelper.activeStateDir(ctx),
                        "proton-state.json");
                if (!f.exists() || f.length() > 16 * 1024 * 1024) {
                    return out;
                }
                // Shared cached parse (read-only); this branch
                // only reads server fields out of it.
                JSONObject state = ProtonHelper.cachedStateJson(f);
                JSONArray servers = state == null ? null
                        : state.optJSONArray("servers");
                if (servers == null) return out;
                for (int i = 0; i < servers.length(); i++) {
                    JSONObject n = servers.optJSONObject(i);
                    if (n == null) continue;
                    String cc = n.optString("country", "")
                            .toUpperCase(Locale.US);
                    String key = n.optString("name", "");
                    if (key.isEmpty()) key = n.optString("id", "");
                    if (cc.length() != 2 || key.isEmpty()
                            || !seen.add(cc + "|" + key)) continue;
                    String city = n.optString("city", "");
                    int load = n.optInt("load", -1);
                    String sub = city;
                    if (load >= 0) {
                        sub = (sub.isEmpty() ? "" : sub +  " • ")
                                +  "بار " + Ui.faNum(load)
                                + "٪";
                    }
                    addServerRow(out, cc, new String[]{key, key, sub,
                            String.valueOf(load >= 0 ? load : 999)});
                }
            } else if ("windscribe".equals(provider)) {
                try {
                    String raw = new String(java.nio.file.Files
                            .readAllBytes(WindscribeStore.cacheFile(ctx)
                                    .toPath()), "UTF-8");
                    JSONArray hosts = new JSONObject(raw)
                            .optJSONArray("hosts");
                    if (hosts != null) {
                        for (int i = 0; i < hosts.length(); i++) {
                            JSONObject h = hosts.optJSONObject(i);
                            if (h == null) continue;
                            String cc = h.optString("country", "")
                                    .toUpperCase(Locale.US);
                            String host = h.optString("hostname", "");
                            if (cc.length() != 2 || host.isEmpty()
                                    || !seen.add(cc + "|" + host)) {
                                continue;
                            }
                            String city = h.optString("city", "");
                            int health = h.optInt("health", -1);
                            addServerRow(out, cc, new String[]{host,
                                    city.isEmpty() ? host : city,
                                    city.isEmpty() ? "" : host,
                                    String.valueOf(health >= 0
                                            ? health : 999)});
                        }
                    }
                } catch (Throwable ignored) {}
                if (out.isEmpty()) {
                    for (WindscribeStore.Entry en
                            : WindscribeStore.entries(ctx)) {
                        if (en.country == null || en.config == null) {
                            continue;
                        }
                        java.util.regex.Matcher m = java.util.regex
                                .Pattern.compile(
                                        "(?im)^\\s*Endpoint\\s*=\\s*([^:\\s]+)")
                                .matcher(en.config);
                        if (!m.find() || !seen.add(
                                en.country + "|" + m.group(1))) {
                            continue;
                        }
                        addServerRow(out, en.country,
                                new String[]{m.group(1), m.group(1),
                                        "", "999"});
                    }
                }
            } else if ("mozilla".equals(provider)) {
                for (MozillaHelper.Server srv
                        : MozillaHelper.cachedServers(ctx)) {
                    if (srv.country == null || srv.host == null
                            || srv.host.isEmpty()
                            || !seen.add(srv.country + "|" + srv.host)) {
                        continue;
                    }
                    String city = srv.city == null
                            ? "" : srv.city.trim();
                    addServerRow(out, srv.country,
                            new String[]{srv.host,
                                    city.isEmpty() ? srv.host : city,
                                    srv.host, "999"});
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private static void addServerRow(
            java.util.Map<String, List<String[]>> out, String cc,
            String[] row) {
        List<String[]> list = out.get(cc);
        if (list == null) {
            list = new ArrayList<String[]>();
            out.put(cc, list);
        }
        list.add(row);
    }

    /** Single writer for a location choice (sheet + this view),
     *  so the pref format above can never drift between them.
     *  serverKey null/empty = country-best (or auto when cc is
     *  empty) and clears any previous single-server choice. */
    static void applySelection(SharedPreferences prefs,
            String provider, String cc, String countryLabelFa,
            String serverKey, String serverLabel) {
        boolean auto = cc == null || cc.isEmpty();
        boolean single = !auto && serverKey != null
                && !serverKey.isEmpty();
        AetherVpnService.setExitMode(prefs, provider);
        SharedPreferences.Editor e = prefs.edit();
        if ("proton".equals(provider)) {
            e.putString("proton_country", auto ? "" : cc)
             .putString("proton_country_label",
                     auto ? "خودکار"
                             : countryLabelFa)
             .putString("proton_server", single ? serverKey
                     : auto ? "auto" : "country:" + cc)
             .putString("proton_server_label", single
                     ? serverLabel
                     : auto ? "خودکار"
                             : countryLabelFa)
             .putBoolean("change_ip_on", true);
        } else if ("windscribe".equals(provider)) {
            e.putString("windscribe_country", auto ? "" : cc)
             .putString("windscribe_server", single ? serverKey : "")
             .putString("windscribe_server_label",
                     single ? serverLabel : "");
        } else if ("mozilla".equals(provider)) {
            e.putString("mozilla_country", auto ? "" : cc)
             .putString("mozilla_server", single ? serverKey : "")
             .putString("mozilla_server_label",
                     single ? serverLabel : "");
        }
        e.apply();
    }

    /** Persisted single-server key for a provider, "" when the
     *  choice is auto/country-best. Proton's legacy
     *  "country:CC"/"auto" values read as no single server. */
    static String selectedServerKey(SharedPreferences prefs,
                                    String provider) {
        String v = prefs.getString(provider + "_server", "");
        if (v == null || v.isEmpty() || "auto".equals(v)
                || v.startsWith("country:")) return "";
        return v;
    }

    /** Best-first within a country: measured ping ascending,
     *  then tested-no-answer, then untested; ties by load/health
     *  rank, then name. Untested never gets a number. */
    static void sortServersByPing(List<String[]> servers,
            final java.util.Map<String, Long> pings,
            final String country) {
        java.util.Collections.sort(servers,
                new java.util.Comparator<String[]>() {
                    @Override public int compare(String[] a,
                                                 String[] b) {
                        Long pa = pings.get(serverPingKey(country, a[0]));
                        Long pb = pings.get(serverPingKey(country, b[0]));
                        int ra = pa == null ? 2 : pa >= 0 ? 0 : 1;
                        int rb = pb == null ? 2 : pb >= 0 ? 0 : 1;
                        if (ra != rb) return ra - rb;
                        if (ra == 0 && !pa.equals(pb)) {
                            return pa.compareTo(pb);
                        }
                        int la = parseRank(a), lb = parseRank(b);
                        if (la != lb) return la - lb;
                        return a[1].compareToIgnoreCase(b[1]);
                    }
                });
    }

    private static int parseRank(String[] row) {
        try {
            return row.length > 3 ? Integer.parseInt(row[3]) : 999;
        } catch (Throwable t) {
            return 999;
        }
    }

    LocationsScreen(Activity host) {
        super(host);
        this.hostActivity = host;
        prefs = getSharedPreferences(AetherVpnService.PREFS, MODE_PRIVATE);
        String mode = AetherVpnService.exitMode(prefs);
        filter = "off".equals(mode) ? "warp" : mode;
        loadPings();
    }

    /** Existing Locations view tree, hosted in the single shell. */
    View createView() {
        if (rootView != null) return rootView;
        LinearLayout top = header();

        LinearLayout content = new LinearLayout(LocationsScreen.this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setLayoutDirection(I18n.dir());
        Ui.pad(content, LocationsScreen.this, DesignTokens.SCREEN_PADDING, 10,
                DesignTokens.SCREEN_PADDING, 0);
        content.addView(searchAndTestRow());
        testResultView = Ui.text(LocationsScreen.this, "", 12.5f, Ui.MUTED, false);
        testResultView.setVisibility(View.GONE);
        LinearLayout.LayoutParams trlp = matchWrap();
        trlp.topMargin = Ui.dp(LocationsScreen.this, 8);
        trlp.setMarginStart(Ui.dp(LocationsScreen.this, 4));
        content.addView(testResultView, trlp);
        chipsView = filterChips();
        content.addView(chipsView);

        ScrollView scroll = new ScrollView(LocationsScreen.this);
        scroll.setLayoutDirection(I18n.dir());
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        col = new LinearLayout(LocationsScreen.this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setLayoutDirection(I18n.dir());
        // Bottom room so the last card clears the floating dock.
        Ui.pad(col, LocationsScreen.this, 0, 2, 0, 118);
        scroll.addView(col, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        content.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout root = new LinearLayout(LocationsScreen.this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutDirection(I18n.dir());
        root.setBackgroundColor(Ui.BG);
        root.addView(top, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(content, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        rootView = root;
        build();
        Ui.fontTree(LocationsScreen.this, root);
        return rootView;
    }

    void onShow() { build(); }
    void onHide() {}
    boolean handleBack() { return false; }

    /** Airy header: big title + muted subtitle, circular theme toggle. */
    private LinearLayout header() {
        LinearLayout bar = new LinearLayout(LocationsScreen.this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setLayoutDirection(I18n.dir());
        bar.setBackgroundColor(Ui.BG);
        bar.setPadding(Ui.dp(LocationsScreen.this, DesignTokens.SCREEN_PADDING),
                Ui.dp(LocationsScreen.this, 16) + Ui.statusBarHeight(hostActivity),
                Ui.dp(LocationsScreen.this, DesignTokens.SCREEN_PADDING), Ui.dp(LocationsScreen.this, 4));
        LinearLayout texts = new LinearLayout(LocationsScreen.this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutDirection(I18n.dir());
        TextView title = Ui.text(LocationsScreen.this, "مکان‌ها", 26, Ui.TEXT, true);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(title, matchWrap());
        TextView sub = Ui.text(LocationsScreen.this, "کشور خروجی را انتخاب کن", 13,
                Ui.MUTED, false);
        sub.setSingleLine(true);
        sub.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams slp = matchWrap();
        slp.topMargin = Ui.dp(LocationsScreen.this, 3);
        texts.addView(sub, slp);
        bar.addView(texts, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        bar.addView(Ui.themeToggle(hostActivity));
        return bar;
    }

    /**
     * Soft pill search: white/elevated surface, subtle shadow, focus
     * ring (border token), magnifier, clear button shown
     * only while there is text. Search behavior unchanged: every
     * keystroke updates {@code query} and rebuilds the list.
     */
    private View searchField() {
        final LinearLayout box = new LinearLayout(LocationsScreen.this);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setLayoutDirection(I18n.dir());
        box.setBackground(Ui.rounded(Ui.SURFACE, Ui.OUTLINE,
                DesignTokens.RADIUS_PILL, LocationsScreen.this));
        DesignTokens.softShadow(box, Ui.dark(), false);
        Ui.pad(box, LocationsScreen.this, 16, 0, 8, 0);
        ImageView iv = new ImageView(LocationsScreen.this);
        iv.setImageResource(R.drawable.ic_search);
        iv.setColorFilter(Ui.TEXT_MUTED);
        box.addView(iv, new LinearLayout.LayoutParams(
                Ui.dp(LocationsScreen.this, 20), Ui.dp(LocationsScreen.this, 20)));
        final EditText input = new EditText(LocationsScreen.this);
        input.setHint(I18n.tr("جستجوی کشور…"));
        input.setTextSize(15);
        input.setTextColor(Ui.TEXT);
        input.setHintTextColor(Ui.TEXT_MUTED);
        input.setTypeface(Ui.font(LocationsScreen.this, false));
        input.setBackgroundColor(Color.TRANSPARENT);
        input.setLayoutDirection(I18n.dir());
        input.setTextDirection(I18n.textDir());
        input.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        input.setSingleLine(true);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                0, Ui.dp(LocationsScreen.this, 50), 1f);
        ilp.setMarginStart(Ui.dp(LocationsScreen.this, 10));
        box.addView(input, ilp);
        // Clear button: soft circle, Phosphor x, only with text.
        final FrameLayout clear = new FrameLayout(LocationsScreen.this);
        clear.setBackground(Ui.oval(Ui.SURFACE_VARIANT, 0, LocationsScreen.this));
        clear.setContentDescription(I18n.tr("پاک کردن جستجو"));
        clear.setVisibility(View.GONE);
        ImageView x = new ImageView(LocationsScreen.this);
        x.setImageResource(R.drawable.ic_x);
        x.setColorFilter(Ui.MUTED);
        FrameLayout.LayoutParams xlp = new FrameLayout.LayoutParams(
                Ui.dp(LocationsScreen.this, 13), Ui.dp(LocationsScreen.this, 13));
        xlp.gravity = Gravity.CENTER;
        clear.addView(x, xlp);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                Ui.dp(LocationsScreen.this, 32), Ui.dp(LocationsScreen.this, 32));
        clp.setMarginStart(Ui.dp(LocationsScreen.this, 4));
        box.addView(clear, clp);
        SoftUi.pressScale(clear);
        clear.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                input.setText("");
            }
        });
        input.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override public void onFocusChange(View v, boolean hasFocus) {
                box.setBackground(Ui.rounded(Ui.SURFACE,
                        hasFocus
                                ? (Ui.dark() ? Ui.PRIMARY
                                        : Ui.OUTLINE)
                                : Ui.OUTLINE,
                        DesignTokens.RADIUS_PILL,
                        LocationsScreen.this));
            }
        });
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                query = s.toString().trim();
                clear.setVisibility(s.length() > 0
                        ? View.VISIBLE : View.GONE);
                build();
            }
        });
        return box;
    }

    /**
     * Horizontally scrollable pill filter chips; flat active
     * state. Filter values and rebuild behavior unchanged.
     */
    private View filterChips() {
        final String[][] items = {
                {"proton", "پروتون"},
                {"windscribe", "Windscribe"}, {"mozilla", "Mozilla"}, {"warp", "WARP"},
        };
        final LinearLayout row = new LinearLayout(LocationsScreen.this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setLayoutDirection(I18n.dir());
        for (int ci = 0; ci < items.length; ci++) {
            final String[] item = items[ci];
            boolean sel = item[0].equals(filter);
            TextView chip = Ui.text(LocationsScreen.this, item[1], 13.5f,
                    sel ? Ui.ON_PRIMARY_CONTAINER : Ui.MUTED, sel);
            Ui.center(chip);
            chip.setSingleLine(true);
            chip.setBackground(Ui.rounded(
                    sel ? Ui.PRIMARY_CONTAINER : Ui.SURFACE,
                    sel ? 0 : Ui.OUTLINE, DesignTokens.RADIUS_PILL, LocationsScreen.this));
            DesignTokens.softShadow(chip, Ui.dark(), false);
            Ui.pad(chip, LocationsScreen.this, 18, 9, 18, 9);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            if (ci < items.length - 1) lp.setMarginEnd(Ui.dp(LocationsScreen.this, 8));
            row.addView(chip, lp);
            chip.setClickable(true);
            chip.setFocusable(true);
            chip.setSelected(sel);
            SoftUi.pressScale(chip);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    filter = item[0];
                    // Rebuild chips + list in place.
                    LinearLayout parent =
                            (LinearLayout) chipsView.getParent();
                    int idx = parent.indexOfChild(chipsView);
                    parent.removeView(chipsView);
                    chipsView = filterChips();
                    parent.addView(chipsView, idx);
                    build();
                }
            });
        }
        HorizontalScrollView scroll = new HorizontalScrollView(LocationsScreen.this);
        scroll.setLayoutDirection(I18n.dir());
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.addView(row, new HorizontalScrollView.LayoutParams(
                HorizontalScrollView.LayoutParams.WRAP_CONTENT,
                HorizontalScrollView.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = Ui.dp(LocationsScreen.this, 14);
        slp.bottomMargin = Ui.dp(LocationsScreen.this, 2);
        scroll.setLayoutParams(slp);
        return scroll;
    }

    private boolean locked() {
        return State.status() != State.Status.DISCONNECTED;
    }

    private boolean serverMatches(List<String[]> servers) {
        if (query.isEmpty() || servers == null) return false;
        for (String[] srv : servers) {
            if (matches(srv[1], "", srv[0] + " " + srv[2])) {
                return true;
            }
        }
        return false;
    }

    private boolean matches(String name, String code, String service) {
        if (query.isEmpty()) return true;
        String q = query.toLowerCase(Locale.US);
        return name.toLowerCase(Locale.US).contains(q)
                || I18n.trForce(name).toLowerCase(Locale.US).contains(q)
                || code.toLowerCase(Locale.US).contains(q)
                || service.toLowerCase(Locale.US).contains(q);
    }

    private void build() {
        if (col == null) return;
        // v1.65 lag fix: onResume used to rebuild the whole country
        // list (dozens of rows, flag text, shadows, fontTree) on
        // every tab swap, mid-animation. Rebuild only when what
        // the list shows actually changed.
        String sig = query + '|' + filter + '|' + locked() + '|' + testing + '|' + testResults + '|' + pingResults + '|'
                + AetherVpnService.exitMode(prefs) + '|'
                + prefs.getString("proton_country", "") + '|'
                + prefs.getString("windscribe_country", "") + '|'
                + prefs.getString("mozilla_country", "") + '|'
                + prefs.getString("proton_server", "") + '|'
                + prefs.getString("windscribe_server", "") + '|'
                + prefs.getString("mozilla_server", "") + '|'
                + expanded + '|'
                + MozillaHelper.signedIn(LocationsScreen.this) + '|'
                + MozillaHelper.cachedServers(LocationsScreen.this).size() + '|'
                + (ProtonHelper.guestExists(LocationsScreen.this)
                        || ProtonHelper.accountExists(LocationsScreen.this)
                        || ProtonHelper.protonConfig(LocationsScreen.this)
                                .contains("PrivateKey")) + '|'
                + ProtonHelper.activeCountries(LocationsScreen.this).size() + '|'
                + WindscribeStore.hasProfile(LocationsScreen.this) + '|'
                + WindscribeStore.entries(LocationsScreen.this).size() + '|'
                + WindscribeStore.countries(LocationsScreen.this).toString().hashCode();
        if (sig.equals(lastBuildSig) && col.getChildCount() > 0) return;
        lastBuildSig = sig;
        col.removeAllViews();
        String mode = AetherVpnService.exitMode(prefs);
        boolean any = false;

        if (locked()) {
            LinearLayout note = SoftUi.inlineNoticeBanner(LocationsScreen.this,
                    "انتخاب مکان جدید، اتصال را از اول شروع می‌کند");
            LinearLayout.LayoutParams nlp = matchWrap();
            nlp.topMargin = Ui.dp(LocationsScreen.this, 10);
            col.addView(note, nlp);
        }

        // ---- WARP only
        if ("warp".equals(filter) && matches("WARP", "", "warp")) {
            any = true;
            LinearLayout card = groupCard();
            card.addView(row("", Ui.iso("WARP"), "خروجی وارپ، بدون خروج دوم", "warp", "WARP",
                    "off".equals(mode), new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            if (guard()) return;
                            AetherVpnService.setExitMode(prefs, "off");
                            build();
                        }
                    }));
        }

        // ---- Proton
        if ("proton".equals(filter) && (ProtonHelper.guestExists(LocationsScreen.this) || ProtonHelper.accountExists(LocationsScreen.this) || ProtonHelper.protonConfig(LocationsScreen.this).contains("PrivateKey"))) {
            java.util.Map<String, List<String[]>> protonServers =
                    allServerRows(LocationsScreen.this, "proton");
            List<String[]> rows = new ArrayList<String[]>();
            for (String[] c : protonCountries()) {
                if (matches(c[1], c[0], "proton پروتون")
                        || serverMatches(protonServers.get(c[0]))) {
                    rows.add(c);
                }
            }
            sortByPing("proton", rows, 0);
            if (!rows.isEmpty()) {
                any = true;
                sectionHeader("پروتون");
                LinearLayout card = groupCard();
                boolean first = true;
                for (final String[] c : rows) {
                    if (!first) card.addView(insetDivider());
                    first = false;
                    if (c[0].isEmpty()) {
                        card.addView(row("", c[1], "بهترین سرور خودکار",
                                null, "", "proton".equals(mode)
                                        && prefs.getString(
                                                "proton_country", "")
                                                .isEmpty(),
                                new View.OnClickListener() {
                                    @Override public void onClick(View v) {
                                        if (guard()) return;
                                        applySelection(prefs, "proton",
                                                "", c[1], null, null);
                                        build();
                                    }
                                }));
                    } else {
                        addCountryTree(card, "proton", c[0], c[1], null,
                                mode, protonServers.get(c[0]));
                    }
                }
            }
        }

        // ---- Windscribe
        if ("windscribe".equals(filter) && (WindscribeStore.hasProfile(LocationsScreen.this) || !WindscribeStore.entries(LocationsScreen.this).isEmpty())) {
            List<String[]> ws = windscribeCountries();
            java.util.Map<String, List<String[]>> wsServers =
                    allServerRows(LocationsScreen.this, "windscribe");
            List<String[]> rows = new ArrayList<String[]>();
            for (String[] c : ws) {
                if (matches(c[1], c[0], "windscribe")
                        || serverMatches(wsServers.get(c[0]))) {
                    rows.add(c);
                }
            }
            sortByPing("windscribe", rows, 0);
            boolean showAuto = !ws.isEmpty() && matches("خودکار", "", "windscribe");
            if (ws.isEmpty() && query.isEmpty()) {
                any = true;
                sectionHeader("Windscribe — جدا و مستقیم");
                TextView hint = Ui.text(LocationsScreen.this,
                        "کشورهای " + Ui.iso("Windscribe")
                                + " بعد از ورود در تنظیمات اینجا می‌آیند",
                        12.5f, Ui.MUTED, false);
                LinearLayout.LayoutParams hlp = matchWrap();
                hlp.topMargin = Ui.dp(LocationsScreen.this, 4);
                col.addView(hint, hlp);
            } else if (showAuto || !rows.isEmpty()) {
                any = true;
                sectionHeader("Windscribe — جدا و مستقیم");
                LinearLayout card = groupCard();
                String wsCc = prefs.getString("windscribe_country", "");
                boolean first = true;
                if (showAuto) {
                    first = false;
                    card.addView(row("", "خودکار", "بهترین سرور خودکار", null, "",
                            "windscribe".equals(mode) && (wsCc == null || wsCc.isEmpty()),
                            new View.OnClickListener() {
                                @Override public void onClick(View v) {
                                    if (guard()) return;
                                    applySelection(prefs, "windscribe",
                                            "", "خودکار", null, null);
                                    build();
                                }
                            }));
                }
                for (final String[] c : rows) {
                    if (!first) card.addView(insetDivider());
                    first = false;
                    addCountryTree(card, "windscribe", c[0], c[1], c[2],
                            mode, wsServers.get(c[0]));
                }
            }
        }

        // ---- Mozilla (separate direct, like Windscribe)
        if ("mozilla".equals(filter)
                && MozillaHelper.signedIn(LocationsScreen.this)) {
            java.util.List<MozillaHelper.Server> countries =
                    MozillaHelper.cachedCountries(LocationsScreen.this);
            boolean showAuto = matches("خودکار", "", "mozilla موزیلا");
            java.util.Map<String, List<String[]>> mozServers =
                    allServerRows(LocationsScreen.this, "mozilla");
            java.util.List<MozillaHelper.Server> rows =
                    new java.util.ArrayList<MozillaHelper.Server>();
            for (MozillaHelper.Server srv : countries) {
                if (matches(countryFa(srv.country), srv.country,
                        "mozilla موزیلا")
                        || serverMatches(mozServers.get(srv.country))) {
                    rows.add(srv);
                }
            }
            java.util.Collections.sort(rows,
                    new java.util.Comparator<MozillaHelper.Server>() {
                        @Override public int compare(MozillaHelper.Server a,
                                                     MozillaHelper.Server b) {
                            return pingCmp("mozilla", a.country, b.country);
                        }
                    });
            if (countries.isEmpty() && query.isEmpty()) {
                any = true;
                sectionHeader("Mozilla — جدا و مستقیم");
                TextView hint = Ui.text(LocationsScreen.this,
                        "کشورهای " + Ui.iso("Mozilla")
                                + " بعد از به‌روزرسانی سرورها در تنظیمات اینجا می‌آیند",
                        12.5f, Ui.MUTED, false);
                LinearLayout.LayoutParams hlp = matchWrap();
                hlp.topMargin = Ui.dp(LocationsScreen.this, 4);
                col.addView(hint, hlp);
            } else if (showAuto || !rows.isEmpty()) {
                any = true;
                sectionHeader("Mozilla — جدا و مستقیم");
                LinearLayout card = groupCard();
                String mozCc = prefs.getString("mozilla_country", "");
                boolean first = true;
                if (showAuto) {
                    first = false;
                    card.addView(row("", "خودکار", "بهترین سرور موزیلا خودکار", null, "",
                            "mozilla".equals(mode)
                                    && (mozCc == null || mozCc.isEmpty()),
                            new View.OnClickListener() {
                                @Override public void onClick(View v) {
                                    if (guard()) return;
                                    applySelection(prefs, "mozilla",
                                            "", "خودکار", null, null);
                                    build();
                                }
                            }));
                }
                for (final MozillaHelper.Server srv : rows) {
                    if (!first) card.addView(insetDivider());
                    first = false;
                    addCountryTree(card, "mozilla", srv.country,
                            countryFa(srv.country), Ui.iso(srv.city),
                            mode, mozServers.get(srv.country));
                }
            }
        }

        if (!any) {
            LinearLayout emptyBox = new LinearLayout(LocationsScreen.this);
            emptyBox.setOrientation(LinearLayout.VERTICAL);
            emptyBox.setGravity(Gravity.CENTER_HORIZONTAL);
            emptyBox.setLayoutDirection(I18n.dir());
            emptyBox.addView(SoftUi.iconBadge(
                    LocationsScreen.this, R.drawable.ic_search, 0));
            TextView empty = Ui.text(LocationsScreen.this, "کشور یا سروری پیدا نشد",
                    13.5f, Ui.MUTED, false);
            Ui.center(empty);
            LinearLayout.LayoutParams elp = matchWrap();
            elp.topMargin = Ui.dp(LocationsScreen.this, 14);
            emptyBox.addView(empty, elp);
            LinearLayout.LayoutParams blp = matchWrap();
            blp.topMargin = Ui.dp(LocationsScreen.this, 44);
            col.addView(emptyBox, blp);
        }
        refreshTestUi();
        Ui.fontTree(LocationsScreen.this, col);
    }

    /** Search field with the per-provider ping/speed test button
     *  beside it (Alireza, v1.99): the button tests the provider
     *  whose tab is open. */
    private View searchAndTestRow() {
        LinearLayout row = new LinearLayout(LocationsScreen.this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setLayoutDirection(I18n.dir());
        row.addView(searchField(), new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout btn = new LinearLayout(LocationsScreen.this);
        btn.setOrientation(LinearLayout.HORIZONTAL);
        btn.setGravity(Gravity.CENTER);
        btn.setLayoutDirection(I18n.dir());
        btn.setBackground(Ui.rounded(Ui.PRIMARY_CONTAINER, 0,
                DesignTokens.RADIUS_PILL, LocationsScreen.this));
        DesignTokens.softShadow(btn, Ui.dark(), false);
        Ui.pad(btn, LocationsScreen.this, 14, 0, 14, 0);
        ImageView bolt = new ImageView(LocationsScreen.this);
        bolt.setImageResource(R.drawable.ic_bolt);
        bolt.setColorFilter(Ui.ON_PRIMARY_CONTAINER);
        btn.addView(bolt, new LinearLayout.LayoutParams(
                Ui.dp(LocationsScreen.this, 16), Ui.dp(LocationsScreen.this, 16)));
        testButton = Ui.text(LocationsScreen.this, "تست", 13.5f,
                Ui.ON_PRIMARY_CONTAINER, true);
        LinearLayout.LayoutParams tblp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        tblp.setMarginStart(Ui.dp(LocationsScreen.this, 5));
        btn.addView(testButton, tblp);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, Ui.dp(LocationsScreen.this, 50));
        blp.setMarginStart(Ui.dp(LocationsScreen.this, 10));
        row.addView(btn, blp);
        btn.setClickable(true);
        btn.setFocusable(true);
        btn.setContentDescription(I18n.tr("تست پینگ و سرعت"));
        SoftUi.pressScale(btn);
        btn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { runProviderTest(); }
        });
        return row;
    }

    private void refreshTestUi() {
        if (testButton != null) {
            testButton.setText(I18n.tr(testing ? "در حال تست…" : "تست"));
        }
        if (testResultView != null) {
            String r = testResults.get(filter);
            testResultView.setText(r == null ? "" : r);
            testResultView.setVisibility(r == null || r.isEmpty()
                    ? View.GONE : View.VISIBLE);
        }
    }

    // ---------------------------------------------------- ping test
    // v2.00 (Alireza): per-provider server test WITHOUT connecting
    // first, Relay-style. Proton = real WG handshake through a
    // bootstrap standalone WARP (own port, refcounted — the main
    // connection is never touched); Mozilla/Windscribe = real TCP
    // connect to the exit host (the app is excluded from its own
    // TUN, so this stays direct even while connected). Results
    // land in front of each row and the list re-sorts best-first.
    // Untested = no number; tested-no-answer = —.

    private void loadPings() {
        for (String provider : new String[]{"proton", "windscribe",
                "mozilla", "warp"}) {
            try {
                JSONObject o = new JSONObject(prefs.getString(
                        "location_pings_" + provider, "{}"));
                java.util.Map<String, Long> m =
                        new java.util.HashMap<String, Long>();
                java.util.Iterator<String> it = o.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    if (!k.startsWith("_")) { long v=o.optLong(k,-1); m.put(k, (v<0||v>60000)?-1L:v); }
                }
                if (!m.isEmpty()) pingResults.put(provider, m);
            } catch (Throwable ignored) {}
        }
    }

    private void savePings(String provider) {
        try {
            JSONObject o = new JSONObject();
            java.util.Map<String, Long> m = pingResults.get(provider);
            if (m != null) {
                for (java.util.Map.Entry<String, Long> e : m.entrySet()) {
                    o.put(e.getKey(), e.getValue().longValue());
                }
            }
            o.put("_at", System.currentTimeMillis());
            prefs.edit().putString("location_pings_" + provider,
                    o.toString()).apply();
        } catch (Throwable ignored) {}
    }

    private int pingCmp(String provider, String a, String b) {
        java.util.Map<String, Long> m = pingResults.get(provider);
        Long pa = m == null ? null : m.get(a);
        Long pb = m == null ? null : m.get(b);
        boolean oka = pa != null && pa >= 0;
        boolean okb = pb != null && pb >= 0;
        if (oka && okb) return pa.compareTo(pb);
        if (oka != okb) return oka ? -1 : 1;
        // Tested-no-answer before never-tested, then stable name.
        if ((pa != null) != (pb != null)) return pa != null ? -1 : 1;
        return a.compareTo(b);
    }

    private void sortByPing(final String provider, List<String[]> rows,
                            int keyIdx) {
        if (!pingResults.containsKey(provider)) return;
        java.util.Collections.sort(rows, new java.util.Comparator<String[]>() {
            @Override public int compare(String[] a, String[] b) {
                if (a[keyIdx].isEmpty() != b[keyIdx].isEmpty()) {
                    return a[keyIdx].isEmpty() ? -1 : 1; // auto pinned
                }
                return pingCmp(provider, a[keyIdx], b[keyIdx]);
            }
        });
    }

    private int pingTone(long ms) {
        // Palette tones only: fast brat, mid neutral, slow alert.
        if (ms < 200) return Ui.SUCCESS;
        if (ms < 450) return Ui.MUTED;
        return Ui.ERROR;
    }

    /** Callback for the Home Choose Location sheet (v2.12). The
     *  sheet shares this exact tester/results store with the
     *  Locations tab, so a ping measured in either place is the
     *  same real measurement in both — never a second fake one. */
    interface PingCallback {
        void onDone(String provider, String message);
    }

    boolean pingTesting() { return testing; }

    String pingTestingProvider() {
        return testing ? testingProvider : null;
    }

    java.util.Map<String, Long> pingSnapshot(String provider) {
        java.util.Map<String, Long> m = pingResults.get(provider);
        return m == null
                ? new java.util.HashMap<String, Long>()
                : new java.util.HashMap<String, Long>(m);
    }

    String pingMessage(String provider) {
        String m = testResults.get(provider);
        return m == null ? "" : m;
    }

    /** Run the existing per-provider test for the sheet. Returns
     *  false when a test is already running (shared guard). */
    boolean runPingForSheet(String provider, PingCallback cb) {
        if (testing) return false;
        startPingTest(provider, cb);
        return true;
    }

    private void runProviderTest() {
        if (testing) return;
        startPingTest(filter, null);
    }

    private void startPingTest(final String provider,
            final PingCallback cb) {
        testing = true;
        testingProvider = provider;
        testResults.put(provider, I18n.tr("در حال تست…"));
        lastBuildSig = null;
        build();
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                java.util.Map<String, Long> results =
                        new java.util.HashMap<String, Long>();
                String error = null;
                try {
                    if ("warp".equals(provider)) {
                        error = testWarp(results);
                    } else {
                        error = runLocationPing(provider, results);
                    }
                } catch (Throwable th) {
                    error = th.getMessage();
                }
                finishPingTest(provider, results, error, cb);
            }
        }, "location-ping");
        t.setDaemon(true);
        t.start();
    }

    /** WARP: bootstrap standalone (never the main connection),
     *  real trace ping through it (ping-only unless WARP is live). */
    private String testWarp(java.util.Map<String, Long> results) {
        for (int attempt = 0; attempt < 2; attempt++) {
            String err = CoreManager.acquireStandalone(
                    LocationsScreen.this, "ping test");
            if (err != null) return err;
            try {
                String r = testWarpOnce(results);
                if (CoreManager.standaloneAlive()) return r;
                // Bootstrap died mid-test: every number from this
                // attempt is invalid, never saved as a result.
                results.clear();
                State.log("[test] standalone WARP died during WARP ping; "
                        + "results invalidated, clean retry "
                        + (attempt + 1) + "/2");
            } finally {
                CoreManager.releaseStandalone();
            }
        }
        return "WARP تست وسط کار متوقف شد — دوباره تلاش کن";
    }

    private String testWarpOnce(java.util.Map<String, Long> results) {
        try {
            java.util.List<Long> pings = new java.util.ArrayList<Long>();
            for (int i = 0; i < 3; i++) {
                long start = System.currentTimeMillis();
                if (SocksTrace.fetch(CoreManager.STANDALONE_PORT, 6000)
                        != null) {
                    pings.add(System.currentTimeMillis() - start);
                }
            }
            if (pings.isEmpty()) {
                results.put("WARP", -1L);
                return null;
            }
            java.util.Collections.sort(pings);
            long med=pings.get(pings.size()/2); results.put("WARP", (med<0||med>6000)?-1L:med);
            return null;
        } catch (Throwable t) {
            return String.valueOf(t.getMessage());
        }
    }

    private String runLocationPing(String provider,
            final java.util.Map<String, Long> results) throws Exception {
        String r = runLocationPingOnce(provider, results);
        if ("proton".equals(provider) && standaloneDiedDuringPing) {
            standaloneDiedDuringPing = false;
            results.clear();
            State.log("[test] standalone WARP died during Proton ping; "
                    + "results invalidated, clean retry once");
            return runLocationPingOnce(provider, results);
        }
        return r;
    }

    private volatile boolean standaloneDiedDuringPing;
    public static java.io.File pingCancelFile(android.content.Context ctx) {
        return new java.io.File(ctx.getCacheDir(), "location-ping.cancel");
    }
    public static void cancelPingTest(android.content.Context ctx) {
        try { pingCancelFile(ctx).createNewFile(); } catch (Throwable ignored) {}
    }

    private String runLocationPingOnce(String provider,
            final java.util.Map<String, Long> results) throws Exception {
        JSONObject input = new JSONObject();
        input.put("provider", provider);
        try { pingCancelFile(LocationsScreen.this).delete(); } catch (Throwable ignored) {}
        input.put("cancel_file", pingCancelFile(LocationsScreen.this).getAbsolutePath());
        String upstream = "direct";
        boolean acquired = false;
        if ("proton".equals(provider)) {
            JSONArray countries = new JSONArray();
            for (String[] c : protonCountries()) {
                if (!c[0].isEmpty()) countries.put(c[0]);
            }
            input.put("countries", countries);
            // Proton handshakes ride bootstrap WARP like connect
            // does; standalone is refcounted on its own port, so
            // an active main connection is untouched. If WARP
            // cannot start, probe direct and say so in the log.
            String err = CoreManager.acquireStandalone(
                    LocationsScreen.this, "proton ping test");
            acquired = err == null;
            upstream = acquired
                    ? "127.0.0.1:" + CoreManager.STANDALONE_PORT
                    : "direct";
            if (!acquired) {
                State.log("[test] proton ping: standalone WARP "
                        + "unavailable (" + err + "); probing direct");
            }
        } else if ("windscribe".equals(provider)
                && !WindscribeStore.session(LocationsScreen.this).isEmpty()) {
            // Correct Auto path: direct WireGuard UDP handshake to
            // WG hosts. The old target list measured TCP/443 to
            // TCP-proxy hosts after direct DNS — a different path
            // (DE ~107ms WG vs HK 343ms TCP-proxy in Alireza log).
            JSONArray countries = new JSONArray();
            for (String[] c : windscribeCountries()) {
                if (!c[0].isEmpty()) countries.put(c[0]);
            }
            input.put("countries", countries);
            input.put("cache_file", WindscribeStore.cacheFile(
                    LocationsScreen.this).getAbsolutePath());
            input.put("wg_private_key",
                    WindscribeStore.wgPrivateKey(LocationsScreen.this));
            // A failed IKEv2 platform profile can still own the
            // VPN slot and make every direct UDP probe read
            // "network unreachable" (v2.37 log ok=0/30). Release
            // it before pinging unless IKEv2 is the live exit.
            if (WindscribeIkev2.transportUp(LocationsScreen.this)
                    && !"ikev2".equals(State.wsProtocol())) {
                State.log("[test] releasing stale IKEv2 platform VPN slot before windscribe ping");
                WindscribeIkev2.stopAndWait(LocationsScreen.this, 8000);
                State.log("[test] ikev2 slot transport_up="
                        + WindscribeIkev2.transportUp(LocationsScreen.this));
            }
            State.log("[test] windscribe ping method=wg-handshake-amnezia-server path=direct (IKEv2 has no ping)");
        } else {
            input.put("targets", pingTargets(provider));
            if (input.getJSONArray("targets").length() == 0) {
                return "سروری برای تست نیست — اول حساب را در تنظیمات کامل کن";
            }
        }
        try {
            List<String> cmd = new ArrayList<String>();
            cmd.add(new java.io.File(
                    getApplicationInfo().nativeLibraryDir,
                    "libproton.so").getAbsolutePath());
            cmd.add("location-ping");
            cmd.add("--upstream"); cmd.add(upstream);
            cmd.add("--state-dir");
            cmd.add(ProtonHelper.activeStateDir(LocationsScreen.this)
                    .getAbsolutePath());
            ProcessBuilder pb = new ProcessBuilder(cmd)
                    .directory(getFilesDir()).redirectErrorStream(true);
            pb.environment().put("HOME", getFilesDir().getAbsolutePath());
            pb.environment().put("TMPDIR", getCacheDir().getAbsolutePath());
            final String[] lastError = {null};
            int code = HelperProcess.run(pb,
                    input.toString().getBytes("UTF-8"), 60_000,
                    new HelperProcess.LineHandler() {
                        @Override public void onLine(String line) {
                            if (line.startsWith("[location-ping] ")) {
                                try {
                                    JSONObject o = new JSONObject(
                                            line.substring(16));
                                    String err = o.optString("error", "");
                                    if ("cancelled".equals(err) || "deadline".equals(err)) return;
                                    long ms = o.optLong("ms", -1);
                                    long cap = o.optLong("timeout_ms", 60000);
                                    if (cap <= 0 || cap > 60000) cap = 60000;
                                    long val = (o.optBoolean("ok") && ms >= 0 && ms <= cap) ? ms : -1L;
                                    if ("server".equals(o.optString("scope"))) {
                                        String cc = o.optString("country", o.optString("key"));
                                        String srv = o.optString("server", o.optString("host"));
                                        if (!cc.isEmpty() && !srv.isEmpty())
                                            results.put(cc + "|" + srv, val);
                                    } else {
                                        results.put(o.optString("key"), val);
                                    }
                                } catch (Throwable ignored) {}
                            } else {
                                State.log(line);
                                int at = line.indexOf("[location-ping] ");
                                if (at >= 0) {
                                    lastError[0] = line.substring(at + 16);
                                }
                            }
                        }
                    });
            if (code == HelperProcess.TIMEOUT) {
                return "تست مهلتش تمام شد — دوباره تلاش کن";
            }
            if (results.isEmpty()) {
                return lastError[0] != null ? lastError[0]
                        : "تست جواب نداد";
            }
            return null;
        } finally {
            if (acquired) {
                if (!CoreManager.standaloneAlive()) {
                    standaloneDiedDuringPing = true;
                }
                CoreManager.releaseStandalone();
            }
        }
    }

    /** Per-server TCP ping targets (v2.21), key "CC|serverKey"
     *  so each server row shows its own measured ping. Mozilla
     *  always takes this path; Windscribe only without an
     *  account session (the account path is the core's real
     *  WireGuard handshake and still reports per country until
     *  the core emits server keys — TCP/443 to a WG host would
     *  measure the wrong path, so it is never substituted).
     *  Capped per country so one test stays bounded; the
     *  selected server is always included, untested servers
     *  honestly show —. */
    private static final int PING_SERVERS_PER_COUNTRY = 20;

    private JSONArray pingTargets(String provider) throws Exception {
        JSONArray out = new JSONArray();
        java.util.Map<String, Integer> perCountry =
                new java.util.HashMap<String, Integer>();
        String chosen = selectedServerKey(prefs, provider);
        if ("mozilla".equals(provider)) {
            List<MozillaHelper.Server> servers =
                    MozillaHelper.cachedServers(LocationsScreen.this);
            // Selected server first so the cap never drops it.
            java.util.Collections.sort(servers,
                    new java.util.Comparator<MozillaHelper.Server>() {
                        @Override public int compare(
                                MozillaHelper.Server a,
                                MozillaHelper.Server b) {
                            boolean sa = a.host != null
                                    && a.host.equals(chosen);
                            boolean sb = b.host != null
                                    && b.host.equals(chosen);
                            return sa == sb ? 0 : sa ? -1 : 1;
                        }
                    });
            for (MozillaHelper.Server srv : servers) {
                if (!pingBudget(perCountry, srv.country)) continue;
                JSONObject o = new JSONObject();
                o.put("key", serverPingKey(srv.country, srv.host));
                o.put("host", srv.host);
                o.put("port", srv.port > 0 ? srv.port : 2499);
                out.put(o);
            }
        } else if ("windscribe".equals(provider)) {
            java.util.Map<String, List<String[]>> byCountry =
                    allServerRows(LocationsScreen.this, "windscribe");
            for (java.util.Map.Entry<String, List<String[]>> e
                    : byCountry.entrySet()) {
                List<String[]> rows = e.getValue();
                java.util.Collections.sort(rows,
                        new java.util.Comparator<String[]>() {
                            @Override public int compare(String[] a,
                                                         String[] b) {
                                boolean sa = a[0].equals(chosen);
                                boolean sb = b[0].equals(chosen);
                                if (sa != sb) return sa ? -1 : 1;
                                return parseRank(a) - parseRank(b);
                            }
                        });
                for (String[] srv : rows) {
                    if (!pingBudget(perCountry, e.getKey())) break;
                    JSONObject o = new JSONObject();
                    o.put("key", serverPingKey(e.getKey(), srv[0]));
                    o.put("host", srv[0]);
                    o.put("port", 443);
                    out.put(o);
                }
            }
        }
        return out;
    }

    private boolean pingBudget(java.util.Map<String, Integer> counts,
                               String cc) {
        Integer n = counts.get(cc);
        if (n != null && n >= PING_SERVERS_PER_COUNTRY) return false;
        counts.put(cc, n == null ? 1 : n + 1);
        return true;
    }

    private void finishPingTest(final String provider,
            final java.util.Map<String, Long> results,
            final String error, final PingCallback cb) {
        // Speed too when this provider is the live connection:
        // per-server speed without connecting would be fake, so
        // it is only measured through the real tunnel.
        String mode = AetherVpnService.exitMode(prefs);
        String active = "off".equals(mode) ? "warp" : mode;
        if (error == null && provider.equals(active)
                && State.status() == State.Status.CONNECTED) {
            SocksTrace.measureSpeedAsync(AetherVpnService.liveSocksPort(),
                    provider, new SocksTrace.SpeedCallback() {
                @Override public void onResult(double mbps, long c) {
                    showPingTest(provider, results, null, mbps, cb);
                }
                @Override public void onFail(String why) {
                    showPingTest(provider, results, null, -1, cb);
                }
            });
            return;
        }
        // Not the live exit: this is explicitly ping-only. Real
        // per-server speed without connecting would be fabricated.
        showPingTest(provider, results, error, -2, cb);
    }

    private void showPingTest(final String provider,
            final java.util.Map<String, Long> results,
            final String error, final double mbps,
            final PingCallback cb) {
        hostActivity.runOnUiThread(new Runnable() {
            @Override public void run() {
                testing = false;
                testingProvider = null;
                if (error != null && results.isEmpty()) {
                    testResults.put(provider, I18n.tr(error));
                    State.log("[test] " + provider + " ping failed: "
                            + error);
                } else {
                    pingResults.put(provider, results);
                    savePings(provider);
                    int ok = 0;
                    String bestKey = null;
                    long bestMs = Long.MAX_VALUE;
                    for (java.util.Map.Entry<String, Long> e
                            : results.entrySet()) {
                        if (e.getValue() >= 0) {
                            ok++;
                            if (e.getValue() < bestMs) {
                                bestMs = e.getValue();
                                bestKey = e.getKey();
                            }
                        }
                    }
                    StringBuilder sb = new StringBuilder();
                    sb.append(Ui.faNum(ok)).append('/')
                            .append(Ui.faNum(results.size())).append(' ')
                            .append(I18n.tr("جواب داد"));
                    if (bestKey != null) {
                        sb.append("  •  ").append(I18n.tr("سریع‌ترین"))
                                .append(": ").append(countryFa(bestKey.split("\\|")[0]))
                                .append(' ').append(Ui.faNum((int) bestMs))
                                .append(" ms");
                    }
                    sb.append("  •  ").append(
                            "windscribe".equals(provider)
                                    ? ("ikev2".equals(AetherVpnService
                                            .windscribeProtocol(prefs))
                                            ? I18n.tr("IKEv2 پینگ ندارد — هندشیک AmneziaWG")
                                            : "WG handshake (Amnezia server)")
                                    : "proton".equals(provider)
                                    ? "WireGuard via standalone WARP"
                                    : "mozilla".equals(provider)
                                    ? "TCP direct"
                                    : "standalone WARP");
                    if (mbps > 0) {
                        sb.append("  •  ").append(I18n.tr("سرعت واقعی"))
                                .append(' ')
                                .append(Ui.faDigits(String.format(
                                        Locale.US, "%.1f", mbps)))
                                .append(" Mbps");
                    } else if (mbps == -1) {
                        sb.append("  •  ").append(I18n.tr(
                                "تست سرعت جواب نداد — فقط پینگ"));
                    } else {
                        sb.append("  •  ").append(I18n.tr(
                                "فقط پینگ — سرعت اندازه‌گیری نشد"));
                    }
                    testResults.put(provider, sb.toString());
                    State.log("[test] " + provider + " locations ok="
                            + ok + "/" + results.size() + " best="
                            + (bestKey == null ? "none (no answer)"
                                    : bestKey + " " + bestMs + "ms") + " "
                            + (mbps > 0
                                    ? "down=" + mbps + "Mbps (real speed)"
                                    : mbps == -1
                                            ? "speed=no-steady-data ping-only"
                                            : "ping-only (speed not measured)"));
                }
                lastBuildSig = null;
                build();
                if (cb != null) {
                    cb.onDone(provider, pingMessage(provider));
                }
            }
        });
    }

    private boolean guard() {
        // v2.45: selection is allowed while connected; the
        // sheet path restarts the connection with the choice.
        return false;
    }

    private List<String[]> windscribeCountries() {
        List<String[]> out = new ArrayList<String[]>();
        try {
            JSONArray arr = WindscribeStore.countries(LocationsScreen.this);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String code = o.optString("code", "").toUpperCase(Locale.US);
                if (code.length() != 2) continue;
                int hosts = o.optInt("hosts", 0);
                out.add(new String[]{code, countryFa(code),
                        hosts > 0 ? Ui.faNum(hosts) + " سرور" : null});
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private void sectionHeader(String s) {
        TextView t = Ui.text(LocationsScreen.this, s, 13, Ui.MUTED, true);
        t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams lp = matchWrap();
        lp.topMargin = Ui.dp(LocationsScreen.this, 20);
        lp.bottomMargin = Ui.dp(LocationsScreen.this, 8);
        lp.setMarginStart(Ui.dp(LocationsScreen.this, 4));
        col.addView(t, lp);
    }

    /** Grouped soft card: 22dp radius, soft shadow, inset rows. */
    private LinearLayout groupCard() {
        LinearLayout card = new LinearLayout(LocationsScreen.this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setLayoutDirection(I18n.dir());
        card.setBackground(Ui.rounded(Ui.SURFACE, Ui.OUTLINE, 22, LocationsScreen.this));
        DesignTokens.softShadow(card, Ui.dark(), false);
        Ui.pad(card, LocationsScreen.this, 6, 6, 6, 6);
        col.addView(card, matchWrap());
        return card;
    }

    /** Hairline divider inset to the text column (past the flag). */
    private View insetDivider() {
        View v = new View(LocationsScreen.this);
        v.setBackgroundColor(Ui.OUTLINE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                Math.max(1, Ui.dp(LocationsScreen.this, 1)));
        lp.setMarginStart(Ui.dp(LocationsScreen.this, 64));
        lp.setMarginEnd(Ui.dp(LocationsScreen.this, 12));
        v.setLayoutParams(lp);
        return v;
    }

    /** Country row + (when expanded) its server rows, best
     *  measured ping first. Tapping the country selects
     *  country-best and clears any single server; the arrow
     *  only expands/collapses; tapping a server persists that
     *  one server (applySelection). Search matching a server
     *  force-expands its country with only matching servers. */
    private void addCountryTree(LinearLayout card,
            final String provider, final String cc,
            final String nameFa, String sub, String mode,
            List<String[]> servers) {
        if (servers == null) {
            servers = new ArrayList<String[]>();
        }
        java.util.Map<String, Long> pings = pingResults.get(provider);
        if (pings == null) {
            pings = new java.util.HashMap<String, Long>();
        }
        List<String[]> sorted = new ArrayList<String[]>(servers);
        sortServersByPing(sorted, pings, cc);
        boolean searching = !query.isEmpty();
        boolean countryMatches = matches(nameFa, cc, provider);
        List<String[]> visible = new ArrayList<String[]>();
        for (String[] srv : sorted) {
            if (!searching || countryMatches
                    || matches(srv[1], cc, srv[0] + " " + srv[2])) {
                visible.add(srv);
            }
        }
        final String treeKey = provider + ":" + cc;
        boolean open = expanded.contains(treeKey)
                || (searching && !countryMatches && !visible.isEmpty());
        boolean sel = provider.equals(mode)
                && cc.equals(prefs.getString(provider + "_country", ""));
        String chosenServer = sel
                ? selectedServerKey(prefs, provider) : "";
        String displaySub = sub;
        if (!chosenServer.isEmpty()) {
            String label = prefs.getString(
                    provider + "_server_label", chosenServer);
            displaySub = label + (sorted.isEmpty() ? ""
                    : " • " + Ui.faNum(sorted.size()) + " سرور");
        } else if (!sorted.isEmpty()) {
            String count = Ui.faNum(sorted.size()) + " سرور";
            displaySub = displaySub == null || displaySub.isEmpty()
                    ? count : displaySub + " • " + count;
        }
        card.addView(row(cc, nameFa, displaySub,
                countryPingMs(pings, cc, sorted), sel,
                sorted.isEmpty() ? -1 : open ? 1 : 0,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (guard()) return;
                        applySelection(prefs, provider, cc, nameFa,
                                null, null);
                        build();
                    }
                },
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (expanded.contains(treeKey)) {
                            expanded.remove(treeKey);
                        } else {
                            expanded.add(treeKey);
                        }
                        lastBuildSig = null;
                        build();
                    }
                }));
        if (!open) return;
        for (final String[] srv : visible) {
            boolean srvSel = sel && srv[0].equals(chosenServer);
            card.addView(serverRow(provider, cc, srv, srvSel,
                    new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            if (guard()) return;
                            applySelection(prefs, provider, cc,
                                    nameFa, srv[0], srv[1]);
                            build();
                        }
                    }));
        }
    }

    /** One server under its country: smaller, indented, real
     *  measured ping or — (untested shows — too, never a
     *  number that was not measured). */
    private LinearLayout serverRow(String provider, String cc,
            String[] srv, boolean selected,
            View.OnClickListener click) {
        LinearLayout r = new LinearLayout(LocationsScreen.this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setLayoutDirection(I18n.dir());
        r.setMinimumHeight(Ui.dp(LocationsScreen.this, 44));
        if (selected) {
            r.setBackground(Ui.rounded(Ui.PRIMARY_CONTAINER, 0, 14,
                    LocationsScreen.this));
        }
        Ui.pad(r, LocationsScreen.this, 10, 5, 10, 5);
        LinearLayout.LayoutParams lp = matchWrap();
        lp.setMarginStart(Ui.dp(LocationsScreen.this, 52));
        lp.setMarginEnd(Ui.dp(LocationsScreen.this, 4));
        lp.topMargin = Ui.dp(LocationsScreen.this, 2);
        r.setLayoutParams(lp);
        r.setContentDescription(I18n.tr(srv[1]));
        r.setSelected(selected);
        LinearLayout texts = new LinearLayout(LocationsScreen.this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams xlp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        xlp.setMarginEnd(Ui.dp(LocationsScreen.this, 8));
        r.addView(texts, xlp);
        TextView nameTv = Ui.text(LocationsScreen.this,
                Ui.iso(srv[1]), 13.5f,
                selected ? Ui.ON_PRIMARY_CONTAINER : Ui.TEXT, true);
        nameTv.setSingleLine(true);
        nameTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(nameTv, matchWrap());
        if (srv[2] != null && !srv[2].isEmpty()
                && !srv[2].equals(srv[1])) {
            TextView subTv = Ui.text(LocationsScreen.this,
                    Ui.iso(srv[2]), 11.5f,
                    selected ? Ui.ON_PRIMARY_CONTAINER : Ui.MUTED,
                    false);
            subTv.setSingleLine(true);
            subTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
            texts.addView(subTv, matchWrap());
        }
        View pill = pingPill(provider, serverPingKey(cc, srv[0]),
                true);
        if (pill != null) r.addView(pill);
        r.addView(radio(selected, 19));
        r.setClickable(true);
        r.setFocusable(true);
        SoftUi.pressScale(r);
        r.setOnClickListener(click);
        return r;
    }

    /** Country ping from real measurements only: the fastest
     *  measured value among the legacy country key and this
     *  country's server keys; -1 when something was tested and
     *  nothing answered; null when nothing was tested. */
    static Long countryPingMs(java.util.Map<String, Long> pings,
            String cc, List<String[]> servers) {
        Long best = null;
        boolean tested = false;
        Long legacy = pings.get(cc);
        if (legacy != null) {
            tested = true;
            if (legacy >= 0) best = legacy;
        }
        if (servers != null) {
            for (String[] srv : servers) {
                Long ms = pings.get(serverPingKey(cc, srv[0]));
                if (ms == null) continue;
                tested = true;
                if (ms >= 0 && (best == null || ms < best)) best = ms;
            }
        }
        if (best != null) return best;
        return tested ? Long.valueOf(-1) : null;
    }

    /** Measured ping pill: real number, — for tested-no-answer;
     *  null (nothing) for untested unless alwaysShow (server
     *  rows, where — reads as "not measured yet"). */
    private View pingPill(String provider, String key,
                          boolean alwaysShow) {
        java.util.Map<String, Long> pm = pingResults.get(provider);
        return pingPillMs(pm == null ? null : pm.get(key),
                alwaysShow);
    }

    private View pingPillMs(Long ms, boolean alwaysShow) {
        if (ms == null && !alwaysShow) return null;
        boolean ok = ms != null && ms >= 0;
        TextView pill = Ui.text(LocationsScreen.this,
                ok ? "● " + Ui.faNum(ms.intValue()) + " ms" : "—",
                11.5f, ok ? pingTone(ms) : Ui.MUTED, true);
        pill.setSingleLine(true);
        pill.setBackground(Ui.rounded(Ui.SURFACE_VARIANT, 0,
                DesignTokens.RADIUS_PILL, LocationsScreen.this));
        Ui.pad(pill, LocationsScreen.this, 8, 3, 8, 3);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        plp.setMarginEnd(Ui.dp(LocationsScreen.this, 8));
        pill.setLayoutParams(plp);
        return pill;
    }

    private FrameLayout radio(boolean selected, int sizeDp) {
        FrameLayout radio = new FrameLayout(LocationsScreen.this);
        radio.setBackground(Ui.oval(
                selected ? Ui.PRIMARY_FILL : Color.TRANSPARENT,
                selected ? 0 : Ui.OUTLINE,
                LocationsScreen.this));
        if (selected) {
            ImageView check = new ImageView(LocationsScreen.this);
            check.setImageResource(R.drawable.ic_check);
            check.setColorFilter(Ui.ON_PRIMARY);
            FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                    Ui.dp(LocationsScreen.this, 13),
                    Ui.dp(LocationsScreen.this, 13));
            clp.gravity = Gravity.CENTER;
            radio.addView(check, clp);
        }
        radio.setLayoutParams(new LinearLayout.LayoutParams(
                Ui.dp(LocationsScreen.this, sizeDp),
                Ui.dp(LocationsScreen.this, sizeDp)));
        return radio;
    }

    private static final java.util.Map<String, android.graphics.Bitmap>
            FLAG_CACHE = new java.util.HashMap<String,
                    android.graphics.Bitmap>();

    /** Real flag image (assets/flags/<iso>.webp, same set as
     *  the Compose sheet); globe icon for auto/WARP/unknown. */
    private View flagBadge(String code, boolean selected) {
        FrameLayout frame = new FrameLayout(LocationsScreen.this);
        frame.setBackground(Ui.rounded(Ui.SURFACE_VARIANT,
                Ui.OUTLINE, 11, LocationsScreen.this));
        frame.setLayoutParams(new LinearLayout.LayoutParams(
                Ui.dp(LocationsScreen.this, 42),
                Ui.dp(LocationsScreen.this, 34)));
        android.graphics.Bitmap bmp = null;
        if (code != null && code.length() == 2) {
            String key = code.toLowerCase(Locale.US);
            bmp = FLAG_CACHE.get(key);
            if (bmp == null && !FLAG_CACHE.containsKey(key)) {
                try {
                    java.io.InputStream in = getAssets().open(
                            "flags/" + key + ".webp");
                    bmp = android.graphics.BitmapFactory
                            .decodeStream(in);
                    in.close();
                } catch (Throwable ignored) {}
                FLAG_CACHE.put(key, bmp);
            }
        }
        ImageView iv = new ImageView(LocationsScreen.this);
        if (bmp != null) {
            iv.setImageBitmap(bmp);
            iv.setScaleType(ImageView.ScaleType.FIT_XY);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    Ui.dp(LocationsScreen.this, 34),
                    Ui.dp(LocationsScreen.this, 26));
            lp.gravity = Gravity.CENTER;
            iv.setLayoutParams(lp);
        } else {
            iv.setImageResource(R.drawable.ic_globe);
            iv.setColorFilter(Ui.PRIMARY);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    Ui.dp(LocationsScreen.this, 20),
                    Ui.dp(LocationsScreen.this, 20));
            lp.gravity = Gravity.CENTER;
            iv.setLayoutParams(lp);
        }
        frame.addView(iv);
        return frame;
    }

    private LinearLayout row(String code, String name, String sub,
                             String pingProvider, String pingKey,
                             boolean selected,
                             View.OnClickListener click) {
        java.util.Map<String, Long> pm = pingProvider == null
                ? null : pingResults.get(pingProvider);
        return row(code, name, sub,
                pm == null ? null : pm.get(pingKey), selected,
                -1, click, null);
    }

    /** expandState: -1 no servers/no arrow, 0 collapsed,
     *  1 expanded. Arrow is its own tap target; the row itself
     *  still selects the country. */
    private LinearLayout row(String code, String name, String sub,
                             Long pingMs,
                             boolean selected, int expandState,
                             View.OnClickListener click,
                             View.OnClickListener expandClick) {
        LinearLayout r = new LinearLayout(LocationsScreen.this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setLayoutDirection(I18n.dir());
        r.setMinimumHeight(Ui.dp(LocationsScreen.this, 52));
        if (selected) {
            r.setBackground(Ui.rounded(Ui.PRIMARY_CONTAINER, 0, 16, LocationsScreen.this));
        }
        Ui.pad(r, LocationsScreen.this, 10, 7, 10, 7);
        r.setLayoutParams(matchWrap());
        r.setContentDescription(I18n.tr(name));
        r.setSelected(selected);
        r.addView(flagBadge(code, selected));
        LinearLayout texts = new LinearLayout(LocationsScreen.this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams xlp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        xlp.setMarginStart(Ui.dp(LocationsScreen.this, 11));
        xlp.setMarginEnd(Ui.dp(LocationsScreen.this, 8));
        r.addView(texts, xlp);
        TextView nameTv = Ui.text(LocationsScreen.this, name, 14.5f,
                selected ? Ui.ON_PRIMARY_CONTAINER : Ui.TEXT, true);
        nameTv.setSingleLine(true);
        nameTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(nameTv, matchWrap());
        if (sub != null && !sub.isEmpty()) {
            TextView subTv = Ui.text(LocationsScreen.this, sub, 11.5f,
                    selected ? Ui.ON_PRIMARY_CONTAINER : Ui.MUTED, false);
            subTv.setSingleLine(true);
            subTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams sublp = matchWrap();
            sublp.topMargin = Ui.dp(LocationsScreen.this, 1);
            texts.addView(subTv, sublp);
        }
        View pill = pingPillMs(pingMs, false);
        if (pill != null) r.addView(pill);
        if (expandState >= 0) {
            FrameLayout arrow = new FrameLayout(LocationsScreen.this);
            arrow.setContentDescription(I18n.tr(expandState == 1
                    ? "بستن سرورهای این کشور"
                    : "نمایش سرورهای این کشور"));
            ImageView chev = new ImageView(LocationsScreen.this);
            chev.setImageResource(R.drawable.ic_expand);
            chev.setColorFilter(Ui.MUTED);
            // caret-down = expanded; collapsed points to the
            // reading-forward side (left in RTL, right in LTR).
            chev.setRotation(expandState == 1 ? 0
                    : I18n.english() ? -90 : 90);
            FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                    Ui.dp(LocationsScreen.this, 18),
                    Ui.dp(LocationsScreen.this, 18));
            clp.gravity = Gravity.CENTER;
            arrow.addView(chev, clp);
            LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                    Ui.dp(LocationsScreen.this, 38),
                    Ui.dp(LocationsScreen.this, 38));
            alp.setMarginEnd(Ui.dp(LocationsScreen.this, 2));
            arrow.setLayoutParams(alp);
            arrow.setClickable(true);
            arrow.setFocusable(true);
            SoftUi.pressScale(arrow);
            arrow.setOnClickListener(expandClick);
            r.addView(arrow);
        }
        r.addView(radio(selected, 21));
        r.setClickable(true);
        r.setFocusable(true);
        SoftUi.pressScale(r);
        r.setOnClickListener(click);
        return r;
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private String countryFa(String code) {
        String[][] c = {
                {"NL", "هلند"}, {"US", "آمریکا"}, {"JP", "ژاپن"}, {"RO", "رومانی"},
                {"PL", "لهستان"}, {"CA", "کانادا"}, {"CH", "سوئیس"}, {"DE", "آلمان"},
                {"FR", "فرانسه"}, {"GB", "انگلستان"}, {"SE", "سوئد"}, {"NO", "نروژ"},
                {"DK", "دانمارک"}, {"FI", "فنلاند"}, {"ES", "اسپانیا"}, {"IT", "ایتالیا"},
                {"AU", "استرالیا"}, {"TR", "ترکیه"}, {"AE", "امارات"}, {"SG", "سنگاپور"},
                {"IR", "ایران"}, {"AT", "اتریش"}, {"BE", "بلژیک"}, {"IE", "ایرلند"},
                {"CZ", "چک"}, {"PT", "پرتغال"}, {"GR", "یونان"}, {"HU", "مجارستان"},
                {"IS", "ایسلند"}, {"UA", "اوکراین"}, {"IN", "هند"}, {"BR", "برزیل"},
                {"MX", "مکزیک"}, {"AR", "آرژانتین"}, {"ZA", "آفریقای جنوبی"},
                {"KR", "کره جنوبی"}, {"HK", "هنگ‌کنگ"}, {"NZ", "نیوزیلند"},
                {"MY", "مالزی"}, {"PH", "فیلیپین"}, {"GH", "غنا"}, {"TH", "تایلند"},
                {"CL", "شیلی"}, {"CO", "کلمبیا"}, {"PE", "پرو"}, {"BG", "بلغارستان"},
        };
        for (String[] e : c) if (e[0].equals(code)) return e[1];
        return code;
    }
}
