package ir.hojjat.aethervpn;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Single owner of every core process lifecycle and local port.
 *
 * Ports are fixed and never shared:
 *   1819 main Aether core (VPN connection)
 *   1820 exit chain core (Proton / Windscribe / Mozilla)
 *   1821 standalone WARP for account setup only (login / server lists)
 *   1822 routing core (`route` subcommand; split-tunnel decisions in
 *        front of the exit, only while routing destinations exist)
 *
 * The v1.14 bug: the standalone WARP for Windscribe login bound the main
 * port 1819 and was never stopped, so the real connection died with
 * "Address already in use". Now the standalone core has its own port, is
 * always killed (and the port waited free) when its work ends or before
 * the main connection starts, and every core start first proves its port
 * is free — killing an orphaned core of our own app if one is holding it
 * instead of dying on the bind error.
 *
 * All starts/stops are serialized on LOCK so the fastest-endpoint rescan,
 * the standalone core and the main connection can never race each other.
 */
public class CoreManager {
    public static final Object LOCK = new Object();
    static final int STANDALONE_PORT = 1821;
    /** Routing core SOCKS5 (hev points here instead of the exit
     *  while split-tunnel destinations exist). Registered here so
     *  every start proves the port free and every stop waits for it,
     *  exactly like the other cores. */
    static final int ROUTER_PORT = 1822;
    private static final long IDLE_STOP_MS = 120_000;

    private static Process standalone;
    private static String standaloneLabel = "";
    private static int standaloneInUse;
    private static int idleGeneration;
    private static long standaloneVerifiedAt; // H-08 last real-traffic proof
    // M-09: ports we started recently; orphan-kill must not kill them.
    private static final java.util.Map<Integer, Long> ownStartAt =
            new java.util.HashMap<Integer, Long>();

    /** Register process ownership under LOCK before releasing it. */
    public static void noteOwnStart(int port) {
        synchronized (LOCK) {
            ownStartAt.put(port, System.currentTimeMillis());
        }
    }

    // ------------------------------------------------------------- probing

    public static boolean portOpen(int port) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress("127.0.0.1", port), 300);
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            try { s.close(); } catch (Throwable ignored) {}
        }
    }

    /** True when nothing listens on the port (we can bind it ourselves). */
    public static boolean portFree(int port) {
        ServerSocket ss = null;
        try {
            ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress("127.0.0.1", port));
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            if (ss != null) try { ss.close(); } catch (Throwable ignored) {}
        }
    }

    public static boolean waitPortFree(int port, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (portFree(port)) return true;
            try { Thread.sleep(200); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return portFree(port);
            }
        }
        return portFree(port);
    }

    static boolean isAlive(Process p) {
        if (p == null) return false;
        try { p.exitValue(); return false; }
        catch (IllegalThreadStateException e) { return true; }
    }

    /** Kill a core process and wait until it is gone and its port is free. */
    public static void killAndWait(Process proc, String label, int port) {
        if (proc == null) return;
        if (isAlive(proc)) {
            State.log("[app] stopping " + label + " core on port " + port);
            proc.destroy();
            try {
                if (!proc.waitFor(2, TimeUnit.SECONDS) && isAlive(proc)) {
                    try { proc.destroyForcibly(); } catch (Throwable ignored) {}
                    proc.waitFor(2, TimeUnit.SECONDS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        boolean free = waitPortFree(port, 5_000);
        State.log("[app] " + label + " core closed, port " + port
                + (free ? " is free" : " STILL BUSY"));
    }

    /**
     * Find a leftover core process of our own app (same UID) listening on
     * the port and kill it. This covers orphans from a previous app
     * process that Android restarted, where we lost the Process handle.
     * Returns true when a process was found and killed.
     */
    public static boolean killOrphanOnPort(int port) {
        try {
            // Listening socket inode for the port from /proc/net/tcp{,6}.
            String hexPort = String.format("%04X", port);
            List<String> inodes = new ArrayList<String>();
            for (String table : new String[]{"/proc/net/tcp", "/proc/net/tcp6"}) {
                try {
                    for (String line : Files.readAllLines(new File(table).toPath())) {
                        String[] f = line.trim().split("\\s+");
                        if (f.length > 9 && f[1].endsWith(":" + hexPort)
                                && "0A".equals(f[3])) { // LISTEN
                            inodes.add(f[9]);
                        }
                    }
                } catch (Throwable ignored) {}
            }
            if (inodes.isEmpty()) return false;
            File[] procs = new File("/proc").listFiles();
            if (procs == null) return false;
            boolean killed = false;
            int myPid = android.os.Process.myPid();
            for (File dir : procs) {
                String name = dir.getName();
                if (!name.matches("\\d+")) continue;
                int pid = Integer.parseInt(name);
                if (pid == myPid) continue;
                try {
                    String cmd = new String(Files.readAllBytes(
                            new File(dir, "cmdline").toPath()), "UTF-8");
                    if (!cmd.contains("libaether.so") && !cmd.contains("libproton.so")) {
                        continue; // only ever kill our own cores
                    }
                    File[] fds = new File(dir, "fd").listFiles();
                    if (fds == null) continue;
                    for (File fd : fds) {
                        String target = Files.readSymbolicLink(fd.toPath()).toString();
                        for (String inode : inodes) {
                            if (target.equals("socket:[" + inode + "]")) {
                                State.log("[app] killing orphaned core pid=" + pid
                                        + " holding port " + port);
                                android.os.Process.killProcess(pid);
                                killed = true;
                            }
                        }
                    }
                } catch (Throwable ignored) {}
            }
            return killed;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Prove the port is free before starting a core on it: wait briefly,
     * kill an orphaned core of our own app if it holds the port, wait
     * again. Caller must hold LOCK. Returns true when the port is free.
     */
    public static boolean ensurePortFreeLocked(int port, String label) {
        if (portFree(port)) return true;
        State.log("[app] port " + port + " busy before starting " + label
                + " core — clearing it");
        if (waitPortFree(port, 2_000)) return true;
        // M-09: a core we started moments ago is not an orphan.
        Long ownAt = ownStartAt.get(port);
        if (ownAt != null && System.currentTimeMillis() - ownAt < 15_000) {
            State.log("[app] port " + port + " held by own recent core; "
                    + "waiting instead of orphan-kill");
            boolean free = waitPortFree(port, 5_000);
            return free;
        }
        killOrphanOnPort(port);
        boolean free = waitPortFree(port, 5_000);
        State.log("[app] port " + port + (free ? " is free" : " STILL BUSY")
                + " for " + label + " core");
        return free;
    }

    // ------------------------------------------------------- standalone WARP

    /**
     * Start (or reuse) the standalone WARP on its own port 1821 for
     * account setup. Marks it in use; callers must pair with
     * releaseStandalone(). Returns an error string or null. Blocking.
     */
    public static String acquireStandalone(final Context ctx, final String label) {
        synchronized (LOCK) {
            standaloneInUse++;
            idleGeneration++; // cancel any pending idle stop
            if (isAlive(standalone) && portOpen(STANDALONE_PORT)) {
                // H-08: reuse only if recently traffic-verified;
                // otherwise prove traffic now, restart if dead.
                if (System.currentTimeMillis() - standaloneVerifiedAt < 60_000
                        || SocksTrace.fetch(STANDALONE_PORT) != null) {
                    standaloneVerifiedAt = System.currentTimeMillis();
                    State.log("[app] reusing standalone WARP on port "
                            + STANDALONE_PORT + " for " + label
                            + " (traffic verified)");
                    return null;
                }
                State.log("[app] standalone WARP listening but traffic "
                        + "dead; restarting");
                stopStandaloneLocked("traffic dead on reuse");
                standaloneInUse++; // stopStandaloneLocked zeroes it
            }
            standalone = null;
            if (!ensurePortFreeLocked(STANDALONE_PORT, "standalone")) {
                standaloneInUse--;
                return "پورت داخلی " + STANDALONE_PORT + " آزاد نشد — اپ را ببند و دوباره باز کن";
            }
            try {
                State.log("[app] starting standalone WARP for " + label
                        + " on port " + STANDALONE_PORT);
                List<String> cmd = new ArrayList<String>();
                cmd.add(new File(ctx.getApplicationInfo().nativeLibraryDir,
                        "libaether.so").getAbsolutePath());
                // Single-layer WireGuard with a fresh balanced scan.
                // The old pinned Gool (warp-in-warp) standalone could
                // validate both tunnels yet pass no data, so the
                // Windscribe API TLS handshake timed out through it
                // (v1.32 login log). One layer is the proven main path.
                cmd.add("--wireguard");
                cmd.add("--bind"); cmd.add("127.0.0.1:" + STANDALONE_PORT);
                cmd.add("-4");
                cmd.add("--scan"); cmd.add("balanced");
                cmd.add("--noize"); cmd.add("balanced");
                cmd.add("--config");
                cmd.add(new File(ctx.getFilesDir(), "aether.toml").getAbsolutePath());
                cmd.add("--quick-reconnect");
                cmd.add("--validate-secs"); cmd.add("10");
                cmd.add("--reconnect-secs"); cmd.add("2");
                cmd.add("--keepalive"); cmd.add("5");
                cmd.add("--log-level"); cmd.add("info");
                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.directory(ctx.getFilesDir());
                pb.redirectErrorStream(true);
                pb.environment().put("HOME", ctx.getFilesDir().getAbsolutePath());
                pb.environment().put("TMPDIR", ctx.getCacheDir().getAbsolutePath());
                // v2.24: match Aether smoltcp TX to RX (upload cap fix)
                pb.environment().put("AETHER_NETSTACK_TCP_TX", "2097152");
                final Process proc = pb.start();
                noteOwnStart(STANDALONE_PORT);
                standalone = proc;
                standaloneLabel = label;
                final boolean[] ready = {false};
                Thread reader = new Thread(new Runnable() {
                    @Override public void run() {
                        try {
                            BufferedReader r = new BufferedReader(
                                    new InputStreamReader(proc.getInputStream(), "UTF-8"));
                            String line;
                            while ((line = r.readLine()) != null) {
                                if (line.contains("socks5 server listening")) {
                                    ready[0] = true;
                                }
                                State.log(line);
                            }
                        } catch (Throwable ignored) {}
                    }
                }, "standalone-log");
                reader.setDaemon(true);
                reader.start();
                // H-08: "listening" is NOT ready — the core binds
                // SOCKS before scanning/validating. Ready means
                // real traffic through 1821 (same proof as connect).
                long deadline = System.currentTimeMillis() + 90_000;
                boolean verified = false;
                while (isAlive(proc)
                        && System.currentTimeMillis() < deadline) {
                    if (ready[0]
                            && SocksTrace.fetch(STANDALONE_PORT) != null) {
                        verified = true;
                        break;
                    }
                    Thread.sleep(500);
                }
                if (!verified) {
                    killAndWait(proc, "standalone", STANDALONE_PORT);
                    if (standalone == proc) standalone = null;
                    standaloneInUse--;
                    return "WARP برای " + label + " وصل نشد — اول با Gool وصل شو و دوباره بزن";
                }
                standaloneVerifiedAt = System.currentTimeMillis();
                State.log("[app] standalone WARP ready on port "
                        + STANDALONE_PORT + " (traffic verified)");
                return null;
            } catch (Throwable t) {
                standaloneInUse--;
                return "خطا در شروع WARP: " + t.getMessage();
            }
        }
    }

    /** True only while the tracked standalone process is alive.
     *  Ping tests use this to invalidate results measured while
     *  the bootstrap WARP died underneath them. */
    public static boolean standaloneAlive() {
        synchronized (LOCK) {
            return isAlive(standalone) && portOpen(STANDALONE_PORT);
        }
    }

    /** Pair with acquireStandalone(); the core stops after a short idle
     *  window so multi-step flows (login -> captcha -> finish) keep the
     *  same WARP exit, but it never lingers forever. */
    public static void releaseStandalone() {
        synchronized (LOCK) {
            if (standaloneInUse > 0) standaloneInUse--;
            LOCK.notifyAll();
            if (standaloneInUse > 0 || standalone == null) return;
            final int gen = ++idleGeneration;
            Thread idle = new Thread(new Runnable() {
                @Override public void run() {
                    try { Thread.sleep(IDLE_STOP_MS); }
                    catch (InterruptedException ignored) { return; }
                    synchronized (LOCK) {
                        if (gen == idleGeneration && standaloneInUse == 0) {
                            stopStandaloneLocked("idle timeout");
                        }
                    }
                }
            }, "standalone-idle-stop");
            idle.setDaemon(true);
            idle.start();
        }
    }

    private static void stopStandaloneLocked(String why) {
        if (standalone == null) return;
        State.log("[app] closing standalone WARP (" + standaloneLabel
                + ", " + why + ")");
        Process proc = standalone;
        standalone = null;
        standaloneInUse = 0;
        idleGeneration++;
        killAndWait(proc, "standalone", STANDALONE_PORT);
        LOCK.notifyAll();
    }

    /**
     * Stop the standalone core now and wait for its port to be free.
     * Called before the main connection starts so account-setup work can
     * never collide with the real connection. Waits briefly for an
     * in-flight account call to finish first.
     */
    public static void stopStandaloneAndWait(String why) {
        synchronized (LOCK) {
            long deadline = System.currentTimeMillis() + 10_000;
            while (standalone != null && standaloneInUse > 0
                    && System.currentTimeMillis() < deadline) {
                try { LOCK.wait(500); }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (standalone != null && standaloneInUse > 0) {
                State.log("[app] standalone still in use after wait; "
                        + "forcing stop (" + why + ")");
            }
            stopStandaloneLocked(why);
            // Even with no tracked process, an orphan may hold the port.
            if (!portFree(STANDALONE_PORT)) {
                ensurePortFreeLocked(STANDALONE_PORT, "standalone");
            }
        }
    }
}
