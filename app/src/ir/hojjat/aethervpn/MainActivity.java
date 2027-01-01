package ir.hojjat.aethervpn;

import android.Manifest;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.TrafficStats;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.widget.Toast;
import androidx.activity.ComponentActivity;
import ir.hojjat.aethervpn.ui.home.HomeCallbacks;
import ir.hojjat.aethervpn.ui.home.HomeHost;
import ir.hojjat.aethervpn.ui.shell.AppShellKt;
import ir.hojjat.aethervpn.ui.shell.ShellCallbacks;
import ir.hojjat.aethervpn.ui.shell.ShellHost;
import ir.hojjat.aethervpn.ui.home.HomeStateBuilder;
import ir.hojjat.aethervpn.ui.home.LocationRowUi;
import ir.hojjat.aethervpn.ui.home.LocationServerUi;
import ir.hojjat.aethervpn.ui.home.LocationSheetUi;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONObject;

/**
 * Home screen (Compose migration Phase 2): the visible UI is Jetpack
 * Compose (ui/home/HomeScreen.kt — hero domes, curved sheet, power
 * button on the seam, location + stat cards, Choose Location
 * ModalBottomSheet, floating pill nav). This activity keeps ALL
 * logic: connection toggle, state binding, speed sampling, location
 * selection prefs. It only pushes immutable UI snapshots into the
 * Compose host. «متصل» still needs verified traffic (State).
 */
public class MainActivity extends ComponentActivity implements State.Listener {
    private boolean builtDark;
    private boolean builtEnglish;
    private static final int REQ_VPN = 10;
    private static final int REQ_NOTIF = 11;

    private final HomeHost host = new HomeHost();
    private final ShellHost shell = new ShellHost();
    private final HomeStateBuilder ui = new HomeStateBuilder();
    private String sheetTab = "proton";
    // v2.23 perf: sheet data is built OFF the main thread.
    // pushSheet used to build every row/server synchronously
    // (file reads, decrypt, JSON parse, sorting thousands)
    // before the sheet state was even set: tap -> sheet ~5s.
    // Now the sheet shows immediately (cached Ui per tab, else
    // a loading placeholder) and the background build swaps
    // the real Ui in when it lands; all tabs are precomputed
    // at idle so the next open is instant. sheetGen guards
    // applies (only the latest request for the open sheet),
    // sheetEpoch guards the cache (selection / ping-done
    // invalidate in-flight builds too).
    private final java.util.concurrent.ExecutorService sheetExec =
            java.util.concurrent.Executors.newFixedThreadPool(2,
                    new java.util.concurrent.ThreadFactory() {
                        @Override public Thread newThread(Runnable r) {
                            Thread t = new Thread(r, "sheet-build");
                            t.setDaemon(true);
                            return t;
                        }
                    });
    private final java.util.Map<String, LocationSheetUi> sheetCache =
            new java.util.concurrent.ConcurrentHashMap<String, LocationSheetUi>();
    private final java.util.Set<String> sheetBuilding =
            new java.util.HashSet<String>();
    private final java.util.Map<String, Integer> sheetPendingGen =
            new HashMap<String, Integer>();
    private volatile java.util.List<String> cachedSheetTabs;
    private volatile int sheetGen;
    private volatile int sheetEpoch;
    // Single-activity shell (v1.67): Locations/Settings keep their
    // existing Views trees + logic as hosted screens, built once.
    private LocationsScreen locationsScreen;
    private SettingsScreen settingsScreen;
    private String lastExitIp = "";
    private String lastLoggedError = "";
    private long lastRx = -1;
    private long lastTx = -1;
    private double smoothRx = -1;
    private double smoothTx = -1;
    private long lastSampleAt;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            tick();
            if (State.status() != State.Status.DISCONNECTED) {
                handler.postDelayed(this, 500);
            }
        }
    };

    private static final Map<String, String> COUNTRY_FA = new HashMap<String, String>();
    static {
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
        for (String[] e : c) COUNTRY_FA.put(e[0], e[1]);
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Ui.initTheme(this);
        builtDark = Ui.dark();
        builtEnglish = I18n.english();
        State.init(this);
        if (saved != null) {
            // v2.17: only Home(0)/Settings(2) exist; a stale
            // Locations tab (1) from an older build -> Home.
            int savedTab = saved.getInt("tab", 0);
            shell.getTab().setValue(savedTab == 2 ? 2 : 0);
        }
        locationsScreen = new LocationsScreen(this);
        settingsScreen = new SettingsScreen(this);
        AppShellKt.attachShell(this, host, shell, new HomeCallbacks() {
            @Override public void onPower() { toggle(); }
            @Override public void onLocationCard() { openLocations(); }
            @Override public void onSelectWarp() {
                boolean wasActive = State.status()
                        != State.Status.DISCONNECTED;
                AetherVpnService.setExitMode(
                        getSharedPreferences(AetherVpnService.PREFS, MODE_PRIVATE), "off");
                closeSheet(true);
                if (wasActive) {
                    LocationsScreen.cancelPingTest(MainActivity.this);
                    AetherVpnService.restart(MainActivity.this);
                }
                refresh();
            }
            @Override public void onSelectRow(String id) { selectRow(id); }
            @Override public void onSegment(int index) {
                // Tabs of the rail actually on screen (cached);
                // sheetTabs() itself reads/decrypts profiles and
                // must not run on the tap path.
                java.util.List<String> tabs = cachedSheetTabs;
                LocationSheetUi cur = host.getSheet().getValue();
                if (cur != null && !cur.getSegmentIds().isEmpty()) {
                    tabs = cur.getSegmentIds();
                }
                if (tabs != null && index >= 0
                        && index < tabs.size()) {
                    sheetTab = tabs.get(index);
                }
                pushSheet();
            }
            @Override public void onTestLocations() {
                testSheetLocations();
            }
            @Override public void onDismissSheet() {
                closeSheet(false);
            }
            @Override public void onOpenSettings() {
                // HA-46: empty sheet state goes straight to Settings.
                closeSheet(false);
                selectTab(2);
            }
        }, new ShellCallbacks() {
            @Override public void onTabSelected(int index) {
                onTabChanged(index);
            }
            @Override public android.view.View settingsView() {
                return settingsScreen.createView();
            }
        });
        // Pre-build hosted screens while Home is idle so the first
        // tab slide never pays view-tree construction mid-animation.
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                settingsScreen.createView();
                onTabChanged(shell.getTab().getValue());
            }
        }, 500);
        refresh();
        // v2.23: precompute every sheet tab in the background
        // once Home is up, so the first location tap opens a
        // ready sheet instead of paying the build on tap.
        handler.postDelayed(new Runnable() {
            @Override public void run() { precomputeSheets(); }
        }, 900);
    }

    private void push() {
        ir.hojjat.aethervpn.ui.home.HomeUiState next = ui.build();
        if (!next.equals(host.getState().getValue())) {
            host.getState().setValue(next);
        }
    }

    private boolean hasProton() {
        SharedPreferences p = getSharedPreferences(AetherVpnService.PREFS, MODE_PRIVATE);
        return ProtonHelper.guestExists(this)
                || ProtonHelper.accountExists(this)
                || ProtonHelper.protonConfig(MainActivity.this).contains("PrivateKey");
    }

    private boolean hasMozilla() {
        return MozillaHelper.signedIn(this);
    }

    private boolean hasWindscribe() {
        return WindscribeStore.hasProfile(this)
                || !WindscribeStore.entries(this).isEmpty();
    }

    /**
     * Choose Location sheet data (v2.12 fundamental redesign).
     * WARP is one provider choice beside Proton/Windscribe/Mozilla,
     * search/test live in the sheet, and ping values come from the
     * exact Locations tester/store — measured only, never invented.
     * Selection prefs and provider separation are unchanged.
     */
    private java.util.List<String> sheetTabs() {
        java.util.List<String> tabs = new ArrayList<String>();
        if (hasProton()) tabs.add("proton");
        if (hasWindscribe()) tabs.add("windscribe");
        if (hasMozilla()) tabs.add("mozilla");
        tabs.add("warp");
        return tabs;
    }

    private void openLocations() {
        // v2.45: sheet opens while connected too; picking a new
        // location restarts the connection with it.
        SharedPreferences prefs = getSharedPreferences(AetherVpnService.PREFS, MODE_PRIVATE);
        String mode = AetherVpnService.exitMode(prefs);
        sheetTab = "off".equals(mode) ? "warp" : mode;
        java.util.List<String> tabs = cachedSheetTabs;
        if (tabs != null && !tabs.contains(sheetTab)) {
            sheetTab = tabs.get(0);
        }
        // No cached tabs yet: trust the stored mode for the
        // immediate placeholder; the background build resolves
        // the real tab list and corrects sheetTab on apply.
        pushSheet();
    }

    private void testSheetLocations() {
        final String provider = sheetTab;
        boolean started = locationsScreen.runPingForSheet(provider,
                new LocationsScreen.PingCallback() {
                    @Override public void onDone(String doneProvider,
                            String message) {
                        // New measurements: cached Uis are stale.
                        invalidateSheetCache();
                        if (host.getSheet().getValue() != null) {
                            pushSheet();
                        } else {
                            precomputeSheets();
                        }
                    }
                });
        if (!started) {
            Ui.toast(this, "در حال تست…", Toast.LENGTH_SHORT);
        }
        if (host.getSheet().getValue() != null) pushSheet();
    }

    /**
     * One country row plus its server tree (v2.21). Servers come
     * from LocationsScreen.allServerRows (the provider's cached
     * list, parsed once per sheet push) and are sorted best
     * measured ping first; a server with no measurement shows
     * —, never an invented number. The country ping is the
     * fastest real measurement (legacy country key or any
     * server key), -1/no-answer only when something was tested.
     */
    private LocationRowUi sheetRow(String provider, String code,
            String nameFa, String sub, boolean selected,
            java.util.Map<String, Long> pings, String extraSearch,
            List<String[]> serverRows, String chosenServerKey,
            String chosenServerLabel) {
        boolean auto = code == null || code.isEmpty();
        boolean testingThis = provider.equals(
                locationsScreen.pingTestingProvider());
        List<LocationServerUi> servers =
                new ArrayList<LocationServerUi>();
        StringBuilder serverSearch = new StringBuilder();
        if (!auto && serverRows != null && !serverRows.isEmpty()) {
            List<String[]> sorted = new ArrayList<String[]>(serverRows);
            LocationsScreen.sortServersByPing(sorted, pings, code);
            boolean badgeUsed = false;
            for (String[] srv : sorted) {
                Long measured = pings.get(
                        LocationsScreen.serverPingKey(code, srv[0]));
                int state = testingThis && measured == null ? 1
                        : measured == null ? 0
                        : measured.longValue() >= 0 ? 2 : 3;
                Long ms = measured != null
                        && measured.longValue() >= 0 ? measured : null;
                String badge = "";
                if (!badgeUsed && ms != null) {
                    badge = I18n.tr("سریع‌ترین");
                    badgeUsed = true;
                }
                String srvSub = srv[2] == null ? "" : srv[2];
                servers.add(new LocationServerUi(
                        provider + ":" + code + "|" + srv[0],
                        Ui.iso(srv[1]),
                        srvSub.equals(srv[1]) ? ""
                                : I18n.tr(Ui.iso(srvSub)),
                        selected && srv[0].equals(chosenServerKey),
                        ms,
                        ms == null ? ""
                                : Ui.faNum(ms.longValue()) + " ms",
                        state,
                        badge,
                        (srv[0] + " " + srv[1] + " " + srvSub)
                                .toLowerCase(Locale.US)));
                serverSearch.append(' ').append(srv[0])
                        .append(' ').append(srv[1]);
            }
        }
        Long countryMs = auto ? null
                : LocationsScreen.countryPingMs(pings, code, serverRows);
        int pingState = auto ? 4
                : testingThis && countryMs == null ? 1
                : countryMs == null ? 0
                : countryMs.longValue() >= 0 ? 2 : 3;
        Long pingMs = countryMs != null
                && countryMs.longValue() >= 0 ? countryMs : null;
        String displaySub = sub;
        if (!servers.isEmpty()) {
            String count = I18n.tr(
                    Ui.faNum(servers.size()) + " سرور");
            if (selected && chosenServerKey != null
                    && !chosenServerKey.isEmpty()) {
                String label = chosenServerLabel == null
                        || chosenServerLabel.isEmpty()
                        ? chosenServerKey : chosenServerLabel;
                displaySub = Ui.iso(label) + " • " + count;
            } else {
                displaySub = displaySub == null
                        || displaySub.isEmpty()
                        ? count : displaySub + " • " + count;
            }
        }
        String search = (nameFa + " " + I18n.trForce(nameFa) + " "
                + (code == null ? "" : code) + " " + sub + " "
                + (extraSearch == null ? "" : extraSearch)
                + serverSearch)
                .toLowerCase(Locale.US);
        return new LocationRowUi(
                provider + ":" + (code == null ? "" : code),
                auto ? "" : code,
                I18n.tr(nameFa),
                displaySub,
                selected,
                pingMs,
                pingMs == null ? "" : Ui.faNum(pingMs.longValue()) + " ms",
                pingState,
                "",
                search,
                auto,
                servers);
    }

    private List<LocationRowUi> finishSheetRows(
            List<LocationRowUi> rows) {
        boolean anyPing = false;
        Long best = null;
        for (LocationRowUi r : rows) {
            if (r.getPingState() == 2 || r.getPingState() == 3) {
                anyPing = true;
            }
            if (r.getPingMs() != null
                    && (best == null || r.getPingMs() < best)) {
                best = r.getPingMs();
            }
        }
        List<LocationRowUi> out = new ArrayList<LocationRowUi>();
        boolean badgeUsed = false;
        for (LocationRowUi r : rows) {
            String badge = "";
            if (!badgeUsed && best != null && best.equals(r.getPingMs())) {
                badge = I18n.tr("سریع‌ترین");
                badgeUsed = true;
            }
            out.add(new LocationRowUi(
                    r.getId(), r.getFlag(), r.getName(), r.getSub(),
                    r.getSelected(), r.getPingMs(), r.getPingText(),
                    r.getPingState(),
                    badge, r.getSearchText(), r.getAuto(),
                    r.getServers()));
        }
        if (anyPing) {
            java.util.Collections.sort(out,
                    new java.util.Comparator<LocationRowUi>() {
                        @Override public int compare(LocationRowUi a,
                                LocationRowUi b) {
                            if (a.getAuto() != b.getAuto()) {
                                return a.getAuto() ? -1 : 1;
                            }
                            int ra = pingRank(a);
                            int rb = pingRank(b);
                            if (ra != rb) return ra - rb;
                            if (a.getPingMs() != null
                                    && b.getPingMs() != null) {
                                return a.getPingMs().compareTo(
                                        b.getPingMs());
                            }
                            return a.getName().compareTo(b.getName());
                        }
                    });
        }
        return out;
    }

    private int pingRank(LocationRowUi r) {
        if (r.getPingState() == 2) return 0;
        if (r.getPingState() == 3) return 1;
        if (r.getPingState() == 1 && r.getPingMs() != null) return 0;
        return 2;
    }

    private String regionFa(String code) {
        if (code == null) return "";
        String c = code.toUpperCase(Locale.US);
        if ("US CA MX BR AR CL CO PE".contains(c)) {
            return I18n.tr("آمریکا");
        }
        if ("JP SG AU NZ KR HK IN MY PH TH".contains(c)) {
            return I18n.tr("آسیا و اقیانوسیه");
        }
        if ("ZA GH".contains(c)) return I18n.tr("آفریقا");
        if ("AE TR IR".contains(c)) return I18n.tr("خاورمیانه");
        return I18n.tr("اروپا");
    }

    private String mozillaMeta(MozillaHelper.Server srv) {
        String city = srv.city == null ? "" : srv.city.trim();
        String countryFa = countryFa(srv.country);
        String countryEn = I18n.trForce(countryFa);
        if (!city.isEmpty()
                && !city.equalsIgnoreCase(countryFa)
                && !city.equalsIgnoreCase(countryEn)
                && !city.equalsIgnoreCase(srv.country)) {
            return Ui.iso(city);
        }
        return regionFa(srv.country);
    }

    /**
     * v2.23: show the sheet IMMEDIATELY — the cached Ui for
     * this tab when present, else a loading placeholder — then
     * build the real data on a background executor and swap it
     * in if this request is still the open one. The build
     * itself (buildSheet) is byte-for-byte the old pushSheet
     * content/selection logic, only moved off the main thread
     * and parameterised by tab so concurrent builds for
     * different tabs cannot race on the sheetTab field.
     * Thread-safety: prefs and I18n are safe to read off-main;
     * pingSnapshot already returns a copy.
     */
    private void pushSheet() {
        final String tab = sheetTab;
        final int gen = ++sheetGen;
        LocationSheetUi cached = sheetCache.get(tab);
        if (cached == null) {
            // Ping-done invalidated the cache while this tab is
            // on screen: keep its current rows up while the
            // fresh build lands instead of flashing loading.
            LocationSheetUi cur = host.getSheet().getValue();
            if (cur != null && !cur.getSegmentIds().isEmpty()
                    && tab.equals(cur.getSegmentIds().get(
                            cur.getSegmentIndex()))) {
                cached = cur;
            }
        }
        host.getSheet().setValue(cached != null ? cached
                : placeholderSheet(tab));
        requestSheetBuild(tab, gen);
    }

    /** Loading Ui shown until the first background build for a
     *  tab lands: same chrome/rail, no rows, no Settings
     *  action (it is loading, not empty), test disabled. */
    private LocationSheetUi placeholderSheet(String tab) {
        SharedPreferences prefs = getSharedPreferences(AetherVpnService.PREFS, MODE_PRIVATE);
        String mode = AetherVpnService.exitMode(prefs);
        java.util.List<String> tabs = cachedSheetTabs;
        if (tabs == null || !tabs.contains(tab)) {
            tabs = new ArrayList<String>();
            tabs.add(tab);
            if (!"warp".equals(tab)) tabs.add("warp");
        }
        String currentProvider = "off".equals(mode) ? "warp" : mode;
        return new LocationSheetUi(
                I18n.tr("انتخاب مکان"),
                I18n.tr("فقط " + Ui.iso("WARP")),
                I18n.tr("بدون تغییر آیپی"),
                "off".equals(mode),
                tabs.size() > 1,
                tabs.indexOf(tab),
                sheetSegments(tabs),
                new ArrayList<LocationRowUi>(),
                I18n.tr("در حال بارگذاری…"),
                I18n.tr("ارائه‌دهنده، کشور و سرور خروجی را انتخاب کن"),
                I18n.tr("بستن انتخاب مکان"),
                I18n.tr("ارائه‌دهنده"),
                "",
                tabs,
                tabs.indexOf(currentProvider),
                I18n.tr("جستجوی کشور یا سرور…"),
                I18n.tr("پاک کردن جستجو"),
                I18n.tr("تست پینگ"),
                I18n.tr("در حال تست…"),
                I18n.tr("تست پینگ این ارائه‌دهنده"),
                false,
                false,
                "",
                I18n.tr("پینگ واقعی اندازه‌گیری می‌شود؛ بدون جواب یعنی —"),
                null,
                "",
                0,
                I18n.tr("انتخاب WARP"),
                I18n.tr("فعلی"),
                I18n.tr("سریع‌ترین"),
                I18n.tr("بدون جواب"),
                I18n.tr("تست نشده"),
                I18n.tr("در حال تست…"),
                I18n.tr("انتخاب‌شده"),
                I18n.tr("کشور یا سروری پیدا نشد"),
                I18n.tr("نام کشور یا سرور را جور دیگری بنویس"),
                I18n.tr("نمایش سرورهای این کشور"),
                I18n.tr("بستن سرورهای این کشور"));
    }

    /**
     * Queue a background build for one tab. gen >= 0 is a
     * user-visible request (apply on land if still current);
     * gen -1 is idle precompute (cache only). A tab already
     * building is not built twice: the newer request is
     * remembered and either satisfied by the in-flight build
     * (same cache epoch — its data is fresh) or rebuilt once.
     */
    private void requestSheetBuild(final String tab, int gen) {
        synchronized (sheetBuilding) {
            if (sheetBuilding.contains(tab)) {
                Integer prev = sheetPendingGen.get(tab);
                if (prev == null || gen > prev.intValue()) {
                    sheetPendingGen.put(tab, gen);
                }
                return;
            }
            sheetBuilding.add(tab);
        }
        sheetExec.execute(new Runnable() {
            @Override public void run() {
                int g = gen;
                while (true) {
                    final int epoch = sheetEpoch;
                    long t0 = System.nanoTime();
                    LocationSheetUi built = null;
                    try {
                        built = buildSheet(tab);
                    } catch (Throwable t) {
                        State.log("[perf] sheet build failed tab="
                                + tab + " " + t);
                    }
                    if (built != null) {
                        int servers = 0;
                        for (LocationRowUi r : built.getRows()) {
                            servers += r.getServers().size();
                        }
                        State.log("[perf] sheet build tab=" + tab
                                + " ms=" + (System.nanoTime() - t0)
                                        / 1000000
                                + " rows=" + built.getRows().size()
                                + " servers=" + servers);
                        if (epoch == sheetEpoch) {
                            java.util.List<String> ids =
                                    built.getSegmentIds();
                            String actual = ids.get(
                                    built.getSegmentIndex());
                            sheetCache.put(actual, built);
                        }
                    }
                    int applyGen;
                    synchronized (sheetBuilding) {
                        Integer pending = sheetPendingGen.get(tab);
                        if (pending != null
                                && pending.intValue() == sheetGen
                                && epoch == sheetEpoch
                                && built != null) {
                            // The in-flight build already
                            // satisfies the waiting request.
                            sheetPendingGen.remove(tab);
                            applyGen = pending.intValue();
                            sheetBuilding.remove(tab);
                        } else if (pending != null) {
                            sheetPendingGen.remove(tab);
                            applyGen = g;
                            g = pending.intValue();
                            // loop: rebuild for the newer request
                            if (built != null) postSheetApply(
                                    built, applyGen, epoch);
                            continue;
                        } else {
                            applyGen = g;
                            sheetBuilding.remove(tab);
                        }
                    }
                    if (built != null) {
                        postSheetApply(built, applyGen, epoch);
                    }
                    break;
                }
            }
        });
    }

    /** Swap a finished build into the open sheet, main thread,
     *  only if it is still the latest request, the sheet is
     *  still open, and no invalidation happened meanwhile. */
    private void postSheetApply(final LocationSheetUi built,
            final int gen, final int epoch) {
        if (gen < 0) return;
        handler.post(new Runnable() {
            @Override public void run() {
                if (gen != sheetGen || epoch != sheetEpoch) return;
                if (host.getSheet().getValue() == null) return;
                java.util.List<String> ids = built.getSegmentIds();
                sheetTab = ids.get(built.getSegmentIndex());
                host.getSheet().setValue(built);
            }
        });
    }

    /** Build every tab in the background (cache only) so the
     *  next open / segment tap is instant. Tab discovery
     *  itself reads profiles, so it also runs off-main. */
    private void precomputeSheets() {
        sheetExec.execute(new Runnable() {
            @Override public void run() {
                java.util.List<String> tabs;
                try {
                    tabs = sheetTabs();
                } catch (Throwable t) {
                    return;
                }
                cachedSheetTabs = tabs;
                for (String tab : tabs) {
                    if (!sheetCache.containsKey(tab)) {
                        requestSheetBuild(tab, -1);
                    }
                }
            }
        });
    }

    private void invalidateSheetCache() {
        sheetEpoch++;
        sheetCache.clear();
        cachedSheetTabs = null;
    }

    /** Every sheet close: cancel pending applies and
     *  precompute tabs so the next open is instant. The cache
     *  is dropped only when the selection changed (plain
     *  dismiss keeps it, so a quick reopen is still instant). */
    private void closeSheet(boolean selectionChanged) {
        sheetGen++;
        host.getSheet().setValue(null);
        if (selectionChanged) invalidateSheetCache();
        precomputeSheets();
    }

    private LocationSheetUi buildSheet(String tab) {
        SharedPreferences prefs = getSharedPreferences(AetherVpnService.PREFS, MODE_PRIVATE);
        String mode = AetherVpnService.exitMode(prefs);
        java.util.List<String> tabs = sheetTabs();
        cachedSheetTabs = tabs;
        if (!tabs.contains(tab)) tab = tabs.get(0);
        List<LocationRowUi> rows = new ArrayList<LocationRowUi>();
        String emptyHint = null;
        java.util.Map<String, Long> pings =
                locationsScreen.pingSnapshot(tab);
        // v2.21 tree: cached servers grouped by country (parsed
        // once), plus the persisted single-server choice.
        java.util.Map<String, List<String[]>> serversByCountry =
                LocationsScreen.allServerRows(this, tab);
        String chosenServer =
                LocationsScreen.selectedServerKey(prefs, tab);
        String chosenServerLabel = prefs.getString(
                tab + "_server_label", "");
        if ("mozilla".equals(tab)) {
            String current = prefs.getString("mozilla_country", "");
            java.util.List<MozillaHelper.Server> countries =
                    MozillaHelper.cachedCountries(this);
            if (countries.isEmpty()) {
                emptyHint = I18n.tr(
                        "کشورهای موزیلا بعد از به‌روزرسانی سرورها در تنظیمات اینجا می‌آیند");
            } else {
                rows.add(sheetRow("mozilla", "", "خودکار",
                        I18n.tr("بهترین سرور موزیلا خودکار"),
                        "mozilla".equals(mode)
                                && (current == null || current.isEmpty()),
                        pings, "auto mozilla", null, "", ""));
                for (MozillaHelper.Server srv : countries) {
                    rows.add(sheetRow("mozilla", srv.country,
                            countryFa(srv.country), mozillaMeta(srv),
                            "mozilla".equals(mode)
                                    && srv.country.equals(current),
                            pings, srv.city + " mozilla",
                            serversByCountry.get(srv.country),
                            chosenServer, chosenServerLabel));
                }
            }
        } else if ("proton".equals(tab)) {
            String current = prefs.getString("proton_country", "");
            // Countries from the active session's real directory
            // (paid account = paid countries); static free list is
            // only the fallback before a directory is cached.
            java.util.List<String[]> countries =
                    new ArrayList<String[]>();
            countries.add(new String[]{"", "خودکار"});
            java.util.List<String[]> dirCountries =
                    ProtonHelper.activeCountries(this);
            if (dirCountries.isEmpty()) {
                String[][] fallback = {
                        {"NL", "هلند"}, {"DE", "آلمان"}, {"CH", "سوئیس"},
                        {"US", "آمریکا"}, {"CA", "کانادا"}, {"JP", "ژاپن"},
                        {"RO", "رومانی"}, {"PL", "لهستان"}, {"GB", "انگلستان"},
                        {"FR", "فرانسه"}, {"SE", "سوئد"}, {"NO", "نروژ"},
                };
                for (String[] c : fallback) countries.add(c);
            } else {
                for (String[] c : dirCountries) {
                    countries.add(new String[]{c[0], countryFa(c[0])});
                }
            }
            for (String[] c : countries) {
                boolean sel = "proton".equals(mode)
                        && c[0].equals(current == null ? "" : current);
                rows.add(sheetRow("proton", c[0], c[1],
                        c[0].isEmpty()
                                ? I18n.tr("بهترین سرور پروتون خودکار")
                                : regionFa(c[0]),
                        sel, pings, "proton",
                        serversByCountry.get(c[0]),
                        chosenServer, chosenServerLabel));
            }
        } else if ("windscribe".equals(tab)) {
            String current = prefs.getString("windscribe_country", "");
            List<String[]> data = new ArrayList<String[]>();
            try {
                org.json.JSONArray arr = WindscribeStore.countries(this);
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String code = o.optString("code", "").toUpperCase(Locale.US);
                    if (code.length() != 2) continue;
                    int hosts = o.optInt("hosts", 0);
                    data.add(new String[]{code, countryFa(code),
                            hosts > 0
                                    ? I18n.tr(Ui.faNum(hosts) + " سرور")
                                    : regionFa(code)});
                }
            } catch (Throwable ignored) {}
            if (data.isEmpty()) {
                Map<String, Integer> counts =
                        new java.util.LinkedHashMap<String, Integer>();
                for (WindscribeStore.Entry e : WindscribeStore.entries(this)) {
                    Integer n = counts.get(e.country);
                    counts.put(e.country, n == null ? 1 : n + 1);
                }
                for (Map.Entry<String, Integer> en : counts.entrySet()) {
                    data.add(new String[]{en.getKey(), countryFa(en.getKey()),
                            I18n.tr(Ui.faNum(en.getValue()) + " کانفیگ")});
                }
            }
            if (data.isEmpty()) {
                emptyHint = I18n.tr(
                        "کشورهای Windscribe بعد از به‌روزرسانی پروفایل در تنظیمات اینجا می‌آیند");
            } else {
                rows.add(sheetRow("windscribe", "", "خودکار",
                        I18n.tr("بهترین سرور Windscribe خودکار"),
                        "windscribe".equals(mode)
                                && (current == null || current.isEmpty()),
                        pings, "auto windscribe", null, "", ""));
                for (String[] c : data) {
                    List<String[]> wsServers =
                            serversByCountry.get(c[0]);
                    rows.add(sheetRow("windscribe", c[0], c[1],
                            wsServers == null || wsServers.isEmpty()
                                    ? c[2] : regionFa(c[0]),
                            "windscribe".equals(mode)
                                    && c[0].equals(current),
                            pings, "windscribe", wsServers,
                            chosenServer, chosenServerLabel));
                }
            }
        }
        rows = finishSheetRows(rows);

        java.util.Map<String, Long> warpPings =
                locationsScreen.pingSnapshot("warp");
        Long warpMeasured = warpPings.get("WARP");
        boolean testingThis = tab.equals(
                locationsScreen.pingTestingProvider());
        int warpPingState = "warp".equals(tab) && testingThis ? 1
                : warpMeasured == null ? 0
                : warpMeasured.longValue() >= 0 ? 2 : 3;
        Long warpPingMs = warpMeasured != null
                && warpMeasured.longValue() >= 0 ? warpMeasured : null;
        String currentProvider = "off".equals(mode) ? "warp" : mode;
        boolean canTest = emptyHint == null;
        return new LocationSheetUi(
                I18n.tr("انتخاب مکان"),
                I18n.tr("فقط " + Ui.iso("WARP")),
                I18n.tr("بدون تغییر آیپی"),
                "off".equals(mode),
                tabs.size() > 1,
                tabs.indexOf(tab),
                sheetSegments(tabs),
                rows,
                emptyHint,
                I18n.tr("ارائه‌دهنده، کشور و سرور خروجی را انتخاب کن"),
                I18n.tr("بستن انتخاب مکان"),
                I18n.tr("ارائه‌دهنده"),
                I18n.tr("رفتن به تنظیمات"),
                tabs,
                tabs.indexOf(currentProvider),
                I18n.tr("جستجوی کشور یا سرور…"),
                I18n.tr("پاک کردن جستجو"),
                I18n.tr("تست پینگ"),
                I18n.tr("در حال تست…"),
                I18n.tr("تست پینگ این ارائه‌دهنده"),
                testingThis,
                canTest,
                locationsScreen.pingMessage(tab),
                I18n.tr("پینگ واقعی اندازه‌گیری می‌شود؛ بدون جواب یعنی —"),
                warpPingMs,
                warpPingMs == null ? ""
                        : Ui.faNum(warpPingMs.longValue()) + " ms",
                warpPingState,
                I18n.tr("انتخاب WARP"),
                I18n.tr("فعلی"),
                I18n.tr("سریع‌ترین"),
                I18n.tr("بدون جواب"),
                I18n.tr("تست نشده"),
                I18n.tr("در حال تست…"),
                I18n.tr("انتخاب‌شده"),
                I18n.tr("کشور یا سروری پیدا نشد"),
                I18n.tr("نام کشور یا سرور را جور دیگری بنویس"),
                I18n.tr("نمایش سرورهای این کشور"),
                I18n.tr("بستن سرورهای این کشور"));
    }

    private java.util.List<String> sheetSegments(
            java.util.List<String> tabs) {
        java.util.List<String> out = new ArrayList<String>();
        for (String tab : tabs) {
            if ("proton".equals(tab)) out.add(I18n.tr("پروتون"));
            else if ("windscribe".equals(tab)) out.add("Windscribe");
            else if ("mozilla".equals(tab)) out.add("Mozilla");
            else out.add(Ui.iso("WARP"));
        }
        return out;
    }

    /**
     * Sheet selection callback. Ids: "provider:" auto,
     * "provider:CC" country-best, "provider:CC|serverKey" one
     * concrete server (v2.21). All pref writes go through
     * LocationsScreen.applySelection — the single format
     * definition (see its tree comment for exact keys).
     */
    private void selectRow(String id) {
        SharedPreferences prefs = getSharedPreferences(AetherVpnService.PREFS, MODE_PRIVATE);
        int colon = id.indexOf(':');
        if (colon <= 0) return;
        String provider = id.substring(0, colon);
        String rest = id.substring(colon + 1);
        String code = rest;
        String serverKey = null;
        int bar = rest.indexOf('|');
        if (bar >= 0) {
            code = rest.substring(0, bar);
            serverKey = rest.substring(bar + 1);
        }
        if (!"proton".equals(provider)
                && !"windscribe".equals(provider)
                && !"mozilla".equals(provider)) {
            return;
        }
        String label = code.isEmpty() ? "خودکار" : countryFa(code);
        // Keep the exact stored Proton labels the Views sheet wrote.
        if ("proton".equals(provider)) {
            for (String[] c : new String[][]{
                    {"NL", "هلند"}, {"DE", "آلمان"}, {"CH", "سوئیس"},
                    {"US", "آمریکا"}, {"CA", "کانادا"}, {"JP", "ژاپن"},
                    {"RO", "رومانی"}, {"PL", "لهستان"}, {"GB", "انگلستان"},
                    {"FR", "فرانسه"}, {"SE", "سوئد"}, {"NO", "نروژ"}}) {
                if (c[0].equals(code)) label = c[1];
            }
        }
        String serverLabel = null;
        if (serverKey != null && !serverKey.isEmpty()) {
            serverLabel = serverKey;
            // v2.23: the label is already in the displayed
            // sheet Ui; only re-parse the provider list on
            // the main thread if it somehow is not.
            LocationSheetUi shown = host.getSheet().getValue();
            if (shown != null) {
                for (LocationRowUi row : shown.getRows()) {
                    for (LocationServerUi srv : row.getServers()) {
                        if (id.equals(srv.getId())) {
                            serverLabel = stripIso(srv.getName());
                        }
                    }
                }
            }
            List<String[]> rows = serverLabel.equals(serverKey)
                    ? LocationsScreen
                            .allServerRows(this, provider).get(code)
                    : null;
            if (rows != null) {
                for (String[] srv : rows) {
                    if (srv[0].equals(serverKey)) {
                        serverLabel = srv[1];
                        break;
                    }
                }
            }
        }
        boolean wasActive = State.status()
                != State.Status.DISCONNECTED;
        LocationsScreen.applySelection(prefs, provider, code, label,
                serverKey, serverLabel);
        closeSheet(true);
        if (wasActive) {
            LocationsScreen.cancelPingTest(this);
            AetherVpnService.restart(this);
        }
        refresh();
    }


    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("tab", shell.getTab().getValue());
    }

    /** Tab switch inside the shell: show/hide hosted screens and
     *  start/stop Home's state ticker. Page slide + pill glide run
     *  in Compose in parallel; nothing here blocks them. */
    private void onTabChanged(int index) {
        locationsScreen.onHide();
        if (index == 2) settingsScreen.onShow(); else settingsScreen.onHide();
        if (index == 0) {
            State.addListener(this);
            refresh();
        } else {
            State.removeListener(this);
            handler.removeCallbacks(ticker);
        }
    }

    private void selectTab(int index) {
        shell.getTab().setValue(index);
        onTabChanged(index);
    }

    @Override public void onBackPressed() {
        int tab = shell.getTab().getValue();
        if (tab == 2 && settingsScreen.handleBack()) return;
        if (tab != 0) {
            selectTab(0);
            return;
        }
        // Back from Home leaves the app; VPN service keeps running.
        moveTaskToBack(true);
    }

    @Override protected void onResume() {
        super.onResume();
        if (builtDark != Ui.isDark(this)
                || builtEnglish != I18n.resolveEnglish(this)) { recreate(); return; }
        Ui.initTheme(this);
        onTabChanged(shell.getTab().getValue());
    }

    @Override protected void onPause() {
        State.removeListener(this);
        settingsScreen.onHide();
        handler.removeCallbacks(ticker);
        super.onPause();
    }

    @Override public void onStateChanged() {
        runOnUiThread(new Runnable() {
            @Override public void run() { refresh(); }
        });
    }

    private String exitLabel(SharedPreferences p) {
        String mode = AetherVpnService.exitMode(p);
        String base;
        if ("mozilla".equals(mode)) {
            String cc = p.getString("mozilla_country", "");
            base = Ui.iso("Mozilla") + (cc == null || cc.isEmpty()
                    ? " • خودکار" : " • " + countryFa(cc));
        } else if ("windscribe".equals(mode)) {
            String cc = p.getString("windscribe_country", "");
            base = Ui.iso("Windscribe") + (cc == null || cc.isEmpty()
                    ? " • خودکار" : " • " + countryFa(cc));
        } else if ("proton".equals(mode)) {
            String label = p.getString("proton_country_label", "خودکار");
            base = "پروتون • " + label;
        } else {
            return "فقط " + Ui.iso("WARP");
        }
        // One concrete server chosen: name it, so Home never
        // implies country-best when a server is pinned.
        String server = LocationsScreen.selectedServerKey(p, mode);
        if (!server.isEmpty()) {
            String serverLabel = p.getString(
                    mode + "_server_label", server);
            base += " • " + Ui.iso(serverLabel == null
                    || serverLabel.isEmpty() ? server : serverLabel);
        }
        return base;
    }

    private String countryFa(String code) {
        String fa = COUNTRY_FA.get(code.toUpperCase(Locale.US));
        return fa != null ? fa : code.toUpperCase(Locale.US);
    }

    private void refresh() {
        State.Status st = State.status();
        String msg = State.message();
        SharedPreferences p = getSharedPreferences(AetherVpnService.PREFS, MODE_PRIVATE);
        String proto = AetherVpnService.protocolLabel(
                st == State.Status.DISCONNECTED ? p.getString("protocol", "auto")
                        : State.protocol());
        String mode = AetherVpnService.exitMode(p);

        ui.setDark(Ui.dark());
        ui.setEnglish(I18n.english());
        ui.setTagline(I18n.tr("امن، سریع، آزاد"));
        // HA-01: power description names the NEXT action.
        ui.setPowerDesc(I18n.tr(st == State.Status.CONNECTED
                ? "قطع اتصال VPN"
                : st == State.Status.CONNECTING
                        ? "لغو اتصال VPN" : "اتصال VPN"));
        ui.setNavSettings(I18n.tr("تنظیمات"));
        ui.setAverageLabel(I18n.tr("میانگین سرعت"));
        ui.setVolumeLabel(I18n.tr("حجم مصرفی"));
        ui.setSessionLabel(I18n.tr("مدت نشست"));
        ui.setSecureTagline(I18n.tr("رمزنگاری‌شده • امن • خصوصی"));
        ui.setIpLabel(I18n.tr("نشانی آی‌پی"));
        ui.setPingLabel(I18n.english() ? "PING" : I18n.tr("پینگ"));
        ui.setProviderText(I18n.tr("proton".equals(mode) ? "پروتون"
                : "windscribe".equals(mode) ? "Windscribe"
                : "mozilla".equals(mode) ? "Mozilla" : "WARP"));

        String title = exitLabel(p);
        boolean direct = "proton".equals(mode) && AetherVpnService.protonDirect(p);
        String sub = "mozilla".equals(mode) || "windscribe".equals(mode)
                ? "مستقیم و جدا"
                : "proton".equals(mode)
                        ? (direct ? "مستقیم" : "بعد از " + Ui.iso("WARP"))
                        : "بدون خروج دوم";
        String badge;
        if ("mozilla".equals(mode)) {
            badge = "HTTPS";
        } else if ("windscribe".equals(mode)) {
            String actual = State.wsProtocol();
            if (st == State.Status.DISCONNECTED || actual == null || actual.isEmpty()) {
                String chosen = AetherVpnService.windscribeProtocol(p);
                actual = "tcp".equals(chosen) ? "tcp"
                        : "amnezia".equals(chosen) ? "amnezia" : "ikev2";
            }
            String actualLabel = "tcp".equals(actual) ? "TCP"
                    : "amnezia".equals(actual) ? "AmneziaWG"
                    : "ikev2".equals(actual) ? "IKEv2" : "WireGuard UDP";
            badge = actualLabel;
        } else {
            badge = proto;
        }
        String flag = selectedFlag(p, mode);
        // Globe target: selected country while connecting; the
        // CONNECTED branch replaces it with the verified exit
        // country only (unknown exit = no hotspot, honest drift).
        String globeFlag = flag;
        ui.setAutoBadge(null);
        ui.setBadge(I18n.tr(badge));

        // Location selector only when a Proton/Windscribe profile
        // exists; without one, after connecting the card simply shows
        // the exit country (Iran for plain WARP).
        boolean canPick = hasProton() || hasWindscribe() || hasMozilla();
        ui.setCanPick(canPick);
        ui.setShowLocation(canPick || st == State.Status.CONNECTED);
        if (!canPick && st == State.Status.CONNECTED) {
            // Title becomes the actual exit country in the
            // CONNECTED branch; selection stays "فقط WARP".
            flag = "IR";
        }

        switch (st) {
            case CONNECTED: {
                ui.setStatus(2);
                String exit = State.exitInfo();
                String country = null, ip = null;
                if (exit != null && !exit.isEmpty()) {
                    String[] parts = exit.split("•");
                    if (parts.length >= 1) ip = parts[0].trim();
                    if (parts.length >= 2) country = parts[1].trim().toUpperCase(Locale.US);
                }
                // HA-26/HA-27: short state title; the country
                // lives in the location card (HA-29), never
                // truncated out of the title.
                ui.setStatusText(I18n.tr("متصل است"));
                ui.setPowerStateDesc(I18n.tr("متصل است"));
                ui.setHelperIsError(false);
                // HA-57: IP stays Latin digits, LTR-isolated.
                lastExitIp = ip == null ? "" : ip;
                globeFlag = "";
                if (country != null && country.length() == 2) {
                    flag = country;
                    globeFlag = country;
                    // HA-29: title = actual exit country (matches
                    // the flag); sub = the user's selection + route.
                    sub = title + " • " + sub;
                    title = countryFa(country);
                }
                // HA-23/HA-24: labelled duration set atomically,
                // not only when the ticker next fires.
                setHelper(connectedHelper(0));
                ui.setExitIp(lastExitIp);
                ui.setSessionText(formatSession(0));
                startTicker();
                break;
            }
            case CONNECTING:
                ui.setStatus(1);
                ui.setStatusText(I18n.tr("در حال اتصال…"));
                ui.setPowerStateDesc(I18n.tr("در حال اتصال…"));
                ui.setHelperIsError(false);
                lastExitIp = "";
                ui.setExitIp("");
                ui.setSessionText(formatSession(0));
                // HA-23: no stale helper from the previous state.
                setHelper(connectingHelper(0));
                startTicker();
                break;
            default: {
                handler.removeCallbacks(ticker);
                boolean error = msg != null && !msg.isEmpty() && !"قطع شد".equals(msg);
                ui.setStatus(error ? 3 : 0);
                ui.setStatusText(I18n.tr(error ? "اتصال برقرار نشد" : "قطع است"));
                ui.setPowerStateDesc(I18n.tr(error ? "اتصال برقرار نشد" : "قطع است"));
                // HA-07: human error + next action, never a raw
                // technical string truncated in the helper.
                setHelper(error ? displayError(msg)
                        : "برای اتصال بزن");
                ui.setHelperIsError(error);
                lastExitIp = "";
                ui.setExitIp("");
                ui.setSessionText("—");
                ui.setVolumeValue("—");
                ui.setAverageValue("—");
                ui.setVolumeDisplay("—");
                ui.setAverageDisplay("—");
                ui.setAverageDesc(I18n.tr("میانگین سرعت: بدون داده"));
                ui.setVolumeDesc(I18n.tr("حجم مصرفی: بدون داده"));
                lastRx = lastTx = -1;
                smoothRx = smoothTx = -1;
                break;
            }
        }
        // HA-32: one honest card description (current location +
        // selection/route + action only when actionable).
        String locDesc = "مکان فعلی: " + stripIso(title) + "، " + stripIso(sub)
                + (canPick
                        ? ". برای تغییر ضربه بزنید"
                        : "");
        ui.setLocationDesc(I18n.tr(locDesc));
        ui.setLocationTitle(I18n.tr(title));
        ui.setLocationSub(I18n.tr(sub));
        ui.setFlag(flag);
        ui.setGlobeFlag(globeFlag);
        ui.setPingText(measuredPing(p, mode, flag));
        push();
        tick();
    }

    private String selectedFlag(SharedPreferences p, String mode) {
        if ("mozilla".equals(mode)) {
            String cc = p.getString("mozilla_country", "");
            return cc == null || cc.length() != 2 ? ""
                    : cc.toUpperCase(Locale.US);
        }
        if ("windscribe".equals(mode)) {
            String cc = p.getString("windscribe_country", "");
            return cc == null || cc.length() != 2 ? ""
                    : cc.toUpperCase(Locale.US);
        }
        if ("proton".equals(mode)) {
            String cc = p.getString("proton_country", "");
            return cc == null || cc.length() != 2 ? ""
                    : cc.toUpperCase(Locale.US);
        }
        return "";
    }

    private void startTicker() {
        handler.removeCallbacks(ticker);
        handler.post(ticker);
    }

    /** Helper text + its semantic label always move together. */
    private void setHelper(String faText) {
        ui.setHelperText(I18n.tr(faText));
        ui.setHelperDesc(I18n.tr(stripIso(faText)));
    }

    private static String stripIso(String s) {
        return s == null ? "" : s.replace("\u2066", "").replace("\u2069", "");
    }

    /** HA-24/HA-57: labelled duration; exit IP in Latin digits. */
    private String connectedHelper(long secs) {
        String out = "مدت اتصال " + formatTime(secs);
        if (!lastExitIp.isEmpty()) out += " • " + Ui.iso(lastExitIp);
        return out;
    }

    /** HA-25: seconds under a minute, then the timer's mm:ss. */
    private String connectingHelper(long secs) {
        return "در حال پیدا کردن بهترین مسیر… " + (secs < 60
                ? Ui.faNum(secs) + " ثانیه" : formatTime(secs));
    }

    /**
     * HA-07: the helper shows a human message + next action.
     * A raw technical (non-Persian) message is kept in the log,
     * not truncated on screen.
     */
    private String displayError(String msg) {
        String out = msg == null ? "" : msg.trim();
        boolean human = false;
        for (int i = 0; i < out.length(); i++) {
            char c = out.charAt(i);
            if (c >= '\u0600' && c <= '\u06FF') { human = true; break; }
        }
        if (!human) {
            if (!out.equals(lastLoggedError)) {
                lastLoggedError = out;
                State.log("[home] raw error kept in log, not helper: " + out);
            }
            out = "اتصال برقرار نشد. دوباره تلاش کن یا پروتکل را عوض کن";
        }
        // Human messages that already carry a guidance clause
        // (after an em dash) keep it as the next action; plain
        // statements get the retry action appended. The generic
        // replacement above already contains its action.
        boolean actionKnown = !human || out.contains("—")
                || out.contains("\n");
        if (!actionKnown) {
            out += "\nبرای تلاش دوباره روی دکمه بزن";
        }
        return out;
    }

    /** HA-41: "دانلود: ۱۷ مگابایت بر ثانیه" as one sentence. */
    private String speedDesc(String labelFa, String formattedFa) {
        String v = stripIso(formattedFa).trim();
        String[] parts = v.split("\\s+", 2);
        String unit = parts.length > 1 ? parts[1] : "";
        String unitFa = "MB/s".equals(unit) ? "مگابایت بر ثانیه"
                : "KB/s".equals(unit) ? "کیلوبایت بر ثانیه"
                : "B/s".equals(unit) ? "بایت بر ثانیه" : unit;
        return I18n.tr(labelFa + ": " + parts[0]
                + (unitFa.isEmpty() ? "" : " " + unitFa));
    }

    private void tick() {
        State.Status st = State.status();
        if (st == State.Status.CONNECTED) {
            long since = State.connectedSince();
            long secs = since > 0 ? (System.currentTimeMillis() - since) / 1000 : 0;
            setHelper(connectedHelper(secs));
            ui.setSessionText(formatSession(secs));
            ui.setExitIp(lastExitIp);
            ui.setHelperIsError(false);
            sampleSpeed();
            push();
        } else if (st == State.Status.CONNECTING) {
            long since = State.connectingSince();
            long secs = since > 0 ? (System.currentTimeMillis() - since) / 1000 : 0;
            setHelper(connectingHelper(secs));
            ui.setSessionText(formatSession(secs));
            ui.setHelperIsError(false);
            push();
        }
    }

    private String formatTime(long secs) {
        long h = secs / 3600, m = (secs % 3600) / 60, s = secs % 60;
        String t = h > 0
                ? String.format(Locale.US, "%d:%02d:%02d", h, m, s)
                : String.format(Locale.US, "%02d:%02d", m, s);
        return Ui.faDigits(t);
    }

    /** Reference session clock HH:MM:SS, real elapsed seconds. */
    private String formatSession(long secs) {
        if (secs < 0) secs = 0;
        String t = String.format(Locale.US, "%02d:%02d:%02d",
                secs / 3600, (secs % 3600) / 60, secs % 60);
        return Ui.faDigits(t);
    }

    /**
     * Last MEASURED location-test ping for this provider/country
     * (Locations test, stored per provider). Never invented:
     * untested or tested-no-answer reads "—".
     */
    private String measuredPing(SharedPreferences p, String mode,
                                String flag) {
        try {
            String provider = "off".equals(mode) ? "warp" : mode;
            String key = "warp".equals(provider) ? "WARP" : flag;
            if (key == null || key.isEmpty()) return "—";
            JSONObject o = new JSONObject(p.getString(
                    "location_pings_" + provider, "{}"));
            String server = LocationsScreen
                    .selectedServerKey(p, provider);
            if (!server.isEmpty()) {
                long sms = o.optLong(LocationsScreen
                        .serverPingKey(key, server), -1);
                if (sms >= 0) return Ui.faNum(sms) + " ms";
            }
            long ms = o.optLong(key, -1);
            return ms >= 0 ? Ui.faNum(ms) + " ms" : "—";
        } catch (Throwable ignored) {
            return "—";
        }
    }

    /** Honest Mbps/Kbps display from real bytes/sec. */
    private String formatMbps(double bytesPerSec) {
        double mbps = Math.max(0, bytesPerSec) * 8.0 / 1000000.0;
        String v;
        if (mbps >= 100) v = String.format(Locale.US, "%.0f Mbps", mbps);
        else if (mbps >= 10) v = String.format(Locale.US, "%.1f Mbps", mbps);
        else if (mbps >= 1) v = String.format(Locale.US, "%.2f Mbps", mbps);
        else v = String.format(Locale.US, "%.0f Kbps", mbps * 1000.0);
        return Ui.faDigits(v);
    }

    /**
     * Session traffic baseline {rx, tx, baseAtMillis} for the
     * current verified connection, persisted so volume/average
     * survive activity recreation. A counter reset (rx/tx below
     * the baseline) rebases instead of showing negative volume.
     */
    private long[] sessionTrafficBase(long rx, long tx, boolean ikev2) {
        long since = State.connectedSince();
        SharedPreferences p = getSharedPreferences(
                AetherVpnService.PREFS, MODE_PRIVATE);
        String key = since + ":" + (ikev2 ? 1 : 0);
        String saved = p.getString("session_traffic_base", "");
        if (saved != null && saved.startsWith(key + ":")) {
            try {
                String[] parts = saved.split(":");
                long brx = Long.parseLong(parts[2]);
                long btx = Long.parseLong(parts[3]);
                long at = Long.parseLong(parts[4]);
                if (rx >= brx && tx >= btx) {
                    return new long[]{brx, btx, at};
                }
            } catch (Throwable ignored) {}
        }
        long at = since > 0 ? since : System.currentTimeMillis();
        p.edit().putString("session_traffic_base",
                key + ":" + rx + ":" + tx + ":" + at).apply();
        return new long[]{rx, tx, at};
    }

    /** Honest session volume from real counter deltas. */
    private String formatVolume(long bytes) {
        if (bytes < 0) bytes = 0;
        String v;
        if (bytes >= 1024L * 1024 * 1024) {
            double gb = bytes / (1024.0 * 1024 * 1024);
            v = String.format(Locale.US,
                    gb >= 100 ? "%.0f GB" : gb >= 10 ? "%.1f GB" : "%.2f GB", gb);
        } else if (bytes >= 1024 * 1024) {
            double mb = bytes / (1024.0 * 1024);
            v = String.format(Locale.US,
                    mb >= 100 ? "%.0f MB" : mb >= 10 ? "%.1f MB" : "%.2f MB", mb);
        } else if (bytes >= 1024) {
            v = String.format(Locale.US, "%.0f KB", bytes / 1024.0);
        } else {
            v = String.format(Locale.US, "%d B", bytes);
        }
        return Ui.faDigits(v);
    }

    /** "حجم مصرفی: ۱۲ مگابایت" as one sentence (HA-41 style). */
    private String volumeDesc(String formattedFa) {
        String v = stripIso(formattedFa).trim();
        String[] parts = v.split("\\s+", 2);
        String unit = parts.length > 1 ? parts[1] : "";
        String unitFa = "GB".equals(unit) ? "گیگابایت"
                : "MB".equals(unit) ? "مگابایت"
                : "KB".equals(unit) ? "کیلوبایت"
                : "B".equals(unit) ? "بایت" : unit;
        return I18n.tr("حجم مصرفی: " + parts[0]
                + (unitFa.isEmpty() ? "" : " " + unitFa));
    }

    /** Real throughput of this app's UID (core processes share it).
     *  Platform IKEv2 forwards other apps outside our UID, so
     *  total counters are the honest source in that mode. */
    private void sampleSpeed() {
        int uid = Process.myUid();
        boolean ikev2 = "ikev2".equals(State.wsProtocol());
        long rx = ikev2 ? TrafficStats.getTotalRxBytes()
                : TrafficStats.getUidRxBytes(uid);
        long tx = ikev2 ? TrafficStats.getTotalTxBytes()
                : TrafficStats.getUidTxBytes(uid);
        long now = System.currentTimeMillis();
        if (rx < 0 || tx < 0) {
            ui.setVolumeValue("—");
            ui.setAverageValue("—");
            ui.setVolumeDisplay("—");
            ui.setAverageDisplay("—");
            ui.setAverageDesc(I18n.tr("میانگین سرعت: بدون داده"));
            ui.setVolumeDesc(I18n.tr("حجم مصرفی: بدون داده"));
            return;
        }
        if (lastRx >= 0 && now > lastSampleAt) {
            double dt = (now - lastSampleAt) / 1000.0;
            // EMA smoothing: raw 500ms UID deltas jump wildly; the
            // cards should read like a speedometer, not a strobe.
            double instRx = Math.max(0, (rx - lastRx) / dt);
            double instTx = Math.max(0, (tx - lastTx) / dt);
            smoothRx = smoothRx < 0 ? instRx : smoothRx * 0.6 + instRx * 0.4;
            smoothTx = smoothTx < 0 ? instTx : smoothTx * 0.6 + instTx * 0.4;
            // v2.49 (Hojjat): bottom card is session average
            // speed + session data volume, both from the real
            // UID counters since the verified connect. The
            // baseline is persisted per connectedSince so an
            // activity recreate does not restart the volume.
            long[] base = sessionTrafficBase(rx, tx, ikev2);
            long volume = Math.max(0, rx - base[0])
                    + Math.max(0, tx - base[1]);
            long since = State.connectedSince();
            double elapsed = Math.max(1.0,
                    (now - (since > 0 ? since : base[2])) / 1000.0);
            double averageBps = volume / elapsed;
            String avg = formatSpeed(averageBps);
            String vol = formatVolume(volume);
            ui.setAverageValue(avg); // HA-35: no bidi isolate
            ui.setVolumeValue(vol);
            ui.setAverageDisplay(formatMbps(averageBps));
            ui.setVolumeDisplay(vol);
            // Chart trend = instant combined throughput; the
            // volume half has no chart at all.
            ui.setAverageBps((float) (smoothRx + smoothTx));
            ui.setSpeedSeq(ui.getSpeedSeq() + 1);
            ui.setAverageDesc(speedDesc("میانگین سرعت", avg));
            ui.setVolumeDesc(volumeDesc(vol));
        }
        lastRx = rx;
        lastTx = tx;
        lastSampleAt = now;
    }

    private String formatSpeed(double bytesPerSec) {
        if (bytesPerSec < 0) bytesPerSec = 0;
        String v;
        if (bytesPerSec >= 1024 * 1024) {
            // HA-34: fewer decimals as the number grows, so a
            // long speed still fits its half-width card.
            double mb = bytesPerSec / (1024 * 1024);
            v = String.format(Locale.US,
                    mb >= 100 ? "%.0f MB/s" : mb >= 10 ? "%.1f MB/s" : "%.2f MB/s",
                    mb);
        } else if (bytesPerSec >= 1024) {
            v = String.format(Locale.US, "%.0f KB/s", bytesPerSec / 1024);
        } else {
            v = String.format(Locale.US, "%.0f B/s", bytesPerSec);
        }
        return Ui.faDigits(v);
    }

    private void toggle() {
        if (State.status() != State.Status.DISCONNECTED) {
            AetherVpnService.stop(this);
            return;
        }
        boolean arm64 = false;
        for (String abi : Build.SUPPORTED_ABIS) if ("arm64-v8a".equals(abi)) arm64 = true;
        if (!arm64) {
            Ui.toast(this, "این نسخه فقط برای پردازندهٔ arm64 است", Toast.LENGTH_LONG);
            return;
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        }
        Intent consent = VpnService.prepare(this);
        if (consent != null) {
            startActivityForResult(consent, REQ_VPN);
        } else {
            LocationsScreen.cancelPingTest(this);
            AetherVpnService.start(this);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_VPN) {
            if (resultCode == RESULT_OK) {
                LocationsScreen.cancelPingTest(this);
            AetherVpnService.start(this);
            } else {
                State.setStatus(State.Status.DISCONNECTED, "اجازهٔ VPN داده نشد");
            }
        }
    }
}
