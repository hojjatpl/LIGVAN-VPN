package ir.hojjat.aethervpn;

import android.content.Context;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;

/**
 * Windscribe account login through the chain core. Everything rides a
 * standalone WARP core (no TUN) so the Windscribe API is reached through
 * WARP, exactly like the Proton guest setup. Credentials and the session
 * hash travel to the core on stdin only — never argv, never the log.
 * A login is one attempt: nothing here retries automatically.
 */
public class WindscribeHelper {

    public static class Result {
        public JSONObject data;   // parsed [tag] JSON on success
        public String error;      // Persian error on failure
    }

    /** Standalone WARP lives on its own port (1821) via CoreManager and
     *  is always closed when its work ends; it can never block the main
     *  connection port again. */
    public static String ensureWarp(final Context ctx) {
        return CoreManager.acquireStandalone(ctx, "Windscribe");
    }

    public static void stopStandaloneWarp() {
        CoreManager.stopStandaloneAndWait("explicit stop");
    }

    /** Runs one core mode with JSON on stdin; parses the [tag] JSON line.
     *  Blocking; call from a background thread. */
    public static Result runCore(Context ctx, String mode, String tag, JSONObject input) {
        // v2.37: the IKEv2 profile fetch is cache-first in the
        // core and usually needs no network at all; bringing the
        // standalone WARP up first cost ~5s per attempt. Try
        // direct first, fall back to WARP only on failure.
        if ("ws-ikev2-profile".equals(mode)) {
            Result direct = runCoreUpstream(ctx, mode, tag, input, "direct");
            if (direct.data != null) return direct;
            State.log("[app] ikev2 profile direct route failed ("
                    + direct.error + "); retrying via standalone WARP");
        }
        String warpErr = ensureWarp(ctx);
        final boolean acquired = warpErr == null;
        String upstream = acquired
                ? "127.0.0.1:" + CoreManager.STANDALONE_PORT : "direct";
        if (!acquired) {
            State.log("[app] standalone WARP unavailable (" + warpErr
                    + "); trying direct route");
        }
        try {
            return runCoreUpstream(ctx, mode, tag, input, upstream);
        } finally {
            // M-07: release only a successful acquire.
            if (acquired) CoreManager.releaseStandalone();
        }
    }

    private static Result runCoreUpstream(Context ctx, String mode,
            String tag, JSONObject input, String upstream) {
        final Result res = new Result();
        try {
            List<String> cmd = new ArrayList<String>();
            cmd.add(new File(ctx.getApplicationInfo().nativeLibraryDir,
                    "libproton.so").getAbsolutePath());
            cmd.add(mode);
            cmd.add("--upstream"); cmd.add(upstream);
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(ctx.getFilesDir());
            pb.redirectErrorStream(true);
            pb.environment().put("HOME", ctx.getFilesDir().getAbsolutePath());
            pb.environment().put("TMPDIR", ctx.getCacheDir().getAbsolutePath());
            final String prefix = "[" + tag + "] ";
            final String[] lastError = {null};
            int code = HelperProcess.run(pb,
                    input.toString().getBytes("UTF-8"), 180_000,
                    new HelperProcess.LineHandler() {
                        @Override public void onLine(String line) {
                            if (line.startsWith(prefix)) {
                                try {
                                    res.data = new JSONObject(
                                            line.substring(prefix.length()));
                                } catch (Throwable ignored) {}
                            } else {
                                State.log(line);
                                int tagAt = line.indexOf("[windscribe] ");
                                if (tagAt >= 0) {
                                    lastError[0] = line.substring(
                                            tagAt + "[windscribe] ".length());
                                }
                            }
                        }
                    });
            if (code == HelperProcess.TIMEOUT) {
                res.error = "Windscribe جواب نداد (مهلت تمام شد) — دوباره تلاش کن";
            } else if (res.data == null) {
                res.error = lastError[0] != null ? lastError[0]
                        : "Windscribe جواب نداد (کد " + code + ") — لاگ را ببین";
            }
            return res;
        } catch (Throwable t) {
            res.error = "خطا: " + t.getMessage();
            return res;
        }
    }

    private static volatile Process scanProc;

    /** Cancel a manual Amnezia scan still running in background
     *  (it shares the account keypair; leaving it alive steals
     *  the connect path's peer endpoint). */
    private static final Object SCAN_LOCK = new Object();

    public static void cancelAmneziaScan() {
        Process p;
        synchronized (SCAN_LOCK) { p = scanProc; }
        if (p != null) {
            State.log("[app] cancelling background amnezia scan before connect");
            // M-06: wait (with escalation) so scan and connect never
            // share the WG keypair/peer endpoint concurrently.
            HelperProcess.cancelAndWait(p, "amnezia scan");
            synchronized (SCAN_LOCK) {
                if (scanProc == p) scanProc = null;
            }
        }
    }

    public interface LineCallback {
        void onLine(String line);
    }

    /** Runs one core mode direct (no standalone WARP: the Amnezia
     *  preset scan handshakes Windscribe servers directly, exactly
     *  like the connect path), streaming every output line to the
     *  callback for live progress. Blocking; background thread. */
    public static Result runCoreDirect(Context ctx, String mode,
                                       JSONObject input,
                                       final LineCallback cb) {
        final Result res = new Result();
        final boolean isScan = "ws-amnezia-scan".equals(mode);
        try {
            List<String> cmd = new ArrayList<String>();
            cmd.add(new File(ctx.getApplicationInfo().nativeLibraryDir,
                    "libproton.so").getAbsolutePath());
            cmd.add(mode);
            cmd.add("--upstream"); cmd.add("direct");
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(ctx.getFilesDir());
            pb.redirectErrorStream(true);
            pb.environment().put("HOME", ctx.getFilesDir().getAbsolutePath());
            pb.environment().put("TMPDIR", ctx.getCacheDir().getAbsolutePath());
            // M-06: single scan owner; a second scan cancels the first
            // and waits, and only the owner clears the handle.
            final Process[] mine = {null};
            final String[] lastError = {null};
            int code;
            if (isScan) {
                cancelAmneziaScan();
                // Tracked start: cancelAmneziaScan needs the handle.
                code = runTrackedScan(pb, input, cb, lastError, mine);
            } else {
                code = HelperProcess.run(pb,
                        input.toString().getBytes("UTF-8"), 180_000,
                        new HelperProcess.LineHandler() {
                            @Override public void onLine(String line) {
                                if (cb != null) cb.onLine(line);
                                int tagAt = line.indexOf("[windscribe] ");
                                if (tagAt >= 0) {
                                    State.log(line);
                                    lastError[0] = line.substring(
                                            tagAt + "[windscribe] ".length());
                                }
                            }
                        });
            }
            if (code == HelperProcess.TIMEOUT) {
                res.error = "Windscribe جواب نداد (مهلت تمام شد) — دوباره تلاش کن";
            } else if (code != 0) {
                res.error = lastError[0] != null ? lastError[0]
                        : "Windscribe جواب نداد (کد " + code + ") — لاگ را ببین";
            }
            return res;
        } catch (Throwable t) {
            res.error = "خطا: " + t.getMessage();
            return res;
        }
    }

    private static int runTrackedScan(ProcessBuilder pb, JSONObject input,
                                      final LineCallback cb,
                                      final String[] lastError,
                                      final Process[] mine) throws Exception {
        final Process proc = pb.start();
        mine[0] = proc;
        synchronized (SCAN_LOCK) { scanProc = proc; }
        try {
            Thread reader = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        BufferedReader r = new BufferedReader(
                                new InputStreamReader(
                                        proc.getInputStream(), "UTF-8"));
                        String line;
                        while ((line = r.readLine()) != null) {
                            if (cb != null) cb.onLine(line);
                            int tagAt = line.indexOf("[windscribe] ");
                            if (tagAt >= 0) {
                                State.log(line);
                                lastError[0] = line.substring(
                                        tagAt + "[windscribe] ".length());
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            }, "amnezia-scan-reader");
            reader.setDaemon(true);
            reader.start();
            try {
                OutputStream stdin = proc.getOutputStream();
                stdin.write(input.toString().getBytes("UTF-8"));
                stdin.close();
            } catch (Throwable ignored) {}
            boolean done = proc.waitFor(180, java.util.concurrent.TimeUnit.SECONDS);
            if (!done) {
                HelperProcess.cancelAndWait(proc, "amnezia scan (timeout)");
                reader.join(2000);
                return HelperProcess.TIMEOUT;
            }
            reader.join(5000);
            return proc.exitValue();
        } finally {
            synchronized (SCAN_LOCK) {
                if (scanProc == proc) scanProc = null;
            }
        }
    }
}
