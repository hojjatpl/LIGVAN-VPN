package ir.hojjat.aethervpn;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import java.io.File;
import java.io.FileWriter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/** Process-wide VPN state + log ring buffer shared by service and UI. */
public final class State {
    public enum Status { DISCONNECTED, CONNECTING, CONNECTED }

    public interface Listener { void onStateChanged(); }

    private static Status status = Status.DISCONNECTED;
    private static String message = "";
    private static String exitInfo = "";
    private static String protocol = "wireguard";
    private static String wsProtocol = ""; // actual Windscribe exit: ikev2|amnezia|tcp|wireguard(imported config)
    private static long connectedSince;
    private static long connectingSince;
    private static Context appCtx;
    private static boolean restored;
    private static final ArrayDeque<String> LOG = new ArrayDeque<String>();
    private static final List<Listener> LISTENERS = new ArrayList<Listener>();
    private static File logFile;

    private State() {}

    /** H-07: restore CONNECTED only from an explicit connected phase
     *  with a fresh service heartbeat and a live VPN transport. A
     *  legacy/stale record (process death, another app's VPN) must
     *  never fake «متصل». Pure, JVM-tested. */
    static boolean shouldRestore(String phase, long since, long heartbeat,
                                 long nowMs, boolean vpnTransport) {
        return "connected".equals(phase) && since > 0 && vpnTransport
                && heartbeat > 0 && nowMs - heartbeat >= 0
                && nowMs - heartbeat <= 120_000;
    }

    /** H-03: cleanup for generation forGen may only release resources
     *  owned by that generation or older, never a newer tunnel's. */
    static boolean generationOwns(int ownerGen, int forGen) {
        return ownerGen <= forGen;
    }

    /** Live-service proof for restore (H-07), refreshed while CONNECTED. */
    public static void heartbeat() {
        try {
            if (appCtx == null) return;
            appCtx.getSharedPreferences(AetherVpnService.PREFS,
                    Context.MODE_PRIVATE).edit()
                    .putLong("state_heartbeat", System.currentTimeMillis())
                    .apply();
        } catch (Throwable ignored) {}
    }

    public static synchronized void init(Context ctx) {
        if (logFile == null) logFile = new File(ctx.getFilesDir(), "aether.log");
        if (appCtx == null) appCtx = ctx.getApplicationContext();
        if (!restored) {
            restored = true;
            restoreLocked();
        }
    }

    /**
     * After the activity (or whole process) was destroyed while the VPN
     * service kept running, rebuild the connected state from prefs —
     * but only if Android still reports an active VPN transport, so a
     * stale record can never fake «متصل» after the tunnel really died.
     */
    private static void restoreLocked() {
        try {
            if (status != Status.DISCONNECTED || appCtx == null) return;
            SharedPreferences p = appCtx.getSharedPreferences(
                    AetherVpnService.PREFS, Context.MODE_PRIVATE);
            long since = p.getLong("state_connected_since", 0);
            if (since <= 0) return;
            if (!shouldRestore(p.getString("state_phase", null), since,
                    p.getLong("state_heartbeat", 0),
                    System.currentTimeMillis(), vpnTransportActive())) {
                p.edit().remove("state_connected_since")
                        .remove("state_exit_info")
                        .putString("state_phase", "disconnected").commit();
                return;
            }
            connectedSince = since;
            exitInfo = p.getString("state_exit_info", "");
            protocol = p.getString("state_protocol", protocol);
            wsProtocol = p.getString("state_ws_protocol", "");
            status = Status.CONNECTED;
            message = "متصل";
        } catch (Throwable ignored) {}
    }

    private static boolean vpnTransportActive() {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    appCtx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                if (caps != null && caps.hasTransport(
                        NetworkCapabilities.TRANSPORT_VPN)) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static void persistLocked() { persistLocked(false); }

    /** Explicit phase persisted on every transition (H-07): CONNECTING
     *  clears the connected record, so death mid-connect/recovery can
     *  never resurrect CONNECTED. Critical transitions commit(). */
    private static void persistLocked(boolean commit) {
        try {
            if (appCtx == null) return;
            SharedPreferences.Editor e = appCtx.getSharedPreferences(
                    AetherVpnService.PREFS, Context.MODE_PRIVATE).edit();
            if (status == Status.CONNECTED && connectedSince > 0) {
                e.putString("state_phase", "connected")
                        .putLong("state_heartbeat", System.currentTimeMillis())
                        .putLong("state_connected_since", connectedSince)
                        .putString("state_exit_info", exitInfo)
                        .putString("state_protocol", protocol)
                        .putString("state_ws_protocol", wsProtocol);
            } else if (status == Status.CONNECTING) {
                e.putString("state_phase", "connecting")
                        .remove("state_connected_since")
                        .remove("state_exit_info");
            } else if (status == Status.DISCONNECTED) {
                e.putString("state_phase", "disconnected")
                        .remove("state_connected_since")
                        .remove("state_exit_info");
            }
            if (commit) e.commit(); else e.apply();
        } catch (Throwable ignored) {}
    }

    public static synchronized Status status() { return status; }
    public static synchronized String message() { return message; }
    public static synchronized String exitInfo() { return exitInfo; }
    public static synchronized String protocol() { return protocol; }
    public static synchronized String wsProtocol() { return wsProtocol; }
    public static synchronized long connectedSince() { return connectedSince; }
    public static synchronized long connectingSince() { return connectingSince; }

    private static boolean recovering;

    /** Explicit CONNECTED -> CONNECTING for auto-recovery only; the
     *  agent-connected log spam must never do this (v1.22 bug). */
    public static void setRecovering(String msg) {
        synchronized (State.class) { recovering = true; }
        try { setStatus(Status.CONNECTING, msg); }
        finally { synchronized (State.class) { recovering = false; } }
    }

    public static void setStatus(Status s, String msg) {
        synchronized (State.class) {
            // Never downgrade a verified connection back to CONNECTING.
            // The Proton local-agent reconnects periodically and its log
            // watcher used to flip CONNECTED -> CONNECTING on every
            // «agent-connected» line, so returning to the app showed
            // «در حال اتصال» while traffic flowed fine (v1.22 bug).
            // Only a real disconnect/error may leave CONNECTED.
            if (status == Status.CONNECTED && s == Status.CONNECTING && !recovering) return;
            if (s == Status.CONNECTED && status != Status.CONNECTED) {
                connectedSince = System.currentTimeMillis();
                connectingSince = 0;
            } else if (s == Status.CONNECTING) {
                if (status != Status.CONNECTING || connectingSince == 0) {
                    connectingSince = System.currentTimeMillis();
                }
                connectedSince = 0;
            } else if (s == Status.DISCONNECTED) {
                connectedSince = 0;
                connectingSince = 0;
            }
            status = s; message = msg == null ? "" : msg;
            persistLocked(true);
        }
        notifyListeners();
    }

    public static void setProtocol(String p) {
        synchronized (State.class) { protocol = p; }
        notifyListeners();
    }

    public static void setWsProtocol(String p) {
        synchronized (State.class) {
            wsProtocol = p == null ? "" : p;
            persistLocked();
        }
        notifyListeners();
    }

    public static void setExitInfo(String info) {
        synchronized (State.class) {
            exitInfo = info == null ? "" : info;
            persistLocked();
        }
        notifyListeners();
    }

    public static void addListener(Listener l) {
        synchronized (State.class) { if (!LISTENERS.contains(l)) LISTENERS.add(l); }
    }

    public static void removeListener(Listener l) {
        synchronized (State.class) { LISTENERS.remove(l); }
    }

    private static void notifyListeners() {
        List<Listener> copy;
        synchronized (State.class) { copy = new ArrayList<Listener>(LISTENERS); }
        for (Listener l : copy) {
            try { l.onStateChanged(); } catch (Throwable ignored) {}
        }
    }

    // M-11/L-04: central redaction + length cap + single writer
    // thread for the persisted log. Diagnostic stage lines pass
    // untouched; secrets never reach ring, file or clipboard.
    static String redactLogLine(String line) {
        if (line == null) return "";
        String out = line;
        if (out.startsWith("[ws-wg-key]")) return "[ws-wg-key] <redacted>";
        out = out.replaceAll("(?i)(Bearer\\s+)\\S+", "$1<redacted>");
        out = out.replaceAll("(?i)(privatekey\\s*=\\s*)\\S+", "$1<redacted>");
        out = out.replaceAll("(?i)(presharedkey\\s*=\\s*)\\S+", "$1<redacted>");
        out = out.replaceAll("(?i)((?:token|session|password|passwd|secret|authorization|cookie|refresh|access_token)\\s*[=:]\\s*)\\S+",
                "$1<redacted>");
        out = out.replaceAll("\\b[0-9a-fA-F]{48,}\\b", "<redacted-hex>");
        out = out.replaceAll("([?&](?:code|token|state)=)[^&\\s]+", "$1<redacted>");
        if (out.length() > 2000) out = out.substring(0, 2000) + "…<truncated>";
        return out;
    }

    private static final java.util.concurrent.ExecutorService LOG_WRITER =
            java.util.concurrent.Executors.newSingleThreadExecutor(
                    new java.util.concurrent.ThreadFactory() {
                        @Override public Thread newThread(Runnable r) {
                            Thread t = new Thread(r, "state-log-writer");
                            t.setDaemon(true);
                            return t;
                        }
                    });

    public static void log(String line) {
        if (line == null) return;
        final String safe = redactLogLine(line);
        final File f;
        synchronized (State.class) {
            LOG.addLast(safe);
            while (LOG.size() > 600) LOG.removeFirst();
            f = logFile;
        }
        if (f != null) {
            LOG_WRITER.execute(new Runnable() {
                @Override public void run() {
                    try {
                        if (f.exists() && f.length() > 512 * 1024) {
                            // Size rotation: keep the live ring only.
                            FileWriter w = new FileWriter(f, false);
                            w.write(logText());
                            w.close();
                        } else {
                            FileWriter w = new FileWriter(f, true);
                            w.write(safe);
                            w.write("\n");
                            w.close();
                        }
                    } catch (Throwable ignored) {}
                }
            });
        }
        notifyListeners();
    }

    public static synchronized String logText() {
        StringBuilder sb = new StringBuilder();
        for (String l : LOG) sb.append(l).append('\n');
        return sb.toString();
    }

    public static void clearLog() {
        final File f;
        synchronized (State.class) { LOG.clear(); f = logFile; }
        if (f != null) {
            try {
                // Ordered after every queued append, so a cleared
                // line can never resurrect (L-04).
                LOG_WRITER.submit(new Runnable() {
                    @Override public void run() {
                        try { new FileWriter(f, false).close(); }
                        catch (Throwable ignored) {}
                    }
                }).get(5, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Throwable ignored) {}
        }
        notifyListeners();
    }
}
