package ir.hojjat.aethervpn;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.VpnService;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import hev.htproxy.TProxyService;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileWriter;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * VPN service: TUN (VpnService) -> hev-socks5-tunnel -> local SOCKS5 served by
 * the embedded Aether core process (libaether.so executed from nativeLibraryDir).
 *
 * Our own package is excluded from the VPN (addDisallowedApplication) so the
 * Aether child process, which shares our UID, reaches the internet directly
 * instead of looping back into the tunnel.
 */
public class AetherVpnService extends VpnService {
    public static final String ACTION_START = "ir.hojjat.aethervpn.START";
    public static final String ACTION_STOP = "ir.hojjat.aethervpn.STOP";
    public static final String ACTION_RESTART = "ir.hojjat.aethervpn.RESTART";
    public static final String PREFS = "settings";
    static final int SOCKS_PORT = 1819;
    static final int PROTON_PORT = 1820;
    // Routing core (chain binary `route`): hev points here instead
    // of the exit while split destinations exist. Port owned by
    // CoreManager's registry like every other core port.
    static final int ROUTER_PORT = CoreManager.ROUTER_PORT;

    private static final int NOTIF_ID = 1;
    // v2.31: new channel id so existing installs leave the
    // IMPORTANCE_LOW "Silent" grouping behind; DEFAULT with
    // no sound/vibration keeps updates silent but promotable.
    private static final String CHANNEL = "vpn_live";

    // v2.29 opt-in live speed in the ongoing notification
    // (Settings toggle, default OFF). While connected a 1s
    // loop samples the same UID TrafficStats counters the
    // Home speed card uses; it only re-posts the notification
    // when the toggle is on, restores the normal connected
    // notification once when toggled off, and dies with the
    // service (onDestroy) or on disconnect.
    static final String PREF_NOTIF_SPEED = "notif_speed";
    private final android.os.Handler speedHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private boolean speedLoopRunning;
    private boolean speedShown;
    private String connectedNotifText = "";
    private long lastNotifRx = -1, lastNotifTx = -1, lastNotifAt;
    private double smoothNotifRx = -1, smoothNotifTx = -1;
    // v2.30: pill shows ONE speed + ONE arrow (dominant
    // direction, hysteresis in NotifPill); re-post only when
    // the pill text (or location) actually changes.
    private final NotifPill notifPill = new NotifPill();
    private String lastPillKey = "";
    private String flagCacheCc = "";
    private android.graphics.Bitmap flagCacheBmp;
    private final Runnable speedTick = new Runnable() {
        @Override public void run() {
            if (State.status() != State.Status.CONNECTED) {
                speedLoopRunning = false;
                speedShown = false;
                lastNotifRx = lastNotifTx = -1;
                smoothNotifRx = smoothNotifTx = -1;
                notifPill.reset();
                lastPillKey = "";
                return;
            }
            boolean on = getSharedPreferences(PREFS, MODE_PRIVATE)
                    .getBoolean(PREF_NOTIF_SPEED, false);
            if (on) {
                updateSpeedNotification();
                speedShown = true;
            } else if (speedShown) {
                speedShown = false;
                lastNotifRx = lastNotifTx = -1;
                smoothNotifRx = smoothNotifTx = -1;
                notifPill.reset();
                lastPillKey = "";
                startForegroundCompat(
                        buildNotification(connectedNotifText));
            }
            speedHandler.postDelayed(this, 1000);
        }
    };

    private void startSpeedLoop() {
        if (speedLoopRunning) return;
        speedLoopRunning = true;
        speedHandler.postDelayed(speedTick, 1000);
    }

    private void updateSpeedNotification() {
        int uid = android.os.Process.myUid();
        // Platform IKEv2 forwards other apps outside our UID;
        // total counters are the honest speed source there.
        boolean ikev2 = "ikev2".equals(State.wsProtocol());
        long rx = ikev2 ? android.net.TrafficStats.getTotalRxBytes()
                : android.net.TrafficStats.getUidRxBytes(uid);
        long tx = ikev2 ? android.net.TrafficStats.getTotalTxBytes()
                : android.net.TrafficStats.getUidTxBytes(uid);
        long now = System.currentTimeMillis();
        if (rx < 0 || tx < 0) return;
        if (lastNotifRx >= 0 && now > lastNotifAt) {
            double dt = (now - lastNotifAt) / 1000.0;
            double instRx = Math.max(0, (rx - lastNotifRx) / dt);
            double instTx = Math.max(0, (tx - lastNotifTx) / dt);
            // Same EMA as the Home speed card.
            smoothNotifRx = smoothNotifRx < 0 ? instRx
                    : smoothNotifRx * 0.6 + instRx * 0.4;
            smoothNotifTx = smoothNotifTx < 0 ? instTx
                    : smoothNotifTx * 0.6 + instTx * 0.4;
            boolean downDir = notifPill.update(
                    smoothNotifRx, smoothNotifTx);
            String pill = (downDir ? "\u2193" : "\u2191")
                    + formatNotifSpeed(downDir
                            ? smoothNotifRx : smoothNotifTx);
            String key = pill + "|" + locationLabel() + "|" + sessionTimerText(State.connectedSince());
            if (!key.equals(lastPillKey)) {
                lastPillKey = key;
                startForegroundCompat(buildSpeedNotification(pill));
            }
        }
        lastNotifRx = rx;
        lastNotifTx = tx;
        lastNotifAt = now;
    }

    /** Same B/s, KB/s, MB/s formatting as the Home card. */
    private static String formatNotifSpeed(double bytesPerSec) {
        if (bytesPerSec < 0) bytesPerSec = 0;
        String v;
        if (bytesPerSec >= 1024 * 1024) {
            double mb = bytesPerSec / (1024 * 1024);
            v = String.format(java.util.Locale.US,
                    mb >= 100 ? "%.0f MB/s"
                            : mb >= 10 ? "%.1f MB/s" : "%.2f MB/s", mb);
        } else if (bytesPerSec >= 1024) {
            v = String.format(java.util.Locale.US,
                    "%.0f KB/s", bytesPerSec / 1024);
        } else {
            v = String.format(java.util.Locale.US,
                    "%.0f B/s", bytesPerSec);
        }
        return Ui.faDigits(v);
    }

    private final Object lock = new Object();
    private ParcelFileDescriptor tun;
    private Process aether;
    // SOCKS5 port of the winning Aether core: 1819 normally, or a race
    // lane port (1831+) when a pinned-endpoint lane wins (v1.27).
    private volatile int aetherPort = SOCKS_PORT;
    private volatile boolean currentProtonDirect = false;
    private final java.util.List<Process> raceLanes =
            new java.util.ArrayList<Process>();
    private final java.util.List<Integer> racePorts =
            new java.util.ArrayList<Integer>();
    private Process protonChain;
    private Process router; // split-tunnel routing core, when needed
    private boolean hevRunning;
    private volatile boolean socksReady;
    private volatile boolean chainReady; // exit-chain SOCKS5 listening (1820)
    private volatile boolean chainAuthorized; // proton local-agent authorized + chain self-verified
    private volatile long lastChainProgressAt; // last [proton]/[windscribe] log line; gate waits on progress, not a blind clock
    // True while a disconnect teardown is still releasing the TUN
    // interface; a new connect waits for it instead of racing
    // establish() against a half-released interface.
    private static volatile boolean tearingDown;
    private volatile int generation; // bumped on every stop/start to cancel stale workers
    // v2.33: exactly one connect attempt runs at a time. Alireza's
    // v2.32 log had a second attempt (profile fetch + standalone
    // WARP) start mid-IKEv2 while the platform profile owned the
    // VPN slot; the second WARP died Network-unreachable and Auto
    // never fell through to Amnezia. Generation alone does not
    // serialize: a superseded attempt only notices at its next
    // check, and the IKEv2 wait had none. connect() now holds
    // this lock for the whole attempt; a queued stale generation
    // returns at once when it finally acquires it.
    private static final Object CONNECT_LOCK = new Object();
    private volatile int coreEpoch; // bumped when we intentionally restart the core (MASQUE fallback)
    private volatile long warpRttMs = -1; // last measured WARP endpoint RTT from the core log
    private volatile String warpEndpoint = "";
    private volatile String lastProtocol = "wireguard";
    private volatile String lastProtocolChoice = "auto";
    private static volatile int lastVerifyPort = SOCKS_PORT;
    private volatile int recoveryAttempts;
    private volatile boolean excludeWsLastGoodOnce; // health recovery: do not retry the host that just failed
    private volatile int excludeWsGen = -1; // H-04/M-46: flag bound to one recovery generation
    private volatile String lastExitMode = "off"; // snapshot at verified connect
    // H-03: resource ownership by generation; cleanup never touches newer.
    private int tunGen = -1, aetherGen = -1, chainGen = -1, hevGen = -1, raceGen = -1, routerGen = -1;
    // H-04: exactly one recovery claim wins; only it counts attempts.
    private final java.util.concurrent.atomic.AtomicBoolean recovering =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile int recoveryGen = -1;
    // M-46: full connect-config snapshot at verified connect.
    private volatile java.util.Map<String, String> lastSnapshot;
    private volatile long lastAgentDropAt; // proton agent = control channel only
    // Dead-tunnel confirmation dedup: speed-meter, WG-dead log lines
    // and health can all fire together; one confirm trace at a time,
    // at most one per cooldown window.
    private final java.util.concurrent.atomic.AtomicBoolean deadConfirmRunning =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile long lastDeadConfirmAt;
    private volatile long lastRecoveryAt;
    private volatile long connectedSinceAt; // verified-connect time, for recovery budget
    // No RTT-threshold rescan: a cached WARP endpoint that validates
    // is used immediately, however slow it measures. On Hojjat's
    // network 400-1000ms is normal; the old >900ms rule fired at
    // 908ms and burned 49s on a balanced rescan before Proton even
    // started (v1.21 log). Speed is pass/fail.

    /**
     * The one provider switch: "off" (plain Aether/WARP), "proton"
     * (WARP -> Proton guest chain), "windscribe" or "mozilla"
     * (both fully separate direct paths, no Aether/WARP at all). Migrates the old
     * proton_enabled + exit_provider pair, which leaked: Windscribe
     * login set exit_provider=windscribe and the Proton guest button
     * never set it back, so "Proton" silently started Windscribe.
     */
    /** Local SOCKS5 of the live exit (1820 chain, 1819 WARP). */
    static int liveSocksPort() { return lastVerifyPort; }

    static String exitMode(SharedPreferences p) {
        String mode = p.getString("exit_mode", null);
        if ("off".equals(mode) || "proton".equals(mode) || "windscribe".equals(mode)
                || "mozilla".equals(mode)) {
            return mode;
        }
        if (!p.getBoolean("proton_enabled", false)) return "off";
        return "windscribe".equals(p.getString("exit_provider", "proton"))
                ? "windscribe" : "proton";
    }

    static void setExitMode(SharedPreferences p, String mode) {
        p.edit().putString("exit_mode", mode)
                .putBoolean("proton_enabled", !"off".equals(mode))
                .putString("exit_provider", "windscribe".equals(mode) ? "windscribe"
                        : "mozilla".equals(mode) ? "mozilla" : "proton")
                .apply();
    }

    /** Proton path: "warp" (default, WARP first then Proton) or
     *  "direct" (straight to Proton, no Aether/WARP started). */
    static boolean protonDirect(SharedPreferences p) {
        return "direct".equals(p.getString("proton_path", "warp"));
    }

    /** Windscribe protocol: "auto" (IKEv2 first, then AmneziaWG,
     *  TCP proxy last), "ikev2" (Android platform IKEv2 only),
     *  "amnezia" (AmneziaWG anti-censorship, TCP proxy fallback)
     *  or "tcp" (proxy only). Plain WireGuard UDP was removed by
     *  Alireza's decision (2026-12-28); a stored "wireguard"
     *  choice migrates to its replacement, IKEv2. WARP's own
     *  WireGuard and manually imported WG configs are untouched. */
    static String windscribeProtocol(SharedPreferences p) {
        String v = p.getString("windscribe_protocol", "auto");
        // v2.19: a TCP value saved before explicit-choice marking
        // existed is stale, not proof the user wants TCP-only now.
        // Migrate it to Auto; only a fresh Settings tap (which sets
        // windscribe_protocol_explicit_v219) may start at TCP.
        if ("tcp".equals(v)
                && !p.getBoolean("windscribe_protocol_explicit_v219", false)) {
            p.edit().putString("windscribe_protocol", "auto").apply();
            return "auto";
        }
        if ("wireguard".equals(v)) {
            p.edit().putString("windscribe_protocol", "ikev2").apply();
            return "ikev2";
        }
        if ("ikev2".equals(v) || "amnezia".equals(v)
                || "tcp".equals(v)) return v;
        return "auto";
    }

    /** Amnezia profile auto-pick toggle (default ON): ON = one
     *  connect tap tests profiles, picks the best, connects;
     *  OFF = the manually selected profile below is used. */
    static boolean windscribeAmneziaAutoPick(SharedPreferences p) {
        return p.getBoolean("windscribe_amnezia_autopick", true);
    }

    /** Last auto-picked / manually chosen preset letter a-j. */
    static String windscribeAmneziaPresetHint(SharedPreferences p) {
        String v = p.getString("windscribe_amnezia_preset", "a");
        if (v != null && v.length() == 1
                && v.charAt(0) >= 'a' && v.charAt(0) <= 'j') return v;
        return "a";
    }

    /** What the chain core receives: "auto" or a manual letter. */
    static String windscribeAmneziaPreset(SharedPreferences p) {
        return windscribeAmneziaAutoPick(p) ? "auto"
                : windscribeAmneziaPresetHint(p);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        State.init(this);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL, "LIGVAN VPN",
                    NotificationManager.IMPORTANCE_DEFAULT);
            ch.setSound(null, null);
            ch.enableVibration(false);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopVpn("قطع شد");
            return START_NOT_STICKY;
        }
        if (ACTION_RESTART.equals(action)) {
            // v2.45: location/provider changed while connected —
            // full teardown, then a fresh connect with the new
            // prefs. connect() serializes behind tearingDown.
            State.log("[app] restart requested (location changed)");
            stopVpn("در حال تغییر مکان…");
            startVpn();
            return START_STICKY;
        }
        if (ACTION_START.equals(action)) {
            startVpn();
            return START_STICKY;
        }
        // M-01: sticky restart with null intent = process was killed;
        // the tunnel is gone, so say so honestly and stop instead of
        // lingering as an empty service over a stale CONNECTED.
        tearingDown = true;
        synchronized (lock) { generation++; }
        recovering.set(false);
        State.setExitInfo("");
        State.setStatus(State.Status.DISCONNECTED, "");
        stopForeground(true);
        stopSelf();
        return START_NOT_STICKY;
    }

    @Override
    public void onRevoke() {
        stopVpn("دسترسی VPN لغو شد");
        super.onRevoke();
    }

    @Override
    public void onDestroy() {
        speedHandler.removeCallbacks(speedTick);
        speedLoopRunning = false;
        synchronized (lock) { generation++; }
        recovering.set(false);
        cleanupLocked(false, Integer.MAX_VALUE);
        if (State.status() != State.Status.DISCONNECTED) {
            State.setStatus(State.Status.DISCONNECTED, "");
            State.setExitInfo("");
        }
        super.onDestroy();
    }

    // ------------------------------------------------------------------ start

    private void startVpn() {
        WindscribeHelper.cancelAmneziaScan();
        final int gen;
        synchronized (lock) {
            if (State.status() != State.Status.DISCONNECTED) {
                // M-01: startForegroundService obliges startForeground
                // even on the double-start guard path.
                startForegroundCompat(buildNotification(
                        State.message().isEmpty() ? "متصل" : State.message()));
                return;
            }
            gen = ++generation;
        }
        // M-46: a manual start never inherits recovery one-shot flags.
        excludeWsLastGoodOnce = false;
        excludeWsGen = -1;
        recovering.set(false);
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (!p.getBoolean("protocol_auto_default_v132", false)) {
            // v1.32: normal state is Auto; a specific protocol is an
            // explicit user choice from settings from now on.
            p.edit().putString("protocol", "auto")
                    .putBoolean("protocol_auto_default_v132", true).apply();
        }
        final String protocol = p.getString("protocol", "auto");
        State.setProtocol(protocol);
        State.setExitInfo("");
        State.setStatus(State.Status.CONNECTING, "در حال اتصال…");
        startForegroundCompat(buildNotification("در حال اتصال…"));

            new Thread(new Runnable() {
            @Override public void run() { connect(gen, protocol, null); }
        }, "vpn-connect").start();
    }

    private void connect(int gen, String requestedProtocol) {
        connect(gen, requestedProtocol, null);
    }

    private void connect(int gen, String requestedProtocol, String forcedExitMode) {
        connect(gen, requestedProtocol, forcedExitMode, null);
    }

    /** M-46: snapshot (recovery) wins over live prefs for the keys it
     *  carries, without rewriting the user's prefs. */
    private static String snapPref(java.util.Map<String, String> snap,
                                   SharedPreferences p, String key, String def) {
        if (snap != null && snap.containsKey(key)) return snap.get(key);
        return p.getString(key, def);
    }

    private void connect(int gen, String requestedProtocol, String forcedExitMode,
                         java.util.Map<String, String> snap) {
        synchronized (CONNECT_LOCK) {
            if (gen != generation) {
                State.log("[app] connect gen=" + gen
                        + " superseded before start; discarded");
                return;
            }
            connectLocked(gen, requestedProtocol, forcedExitMode, snap);
        }
    }

    private void connectLocked(int gen, String requestedProtocol,
                               String forcedExitMode,
                               java.util.Map<String, String> snapIn) {
        String protocol = requestedProtocol;
        // Work on a copy: the Auto fallback rewrites the attempt
        // snapshot (ikev2 -> amnezia), and mutating the recovery
        // snapshot in place would corrupt what verified.
        java.util.Map<String, String> snap = snapIn == null ? null
                : new java.util.HashMap<String, String>(snapIn);
        try {
            SharedPreferences earlyPrefs = getSharedPreferences(PREFS, MODE_PRIVATE);
            // Recovery passes the exit mode snapshot from the verified
            // connection: re-reading prefs here is how a Proton drop
            // silently came back as plain WARP (exit mode=off in the
            // v1.34 log) when the setting had been touched meanwhile.
            String exitMode = forcedExitMode != null ? forcedExitMode
                    : exitMode(earlyPrefs);
            boolean protonOn = "proton".equals(exitMode);
            boolean wsMode = "windscribe".equals(exitMode);
            boolean mozMode = "mozilla".equals(exitMode);
            boolean protonDirect = protonOn
                    && "direct".equals(snapPref(snap, earlyPrefs, "proton_path", "warp"));
            // Windscribe alone and Proton-direct start no Aether/WARP.
            currentProtonDirect = protonDirect;
            boolean noAether = wsMode || mozMode || protonDirect;
            boolean chainOn = protonOn || wsMode || mozMode;
            State.log("[app] exit mode=" + exitMode + (wsMode || mozMode
                    ? " (separate direct path: no aether/warp/proton)"
                    : protonDirect
                    ? " (proton direct: no aether/warp)"
                    : protonOn ? " (proton via warp)" : ""));
            // Windscribe protocol order is frozen for this attempt
            // (WindscribeProtocolPlan): recovery snapshot wins over
            // live prefs, so a verified AmneziaWG connection
            // recovers as AmneziaWG instead of looping back into
            // IKEv2 because prefs still say Auto. Auto itself is a
            // monotonic cursor in this same serialized attempt:
            // IKEv2 -> AmneziaWG -> TCP, each stage once.
            final String wsSetting = wsMode
                    ? WindscribeProtocolPlan.effectiveSetting(
                            snap == null ? null
                                    : snap.get("windscribe_protocol"),
                            windscribeProtocol(earlyPrefs))
                    : WindscribeProtocolPlan.AUTO;
            boolean ikeAttempted = false;
            if (wsMode) {
                State.log("[app] windscribe plan setting=" + wsSetting
                        + " stages=" + WindscribeProtocolPlan.stages(wsSetting)
                        + " gen=" + gen);
            }
            // Routing (split tunnel): resolved once for this attempt
            // — recovery snapshot wins over live prefs (M-46) — and
            // the same config drives the TUN builder, the router
            // process and the verified-connect snapshot below, so
            // the three can never disagree mid-connect.
            final Routing.Config routing =
                    Routing.fromSnapshot(snap, earlyPrefs);
            State.log("[app] routing mode=" + routing.mode
                    + " iran=" + (routing.iran ? 1 : 0)
                    + " lan=" + (routing.lan ? 1 : 0)
                    + " apps=" + routing.apps.size()
                    + " sites=" + routing.sites.size()
                    + " router=" + (routing.routerNeeded()
                            ? "127.0.0.1:" + ROUTER_PORT : "off"));
            if (Routing.MODE_ONLY.equals(routing.mode)
                    && !routing.apps.isEmpty()
                    && installedApps(routing.effectiveApps()).isEmpty()) {
                // Every chosen app was uninstalled since it was
                // picked. An empty allowlist would silently capture
                // ALL apps (Android semantics) — the exact opposite
                // of "only these" — so fail honestly instead.
                throw new Exception("هیچ‌کدام از برنامه‌های انتخاب‌شده نصب نیستند — از تنظیمات مسیریابی دوباره انتخاب کن");
            }
            if (wsMode) {
                String switched = WindscribeStore.ensureUsableProfile(this);
                if (switched != null) {
                    State.log("[app] windscribe profile auto-switched to " + switched);
                }
                WindscribeStore.Profile activeWs = WindscribeStore.activeProfile(this);
                if (activeWs != null && activeWs.exhausted()
                        && WindscribeStore.entries(this).isEmpty()) {
                    throw new Exception("حجم همه پروفایل‌های Windscribe تمام شده — "
                            + "یک حساب دیگر در تنظیمات اضافه کن");
                }
            }
            if (protonOn && ProtonHelper.guestSetupRunning()) {
                throw new Exception("ساخت حساب مهمان پروتون در حال انجام است — صبر کن و دوباره بزن");
            }
            if (protonOn && ProtonHelper.accountMode(this)
                    && !ProtonHelper.accountExists(this)) {
                throw new Exception("حساب پروتون اضافه نشده — از حساب‌های VPN وارد شو");
            }
            if (mozMode) {
                String mozSwitched = MozillaHelper.ensureUsableAccount(this);
                if (mozSwitched != null) {
                    State.log("[app] mozilla account auto-switched "
                            + "(previous quota exhausted)");
                }
                if (!MozillaHelper.signedIn(this)) {
                    throw new Exception("به موزیلا وارد نشده‌ای — از تنظیمات وارد شو");
                }
            }
            if (wsMode && WindscribeStore.session(this).isEmpty()
                    && WindscribeStore.entries(this).isEmpty()) {
                throw new Exception("به Windscribe وارد نشده‌ای — از تنظیمات وارد شو");
            }
            warpRttMs = -1;
            aetherPort = SOCKS_PORT;
            warpEndpoint = "";
            chainReady = false;
            chainAuthorized = false;
            lastChainProgressAt = System.currentTimeMillis();
            // Clean slate before every connect, provider switches
            // included: previous TUN/hev/processes fully torn down and
            // ports proven free, so a stale interface can never make
            // establish() die with "Cannot set address".
            // Serialize with a disconnect teardown still in flight:
            // establish() racing a half-released interface is exactly
            // the "Cannot set address" seen when switching providers
            // right after disconnecting (off -> proton failed, while
            // windscribe minutes later worked).
            long tdDeadline = System.currentTimeMillis() + 15000;
            while (tearingDown && System.currentTimeMillis() < tdDeadline) {
                Thread.sleep(150);
                if (gen != generation) return;
            }
            cleanupLocked(true, gen);
            CoreManager.stopStandaloneAndWait("before main connect");
            synchronized (CoreManager.LOCK) {
                CoreManager.ensurePortFreeLocked(SOCKS_PORT, "main");
                CoreManager.ensurePortFreeLocked(PROTON_PORT, "chain");
                if (routing.routerNeeded()) {
                    CoreManager.ensurePortFreeLocked(ROUTER_PORT, "router");
                }
            }
            if (gen != generation) return;
            // Windscribe IKEv2 (platform profile) owns the system
            // VPN slot, so it runs INSTEAD of our TUN/hev/chain
            // path, never beside it — hence here, after the
            // previous tunnel is fully torn down. Auto tries
            // IKEv2 first; on failure it falls through to
            // AmneziaWG -> TCP below (chain protocol forced to
            // "amnezia" so the removed plain WireGuard UDP never
            // comes back through Auto or the chain's own auto).
            boolean wsIkev2First = wsMode
                    && !WindscribeStore.session(this).isEmpty()
                    && WindscribeProtocolPlan.ikev2First(wsSetting);
            if (wsIkev2First) {
                ikeAttempted = true;
                boolean explicitIkev2 =
                        WindscribeProtocolPlan.explicitIkev2(wsSetting);
                State.setStatus(State.Status.CONNECTING,
                        "در حال اتصال IKEv2 به Windscribe…");
                State.setWsProtocol("ikev2");
                final int ikeAttemptGen = gen;
                WindscribeIkev2.Result ike = WindscribeIkev2.connect(this,
                        snapPref(snap, earlyPrefs, "windscribe_country", ""),
                        snapPref(snap, earlyPrefs, "windscribe_server", ""),
                        new WindscribeIkev2.AbortCheck() {
                            @Override public boolean aborted() {
                                return ikeAttemptGen != generation;
                            }
                        });
                if (gen != generation) { WindscribeIkev2.stop(this); return; }
                if (ike.connected) {
                    // Traffic already verified inside connect()
                    // (trace exit in the chosen country).
                    State.setExitInfo(ike.exitInfo);
                    // Verified-connect snapshot, same contract as
                    // the chain path: recovery resumes THIS exit
                    // and setting, never live prefs.
                    lastExitMode = exitMode;
                    lastProtocol = protocol;
                    lastProtocolChoice = requestedProtocol;
                    {
                        java.util.Map<String, String> m =
                                new java.util.HashMap<String, String>();
                        String[] keys = {"exit_mode", "protocol",
                                "windscribe_country", "windscribe_server",
                                "windscribe_amnezia_preset",
                                "mozilla_country", "mozilla_server"};
                        for (String k : keys) {
                            String v = snapPref(snap, earlyPrefs, k, null);
                            if (v != null) m.put(k, v);
                        }
                        m.put("exit_mode", exitMode);
                        m.put("protocol", protocol);
                        m.put("windscribe_protocol", wsSetting);
                        m.put("windscribe_protocol_explicit_v219",
                                earlyPrefs.getBoolean(
                                        "windscribe_protocol_explicit_v219",
                                        false) ? "1" : "0");
                        routing.putSnapshot(m);
                        lastSnapshot = m;
                    }
                    recovering.set(false);
                    recoveryGen = -1;
                    connectedSinceAt = System.currentTimeMillis();
                    if (connectedSinceAt - lastRecoveryAt > 300_000) {
                        recoveryAttempts = 0;
                    }
                    State.heartbeat();
                    connectedNotifText = "متصل — Windscribe (IKEv2)";
                    State.setStatus(State.Status.CONNECTED, connectedNotifText);
                    startForegroundCompat(buildNotification(connectedNotifText));
                    startSpeedLoop();
                    final int ikeGen = gen;
                    new Thread(new Runnable() {
                        @Override public void run() {
                            int traceFails = 0;
                            while (ikeGen == generation
                                    && State.status() == State.Status.CONNECTED
                                    && "ikev2".equals(State.wsProtocol())) {
                                try { Thread.sleep(15000); }
                                catch (InterruptedException e) { return; }
                                if (ikeGen != generation
                                        || State.status() != State.Status.CONNECTED) {
                                    return;
                                }
                                if (!WindscribeIkev2.transportUp(
                                        AetherVpnService.this)) {
                                    State.log("[app] ikev2 platform VPN dropped");
                                    stopVpn("اتصال IKEv2 قطع شد");
                                    return;
                                }
                                // Data-plane proof, not just SA-up:
                                // two failed traces = honest drop.
                                if (WindscribeIkev2.fetchTrace(6000) == null) {
                                    if (++traceFails >= 2) {
                                        State.log("[app] ikev2 trace failed twice; dropping");
                                        stopVpn("اتصال IKEv2 قطع شد");
                                        return;
                                    }
                                } else {
                                    traceFails = 0;
                                }
                            }
                        }
                    }, "ikev2-watch").start();
                    State.log("[app] windscribe ikev2 connected country="
                            + ike.country + " host=" + ike.hostname);
                    return;
                }
                String nextStage = WindscribeProtocolPlan
                        .afterIkev2Failure(wsSetting, ike.aborted);
                State.log("[app] windscribe ikev2 failed: " + ike.error
                        + (nextStage == null
                                ? "; attempt ends (explicit/aborted)"
                                : "; auto cursor advances to " + nextStage
                                        + " in same attempt gen=" + gen));
                if (nextStage == null) {
                    throw new Exception(ike.error);
                }
                // Keep the user's Auto choice in prefs; hand the
                // fallback to the chain branch via the attempt
                // snapshot. Consent-needed also lands here in
                // Auto: the dialog was launched for next time and
                // AmneziaWG needs no platform-profile consent.
                if (snap == null) snap = new java.util.HashMap<String, String>();
                snap.put("windscribe_protocol", nextStage);
            }
            // 1) TUN first (leak-safe: traffic is captured before the core is up).
            // MTU 1280 in EVERY mode. 1280 is the IPv6 minimum MTU
            // (RFC 8200); the builder carries an IPv6 address
            // (fd00::1), so a smaller MTU makes establish() throw
            // "Cannot set address" deterministically. That was the
            // Proton bug: proton-via-WARP used 1160 (v1.11 speed
            // tweak) while off/windscribe used 1280 and worked —
            // proven by the v1.20 log where the builder params were
            // identical except mtu. Fragmentation headroom for the
            // nested Proton tunnel belongs to the chain core's inner
            // MTU/MSS clamp (1120/1080), not the TUN.
            if (ikeAttempted) {
                // connect() already waited for observable slot
                // release; this is the cheap belt-and-braces check
                // immediately before our own TUN establish, so a
                // slow platform teardown can never silently eat
                // the AmneziaWG fallback.
                WindscribeIkev2.stopAndWait(this, 8000);
                if (gen != generation) return;
            }
            int tunMtu = 1280;
            ParcelFileDescriptor fd = null;
            String establishError = null;
            // establish() throws "Cannot set address" while the previous
            // VPN interface (same 198.18.0.1/fd00::1) is still being
            // released after a failed connect or provider switch. The
            // old code retried on the same Builder with a cleanup that
            // had nothing left to clean, so all 4 retries failed the
            // same way. Now: full teardown that waits for hev to stop
            // and the old interface to disappear, a fresh Builder per
            // attempt, and growing backoff.
            String tunAddr = "198.18.0.1";
            String tunAddr6 = "fd00::1";
            String mapDns = "198.18.0.2";
            for (int attempt = 0; attempt < 5 && fd == null; attempt++) {
                // Wait for any previous interface to really disappear
                // first (the old wait was skipped once our fd reference
                // was nulled, so retries raced a still-owned address).
                waitTunGone(3000);
                try {
                    State.log("[app] TUN builder mtu=" + tunMtu + " addr=" + tunAddr
                            + "/24 addr6=" + tunAddr6 + "/120 dns=" + mapDns);
                    fd = buildTunBuilder(tunMtu, tunAddr, tunAddr6, mapDns,
                            routing).establish();
                } catch (Throwable t) {
                    establishError = t.getMessage();
                    State.log("[app] TUN establish failed (" + establishError
                            + "), retry " + (attempt + 1) + "/5");
                    cleanupLocked(true, gen);
                    if (ikeAttempted) {
                        WindscribeIkev2.stopAndWait(this, 4000);
                    }
                    if (attempt >= 1 && "198.18.0.1".equals(tunAddr)) {
                        // The old interface is stuck owning 198.18.0.1
                        // (hev dup fd / slow Android release). A fresh
                        // subnet establishes immediately instead of
                        // failing the whole connect.
                        // v1.19 changed only IPv4 here and kept
                        // fd00::1, so the fallback died with the same
                        // "Cannot set address" on the still-owned
                        // IPv6 address. Change every address.
                        tunAddr = "198.18.1.1";
                        tunAddr6 = "fd00::101";
                        mapDns = "198.18.1.2";
                        State.log("[app] TUN address fallback -> " + tunAddr
                                + " (previous interface still held)");
                    }
                    Thread.sleep(800L * (attempt + 1));
                    if (gen != generation) return;
                }
            }
            if (fd == null) {
                if (VpnService.prepare(this) != null) {
                    throw new Exception("اجازه VPN داده نشده — یک بار از داخل اپ اجازه بده");
                }
                throw new Exception("اینترفیس VPN قبلی هنوز آزاد نشده ("
                        + establishError + ") — چند ثانیه صبر کن و دوباره بزن");
            }
            State.log("[app] TUN established (mtu=" + tunMtu + ", addr=" + tunAddr + ", addr6=" + tunAddr6 + ", mapdns=" + mapDns + ")");
            // IPv6 is captured (::/0, never leaks) and translated:
            // mapdns AAAA answers live in 64:ff9b::/96 and the
            // router/chain dial the embedded IPv4 on the IPv4 exit;
            // bare IPv6 fails fast so apps fall back to IPv4.
            State.log("[app] ipv6 captured ::/0, NAT64 64:ff9b::/96 -> embedded IPv4, bare IPv6 fail-fast");
            synchronized (lock) {
                if (gen != generation) { closeQuietly(fd); return; }
                tun = fd; tunGen = gen;
            }

            // 2) Bridge TUN -> SOCKS5 only AFTER traffic is verified
            // (step 6 below). The TUN is already up, so traffic is
            // captured and held by the kernel (no leak, TCP SYNs simply
            // retransmit). Starting hev immediately pointed every app
            // connection at a still-dead SOCKS5 port while WARP+Proton
            // were probing: those connections failed/timed out (hev
            // connect-timeout 5s) and apps backed off 20-30s before
            // retrying, so Proton showed «متصل» long before real
            // traffic flowed (Hojjat, v1.24). Holding packets in the
            // TUN until the chain is proven makes the first real
            // connection succeed at once.
            State.log("[app] TUN holding traffic until exit verified");

            // 3) Start the Aether core, following a small attempt plan.
            // Only the core's tunnel-validated log line counts as ready —
            // it binds the SOCKS5 port before scanning, so a probe lies.
            //
            // Fresh install / clear-data (v1.26): the default used to be
            // MASQUE, which has never found a gateway on Hamrah Aval, so
            // a cleared app burned ~70s on two MASQUE attempts; and a
            // fresh WireGuard turbo scan (285 candidates, 30s) found no
            // endpoint even though cached endpoints reconnect in 2s,
            // after which the core silently cycled 4 noize profiles x
            // 30s scans. Now: default is WireGuard, proven endpoints
            // are seeded into the core's last-connection cache so the
            // quick-reconnect path tries them first, MASQUE falls back
            // to WireGuard after one short attempt, and a failed turbo
            // scan escalates to balanced then thorough (more candidates
            // and waves) with the elapsed time shown honestly.
            long connectStart = System.currentTimeMillis();
            if (!noAether) {
                seedWireGuardEndpoints();
                // v2.32: bound the ring the core verifies serially
                // (6s per dead endpoint) and drop endpoints already
                // proven dead, so a dead cache reaches the fresh
                // scan in ~12s worst case, not ~24s+ (Alireza
                // v2.31 log: 4 dead cached endpoints in sequence).
                pruneWarpCache();
            }
            // v1.29: match what actually worked in Oblivion's log
            // on this network (2026-12-23): ONE core, --scan balanced
            // --noize balanced --validate-secs 10 --quick-reconnect,
            // patient ~180s wait. Its balanced scan found first
            // candidates at ~29s (RTTs up to 5.3s), first pick failed
            // validation twice, rescan connected at ~123s. Our v1.28
            // turbo/firewall + 6 parallel lanes + validate 3 + 18/27s
            // caps killed exactly that path; the lane UDP burst likely
            // throttles DPI/carrier. Patience beats parallelism:
            // single core, balanced+balanced, validate 10, cached
            // endpoint first (fast path in seconds when alive), then
            // the core's own scan/rescan/reconnect loop runs up to
            // ~150s before Gool/MASQUE fallback. No lane race.
            // Each entry: protocol, variant, timeout ms, noize, label.
            // «پیدا کردن سریع‌ترین مسیر» (settings, one-shot): skip the
            // cached endpoint once and let a balanced scan collect
            // candidates and pick the fastest; the winner is cached by
            // the core, so normal reconnects stay seconds-fast. If the
            // scan finds nothing, fall back to the cached endpoint.
            SharedPreferences prefsNow = getSharedPreferences(PREFS, MODE_PRIVATE);
            boolean fastestRoute = prefsNow.getBoolean("fastest_route_once", false);
            if (fastestRoute) {
                prefsNow.edit().remove("fastest_route_once").apply();
                State.log("[app] fastest-route scan requested (one-shot, balanced, no quick-reconnect)");
            }
            // Protocol choice (v1.32): "auto" (default) tries
            // WireGuard -> Gool -> MASQUE. A specific protocol chosen
            // by the user is tried ALONE; on failure we tell the user
            // to change it instead of silently falling back.
            boolean autoProtocol = protocol == null || "auto".equals(protocol);
            List<Object[]> plan = new ArrayList<Object[]>();
            if (!autoProtocol && "masque".equals(protocol)) {
                plan.add(new Object[]{"masque", 0, 45_000L, "gfw", "تلاش با MASQUE\u2026"});
            } else if (!autoProtocol && "gool".equals(protocol)) {
                plan.add(new Object[]{"gool", 0, 60_000L, "balanced", "تلاش با Gool\u2026"});
            } else if (!autoProtocol) { // wireguard only
                plan.add(new Object[]{"wireguard", 0, 150_000L, "balanced", "در حال پیدا کردن بهترین مسیر\u2026"});
            } else {
                plan.add(new Object[]{"wireguard", 0, 150_000L, "balanced", "در حال پیدا کردن بهترین مسیر\u2026"});
                plan.add(new Object[]{"gool", 0, 30_000L, "balanced", "تلاش با Gool\u2026"});
                plan.add(new Object[]{"masque", 0, 25_000L, "gfw", "تلاش با MASQUE\u2026"});
            }
            if (fastestRoute && !noAether
                    && (autoProtocol || "wireguard".equals(protocol))) {
                plan.add(0, new Object[]{"wireguard", 1, 120_000L, "balanced",
                        "در حال پیدا کردن سریع‌ترین مسیر…"});
                plan.add(1, new Object[]{"wireguard", 0, 60_000L, "balanced",
                        "در حال پیدا کردن بهترین مسیر…"});
            }
            long aetherDeadline = connectStart + (fastestRoute ? 300_000L : 215_000L);
            // Cached endpoint / turbo first, always. No RTT rescan:
            // a validated cached endpoint is used as-is (see above).
            boolean freshSpeedScan = fastestRoute;
            Process proc = null;
            String activeProtocol = autoProtocol ? "wireguard" : protocol;
            for (int attempt = 0; !noAether && attempt < plan.size(); attempt++) {
                String attemptProtocol = (String) plan.get(attempt)[0];
                int variant = (Integer) plan.get(attempt)[1];
                long attemptMs = Math.min((Long) plan.get(attempt)[2],
                        Math.max(5_000L, aetherDeadline - System.currentTimeMillis()));
                String attemptNoize = (String) plan.get(attempt)[3];
                String stageLabel = (String) plan.get(attempt)[4];
                State.setStatus(State.Status.CONNECTING, stageLabel);
                State.log("[app] scan stage " + (attempt + 1) + "/" + plan.size()
                        + " protocol=" + attemptProtocol + " variant=" + variant
                        + " noize=" + attemptNoize + " cap=" + (attemptMs / 1000) + "s");
                if (!attemptProtocol.equals(activeProtocol)) {
                    State.log("[app] falling back from " + activeProtocol
                            + " to " + attemptProtocol);
                    activeProtocol = attemptProtocol;
                    State.setProtocol(activeProtocol);
                    State.setStatus(State.Status.CONNECTING,
                            "با " + protocolLabel(attemptProtocol) + " وصل می‌شم…");
                }
                List<String> cmd = buildCommand(attemptProtocol, variant, freshSpeedScan, attemptNoize);
                State.log("[app] " + join(cmd));
                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.directory(getFilesDir());
                pb.redirectErrorStream(true);
                Map<String, String> env = pb.environment();
                env.put("HOME", getFilesDir().getAbsolutePath());
                env.put("TMPDIR", getCacheDir().getAbsolutePath());
                // Never let the core silently cycle noize profiles
                // (firewall->balanced->aggressive->light, a full 30s
                // scan each) when a scan finds nothing. Our attempt
                // plan escalates the scan itself, visibly.
                env.put("AETHER_WG_NO_PROFILE_RETRY", "1");
                // v2.24: Aether's smoltcp TX buffer is 1/4 of RX by
                // design (512K vs 2M on the high tier), capping
                // single-flow upload at TX/RTT on WARP and under
                // Proton. Raise TX to match RX via the core's own
                // env override; RX keeps its tier default.
                env.put("AETHER_NETSTACK_TCP_TX", "2097152");
                synchronized (CoreManager.LOCK) {
                    if (!CoreManager.ensurePortFreeLocked(SOCKS_PORT, "main")) {
                        throw new Exception("پورت داخلی " + SOCKS_PORT
                                + " آزاد نشد — اپ را ببند و دوباره باز کن");
                    }
                    socksReady = false;
                    State.log("[app] starting main core on port " + SOCKS_PORT);
                    proc = pb.start();
                    CoreManager.noteOwnStart(SOCKS_PORT);
                }
                synchronized (lock) {
                    if (gen != generation) { CoreManager.killAndWait(proc, "main", aetherPort); return; }
                    aether = proc; aetherGen = gen;
                    socksReady = false;
                }
                startLogReader(proc, gen);
                startDeathMonitor(proc, gen, "Aether");
                // v1.27 scan race (WireGuard variant 0): the core's own
                // turbo scan tries at most ~72 of its 285 candidates
                // (concurrency 12 x 30s / 5s per probe, one rotated
                // port per IP out of 53), so it can miss every working
                // endpoint. In parallel, race pinned lanes on proven
                // endpoint:port pairs (--wg-peer): each validates
                // handshake+data-plane in ~1-3s if alive. First lane
                // (or the main core) to serve SOCKS5 wins; losers die.
                final java.util.List<Object[]> lanes =
                        new java.util.ArrayList<Object[]>();
                final boolean[] lanesActive = new boolean[]{true};
                // v1.29: lane race disabled (dormant) — parallel UDP
                // burst throttled everything; single patient core.

                long deadline = System.currentTimeMillis() + attemptMs;
                long lastShown = -1;
                while (System.currentTimeMillis() < deadline) {
                    if (gen != generation) return; // user stopped meanwhile
                    if (!isAlive(proc) && lanes.isEmpty()) break;
                    if (socksReady) break;
                    Object[] winner = null;
                    for (Object[] lane : lanes) {
                        if ((Boolean) lane[3]) { winner = lane; break; }
                    }
                    if (winner != null) {
                        Process wproc = (Process) winner[0];
                        int wport = (Integer) winner[1];
                        String wpeer = (String) winner[2];
                        State.log("[app] scan race winner " + (wpeer == null ? "scan-core" : wpeer)
                                + " on port " + wport + " after "
                                + ((System.currentTimeMillis() - connectStart) / 1000)
                                + "s");
                        synchronized (lock) {
                            coreEpoch++; // main death monitor stands down
                            aether = wproc; aetherGen = gen;
                            aetherPort = wport;
                        }
                        proc = wproc;
                        socksReady = true;
                        if (wpeer != null) {
                            warpEndpoint = wpeer;
                            rememberEndpoint(wpeer);
                        }
                        startDeathMonitor(wproc, gen, "Aether");
                        break;
                    }
                    long elapsed = (System.currentTimeMillis() - connectStart) / 1000;
                    if (elapsed >= 5 && elapsed / 5 != lastShown) {
                        lastShown = elapsed / 5;
                        State.setStatus(State.Status.CONNECTING,
                                stageLabel + " (" + elapsed + " ثانیه)");
                    }
                    // 150ms poll: the old 400ms added up to 400ms
                    // of pure latency after the core was already up.
                    Thread.sleep(150);
                }
                // Kill race losers (and the main core if a lane won).
                lanesActive[0] = false;
                for (Object[] lane : lanes) {
                    Process lp = (Process) lane[0];
                    if (lp != proc) {
                        synchronized (lock) { raceLanes.remove(lp); }
                        lp.destroy();
                    }
                }
                synchronized (lock) { raceLanes.clear(); racePorts.clear(); }
                if (socksReady) break;
                if (attempt + 1 < plan.size()) {
                    State.log("[app] attempt " + (attempt + 1) + " ("
                            + attemptProtocol + ") did not connect, next attempt");
                    synchronized (lock) { coreEpoch++; aether = null; aetherGen = -1; }
                    CoreManager.killAndWait(proc, "main", SOCKS_PORT);
                    if (gen != generation) return;
                }
            }
            protocol = activeProtocol;
            if (!noAether && !socksReady) throw new Exception(autoProtocol
                    ? "سروری پیدا نشد — شبکه را عوض کن و دوباره بزن"
                    : "با " + protocolLabel(protocol) + " وصل نشد — پروتکل را از تنظیمات عوض کن");
            if (gen != generation) return;
            if (warpRttMs >= 0) {
                State.log("[app] warp endpoint " + warpEndpoint + " RTT=" + warpRttMs
                        + "ms (cached endpoint validated, using it as-is)");
            }
            State.log("[app] " + (mozMode ? "mozilla direct path, starting exit"
                    : wsMode ? "windscribe direct path, starting exit"
                    : protonDirect ? "proton direct path, starting exit"
                    : "tunnel up after "
                    + ((System.currentTimeMillis() - connectStart) / 1000)
                    + "s, verifying traffic"));

            // 4b) Second-exit chain: Proton or Windscribe WireGuard
            // through the WARP SOCKS5, chosen in settings.
            int verifyPort = aetherPort;
            if (chainOn) {
                SharedPreferences pp = getSharedPreferences(PREFS, MODE_PRIVATE);
                boolean windscribe = wsMode; // strict: never the other provider
                boolean mozilla = mozMode;
                List<String> pcmd = new ArrayList<String>();
                pcmd.add(new File(getApplicationInfo().nativeLibraryDir, "libproton.so").getAbsolutePath());
                String chainLabel;
                String wsStdin = null;
                if (mozilla) {
                    String mozCountry = snapPref(snap, pp, "mozilla_country", "");
                    State.setStatus(State.Status.CONNECTING,
                            "در حال اتصال به موزیلا…");
                    pcmd.add("mozilla-connect");
                    // Pass + access token travel on stdin only.
                    // Fetching them here (platform HTTPS, direct)
                    // keeps Go's TLS away from FxA's Fastly 406.
                    wsStdin = MozillaHelper.connectInput(this,
                            mozCountry == null ? "" : mozCountry,
                            snapPref(snap, pp, "mozilla_server", ""));
                    chainLabel = "mozilla firefox vpn (direct)";
                } else if (windscribe && !WindscribeStore.session(this).isEmpty()) {
                    String wsCountry = snapPref(snap, pp, "windscribe_country", "");
                    // Cursor stage for this attempt: after an IKEv2
                    // failure the snapshot says amnezia; otherwise
                    // the frozen setting decides. Never re-read
                    // live prefs here — that is how a fallback or
                    // recovery could restart the order.
                    String wsCursor = snapPref(snap, pp,
                            "windscribe_protocol", wsSetting);
                    boolean wsExplicit = pp.getBoolean(
                            "windscribe_protocol_explicit_v219", false)
                            || (snap != null && "1".equals(snap.get(
                                    "windscribe_protocol_explicit_v219")));
                    String wsProto = WindscribeProtocolPlan
                            .chainProtocol(wsCursor);
                    State.log("[app] windscribe setting=" + wsSetting
                            + " cursor=" + wsCursor
                            + " chain=" + wsProto
                            + " explicit=" + wsExplicit
                            + " reason=" + (WindscribeProtocolPlan.AUTO
                                            .equals(wsSetting)
                                    ? "auto order IKEv2 -> AmneziaWG handshake+data -> TCP only after documented failure"
                                    : "explicit/snapshot setting")
                            + " gen=" + gen);
                    State.setStatus(State.Status.CONNECTING, "در حال اتصال به Windscribe…");
                    State.setWsProtocol(wsProto);
                    pcmd.add("ws-connect");
                    try {
                        org.json.JSONObject in = new org.json.JSONObject();
                        in.put("session", WindscribeStore.session(this));
                        in.put("country", wsCountry == null ? "" : wsCountry);
                        in.put("server", snapPref(snap, pp, "windscribe_server", ""));
                        in.put("protocol", wsProto);
                        in.put("amnezia_preset", snapPref(snap, pp, "windscribe_amnezia_preset_effective", windscribeAmneziaPreset(pp)));
                        in.put("amnezia_preset_hint",
                                snapPref(snap, pp, "windscribe_amnezia_preset", windscribeAmneziaPresetHint(pp)));
                        // WG private key + device id travel on stdin
                        // only, never argv/log. Empty key = core
                        // generates one and hands it back on a tagged
                        // line the log reader stores encrypted.
                        in.put("wg_private_key", WindscribeStore.wgPrivateKey(this));
                        in.put("device_id", WindscribeStore.deviceId(this));
                        in.put("cache_file", WindscribeStore.cacheFile(this)
                                .getAbsolutePath());
                        WindscribeStore.Profile wsPr =
                                WindscribeStore.activeProfile(this);
                        in.put("profile_id", wsPr == null ? "" : wsPr.id);
                        if (excludeWsLastGoodOnce && excludeWsGen == gen) {
                            in.put("exclude_last_good", true);
                            excludeWsLastGoodOnce = false;
                            excludeWsGen = -1;
                        }
                        wsStdin = in.toString();
                    } catch (Throwable t) {
                        throw new Exception("نشست Windscribe خوانده نشد — دوباره وارد شو");
                    }
                    chainLabel = "windscribe account (" + wsProto + ", direct)";
                } else if (windscribe) {
                    if (WindscribeStore.entries(this).isEmpty()) {
                        throw new Exception("به Windscribe وارد نشده‌ای — از تنظیمات وارد شو");
                    }
                    String wsCountry = snapPref(snap, pp, "windscribe_country", "");
                    State.setStatus(State.Status.CONNECTING, "در حال اتصال به Windscribe…");
                    pcmd.add("windscribe-connect");
                    pcmd.add("--config-dir");
                    pcmd.add(WindscribeStore.writeConfigDir(this).getAbsolutePath());
                    pcmd.add("--country");
                    pcmd.add(wsCountry == null || wsCountry.isEmpty() ? "auto" : wsCountry);
                    State.setWsProtocol("wireguard");
                    chainLabel = "windscribe config (wireguard udp, direct)";
                } else {
                    boolean account = "account".equals(
                            snapPref(snap, pp, "proton_mode", "guest"))
                            && ProtonHelper.accountExists(this);
                    boolean manual = !account
                            && "manual".equals(snapPref(snap, pp, "proton_mode", "guest"))
                            && ProtonHelper.protonConfig(this).contains("PrivateKey")
                            && !ProtonHelper.guestExists(this);
                    State.setStatus(State.Status.CONNECTING, manual
                            ? "در حال اتصال به پروتون…"
                            : "در حال آماده‌سازی پروتون…");
                    if (manual) {
                        File pcfg = new File(getFilesDir(), "proton.conf");
                        // 0600 before secret content (H-02); deleted
                        // again in cleanupLocked after consumption.
                        pcfg.createNewFile();
                        pcfg.setReadable(false, false);
                        pcfg.setReadable(true, true);
                        pcfg.setWritable(false, false);
                        pcfg.setWritable(true, true);
                        java.io.FileWriter fw = new java.io.FileWriter(pcfg);
                        fw.write(ProtonHelper.protonConfig(this));
                        fw.close();
                        pcmd.add("--config"); pcmd.add(pcfg.getAbsolutePath());
                    } else {
                        pcmd.add("connect");
                        pcmd.add("--guest");
                        if (account) pcmd.add("--account");
                        pcmd.add("--server");
                        String protonCountry = snapPref(snap, pp, "proton_country", "");
                        String protonServer = snapPref(snap, pp, "proton_server", "auto");
                        boolean pinned = protonServer != null && !protonServer.isEmpty()
                                && !"auto".equals(protonServer)
                                && !protonServer.startsWith("country:");
                        pcmd.add(pinned ? protonServer
                                : protonCountry != null && !protonCountry.isEmpty()
                                ? "country:" + protonCountry : protonServer);
                        pcmd.add("--state-dir");
                        pcmd.add((account ? ProtonHelper.accountDir(this)
                                : ProtonHelper.stateDir(this)).getAbsolutePath());
                        pcmd.add("--device-json");
                        pcmd.add(ProtonHelper.deviceJson(this));
                    }
                    chainLabel = (manual ? "proton manual config"
                            : account ? "proton account" : "proton guest")
                            + (protonDirect ? " (direct)" : " (via warp)");
                }
                // Windscribe and Proton-direct: direct, no Aether/WARP
                // in the path. Proton via WARP: through its SOCKS5.
                pcmd.add("--upstream");
                pcmd.add(noAether ? "direct" : "127.0.0.1:" + aetherPort);
                pcmd.add("--listen"); pcmd.add("127.0.0.1:" + PROTON_PORT);
                State.log("[app] starting exit chain (" + chainLabel
                        + ") on port " + PROTON_PORT);
                ProcessBuilder ppb = new ProcessBuilder(pcmd);
                ppb.directory(getFilesDir());
                ppb.redirectErrorStream(true);
                Map<String, String> penv = ppb.environment();
                penv.put("HOME", getFilesDir().getAbsolutePath());
                penv.put("TMPDIR", getCacheDir().getAbsolutePath());
                Process pproc;
                synchronized (CoreManager.LOCK) {
                    if (!CoreManager.ensurePortFreeLocked(PROTON_PORT, "chain")) {
                        throw new Exception("پورت داخلی " + PROTON_PORT
                                + " آزاد نشد — اپ را ببند و دوباره باز کن");
                    }
                    pproc = ppb.start();
                    CoreManager.noteOwnStart(PROTON_PORT);
                }
                synchronized (lock) {
                    if (gen != generation) { CoreManager.killAndWait(pproc, "chain", PROTON_PORT); return; }
                    protonChain = pproc; chainGen = gen;
                }
                // M-05: reader first, then stdin (large Mozilla JSON
                // + chatty stdout must not deadlock both pipes);
                // stdin always closed.
                startLogReader(pproc, gen);
                startDeathMonitor(pproc, gen, "exit chain");
                try {
                    java.io.OutputStream stdin = pproc.getOutputStream();
                    if (wsStdin != null) {
                        // Session travels on stdin only, never argv/log.
                        stdin.write(wsStdin.getBytes("UTF-8"));
                    }
                    stdin.close();
                } catch (Throwable ignored) {}
                verifyPort = PROTON_PORT;
            }

            // 4c) Routing core: the chain binary's `route` SOCKS5 in
            // front of the proven exit. Spawned now (exit port is
            // known) so it loads its lists while traffic verifies;
            // hev points at it instead of the exit, and it decides
            // per destination. Verification below still runs against
            // the exit port itself, unchanged — the router must not
            // be able to fake a working exit, and health checks keep
            // measuring the exit, not the split.
            if (routing.routerNeeded()) {
                startRouter(gen, routing, verifyPort);
                if (gen != generation) return;
            }

            // 5) Do not claim "connected" until real traffic passes: fetch
            // Cloudflare trace through the core SOCKS5 (data-plane check).
            String exit = null;
            long verifyDeadline = System.currentTimeMillis() + (chainOn ? 240_000 : 45_000);
            int verifyAttempt = 0;
            long readyWaitStart = 0;
            long authWaitStart = 0;
            long gateLogAt = 0;
            long verifyPhaseDeadline = 0;
            boolean gateBypassed = false;
            // Stage timings (ms since connect start) so a slow
            // connect log shows WHICH stage ate the seconds —
            // chain probing, chain self-check, or our own verify —
            // instead of one opaque ~13s total.
            long verifyStageStart = System.currentTimeMillis();
            boolean readyLogged = false;
            boolean authorizedLogged = false;
            while (System.currentTimeMillis() < verifyDeadline) {
                if (gen != generation) return;
                if (!noAether && !isAlive(proc)) throw new Exception("هستهٔ Aether متوقف شد — لاگ را ببین");
                if (chainOn) {
                    Process pc;
                    synchronized (lock) { pc = protonChain; }
                    if (pc != null && !isAlive(pc)) {
                        throw new Exception("زنجیره خروج متوقف شد — لاگ را ببین (خط‌های [proton] یا [windscribe] یا [mozilla])");
                    }
                }
                if (routing.routerNeeded()) {
                    Process rp;
                    synchronized (lock) { rp = router; }
                    if (rp != null && !isAlive(rp)) {
                        throw new Exception("هستهٔ مسیریابی متوقف شد — لاگ را ببین");
                    }
                }
                if (chainOn && !chainReady) {
                    // Chain still probing/selecting its server; a
                    // traffic check now would only log a false failure.
                    if (readyWaitStart == 0) {
                        readyWaitStart = System.currentTimeMillis();
                        State.log("[app] stage=waiting-chain-ready t="
                                + (readyWaitStart - connectStart) + "ms");
                    } else if (System.currentTimeMillis() - gateLogAt > 10_000) {
                        gateLogAt = System.currentTimeMillis();
                        State.log("[app] stage=waiting-chain-ready elapsed="
                                + ((gateLogAt - readyWaitStart) / 1000) + "s");
                    }
                    // 200ms poll: 1000ms added up to a second of
                    // dead time after the chain was already ready.
                    Thread.sleep(200);
                    continue;
                }
                if (chainOn && chainReady && !readyLogged) {
                    readyLogged = true;
                    State.log("[app] stage=chain-ready t="
                            + (System.currentTimeMillis() - connectStart)
                            + "ms ready_wait="
                            + (readyWaitStart == 0 ? 0
                                    : System.currentTimeMillis() - readyWaitStart)
                            + "ms");
                }
                boolean wgFamily = protonOn || (wsMode
                        && ("wireguard".equals(State.wsProtocol())
                        || "amnezia".equals(State.wsProtocol())));
                if (wgFamily && !chainAuthorized && !gateBypassed) {
                    // Wait for chain authorization + the chain core's
                    // own traffic self-check (it falls through to the
                    // next candidate server itself if one fails).
                    // Bounded by PROGRESS, not a blind clock: the
                    // Proton agent can take >40s on a slow network
                    // (v1.38 log: agent tls ok at ~18s, still
                    // self-checking when the old shared 40s gate —
                    // started back in waiting-chain-ready — gave up
                    // on a connection that was advancing). Separate
                    // timer for this stage; bypass to direct verify
                    // only after 45s with no chain log progress at
                    // all (and at least 60s in this stage for Proton,
                    // 40s for Windscribe), so a progressing connect
                    // is never killed, yet a truly stuck one still
                    // verifies directly instead of hanging.
                    long now = System.currentTimeMillis();
                    if (authWaitStart == 0) {
                        authWaitStart = now;
                        State.log("[app] stage=waiting-chain-authorized t="
                                + (now - connectStart) + "ms");
                    } else if (now - gateLogAt > 10_000) {
                        gateLogAt = now;
                        State.log("[app] stage=waiting-chain-authorized elapsed="
                                + ((now - authWaitStart) / 1000) + "s");
                    }
                    long minWait = protonOn ? 60_000 : 40_000;
                    if (now - authWaitStart > minWait
                            && now - lastChainProgressAt > 45_000) {
                        gateBypassed = true;
                        State.log("[app] stage=chain-authorized timeout; "
                                + "verifying traffic directly");
                    } else {
                        Thread.sleep(200);
                        continue;
                    }
                }
                if (wgFamily && chainAuthorized && !authorizedLogged) {
                    authorizedLogged = true;
                    State.log("[app] stage=chain-authorized t="
                            + (System.currentTimeMillis() - connectStart)
                            + "ms auth_wait="
                            + (authWaitStart == 0 ? 0
                                    : System.currentTimeMillis() - authWaitStart)
                            + "ms");
                }
                if (verifyPhaseDeadline == 0) {
                    verifyPhaseDeadline = System.currentTimeMillis() + 45_000;
                    State.log("[app] stage=verify-traffic t="
                            + (System.currentTimeMillis() - connectStart) + "ms");
                } else if (System.currentTimeMillis() > verifyPhaseDeadline) {
                    break; // honest failure below, no minute-long hang
                }
                verifyAttempt++;
                // First attempt gets a shorter budget: two raced
                // connections that both hang 7s teach us nothing a
                // 4.5s hang does not, and the retry (fresh SOCKS
                // connections, warm DNS cache) is what usually
                // lands. Later attempts keep the full 7s for a
                // genuinely slow-but-alive tunnel. Either real
                // reply still proves traffic — nothing is claimed
                // on a timeout or a handshake alone.
                int attemptTimeoutMs = verifyAttempt == 1 ? 4500 : 7000;
                long attemptStart = System.currentTimeMillis();
                State.log("[app] verify traffic via socks5 127.0.0.1:" + verifyPort
                        + " attempt=" + verifyAttempt
                        + " timeout=" + attemptTimeoutMs + "ms t="
                        + (attemptStart - connectStart) + "ms");
                exit = SocksTrace.fetchRace(verifyPort, attemptTimeoutMs);
                long attemptMs = System.currentTimeMillis() - attemptStart;
                if (exit != null) {
                    State.log("[app] verify attempt=" + verifyAttempt
                            + " ok in " + attemptMs + "ms via "
                            + SocksTrace.lastRaceInfo);
                    break;
                }
                // Patient retries with backoff over ~30s+: the nested
                // tunnel can need a few seconds after authorization
                // before data flows. Never tear down on first failure.
                long backoff = Math.min(2000L, 300L * verifyAttempt);
                State.log("[app] traffic check failed in " + attemptMs
                        + "ms (" + SocksTrace.lastError
                        + "), retrying in " + backoff + "ms");
                Thread.sleep(backoff);
            }
            if (exit == null) throw new Exception(!noAether
                    ? "تونل بالا آمد ولی ترافیک رد نمی‌شود — Fragment را در تنظیمات پیشرفته امتحان کن"
                    : "با " + protocolLabel(protocol) + " ترافیک رد نشد — پروتکل را از تنظیمات عوض کن");
            if (gen != generation) return;
            State.log("[app] traffic verified: " + exit
                    + " total=" + (System.currentTimeMillis() - connectStart)
                    + "ms verify_stage="
                    + (System.currentTimeMillis() - verifyStageStart)
                    + "ms attempts=" + verifyAttempt);
            // 6) Data plane: start the TUN bridge now that the exit
            // SOCKS5 is proven. Held packets flow immediately; only
            // then may the UI say «متصل».
            {
                ParcelFileDescriptor tunFd;
                synchronized (lock) { tunFd = tun; }
                if (tunFd == null) throw new Exception("پل TUN شروع نشد");
                // hev must never point at a router that is not
                // listening yet: held packets would fail against a
                // dead port exactly like the v1.24 early-hev bug.
                // The router had the whole verify phase to come up;
                // this wait is only the tail of that.
                if (routing.routerNeeded()) {
                    long routerDeadline =
                            System.currentTimeMillis() + 15_000;
                    while (!CoreManager.portOpen(ROUTER_PORT)) {
                        if (gen != generation) return;
                        Process rp;
                        synchronized (lock) { rp = router; }
                        if (rp == null || !isAlive(rp)) {
                            throw new Exception("هستهٔ مسیریابی متوقف شد — لاگ را ببین");
                        }
                        if (System.currentTimeMillis() > routerDeadline) {
                            throw new Exception("هستهٔ مسیریابی بالا نیامد — لاگ را ببین");
                        }
                        Thread.sleep(100);
                    }
                    State.log("[app] router listening on 127.0.0.1:"
                            + ROUTER_PORT + " -> exit 127.0.0.1:"
                            + verifyPort);
                }
                File cfg = writeHevConfig(routing.routerNeeded()
                                ? ROUTER_PORT
                                : chainOn ? PROTON_PORT : aetherPort,
                        tunMtu, tunAddr, tunAddr6, mapDns);
                boolean ok = TProxyService.TProxyStartService(
                        cfg.getAbsolutePath(), tunFd.getFd());
                if (!ok) throw new Exception("پل TUN شروع نشد");
                synchronized (lock) {
                    if (gen != generation) {
                        try { TProxyService.TProxyStopService(); } catch (Throwable ignored) {}
                        return;
                    }
                    hevRunning = true; hevGen = gen;
                }
                State.log("[app] TUN bridge started, data plane ready after "
                        + ((System.currentTimeMillis() - connectStart) / 1000) + "s");
            }
            State.setExitInfo(exit);
            lastProtocol = protocol;
                    lastProtocolChoice = requestedProtocol;
            lastVerifyPort = verifyPort;
            lastExitMode = exitMode;
            // M-46 snapshot of the exact config that just verified.
            {
                SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
                java.util.Map<String, String> m =
                        new java.util.HashMap<String, String>();
                String[] keys = {"exit_mode", "protocol", "proton_path",
                        "proton_mode", "proton_country", "proton_server",
                        "windscribe_country", "windscribe_server", "windscribe_protocol",
                        "windscribe_amnezia_preset", "mozilla_country", "mozilla_server"};
                for (String k : keys) {
                    String v = snapPref(snap, sp, k, null);
                    if (v != null) m.put(k, v);
                }
                m.put("windscribe_protocol_explicit_v219",
                        sp.getBoolean("windscribe_protocol_explicit_v219", false)
                                ? "1" : "0");
                m.put("exit_mode", exitMode);
                m.put("protocol", protocol);
                m.put("windscribe_amnezia_preset_effective",
                        snapPref(snap, sp, "windscribe_amnezia_preset_effective",
                                windscribeAmneziaPreset(sp)));
                // The split that just verified, from the config this
                // attempt actually applied (not live prefs).
                routing.putSnapshot(m);
                lastSnapshot = m;
            }
            recovering.set(false);
            recoveryGen = -1;
            State.heartbeat();
            // Only a connection that stayed up a while earns a fresh
            // recovery budget; resetting on every brief reconnect let
            // a flapping tunnel recover forever.
            connectedSinceAt = System.currentTimeMillis();
            if (connectedSinceAt - lastRecoveryAt > 300_000) {
                recoveryAttempts = 0;
            }
            State.setStatus(State.Status.CONNECTED, "متصل");
            // v2.15: if the plain-IP echo won the verify race, the
            // exit info has no country and the globe cannot show
            // the destination/arc. Enrich it from trace in the
            // background through the SAME exit port (never the
            // Aether port on direct paths); data plane is already
            // up, so this never delays connecting.
            if (!SocksTrace.exitHasCountry(exit)) {
                fetchExitInfo(gen, verifyPort);
            }
            if (!chainOn) {
                // WARP-only has no chain core to log [speed]; measure
                // steady throughput through the Aether SOCKS5 so all
                // paths are comparable — delayed 25s, user data first
                // (same rule as every chain exit).
                final int genAtConnect = gen;
                final int portAtConnect = aetherPort;
                new Thread(new Runnable() {
                    @Override public void run() {
                        try { Thread.sleep(25_000); }
                        catch (InterruptedException e) { return; }
                        if (genAtConnect == generation
                                && State.status() == State.Status.CONNECTED) {
                            SocksTrace.measureSpeedAsync(portAtConnect, "warp");
                        }
                    }
                }, "warp-speed-delayed").start();
            }
            startHealthMonitor(gen);
            connectedNotifText = "متصل — "
                    + (mozMode ? "Mozilla"
                    : wsMode ? "Windscribe (" + ("tcp".equals(State.wsProtocol())
                            ? "TCP" : "ikev2".equals(State.wsProtocol())
                            ? "IKEv2" : "amnezia".equals(State.wsProtocol())
                            ? "AmneziaWG" : "WireGuard UDP") + ")"
                    : protonDirect ? "Proton (مستقیم)"
                    : protonOn ? "Proton" : protocolLabel(protocol));
            startForegroundCompat(buildNotification(connectedNotifText));
            startSpeedLoop();
        } catch (Throwable t) {
            if (gen != generation) return; // a stop already handled cleanup/status
            State.log("[app] خطا: " + t.getMessage());
            cleanupLocked(true, gen);
            // M-46: a failed recovery connect spends the remaining
            // budget with backoff instead of disconnecting at once.
            if (gen == recoveryGen && recoveryAttempts < 5) {
                recovering.set(false);
                State.setRecovering("در حال بازیابی اتصال…");
                final long backoffMs = Math.min(30_000L,
                        3_000L * Math.max(1, recoveryAttempts));
                State.log("[health " + clock() + "] recovery connect failed; "
                        + "retrying from budget in " + (backoffMs / 1000) + "s");
                new Thread(new Runnable() {
                    @Override public void run() {
                        try { Thread.sleep(backoffMs); }
                        catch (InterruptedException e) { return; }
                        if (gen == generation
                                && State.status() == State.Status.CONNECTING) {
                            recover(gen, "recovery connect failed");
                        }
                    }
                }, "vpn-recover-retry").start();
                return;
            }
            recovering.set(false);
            recoveryGen = -1;
            synchronized (lock) { generation++; }
            State.setExitInfo("");
            State.setStatus(State.Status.DISCONNECTED, t.getMessage() == null ? "خطا" : t.getMessage());
            stopForeground(true);
            stopSelf();
        }
    }

    /**
     * Seed the Aether core's last-connection cache with WireGuard
     * endpoints proven on Hojjat's Hamrah Aval network, so a fresh
     * install / clear-data first connect takes the quick-reconnect
     * path (verify known endpoints, ~2s) instead of a blind turbo
     * scan that found nothing in 30s. The core reads
     * aether-lastconn.toml (sibling of aether.toml): peer/profile/
     * carrier/recent, tries peer then recent in order, and rewrites
     * the ring itself after every successful connect — so an existing
     * cache is never touched here, and seeds only matter until the
     * first real connect replaces them with live endpoints.
     */

    /**
     * Race lanes (v1.27): parallel pinned-endpoint cores. Proven
     * endpoint:port pairs from Hojjat's logs first, then anchor IPs of
     * the WARP ranges on proven ports. Each lane is a full core on its
     * own SOCKS5 port; forced peers never write the lastconn cache.
     * Lanes start only once the identity file exists, so concurrent
     * cores never race first-time provisioning of aether.toml.
     */
    // L-20: dormant race lanes quarantined behind an explicit test
    // flag. Parallel UDP burst throttled the carrier (v1.29); never
    // enable without a full lifecycle + phone proof.
    private static final boolean RACE_LANES_TEST_FLAG = false;

    private void startRaceLanes(final int gen,
            final java.util.List<Object[]> lanes,
            final boolean[] lanesActive, final int variant) {
        if (!RACE_LANES_TEST_FLAG) return; // quarantined (L-20)
        // Proven peers first, then anchor IPs of the WARP ranges on
        // proven ports. A lane that fails rotates to the NEXT pool
        // peer; a dead peer is never retried (v1.27 retried the same
        // 10 peers at 17/29/41s while the network/DPI state had
        // changed under them).
        final String[] pool = {
                "188.114.97.75:3138", "162.159.195.234:7281",
                "188.114.97.20:3138", "162.159.195.144:2371",
                "188.114.99.28:3581", "162.159.195.242:2371",
                "188.114.97.1:3138", "162.159.195.1:2371",
                "188.114.96.1:3138", "162.159.192.1:2408",
                "188.114.98.236:3476", "162.159.192.93:4177",
                "188.114.98.1:3138", "162.159.193.1:2371",
                "188.114.99.1:3581", "162.159.194.1:3138",
                "188.114.96.74:7559", "162.159.195.130:500",
                "188.114.97.19:5279", "162.159.195.243:4198",
                "188.114.98.204:5956", "162.159.192.4:7156",
        };
        // Diverse noize per lane: DPI may fingerprint one profile's
        // junk-packet pattern; six lanes cover six profiles. Six
        // lanes (not ten) to avoid CPU/UDP-burst throttling — the
        // sysprofile dropped High(8) -> Medium(4) under 11 cores.
        final String[] profiles = {
                "firewall", "balanced", "aggressive", "light", "gfw", "off",
        };
        final java.util.concurrent.atomic.AtomicInteger cursor =
                new java.util.concurrent.atomic.AtomicInteger(variant * 6);
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                File id = new File(getFilesDir(), "aether.toml");
                long deadline = System.currentTimeMillis() + 20_000;
                while ((!id.exists() || id.length() == 0)
                        && System.currentTimeMillis() < deadline
                        && gen == generation && !socksReady) {
                    try { Thread.sleep(250); } catch (InterruptedException e) { return; }
                }
                if (gen != generation || socksReady || !lanesActive[0]) return;
                State.log("[app] scan race: 6 diverse-noize lanes rotating peers"
                        + (variant >= 1 ? " + 1 parallel scan core" : "")
                        + " + main scan");
                for (int slot = 0; slot < profiles.length; slot++) {
                    final int fslot = slot;
                    Thread lane = new Thread(new Runnable() {
                        @Override public void run() {
                            int port = 1831 + fslot;
                            while (lanesActive[0] && gen == generation
                                    && !socksReady) {
                                int idx = cursor.getAndIncrement();
                                if (idx >= pool.length) return;
                                String peer = pool[idx];
                                Process lp = startLaneCore(port, peer,
                                        profiles[fslot], null);
                                if (lp == null) return;
                                final Object[] entry =
                                        new Object[]{lp, port, peer, false};
                                synchronized (lock) {
                                    if (gen != generation || !lanesActive[0]) {
                                        lp.destroy(); return;
                                    }
                                    lanes.add(entry);
                                    raceLanes.add(lp); raceGen = gen;
                                    racePorts.add(port);
                                }
                                watchLane(lp, entry, peer, profiles[fslot]);
                                // Failed (or killed): rotate to next
                                // peer, never retry this one.
                                synchronized (lock) {
                                    lanes.remove(entry);
                                    raceLanes.remove(lp);
                                }
                                if ((Boolean) entry[3]) return; // winner
                            }
                        }
                    }, "scan-lane-" + slot);
                    lane.setDaemon(true);
                    lane.start();
                }
                if (variant >= 1) {
                    // One extra scan core, different mode+profile,
                    // racing the main balanced scan (effective
                    // concurrency ~20 without 10 pinned cores).
                    Thread scan = new Thread(new Runnable() {
                        @Override public void run() {
                            Process lp = startLaneCore(1842, null,
                                    "aggressive", "turbo");
                            if (lp == null) return;
                            final Object[] entry =
                                    new Object[]{lp, 1842, null, false};
                            synchronized (lock) {
                                if (gen != generation || !lanesActive[0]) {
                                    lp.destroy(); return;
                                }
                                lanes.add(entry);
                                raceLanes.add(lp); raceGen = gen;
                                racePorts.add(1842);
                            }
                            watchLane(lp, entry, "scan-core", "aggressive");
                        }
                    }, "scan-core");
                    scan.setDaemon(true);
                    scan.start();
                }
            }
        }, "scan-race");
        t.setDaemon(true);
        t.start();
    }

    /** Start one lane/scan core; peer==null means a scanning core. */
    private Process startLaneCore(int port, String peer, String noize,
            String scanMode) {
        try {
            List<String> cmd = new ArrayList<String>();
            cmd.add(new File(getApplicationInfo().nativeLibraryDir,
                    "libaether.so").getAbsolutePath());
            cmd.add("--wireguard");
            if (peer != null) { cmd.add("--wg-peer"); cmd.add(peer); }
            else { cmd.add("--scan"); cmd.add(scanMode); }
            cmd.add("--bind"); cmd.add("127.0.0.1:" + port);
            cmd.add("-4");
            cmd.add("--config");
            cmd.add(new File(getFilesDir(), "aether.toml").getAbsolutePath());
            cmd.add("--no-quick-reconnect");
            cmd.add("--validate-secs"); cmd.add("10");
            cmd.add("--reconnect-secs"); cmd.add("2");
            cmd.add("--keepalive"); cmd.add("5");
            cmd.add("--noize"); cmd.add(noize);
            cmd.add("--log-level"); cmd.add("info");
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(getFilesDir());
            pb.redirectErrorStream(true);
            Map<String, String> env = pb.environment();
            env.put("HOME", getFilesDir().getAbsolutePath());
            env.put("TMPDIR", getCacheDir().getAbsolutePath());
            env.put("AETHER_WG_NO_PROFILE_RETRY", "1");
                // v2.24: Aether's smoltcp TX buffer is 1/4 of RX by
                // design (512K vs 2M on the high tier), capping
                // single-flow upload at TX/RTT on WARP and under
                // Proton. Raise TX to match RX via the core's own
                // env override; RX keeps its tier default.
                env.put("AETHER_NETSTACK_TCP_TX", "2097152");
            synchronized (CoreManager.LOCK) {
                if (!CoreManager.ensurePortFreeLocked(port, "lane")) return null;
                return pb.start();
            }
        } catch (Throwable e) {
            State.log("[app] race lane " + peer + " failed: " + e.getMessage());
            return null;
        }
    }

    /** Read a lane's log until it wins, fails, or is killed. A
     *  forced-peer failure line kills it at once so the lane rotates
     *  instead of waiting out the core's own retry loop. */
    private void watchLane(Process lp, Object[] entry, String label,
            String profile) {
        try {
            BufferedReader r = new BufferedReader(
                    new InputStreamReader(lp.getInputStream(), "UTF-8"));
            String line;
            while ((line = r.readLine()) != null) {
                if (line.contains("socks5 server listening")) {
                    entry[3] = true;
                }
                if (line.contains("using cloudflare edge")
                        || line.contains("validated")
                        || line.contains("failed")) {
                    State.log("[lane " + label + "/" + profile + "] " + line);
                }
                if (line.contains("failed on forced peer")
                        || line.contains("no clean endpoint")) {
                    lp.destroy();
                }
            }
        } catch (Throwable ignored) {}
        try { lp.waitFor(); } catch (Throwable ignored) {}
    }

    /** Persist a race-winning endpoint as the core's last connection,
     *  so the next connect quick-reconnects to it (forced peers do not
     *  write the cache themselves). */
    private void rememberEndpoint(String peer) {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("peer = \"").append(peer).append("\"\n");
            sb.append("profile = \"balanced\"\n");
            sb.append("carrier = \"wireguard\"\n");
            sb.append("recent = [\"").append(peer).append("\"]\n");
            FileWriter w = new FileWriter(
                    new File(getFilesDir(), "aether-lastconn.toml"));
            w.write(sb.toString());
            w.close();
        } catch (Throwable ignored) {}
    }

    private void seedWireGuardEndpoints() {
        try {
            File f = new File(getFilesDir(), "aether-lastconn.toml");
            if (f.exists() && f.length() > 0) return; // core maintains it
            String[] seeds = {
                    "188.114.97.75:3138", "162.159.195.234:7281",
                    "188.114.97.20:3138", "162.159.195.144:2371",
                    "188.114.99.28:3581", "162.159.195.242:2371",
            };
            StringBuilder sb = new StringBuilder();
            sb.append("peer = \"").append(seeds[0]).append("\"\n");
            sb.append("profile = \"balanced\"\n");
            sb.append("carrier = \"wireguard\"\n");
            sb.append("recent = [");
            for (int i = 0; i < seeds.length; i++) {
                if (i > 0) sb.append(", ");
                sb.append('"').append(seeds[i]).append('"');
            }
            sb.append("]\n");
            FileWriter w = new FileWriter(f);
            w.write(sb.toString());
            w.close();
            State.log("[app] seeded " + seeds.length
                    + " known-good WireGuard endpoints (fresh install)");
        } catch (Throwable t) {
            State.log("[app] endpoint seed failed: " + t.getMessage());
        }
    }


    /** Prune aether-lastconn.toml via WarpCache (cap + dead
     *  eviction). Best-effort: a prune failure must never block a
     *  connect — the core still handles the unpruned ring. */
    private void pruneWarpCache() {
        try {
            File f = new File(getFilesDir(), "aether-lastconn.toml");
            if (!f.exists() || f.length() == 0) return;
            String text = readTextFile(f);
            if (text == null) return;
            SharedPreferences cp = getSharedPreferences(PREFS, MODE_PRIVATE);
            java.util.Set<String> dead = WarpCache.activeDead(
                    cp.getString("warp_dead_endpoints", ""),
                    System.currentTimeMillis());
            java.util.Set<String> slow = WarpCache.activeDead(
                    cp.getString("warp_slow_endpoints", ""),
                    System.currentTimeMillis());
            String pruned = WarpCache.prune(text, dead, slow);
            if (pruned == null) return;
            writeTextFile(f, pruned);
            State.log("[app] warp cache ring pruned to "
                    + WarpCache.ringOf(pruned)
                    + " (serial verify cap " + WarpCache.RING_CAP
                    + ", dead excluded " + dead + ")");
        } catch (Throwable t) {
            State.log("[app] warp cache prune skipped: " + t.getMessage());
        }
    }

    private static String readTextFile(File f) {
        try {
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            byte[] buf = new byte[(int) Math.min(f.length(), 65536)];
            int n = in.read(buf);
            in.close();
            return n <= 0 ? "" : new String(buf, 0, n, "UTF-8");
        } catch (Throwable t) {
            return null;
        }
    }

    private static void writeTextFile(File f, String text)
            throws Exception {
        FileWriter w = new FileWriter(f);
        w.write(text);
        w.close();
    }

    private List<String> buildCommand(String protocol, int masqueAttempt, boolean freshSpeedScan, String noize) {
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        String scan = p.getString("scan_mode", "turbo"); // turbo: first working gateway wins, no collecting 5-6
        boolean h2 = p.getBoolean("h2", true); // HTTP/2 default: QUIC/UDP is often cut in Iran (AetherST defaults the same)
        boolean fragment = p.getBoolean("fragment", true);
        if ("masque".equals(protocol) && masqueAttempt == 1) {
            h2 = !h2; // second attempt: the other transport
            fragment = true;
        }

        List<String> cmd = new ArrayList<String>();
        cmd.add(new File(getApplicationInfo().nativeLibraryDir, "libaether.so").getAbsolutePath());
        if ("wireguard".equals(protocol)) cmd.add("--wireguard");
        else if ("gool".equals(protocol)) {
            // Classic gool (WireGuard-in-WireGuard), as in AetherST: it rides
            // on WireGuard, which works on this network, instead of the new
            // gool whose outer MASQUE hop cannot find a gateway here.
            cmd.add("--gool-classic");
            // Seed with the endpoints that already worked on his network;
            // the log reader overwrites them whenever a scan finds new ones.
            String outer = p.getString("gool_outer", "188.114.97.20:3138");
            String inner = p.getString("gool_inner", "162.159.195.144:2371");
            if (!freshSpeedScan && masqueAttempt == 0 && outer != null && inner != null) {
                cmd.add("--wiw-outer"); cmd.add(outer);
                cmd.add("--wiw-inner"); cmd.add(inner);
            } else {
                cmd.add("--wiw-scan");
            }
        } else cmd.add("--masque");
        cmd.add("--bind"); cmd.add("127.0.0.1:" + SOCKS_PORT);
        // MASQUE scans dual-stack (AetherST's AUTO mode); WireGuard/Gool
        // keep IPv4, which is verified working.
        cmd.add("masque".equals(protocol) ? "--dual" : "-4");
        // Variant escalates the scan when the previous attempt found
        // nothing: 0 = user's scan mode (turbo default) with the
        // seeded/cached endpoints tried first via quick-reconnect,
        // 1 = balanced (more candidates/waves), 2 = thorough (full
        // subnet). Escalated scans skip quick-reconnect so they don't
        // re-verify the same dead endpoints first.
        // v1.29 Oblivion-proven combo: balanced scan, cached
        // endpoint first via quick-reconnect (seconds when alive;
        // core falls into its own scan/rescan loop when dead).
        String scanMode = "wireguard".equals(protocol) ? "balanced" : scan;
        boolean quick = "wireguard".equals(protocol) && masqueAttempt == 0;
        if ("wireguard".equals(protocol) && masqueAttempt >= 1) {
            scanMode = "balanced"; quick = false;
        } else if (freshSpeedScan) {
            scanMode = "balanced";
        }
        cmd.add("--scan"); cmd.add(scanMode);
        cmd.add("--config"); cmd.add(new File(getFilesDir(), "aether.toml").getAbsolutePath());
        cmd.add(quick ? "--quick-reconnect" : "--no-quick-reconnect");
        cmd.add("--validate-secs"); cmd.add("10");
        cmd.add("--reconnect-secs"); cmd.add("2");
        if (!"masque".equals(protocol)) { cmd.add("--keepalive"); cmd.add("5"); }
        // MASQUE gets gfw obfuscation (AetherST default); WireGuard and
        // classic Gool keep firewall, verified working on this network.
        cmd.add("--noize");
        cmd.add(noize);
        cmd.add("--log-level"); cmd.add("info");
        if ("masque".equals(protocol) && h2) cmd.add("--h2");
        if ("masque".equals(protocol) && h2 && fragment) cmd.add("--fragment");
        return cmd;
    }

    private File writeHevConfig(int socksPort, int tunMtu, String tunAddr, String tunAddr6, String mapDns) throws Exception {
        // v1.51 MTU alignment: Android TUN builder must stay 1280
        // (IPv6 minimum; smaller throws "Cannot set address",
        // proven v1.20), so clamp hev's stack MTU to the chain
        // tunnel MTU 1240 (MSS 1200) instead — app TCP segments
        // then never exceed the AmneziaWG tunnel MTU.
        int hevMtu = Math.min(tunMtu, 1240);
        State.log("[app] MTU alignment TUN=" + tunMtu + " hev=" + hevMtu
                + " tunnel=1240 mss=1200");
        String yml = "tunnel:\n"
                + "  name: tun0\n"
                + "  mtu: " + hevMtu + "\n"
                + "  ipv4: " + tunAddr + "\n"
                + "  ipv6: '" + tunAddr6 + "'\n"
                + "  icmp: 'off'\n"
                + "socks5:\n"
                + "  port: " + socksPort + "\n"
                + "  address: 127.0.0.1\n"
                + "  udp: 'udp'\n"
                // Pipeline the SOCKS5 handshake: one round trip
                // instead of greeting-then-request serial waits.
                + "  pipeline: true\n"
                + "mapdns:\n"
                + "  address: " + mapDns + "\n"
                + "  port: 53\n"
                + "  network: 100.64.0.0\n"
                + "  netmask: 255.192.0.0\n"
                + "  cache-size: 10000\n"
                + "  nat64-prefix: 64:ff9b::/96\n"
                + "misc:\n"
                // Bigger splice buffers: defaults (64KB TCP, 512KB UDP)
                // stall bursts on a high-RTT nested tunnel. Task stack
                // must cover 20480 + tcp-buffer-size.
                + "  task-stack-size: 1069056\n"
                + "  tcp-buffer-size: 1048576\n"
                + "  udp-recv-buffer-size: 8388608\n"
                + "  udp-copy-buffer-nums: 128\n"
                + "  log-level: warn\n"
                + "  connect-timeout: 5000\n"
                + "  read-write-timeout: 60000\n"
                + "  udp-read-write-timeout: 180000\n";
        File f = new File(getFilesDir(), "hev.yml");
        FileWriter w = new FileWriter(f);
        w.write(yml);
        w.close();
        return f;
    }

    private void startLogReader(final Process proc, final int gen) {
        // H-06: lines from a stale generation (or a superseded core
        // epoch after MASQUE/lane restart) must never set readiness,
        // prefs or UI for the current connection. Chain readers are
        // generation-scoped only (coreEpoch is an Aether concept);
        // the caller distinguishes via epochScoped below.
        final int epoch = coreEpoch;
        final boolean epochScoped = proc == aether;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    BufferedReader r = new BufferedReader(
                            new InputStreamReader(proc.getInputStream(), "UTF-8"));
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (gen != generation
                                || (epochScoped && epoch != coreEpoch)) {
                            continue; // drain stale output silently
                        }
                        if (line.startsWith("[ws-wg-key] ")) {
                            // Freshly generated WG private key: store
                            // encrypted, NEVER log the line itself.
                            try {
                                org.json.JSONObject k = new org.json.JSONObject(
                                        line.substring("[ws-wg-key] ".length()));
                                WindscribeStore.saveWgKey(AetherVpnService.this,
                                        k.optString("private_key", ""),
                                        k.optString("public_key", ""));
                                State.log("[app] windscribe wireguard key stored (encrypted)");
                            } catch (Throwable ignored) {}
                            continue;
                        }
                        if (line.startsWith("[ws-amnezia-progress] ")
                                || line.startsWith("[ws-amnezia-result] ")) {
                            try {
                                org.json.JSONObject pr = new org.json.JSONObject(
                                        line.substring(line.indexOf(' ') + 1));
                                if (line.startsWith("[ws-amnezia-result] ")) {
                                    String w = pr.optString("winner");
                                    if (w.length() == 1) {
                                        getSharedPreferences(PREFS, MODE_PRIVATE)
                                                .edit().putString(
                                                        "windscribe_amnezia_preset", w)
                                                .apply();
                                    }
                                    if (State.status() == State.Status.CONNECTING) {
                                        State.setStatus(State.Status.CONNECTING,
                                                "بهترین پروفایل ضدسانسور انتخاب شد — در حال اتصال…");
                                    }
                                } else if (State.status() == State.Status.CONNECTING) {
                                    State.setStatus(State.Status.CONNECTING,
                                            "در حال تست پروفایل‌های ضدسانسور… "
                                            + pr.optInt("done") + " از "
                                            + pr.optInt("total"));
                                }
                            } catch (Throwable ignored) {}
                        }
                        if (line.contains("[windscribe] amnezia auto-pick: testing")
                                && State.status() == State.Status.CONNECTING) {
                            State.setStatus(State.Status.CONNECTING,
                                    "در حال تست پروفایل‌های ضدسانسور…");
                        }
                        if (line.contains("[windscribe] protocol=amneziawg")) {
                            State.setWsProtocol("amnezia");
                        } else if (line.contains("[windscribe] protocol=wireguard-udp")) {
                            State.setWsProtocol("wireguard");
                        } else if (line.contains("[windscribe] protocol=tcp-proxy")) {
                            State.setWsProtocol("tcp");
                        }
                        if (line.contains("[proton]") || line.contains("[windscribe]")
                                || line.contains("[mozilla]")) {
                            lastChainProgressAt = System.currentTimeMillis();
                        }
                        if (line.contains("chain-authorized")) {
                            // Label is the chain's own: [proton] or
                            // [windscribe]. Matching only [proton]
                            // left plain Windscribe WG stuck in
                            // «در حال اتصال» forever (v1.36 log:
                            // self-check ok, chain-authorized, then
                            // no verify/TUN bridge at all).
                            chainAuthorized = true;
                        }
                        if (line.contains("[proton] socks5 server listening")
                                || line.contains("[windscribe] socks5 server listening")
                                || line.contains("[mozilla] socks5 server listening")) {
                            chainReady = true;
                        } else if (line.contains("socks5 server listening")
                                && !line.contains("[route]")) {
                            // [route] is the routing core in front of
                            // the exit; its listening line must never
                            // mark the Aether core ready.
                            socksReady = true;
                        }
                        // Progress messages only while connecting: the
                        // Proton agent reconnects periodically after a
                        // verified connection and its «agent-connected»
                        // lines must not flip the UI back to connecting.
                        boolean connecting =
                                State.status() == State.Status.CONNECTING;
                        if (connecting && line.contains("[proton] verification-required")) {
                            State.setStatus(State.Status.CONNECTING,
                                    "تأیید انسانی پروتون لازم است — پازل را حل کن");
                            android.content.Intent vi = new android.content.Intent(
                                    AetherVpnService.this, VerifyActivity.class);
                            vi.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                            if (!currentProtonDirect) {
                                vi.putExtra("socksPort", aetherPort);
                            }
                            try {
                                startActivity(vi);
                            } catch (Throwable t) {
                                State.log("[app] verify activity start blocked: "
                                        + t.getMessage());
                                notifyVerifyNeeded(vi);
                            }
                        } else if (connecting && (line.contains("[proton] stage=guest_setup")
                                || line.contains("[proton] stage=anonymous_session")
                                || line.contains("[proton] stage=credentialless"))) {
                            State.setStatus(State.Status.CONNECTING, "در حال ساخت حساب مهمان پروتون…");
                        } else if (connecting && (line.contains("[proton] stage=server_directory")
                                || line.contains("[proton] stage=refresh_directory"))) {
                            State.setStatus(State.Status.CONNECTING, "در حال گرفتن لیست سرورهای پروتون…");
                        } else if (connecting && line.contains("[proton] connecting server=")) {
                            State.setStatus(State.Status.CONNECTING, "در حال اتصال به سرور پروتون…");
                        } else if (connecting && line.contains("[proton] agent-connected")) {
                            State.setStatus(State.Status.CONNECTING, "پروتون وصل شد — بررسی ترافیک…");
                        }
                        if (line.contains("agent disconnected")) {
                            // The Proton local agent is only the
                            // control channel; the chain core
                            // re-authorizes in place and the data
                            // tunnel must not be torn down for it.
                            lastAgentDropAt = System.currentTimeMillis();
                            State.log("[health " + clock() + "] " + line
                                    + " (control channel only; tunnel stays up)");
                        } else if (line.contains("no valid data from peer")
                                || line.contains("tunnel considered dead")
                                || line.contains("tunnel ended")) {
                            // The WG core itself says the peer is
                            // dead. This used to be log-only, so we
                            // stayed «متصل» on a dead tunnel until
                            // the periodic health check failed twice
                            // (up to ~80s). Confirm with one real
                            // trace now; recover only if it fails,
                            // so a transient core warning on a live
                            // tunnel never flaps it.
                            State.log("[health " + clock() + "] " + line);
                            if (State.status() == State.Status.CONNECTED
                                    && gen == generation) {
                                confirmDeadTunnel(gen,
                                        "wireguard peer dead (" + line.trim() + ")");
                            }
                        }
                        if (line.contains("[windscribe] connect-failover signal")
                                && State.status() == State.Status.CONNECTED
                                && gen == generation) {
                            State.log("[health " + clock()
                                    + "] repeated CONNECT timeouts; auto failover (not staying connected)");
                            recover(gen, "repeated Windscribe CONNECT timeouts");
                        }
                        // EOF/no-steady-data from the speed meter is
                        // a failover signal, not a log decoration:
                        // confirm with a real trace, and only then
                        // recover (switch server/protocol) so a speed
                        // endpoint hiccup alone never flaps a tunnel.
                        if (line.contains("[speed]")
                                && (line.contains("no steady data")
                                        || line.contains("got no connection"))
                                && State.status() == State.Status.CONNECTED
                                && gen == generation) {
                            confirmDeadTunnel(gen,
                                    "no steady data (EOF/dead data plane)");
                        }
                        // v2.32: a cached endpoint the core just
                        // proved dead is evicted from the ring at
                        // once (30m exclusion), so no later connect
                        // re-burns its 6s serial verify; a cached
                        // success clears any stale dead mark.
                        String deadEp = WarpCache.parseCachedFailure(line);
                        if (deadEp != null) {
                            android.content.SharedPreferences dp =
                                    getSharedPreferences(PREFS, MODE_PRIVATE);
                            dp.edit().putString("warp_dead_endpoints",
                                    WarpCache.markDead(
                                            dp.getString("warp_dead_endpoints", ""),
                                            deadEp,
                                            System.currentTimeMillis()))
                                    .apply();
                            pruneWarpCache();
                            State.log("[app] cached endpoint " + deadEp
                                    + " evicted (dead, excluded 30m)");
                        } else {
                            String liveEp =
                                    WarpCache.parseCachedSuccess(line);
                            if (liveEp != null) {
                                android.content.SharedPreferences dp =
                                        getSharedPreferences(PREFS, MODE_PRIVATE);
                                long rtt = WarpCache
                                        .parseCachedSuccessRttMs(line);
                                // v2.33: a slow-but-alive cached
                                // endpoint (5.15s in Alireza's log)
                                // is demoted behind alternatives
                                // for 30m, never evicted outright.
                                String slowStored = rtt > WarpCache.SLOW_RTT_MS
                                        ? WarpCache.markDead(
                                                dp.getString("warp_slow_endpoints", ""),
                                                liveEp,
                                                System.currentTimeMillis())
                                        : WarpCache.clearDead(
                                                dp.getString("warp_slow_endpoints", ""),
                                                liveEp);
                                dp.edit().putString("warp_dead_endpoints",
                                        WarpCache.clearDead(
                                                dp.getString("warp_dead_endpoints", ""),
                                                liveEp))
                                        .putString("warp_slow_endpoints",
                                                slowStored)
                                        .apply();
                                if (rtt > WarpCache.SLOW_RTT_MS) {
                                    State.log("[app] cached endpoint "
                                            + liveEp + " slow (rtt "
                                            + rtt + "ms); demoted 30m");
                                }
                            }
                        }
                        parseWarpRtt(line);
                        // Remember Gool's outer/inner endpoints so the next
                        // connect skips the two-endpoint scan entirely.
                        int oi = line.indexOf("using cloudflare edge ");
                        int oo = line.indexOf(" (outer) and ");
                        int ii = line.indexOf(" (inner)");
                        if (oi >= 0 && oo > oi && ii > oo) {
                            String outer = line.substring(oi + 22, oo).trim();
                            String inner = line.substring(oo + 13, ii).trim();
                            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                                    .putString("gool_outer", outer)
                                    .putString("gool_inner", inner).apply();
                            State.log("[app] cached gool endpoints " + outer + " / " + inner);
                        }
                        State.log(line);
                    }
                } catch (Throwable ignored) {}
            }
        }, "aether-log").start();
    }

    // Extract the WARP endpoint RTT the core measured, e.g.
    // "cached endpoint 188.114.97.75:3138 still works (rtt 748.98ms)" or
    // "selected WireGuard endpoint 188.114.96.1:2408 (rtt 1.27s)".
    // Persisted so the next connect can skip a known-slow cached endpoint.
    private void parseWarpRtt(String line) {
        try {
            long rtt = -1;
            String endpoint = null;
            int ri = line.indexOf("(rtt ");
            if (ri >= 0 && (line.contains("cached endpoint")
                    || line.contains("selected WireGuard endpoint")
                    || line.contains("selected MASQUE gateway")
                    || line.contains("best gateway"))) {
                String rest = line.substring(ri + 5);
                int end = rest.indexOf(')');
                if (end > 0) {
                    String v = rest.substring(0, end).trim();
                    if (v.endsWith("ms")) rtt = Math.round(Double.parseDouble(v.substring(0, v.length() - 2)));
                    else if (v.endsWith("s")) rtt = Math.round(Double.parseDouble(v.substring(0, v.length() - 1)) * 1000);
                    else if (v.endsWith("µs") || v.endsWith("us")) rtt = 0;
                }
                String[] parts = line.split("\\s+");
                for (String part : parts) {
                    if (part.matches("\\d+\\.\\d+\\.\\d+\\.\\d+:\\d+")) { endpoint = part; break; }
                }
            } else if (warpRttMs < 0 && line.contains("ms to cloudflare")) {
                int mi = line.indexOf("ms to cloudflare");
                int start = line.lastIndexOf(' ', mi - 1);
                rtt = Long.parseLong(line.substring(start + 1, mi).trim());
            }
            if (rtt >= 0) {
                warpRttMs = rtt;
                if (endpoint != null) warpEndpoint = endpoint;
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putLong("warp_rtt_ms", rtt)
                        .putString("warp_endpoint", warpEndpoint)
                        .putLong("warp_rtt_at", System.currentTimeMillis())
                        .apply();
            }
        } catch (Throwable ignored) {}
    }

    private void startDeathMonitor(final Process proc, final int gen, final String what) {
        final int epoch = coreEpoch;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    int code = proc.waitFor();
                    if (gen != generation || epoch != coreEpoch) return; // intentional stop/restart
                    State.log("[health " + clock() + "] " + what
                            + " exited, code=" + code);
                    if (State.status() == State.Status.CONNECTED) {
                        recover(gen, what + " process died");
                        return;
                    }
                    // H-05: while CONNECTING the connect loop owns
                    // fallback/failure (it polls isAlive and the
                    // verify loop checks the chain); tearing down
                    // here would kill the intended protocol fallback.
                    State.log("[health " + clock() + "] " + what
                            + " died while connecting; connect loop owns fallback");
                } catch (InterruptedException ignored) {}
            }
        }, "aether-monitor").start();
    }

    /** Degradation threshold: 3 health fails inside 5 minutes,
     *  even with ok checks between them, means switch server.
     *  A single transient fail never triggers this. */
    static boolean healthDegraded(java.util.Collection<Long> failTimes,
                                  long nowMs) {
        int recent = 0;
        for (Long at : failTimes) {
            if (at != null && nowMs - at <= 300_000) recent++;
        }
        return recent >= 3;
    }

    private static String clock() {
        return new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                .format(new java.util.Date());
    }

    /** One deduped dead-tunnel confirmation: a short raced trace
     *  through the exit. Real reply = stay connected (the signal
     *  was a hiccup); no reply = recover now instead of waiting
     *  for the periodic health monitor to fail twice. At most one
     *  confirm runs at a time and at most one per 20s, so a burst
     *  of speed/WG-dead lines cannot spawn a trace storm. */
    private void confirmDeadTunnel(final int gen, final String why) {
        long now = System.currentTimeMillis();
        if (now - lastDeadConfirmAt < 20_000) return;
        if (!deadConfirmRunning.compareAndSet(false, true)) return;
        lastDeadConfirmAt = now;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String info = SocksTrace.fetchRace(lastVerifyPort, 5000);
                    if (gen != generation
                            || State.status() != State.Status.CONNECTED) {
                        return;
                    }
                    if (info == null) {
                        State.log("[health " + clock() + "] " + why
                                + " + confirm trace failed ("
                                + SocksTrace.lastRaceInfo
                                + "); auto failover, not staying connected");
                        recover(gen, why);
                    } else {
                        State.log("[health " + clock() + "] " + why
                                + " but confirm trace ok ("
                                + SocksTrace.lastRaceInfo
                                + "); staying connected");
                    }
                } finally {
                    deadConfirmRunning.set(false);
                }
            }
        }, "dead-tunnel-confirm").start();
    }

    /** Post-connect stability (v1.30): every 30s fetch Cloudflare
     *  trace through the exit SOCKS5 and log it timestamped, so the
     *  next log proves WHICH layer drops (Aether WG vs Proton chain
     *  vs agent). Two consecutive failures trigger auto-recovery
     *  instead of silently showing «متصل» over a dead tunnel. */
    private void startHealthMonitor(final int gen) {
        new Thread(new Runnable() {
            @Override public void run() {
                int fails = 0;
                int graceSuppressions = 0;
                // Degradation window: repeated FAILs count even
                // when an ok lands between them (v1.49 log: FAIL
                // ~every minute, ok again, speed fluctuating and
                // disconnecting). 3 fails in 5 minutes switches
                // server via recovery before a visible drop; a
                // single transient fail never flaps.
                final java.util.ArrayDeque<Long> failTimes =
                        new java.util.ArrayDeque<Long>();
                // Windscribe/Amnezia (direct UDP) dies silently when
                // carrier NAT drops the mapping: check sooner and
                // more often so recovery starts in ~30s, not ~65s+.
                final boolean wsExit = "windscribe".equals(lastExitMode);
                long sleepMs = wsExit ? 10_000 : 15_000;
                while (gen == generation
                        && State.status() == State.Status.CONNECTED) {
                    try { Thread.sleep(sleepMs); } catch (InterruptedException e) { return; }
                    // 30s (was 45s) + a raced 6s check (was serial
                    // trace-then-ip, up to 16s): worst-case dead-
                    // tunnel detection drops from ~80s to ~45s,
                    // still one small fetch per interval.
                    sleepMs = wsExit ? 15_000 : 30_000;
                    if (gen != generation
                            || State.status() != State.Status.CONNECTED) return;
                    State.heartbeat(); // H-07 live-service proof
                    String info = SocksTrace.fetchRace(lastVerifyPort, 6000);
                    if (gen != generation) return;
                    if (info != null) {
                        // Self-heal a country-less exit info (plain-IP
                        // verify winner) so the globe destination
                        // appears even if enrichment missed.
                        if (SocksTrace.exitHasCountry(info)
                                && !SocksTrace.exitHasCountry(State.exitInfo())) {
                            State.setExitInfo(info);
                        }
                        if (fails > 0) State.log("[health " + clock()
                                + "] ok again: " + info);
                        fails = 0;
                        graceSuppressions = 0;
                        long nowMs = System.currentTimeMillis();
                        while (!failTimes.isEmpty()
                                && nowMs - failTimes.peekFirst() > 300_000) {
                            failTimes.pollFirst();
                        }
                        // Five stable minutes earn a fresh recovery
                        // budget; a flapping tunnel never does.
                        if (System.currentTimeMillis() - connectedSinceAt > 300_000) {
                            recoveryAttempts = 0;
                        }
                    } else if (System.currentTimeMillis() - lastAgentDropAt < 60_000
                            && graceSuppressions < 3) {
                        // Agent just dropped and is re-authorizing in
                        // place; a failed check inside that window is
                        // not proof the tunnel is dead. Recheck soon
                        // instead of counting toward recovery. Capped
                        // at 3 suppressions: an agent flapping every
                        // <60s used to refresh the window forever and
                        // a genuinely dead tunnel never counted a
                        // single failure.
                        graceSuppressions++;
                        State.log("[health " + clock()
                                + "] check failed during agent re-authorization grace ("
                                + graceSuppressions + "/3); rechecking in 10s");
                        sleepMs = 10_000;
                    } else {
                        fails++;
                        long failNow = System.currentTimeMillis();
                        failTimes.addLast(failNow);
                        while (!failTimes.isEmpty()
                                && failNow - failTimes.peekFirst() > 300_000) {
                            failTimes.pollFirst();
                        }
                        State.log("[health " + clock() + "] FAIL " + fails
                                + "/2 degradation=" + failTimes.size()
                                + "/3 in 5m via socks5 127.0.0.1:" + lastVerifyPort
                                + " (" + SocksTrace.lastError + ")");
                        if (fails >= 2) {
                            recover(gen, "health check failed twice");
                            return;
                        }
                        if (healthDegraded(failTimes, failNow)) {
                            recover(gen, "repeated health degradation ("
                                    + failTimes.size() + " fails in 5m)");
                            return;
                        }
                        // Confirm a first failure quickly instead of
                        // leaving a dead tunnel up for another 30s.
                        sleepMs = 3_000;
                    }
                }
            }
        }, "health-monitor").start();
    }

    /** Auto-recovery: honest «در حال بازیابی اتصال», full reconnect
     *  with cached endpoint (seconds when alive), max 5 attempts. */
    private void recover(int gen, String why) {
        if (gen != generation) return;
        // H-04: atomic claim — death + health monitors racing here
        // must produce exactly one recovery connect.
        if (!recovering.compareAndSet(false, true)) {
            State.log("[health " + clock() + "] recovery already claimed; "
                    + "ignoring duplicate trigger: " + why);
            return;
        }
        if (++recoveryAttempts > 5) {
            recovering.set(false);
            State.log("[health " + clock() + "] recovery gave up after 5 attempts (" + why + ")");
            stopVpn("اتصال پایدار نشد — دوباره وصل شو");
            return;
        }
        lastRecoveryAt = System.currentTimeMillis();
        final String snapshotMode = lastExitMode;
        final java.util.Map<String, String> snap = lastSnapshot;
        State.log("[health " + clock() + "] recovering attempt "
                + recoveryAttempts + "/5: " + why
                + " (same exit mode=" + snapshotMode + ")");
        // M-46: snapshot travels with the connect; user prefs are
        // NOT rewritten to match recovery.
        final int newGen;
        synchronized (lock) { newGen = ++generation; }
        recoveryGen = newGen;
        if ("windscribe".equals(snapshotMode)) {
            excludeWsLastGoodOnce = true;
            excludeWsGen = newGen;
        }
        State.setRecovering("در حال بازیابی اتصال…");
        startForegroundCompat(buildNotification("در حال بازیابی اتصال…"));
        final String proto = lastProtocolChoice; // auto keeps Gool/MASQUE fallback on recovery
        new Thread(new Runnable() {
            @Override public void run() { connect(newGen, proto, snapshotMode, snap); }
        }, "vpn-recover").start();
    }

    /** Enrich a country-less exit info from Cloudflare trace
     *  through the verified exit port. Only a reply that actually
     *  carries loc= may replace it; a plain IP never overwrites. */
    private void fetchExitInfo(final int gen, final int exitPort) {
        new Thread(new Runnable() {
            @Override public void run() {
                for (int i = 0; i < 6; i++) {
                    if (gen != generation || State.status() != State.Status.CONNECTED) return;
                    if (SocksTrace.exitHasCountry(State.exitInfo())) return;
                    String info = SocksTrace.fetchTraceOnly(exitPort, 8000);
                    if (info != null && SocksTrace.exitHasCountry(info)) {
                        if (gen == generation
                                && State.status() == State.Status.CONNECTED) {
                            State.setExitInfo(info);
                            State.log("[app] exit country resolved: " + info);
                        }
                        return;
                    }
                    try { Thread.sleep(3000); } catch (InterruptedException e) { return; }
                }
            }
        }, "exit-info").start();
    }

    private boolean probeSocks() {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress("127.0.0.1", aetherPort), 300);
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            try { s.close(); } catch (Throwable ignored) {}
        }
    }

    // ------------------------------------------------------------------- stop

    private void stopVpn(String msg) {
        final int stopGen;
        synchronized (lock) { stopGen = ++generation; }
        // H-03: tearingDown synchronously BEFORE publishing
        // DISCONNECTED, so a fast reconnect always waits for this
        // teardown instead of racing it.
        tearingDown = true;
        recovering.set(false);
        recoveryGen = -1;
        excludeWsLastGoodOnce = false;
        excludeWsGen = -1;
        State.setExitInfo("");
        State.setStatus(State.Status.DISCONNECTED, msg);
        WindscribeIkev2.stop(this);
        stopForeground(true);
        // Full teardown off the main thread, waiting for hev and the
        // TUN interface to really go, then stopSelf so Android fully
        // releases the VPN interface before the next connect.
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    // Generation-scoped: even if a newer connect has
                    // begun (it waits on tearingDown), only this
                    // generation's resources are released.
                    cleanupLocked(true, stopGen);
                } finally {
                    tearingDown = false;
                }
                // A fresh connect may already be running in this
                // service instance; only stop if nothing newer began.
                if (stopGen == generation) stopSelf();
            }
        }, "vpn-stop").start();
    }

    /** Packages from the list that are actually installed (and not
     *  us): addAllowed/DisallowedApplication throw for a package
     *  that is not installed, and a chosen app may have been
     *  uninstalled since it was picked. */
    private java.util.List<String> installedApps(
            java.util.List<String> packages) {
        java.util.List<String> out = new ArrayList<String>();
        PackageManager pm = getPackageManager();
        for (String pkg : packages) {
            if (pkg == null || pkg.equals(getPackageName())) continue;
            try {
                pm.getPackageInfo(pkg, 0);
                out.add(pkg);
            } catch (PackageManager.NameNotFoundException ignored) {
                // Not installed: costs nothing, skipped.
            }
        }
        return out;
    }

    /**
     * Spawn the routing core (chain binary `route` subcommand),
     * generation-scoped exactly like the exit chain: port proven
     * free under CoreManager.LOCK, ownership registered before the
     * lock is released, log reader + death monitor attached, stdin
     * closed. The sites file is (re)written first, owner-only,
     * even when empty (Iran preset alone) because --sites-file is
     * always passed.
     */
    private void startRouter(int gen, Routing.Config routing,
                             int exitPort) throws Exception {
        File sitesFile = new File(getFilesDir(), "routing-sites.txt");
        sitesFile.createNewFile();
        sitesFile.setReadable(false, false);
        sitesFile.setReadable(true, true);
        sitesFile.setWritable(false, false);
        sitesFile.setWritable(true, true);
        FileWriter sw = new FileWriter(sitesFile);
        try {
            for (String site : routing.sites) {
                sw.write(site);
                sw.write('\n');
            }
        } finally {
            sw.close();
        }
        List<String> cmd = new ArrayList<String>();
        cmd.add(new File(getApplicationInfo().nativeLibraryDir,
                "libproton.so").getAbsolutePath());
        cmd.add("route");
        cmd.add("--listen");
        cmd.add("127.0.0.1:" + ROUTER_PORT);
        cmd.add("--exit");
        cmd.add("127.0.0.1:" + exitPort);
        cmd.add("--mode");
        cmd.add(routing.mode);
        cmd.add("--iran");
        cmd.add(routing.iran ? "1" : "0");
        // v2.41: the router must know the LAN setting. Without it
        // lan=0 captured private ranges into the TUN and the router
        // handed them straight back direct (poisoned sinkhole
        // 10.10.34.35 dialled direct in the 2026-12-29 log).
        cmd.add("--lan");
        cmd.add(routing.lan ? "1" : "0");
        cmd.add("--sites-file");
        cmd.add(sitesFile.getAbsolutePath());
        State.log("[app] starting router (mode=" + routing.mode
                + " iran=" + (routing.iran ? 1 : 0)
                + " lan=" + (routing.lan ? 1 : 0)
                + " sites=" + routing.sites.size()
                + ") on port " + ROUTER_PORT
                + " -> exit 127.0.0.1:" + exitPort);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(getFilesDir());
        pb.redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.put("HOME", getFilesDir().getAbsolutePath());
        env.put("TMPDIR", getCacheDir().getAbsolutePath());
        Process proc;
        synchronized (CoreManager.LOCK) {
            if (!CoreManager.ensurePortFreeLocked(ROUTER_PORT, "router")) {
                throw new Exception("پورت داخلی " + ROUTER_PORT
                        + " آزاد نشد — اپ را ببند و دوباره باز کن");
            }
            proc = pb.start();
            CoreManager.noteOwnStart(ROUTER_PORT);
        }
        synchronized (lock) {
            if (gen != generation) {
                CoreManager.killAndWait(proc, "router", ROUTER_PORT);
                return;
            }
            router = proc;
            routerGen = gen;
        }
        startLogReader(proc, gen);
        startDeathMonitor(proc, gen, "router");
        try {
            proc.getOutputStream().close();
        } catch (Throwable ignored) {}
    }

    private Builder buildTunBuilder(int tunMtu, String tunAddr, String tunAddr6, String mapDns,
                                    Routing.Config routing) throws Exception {
        Builder b = new Builder();
        b.setSession("LIGVAN VPN");
        b.setMtu(tunMtu);
        b.addAddress(tunAddr, 24);
        b.addAddress(tunAddr6, 120);
        // IPv4 routes. "Reach local network" keeps the private /
        // link-local ranges out of the TUN so LAN devices (router
        // admin, printer, NAS) stay reachable directly: excludeRoute
        // on Android 13+, the exact complement route set below it.
        // IPv6 is unchanged either way (::/0 captured).
        if (!routing.lan) {
            b.addRoute("0.0.0.0", 0);
        } else if (Build.VERSION.SDK_INT >= 33) {
            b.addRoute("0.0.0.0", 0);
            for (String[] r : Routing.LAN_PRIVATE) {
                b.excludeRoute(new android.net.IpPrefix(
                        InetAddress.getByName(r[0]),
                        Integer.parseInt(r[1])));
            }
        } else {
            for (String[] r : Routing.LAN_COMPLEMENT) {
                b.addRoute(r[0], Integer.parseInt(r[1]));
            }
        }
        b.addRoute("::", 0);
        // DNS goes to hev mapdns (198.18.0.2): names become fake IPs and
        // the domain itself is handed to the SOCKS5 core, instead of UDP
        // DNS to 1.1.1.1 through the tunnel, which often dies silently.
        b.addDnsServer(mapDns);
        // Per-app split. Our own package must always stay OUT of the
        // TUN: the cores share our UID and their direct dials (exit
        // chain, router bypass) would loop back into hev otherwise.
        // In "only" mode with listed apps that is automatic (we are
        // never in the allowlist); in every other shape we disallow
        // ourselves explicitly.
        java.util.List<String> listed =
                installedApps(routing.effectiveApps());
        try {
            if (Routing.MODE_ONLY.equals(routing.mode)
                    && !listed.isEmpty()) {
                // Only these apps enter the TUN. With destinations
                // the router then decides inside them (intersection);
                // without, hev points straight at the exit.
                for (String pkg : listed) {
                    b.addAllowedApplication(pkg);
                }
            } else {
                b.addDisallowedApplication(getPackageName());
                if (Routing.MODE_BYPASS.equals(routing.mode)) {
                    // Except these: listed apps (incl. the Iranian
                    // preset apps) never see the VPN at all.
                    for (String pkg : listed) {
                        b.addDisallowedApplication(pkg);
                    }
                }
                // "only" with no listed apps: everything is captured
                // and the router carries only the destinations.
                // "off": plain full tunnel, as before.
            }
        } catch (PackageManager.NameNotFoundException e) {
            throw new Exception("addDisallowedApplication failed");
        }
        return b;
    }

    /** True while an interface still owns our TUN address. */
    private static boolean tunInterfacePresent() {
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                Enumeration<InetAddress> addrs = ifs.nextElement().getInetAddresses();
                while (addrs.hasMoreElements()) {
                    String host = addrs.nextElement().getHostAddress();
                    if ("198.18.0.1".equals(host) || "198.18.1.1".equals(host)
                            || "fd00:0:0:0:0:0:0:1".equals(host)
                            || "fd00:0:0:0:0:0:0:101".equals(host)
                            || "fd00::1".equals(host) || "fd00::101".equals(host)) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /** Block (background threads) until no interface owns our TUN
     *  addresses, or the budget runs out. */
    private static void waitTunGone(long budgetMs) {
        long deadline = System.currentTimeMillis() + budgetMs;
        while (System.currentTimeMillis() < deadline && tunInterfacePresent()) {
            try { Thread.sleep(150); } catch (InterruptedException e) { return; }
        }
    }

    private void cleanupLocked(boolean wait) {
        cleanupLocked(wait, generation);
    }

    /** H-03 generation-scoped teardown: only resources owned by
     *  forGen or older are released; a newer tunnel's TUN/hev/core
     *  are never touched. Idempotent. With wait=true (background
     *  threads only) also waits for hev to actually stop and the old
     *  TUN interface to disappear (proven behaviour, kept). */
    private void cleanupLocked(boolean wait, int forGen) {
        ParcelFileDescriptor fd = null;
        Process proc = null;
        Process chain = null;
        Process route = null;
        boolean hev = false;
        java.util.List<Process> lanesCopy = new java.util.ArrayList<Process>();
        synchronized (lock) {
            if (State.generationOwns(tunGen, forGen)) {
                fd = tun; tun = null; tunGen = -1;
            }
            if (State.generationOwns(aetherGen, forGen)) {
                proc = aether; aether = null; aetherGen = -1;
            }
            if (State.generationOwns(chainGen, forGen)) {
                chain = protonChain; protonChain = null; chainGen = -1;
            }
            if (State.generationOwns(routerGen, forGen)) {
                route = router; router = null; routerGen = -1;
            }
            if (State.generationOwns(hevGen, forGen)) {
                hev = hevRunning; hevRunning = false; hevGen = -1;
            }
            if (State.generationOwns(raceGen, forGen)) {
                lanesCopy.addAll(raceLanes);
                raceLanes.clear(); racePorts.clear(); raceGen = -1;
            }
            if (forGen >= generation) {
                socksReady = false;
                chainReady = false;
                chainAuthorized = false;
            }
        }
        final Process fChain = chain;
        final Process fProc = proc;
        final Process fRoute = route;
        // Platform IKEv2 profile is a tunnel resource too: a
        // teardown for this/older generation must not leave it
        // owning the VPN slot behind the next attempt. Guarded
        // inside stop() to profiles we started.
        if (forGen >= generation) WindscribeIkev2.stop(this);
        // Stop hev only if it is ours, or nobody newer owns it
        // (dup-fd case). Never stop a newer generation's bridge.
        boolean hevOurs;
        synchronized (lock) { hevOurs = hev || !hevRunning; }
        if (hev || (wait && hevOurs)) {
            try { TProxyService.TProxyStopService(); } catch (Throwable ignored) {}
            if (wait) {
                long deadline = System.currentTimeMillis() + 3000;
                while (System.currentTimeMillis() < deadline) {
                    boolean running;
                    try { running = TProxyService.TProxyIsRunning(); }
                    catch (Throwable t) { running = false; }
                    if (!running) break;
                    try { Thread.sleep(100); } catch (InterruptedException e) { break; }
                }
            }
        }
        closeQuietly(fd);
        if (wait && forGen >= generation) {
            waitTunGone(8000);
            if (tunInterfacePresent()) {
                State.log("[app] old TUN interface still present after teardown wait");
            }
        }
        if (chain != null) chain.destroy();
        if (proc != null) proc.destroy();
        if (route != null) route.destroy();
        // Temp manual-config / sites files never outlive the
        // connection (a recovery reconnect rewrites both).
        if (forGen >= generation) {
            try { new File(getFilesDir(), "proton.conf").delete(); }
            catch (Throwable ignored) {}
            try { new File(getFilesDir(), "routing-sites.txt").delete(); }
            catch (Throwable ignored) {}
        }
        for (Process lp : lanesCopy) lp.destroy();
        if (chain != null || proc != null || route != null) {
            new Thread(new Runnable() {
                @Override public void run() {
                    CoreManager.killAndWait(fRoute, "router", ROUTER_PORT);
                    CoreManager.killAndWait(fChain, "chain", PROTON_PORT);
                    CoreManager.killAndWait(fProc, "main", SOCKS_PORT);
                }
            }, "core-kill").start();
        }
    }

    private static boolean isAlive(Process p) {
        try { p.exitValue(); return false; } catch (IllegalThreadStateException e) { return true; }
    }

    private static void closeQuietly(ParcelFileDescriptor fd) {
        if (fd != null) try { fd.close(); } catch (Throwable ignored) {}
    }

    private static String join(List<String> parts) {
        StringBuilder sb = new StringBuilder();
        for (String s : parts) { if (sb.length() > 0) sb.append(' '); sb.append(s); }
        return sb.toString();
    }

    static String protocolLabel(String p) {
        if (p == null || "auto".equals(p)) return "خودکار";
        if ("wireguard".equals(p)) return "WireGuard";
        if ("gool".equals(p)) return "Gool";
        return "MASQUE";
    }

    // ------------------------------------------------------------ notification

    private void startForegroundCompat(Notification n) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    private void notifyVerifyNeeded(android.content.Intent vi) {
        try {
            android.app.PendingIntent pi = android.app.PendingIntent
                    .getActivity(this, 77, vi,
                            android.app.PendingIntent.FLAG_UPDATE_CURRENT
                            | android.app.PendingIntent.FLAG_IMMUTABLE);
            Notification n = new Notification.Builder(this, CHANNEL)
                    .setContentTitle("LIGVAN VPN")
                    .setContentText(I18n.tr("تأیید انسانی پروتون لازم است — پازل را حل کن"))
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setColor(0xFF0B7A6B)
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build();
            NotificationManager nm = (NotificationManager)
                    getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(77, n);
        } catch (Throwable ignored) {}
    }

    /**
     * v2.31 notification: STANDARD template only. Root cause
     * of the v2.30 regression (buttons gone, pill gone):
     * Android 16 promoted-ongoing eligibility explicitly
     * forbids customContentView/RemoteViews (developer docs,
     * "Create live update notifications": standard/BigText/
     * Call/Progress/Metric style, ongoing, contentTitle, NO
     * customContentView, not colorized, channel not
     * IMPORTANCE_MIN, POST_PROMOTED_NOTIFICATIONS). The
     * v2.30 RemoteViews card disqualified the pill and this
     * ROM also clipped the actions under the custom view.
     *
     * So: BigTextStyle standard card, Disconnect + Open
     * actions (praised in v2.29), flag as large icon, brat
     * accent, title = where connected (country \u2022
     * provider, full), text = status + session timer beside
     * it. Speed ON: no builder chronometer (that hijacked
     * the pill in v2.29); timer is text, refreshed by the 1s
     * speed loop, and setShortCriticalText carries the
     * single-arrow speed. Speed OFF: builder chronometer
     * shows the timer in the header, no pill requested.
     */
    private Notification.Builder notifBuilder() {
        I18n.init(this);
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, AetherVpnService.class)
                .setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_vpn)
                .setColor(0xFF0B7A6B)
                .setContentIntent(openPi)
                .addAction(new Notification.Action.Builder(
                        null, I18n.tr("قطع اتصال"), stopPi).build())
                .addAction(new Notification.Action.Builder(
                        null, I18n.tr("باز کردن برنامه"), openPi).build())
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PUBLIC);
    }

    private String providerLabel() {
        String t = connectedNotifText;
        int i = t.indexOf("\u2014 ");
        return i >= 0 ? t.substring(i + 2).trim() : t;
    }

    /** "Singapore \u2022 Proton" from the verified exit country. */
    private String locationLabel() {
        String cc = SocksTrace.exitCountry(State.exitInfo());
        String provider = providerLabel();
        if (cc == null) return provider;
        java.util.Locale loc = I18n.english()
                ? java.util.Locale.ENGLISH : new java.util.Locale("fa");
        String country = new java.util.Locale("", cc)
                .getDisplayCountry(loc);
        if (country == null || country.isEmpty()) country = cc;
        return provider.isEmpty() ? country
                : country + " \u2022 " + provider;
    }

    /** Circular-cropped flag from assets/flags, cached. */
    private android.graphics.Bitmap flagBitmap(String cc) {
        if (cc == null) return null;
        if (cc.equals(flagCacheCc)) return flagCacheBmp;
        android.graphics.Bitmap out = null;
        try {
            java.io.InputStream in = getAssets().open(
                    "flags/" + cc.toLowerCase(java.util.Locale.US)
                            + ".webp");
            android.graphics.Bitmap src =
                    android.graphics.BitmapFactory.decodeStream(in);
            in.close();
            if (src != null) {
                int size = 192;
                int side = Math.min(src.getWidth(), src.getHeight());
                android.graphics.Bitmap square =
                        android.graphics.Bitmap.createBitmap(src,
                                (src.getWidth() - side) / 2,
                                (src.getHeight() - side) / 2,
                                side, side);
                android.graphics.Bitmap scaled =
                        android.graphics.Bitmap.createScaledBitmap(
                                square, size, size, true);
                out = android.graphics.Bitmap.createBitmap(size, size,
                        android.graphics.Bitmap.Config.ARGB_8888);
                android.graphics.Canvas canvas =
                        new android.graphics.Canvas(out);
                android.graphics.Path clip = new android.graphics.Path();
                clip.addCircle(size / 2f, size / 2f, size / 2f,
                        android.graphics.Path.Direction.CW);
                canvas.clipPath(clip);
                canvas.drawBitmap(scaled, 0, 0, null);
            }
        } catch (Throwable ignored) {
            out = null;
        }
        flagCacheCc = cc;
        flagCacheBmp = out;
        return out;
    }

    private static String sessionTimerText(long since) {
        long sec = Math.max(0,
                (System.currentTimeMillis() - since) / 1000);
        String t = String.format(java.util.Locale.US,
                "%02d:%02d:%02d", sec / 3600, (sec / 60) % 60,
                sec % 60);
        return Ui.faDigits(t);
    }

    /** Standard-template card: location title, status + timer
     *  text, flag large icon, actions from notifBuilder(). */
    private Notification.Builder standardBuilder(boolean speedMode) {
        boolean connected =
                State.status() == State.Status.CONNECTED;
        long since = State.connectedSince();
        Notification.Builder b = notifBuilder();
        if (connected) {
            String location = locationLabel();
            String status = I18n.tr("متصل");
            String text = speedMode && since > 0
                    ? status + "  \u2022  " + sessionTimerText(since)
                    : status;
            b.setContentTitle(location)
                    .setContentText(text)
                    .setStyle(new Notification.BigTextStyle()
                            .bigText(text)
                            .setBigContentTitle(location));
            android.graphics.Bitmap flag = flagBitmap(
                    SocksTrace.exitCountry(State.exitInfo()));
            if (flag != null) b.setLargeIcon(flag);
            if (speedMode) {
                // No chronometer: it hijacked the pill (v2.29).
                b.setShowWhen(false);
            } else if (since > 0) {
                b.setWhen(since)
                        .setShowWhen(true)
                        .setUsesChronometer(true);
            } else {
                b.setShowWhen(false);
            }
        } else {
            String text = I18n.tr(connectedNotifText.isEmpty()
                    ? "در حال اتصال\u2026" : connectedNotifText);
            b.setContentTitle("LIGVAN VPN")
                    .setContentText(text)
                    .setStyle(new Notification.BigTextStyle()
                            .bigText(text))
                    .setShowWhen(false);
        }
        return b;
    }

    private Notification buildSpeedNotification(String pill) {
        Notification.Builder b = standardBuilder(true);
        if (Build.VERSION.SDK_INT >= 36) {
            try {
                Notification.Builder.class
                        .getMethod("setRequestPromotedOngoing",
                                boolean.class)
                        .invoke(b, true);
                Notification.Builder.class
                        .getMethod("setShortCriticalText",
                                CharSequence.class)
                        .invoke(b, pill);
            } catch (Throwable ignored) {
                // ROM without promoted notifications: standard
                // ongoing card still shows location + timer.
            }
        }
        return b.build();
    }

    private Notification buildNotification(String text) {
        if (State.status() == State.Status.CONNECTED) {
            return standardBuilder(false).build();
        }
        Notification.Builder b = notifBuilder()
                .setContentTitle("LIGVAN VPN")
                .setContentText(I18n.tr(text))
                .setStyle(new Notification.BigTextStyle()
                        .bigText(I18n.tr(text)))
                .setShowWhen(false);
        return b.build();
    }

    static void start(Context ctx) {
        Intent i = new Intent(ctx, AetherVpnService.class).setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    static void restart(Context ctx) {
        Intent i = new Intent(ctx, AetherVpnService.class).setAction(ACTION_RESTART);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    static void stop(Context ctx) {
        Intent i = new Intent(ctx, AetherVpnService.class).setAction(ACTION_STOP);
        ctx.startService(i);
    }
}
