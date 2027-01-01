package ir.hojjat.aethervpn;

import android.content.Context;
import android.content.Intent;
import android.os.Build;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import org.json.JSONObject;

/** One-click Proton guest: runs the chain core's guest-setup through a
 *  standalone WARP core (no TUN) so the Proton API rides WARP. */
public class ProtonHelper {
    private static final java.util.concurrent.atomic.AtomicBoolean
            GUEST_SETUP_RUNNING =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    public static boolean guestSetupRunning() {
        return GUEST_SETUP_RUNNING.get();
    }

    private static final String CONFIG_ALIAS = "ligvan_proton_config";
    private static final String CONFIG_PREF = "proton_config_enc";

    /** Phase 2 step 3a: manual config lives encrypted
     *  (proton_config_enc); the legacy plaintext pref is read as
     *  fallback and migrated into the encrypted store, but NOT
     *  deleted yet — deletion (3b) waits for phone confirmation
     *  that the encrypted copy works, keeping rollback possible. */
    public static String protonConfig(Context ctx) {
        String enc = SecureStore.loadText(ctx, CONFIG_ALIAS, CONFIG_PREF);
        if (enc != null && enc.contains("PrivateKey")) return enc;
        String plain = ctx.getSharedPreferences(
                AetherVpnService.PREFS, Context.MODE_PRIVATE)
                .getString("proton_config", "");
        if (plain != null && plain.contains("PrivateKey")) {
            if (enc == null || enc.isEmpty()) {
                SecureStore.saveText(ctx, CONFIG_ALIAS, CONFIG_PREF, plain);
            }
            return plain;
        }
        return enc == null ? "" : enc;
    }

    public static boolean hasManualConfig(Context ctx) {
        return protonConfig(ctx).contains("PrivateKey");
    }

    /** New saves go encrypted only; a stale plaintext copy, if any,
     *  is left for the 3b deletion step and never wins dual-read. */
    public static boolean saveProtonConfig(Context ctx, String text) {
        return SecureStore.saveText(ctx, CONFIG_ALIAS, CONFIG_PREF, text);
    }

    public static File stateDir(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "proton");
        dir.mkdirs();
        return dir;
    }

    // v2.23 perf: proton-state.json (up to 16MB, thousands of
    // servers) was read + parsed ~4x per locations-sheet open on
    // the main thread (guestExists, accountState, activeCountries,
    // allServerRows). Cache the parsed JSONObject per file path,
    // validated by mtime + length, so an unchanged file parses
    // once. Two real paths (guest/account) alternate within one
    // refresh, hence a small map, not a single entry. The cached
    // object is shared: callers MUST treat it as read-only and
    // never mutate it. It holds session secrets in memory only;
    // never log it. Parse failures are cached under the same key
    // (same null result until the file changes).
    private static final Object STATE_CACHE_LOCK = new Object();
    private static final java.util.Map<String, CachedState> STATE_CACHE =
            new java.util.HashMap<String, CachedState>();

    private static final class CachedState {
        final long mtime;
        final long length;
        final JSONObject json; // null = unparseable at this key
        CachedState(long mtime, long length, JSONObject json) {
            this.mtime = mtime;
            this.length = length;
            this.json = json;
        }
    }

    /** Parsed proton-state.json, or null when missing, over the
     *  16MB cap, or unparseable. READ-ONLY: do not mutate the
     *  returned object, it is the shared cached copy. Callers
     *  keep their own stricter length guards (e.g. <= 50). */
    static JSONObject cachedStateJson(File f) {
        synchronized (STATE_CACHE_LOCK) {
            try {
                if (!f.exists() || f.length() > 16 * 1024 * 1024) {
                    STATE_CACHE.remove(f.getAbsolutePath());
                    return null;
                }
                long mtime = f.lastModified();
                long length = f.length();
                CachedState hit = STATE_CACHE.get(f.getAbsolutePath());
                if (hit != null && hit.mtime == mtime
                        && hit.length == length) {
                    return hit.json;
                }
                JSONObject parsed = null;
                try {
                    parsed = new JSONObject(new String(
                            java.nio.file.Files.readAllBytes(f.toPath()),
                            "UTF-8"));
                } catch (Throwable ignored) {}
                // Cache only if the file did not change under the
                // read; a changed file re-reads on the next call.
                if (f.lastModified() == mtime && f.length() == length) {
                    if (STATE_CACHE.size() >= 4) STATE_CACHE.clear();
                    STATE_CACHE.put(f.getAbsolutePath(),
                            new CachedState(mtime, length, parsed));
                }
                return parsed;
            } catch (Throwable t) {
                return null;
            }
        }
    }

    private static void invalidateStateCache(File dir) {
        synchronized (STATE_CACHE_LOCK) {
            STATE_CACHE.remove(new File(dir, "proton-state.json")
                    .getAbsolutePath());
        }
    }

    public static boolean guestExists(Context ctx) {
        // Real guest = credentialless UserID stored. An anonymous
        // session alone (saved before credentialless failed) used
        // to count as ready, hiding that creation never finished.
        try {
            File f = new File(stateDir(ctx), "proton-state.json");
            if (!f.exists() || f.length() <= 50) return false;
            if (f.length() > 16 * 1024 * 1024) return false;
            JSONObject o = cachedStateJson(f);
            if (o == null) return false;
            String seed = o.optString("edSeed", "");
            boolean seedOk = false;
            try {
                seedOk = android.util.Base64.decode(seed,
                        android.util.Base64.DEFAULT).length == 32;
            } catch (Throwable ignored) {}
            return !o.optString("userId", "").isEmpty()
                    && !o.optString("refreshToken", "").isEmpty()
                    && seedOk;
        } catch (Throwable t) {
            return false;
        }
    }

    public static String deviceJson(Context ctx) {
        try {
            TimeZone tz = TimeZone.getDefault();
            int offsetMin = -(tz.getOffset(System.currentTimeMillis()) / 60000);
            JSONObject o = new JSONObject();
            o.put("osRelease", Build.VERSION.RELEASE);
            o.put("brand", Build.BRAND);
            o.put("model", Build.MODEL);
            o.put("device", Build.DEVICE);
            o.put("locale", Locale.getDefault().getLanguage());
            String region = Locale.getDefault().getCountry();
            o.put("region", region.isEmpty() ? "US" : region);
            o.put("timezone", tz.getID());
            o.put("tzOffset", offsetMin);
            double storageGb = 64.0;
            try {
                android.os.StatFs stat = new android.os.StatFs(
                        ctx.getFilesDir().getAbsolutePath());
                storageGb = stat.getTotalBytes() / 1_000_000_000.0;
            } catch (Throwable ignored) {}
            o.put("storageGb", storageGb);
            return o.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /** Blocking; call from a background thread. Returns null on success,
     *  otherwise a Persian error message carrying the exact chain-core
     *  failure line. Route: standalone WARP first (proven for Hojjat);
     *  on transport failure only, one direct retry (Alireza: guest
     *  creation never happened at all — WARP route may be dead on his
     *  network while direct Proton API works). Captcha/rate-limit/API
     *  refusals are NOT retried direct; they surface exactly. */
    /** Real guest-setup stages for the UI spinner pill. */
    public interface GuestStageListener {
        void onStage(String stage);
    }

    private static void emitStage(GuestStageListener listener, String stage) {
        if (listener == null) return;
        try {
            listener.onStage(stage);
        } catch (Throwable ignored) {}
    }

    public static String runGuestSetup(final Context ctx) {
        return runGuestSetup(ctx, null);
    }

    public static String runGuestSetup(final Context ctx,
            final GuestStageListener listener) {
        if (!GUEST_SETUP_RUNNING.compareAndSet(false, true)) {
            return "ساخت حساب مهمان پروتون همین حالا در حال انجام است — صبر کن";
        }
        try {
            return runGuestSetupInner(ctx, listener);
        } finally {
            GUEST_SETUP_RUNNING.set(false);
        }
    }

    /** Delete guest state + HV files (not manual config). Caller
     *  must ensure disconnected / not creating. */
    public static boolean deleteGuest(Context ctx) {
        if (GUEST_SETUP_RUNNING.get()) return false;
        boolean ok = true;
        File dir = stateDir(ctx);
        invalidateStateCache(dir);
        for (String name : new String[]{"proton-state.json",
                "verify-url.txt", "verify-result.json"}) {
            File f = new File(dir, name);
            if (f.exists() && !f.delete()) ok = false;
        }
        return ok;
    }

    private static String runGuestSetupInner(final Context ctx,
            final GuestStageListener listener) {
        emitStage(listener, "preparing");
        String warpErr = CoreManager.acquireStandalone(ctx, "proton guest setup");
        if (warpErr != null) {
            State.log("[app] proton guest: standalone WARP unavailable ("
                    + warpErr + "), trying direct route");
            emitStage(listener, "direct_retry");
            String directErr = runGuestSetupOnce(ctx, "direct", listener);
            if (directErr == null) return null;
            return directErr + " | WARP: " + warpErr;
        }
        try {
            String err = runGuestSetupOnce(ctx,
                    "127.0.0.1:" + CoreManager.STANDALONE_PORT, listener);
            if (err == null) return null;
            if (isTransportFailure(err)) {
                State.log("[app] proton guest: WARP route transport "
                        + "failure, retrying direct once");
                emitStage(listener, "direct_retry");
                String directErr = runGuestSetupOnce(ctx, "direct", listener);
                if (directErr == null) return null;
                return directErr + " | via WARP: " + err;
            }
            return err;
        } finally {
            // Release only our refcount; never stop a standalone
            // another flow (login/connect) may still be using.
            CoreManager.releaseStandalone();
        }
    }

    private static boolean isTransportFailure(String err) {
        String e = err.toLowerCase(java.util.Locale.US);
        return e.contains("transport") || e.contains("socks")
                || e.contains("timeout") || e.contains("timed out")
                || e.contains("eof") || e.contains("connection reset")
                || e.contains("connection refused")
                || e.contains("no such host") || e.contains("i/o timeout");
    }

    private static String runGuestSetupOnce(final Context ctx,
                                            String upstream,
                                            final GuestStageListener listener) {
        try {
            List<String> cmd = new ArrayList<String>();
            cmd.add(new File(ctx.getApplicationInfo().nativeLibraryDir,
                    "libproton.so").getAbsolutePath());
            cmd.add("guest-setup");
            cmd.add("--upstream"); cmd.add(upstream);
            cmd.add("--state-dir"); cmd.add(stateDir(ctx).getAbsolutePath());
            cmd.add("--device-json"); cmd.add(deviceJson(ctx));
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(ctx.getFilesDir());
            pb.redirectErrorStream(true);
            pb.environment().put("HOME", ctx.getFilesDir().getAbsolutePath());
            pb.environment().put("TMPDIR", ctx.getCacheDir().getAbsolutePath());
            final boolean[] ok = {false};
            final String[] failure = {""};
            final String[] lastStage = {""};
            // Generous timeout: HV puzzle wait alone is 300s in Go.
            int code = HelperProcess.run(pb, null, 420_000,
                    new HelperProcess.LineHandler() {
                        @Override public void onLine(String line) {
                            State.log(line);
                            if (line.contains("verification-required")) {
                                emitStage(listener, "verification");
                                Intent i = new Intent(ctx, VerifyActivity.class);
                                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                if (!"direct".equals(upstream)) {
                                    i.putExtra("socksPort",
                                            CoreManager.STANDALONE_PORT);
                                }
                                ctx.startActivity(i);
                            }
                            if (line.contains("guest-ready")) {
                                ok[0] = true;
                                emitStage(listener, "ready");
                            }
                            if (line.contains("hv-rejected")) {
                                emitStage(listener, "hv_restart");
                            }
                            int gi = line.indexOf("[proton] stage=");
                            if (gi >= 0) {
                                String rest = line.substring(
                                        gi + "[proton] stage=".length()).trim();
                                int sp = rest.indexOf(' ');
                                emitStage(listener, sp > 0
                                        ? rest.substring(0, sp) : rest);
                            }
                            int fi = line.indexOf("guest-setup failed:");
                            if (fi >= 0) failure[0] = line.substring(fi).trim();
                            int si = line.indexOf("[proton] stage=");
                            if (si >= 0) lastStage[0] = line.substring(si).trim();
                        }
                    });
            if (code == HelperProcess.TIMEOUT) {
                return "ساخت حساب مهمان پروتون مهلتش تمام شد (" + upstream
                        + ") — دوباره تلاش کن";
            }
            if (ok[0] && code == 0) return null;
            String detail = !failure[0].isEmpty() ? failure[0]
                    : ("exit=" + code
                       + (lastStage[0].isEmpty() ? "" : " last " + lastStage[0]));
            return "ساخت حساب مهمان پروتون نشد (" + upstream + "): "
                    + detail;
        } catch (Throwable t) {
            return "خطا در ساخت حساب پروتون (" + upstream + "): "
                    + t.getMessage();
        }
    }


    // ---------- signed-in Proton account (paid or free) ----------
    // Separate state directory from the guest session: adding or
    // removing an account never touches the guest account, and a
    // failed login leaves both untouched. proton_mode pref picks
    // which session connect/locations/ping use:
    // "guest" (default) | "manual" | "account".

    public static File accountDir(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "proton-account");
        dir.mkdirs();
        return dir;
    }

    public static boolean accountMode(Context ctx) {
        return "account".equals(ctx.getSharedPreferences(
                AetherVpnService.PREFS, Context.MODE_PRIVATE)
                .getString("proton_mode", "guest"));
    }

    /** State dir of the session currently selected for Proton. */
    public static File activeStateDir(Context ctx) {
        return accountMode(ctx) && accountExists(ctx)
                ? accountDir(ctx) : stateDir(ctx);
    }

    private static JSONObject accountState(Context ctx) {
        try {
            File f = new File(accountDir(ctx), "proton-state.json");
            if (!f.exists() || f.length() <= 50
                    || f.length() > 16 * 1024 * 1024) return null;
            JSONObject o = cachedStateJson(f);
            if (o == null) return null;
            return o.optBoolean("account", false)
                    && !o.optString("refreshToken", "").isEmpty()
                    && !o.optString("username", "").isEmpty() ? o : null;
        } catch (Throwable t) {
            return null;
        }
    }

    public static boolean accountExists(Context ctx) {
        return accountState(ctx) != null;
    }

    public static String accountUsername(Context ctx) {
        JSONObject o = accountState(ctx);
        return o == null ? "" : o.optString("username", "");
    }

    /** MaxTier from /vpn/v2: 0 = free, >0 = paid tiers. -1 = none. */
    public static int accountMaxTier(Context ctx) {
        JSONObject o = accountState(ctx);
        return o == null ? -1 : o.optInt("maxTier", 0);
    }

    public static boolean deleteAccount(Context ctx) {
        if (GUEST_SETUP_RUNNING.get()) return false;
        boolean ok = true;
        invalidateStateCache(accountDir(ctx));
        for (String name : new String[]{"proton-state.json",
                "verify-url.txt", "verify-result.json"}) {
            File f = new File(accountDir(ctx), name);
            if (f.exists() && !f.delete()) ok = false;
        }
        return ok;
    }

    /** Blocking; call from a background thread. Null on success,
     *  otherwise a Persian error. Markers the UI maps:
     *  "proton-2fa-required" (ask for the TOTP code and retry),
     *  "proton-fido2-only" (security-key-only account). Route:
     *  standalone WARP first like guest setup; one direct retry on
     *  transport failure only — never on wrong password/2FA/HV,
     *  so credentials are not replayed against a refusal.
     *  Credentials travel on stdin only, never argv or the log. */
    public static String runAccountLogin(final Context ctx,
            final String username, final String password,
            final String totp) {
        if (!GUEST_SETUP_RUNNING.compareAndSet(false, true)) {
            return "ورود پروتون همین حالا در حال انجام است — صبر کن";
        }
        try {
            String warpErr = CoreManager.acquireStandalone(
                    ctx, "proton account login");
            if (warpErr != null) {
                State.log("[app] proton account: standalone WARP "
                        + "unavailable (" + warpErr + "), trying direct");
                String directErr = runAccountLoginOnce(ctx, "direct",
                        username, password, totp);
                return directErr == null ? null
                        : directErr + " | WARP: " + warpErr;
            }
            try {
                String err = runAccountLoginOnce(ctx,
                        "127.0.0.1:" + CoreManager.STANDALONE_PORT,
                        username, password, totp);
                if (err == null) return null;
                if (isTransportFailure(err)) {
                    State.log("[app] proton account: WARP route "
                            + "transport failure, retrying direct once");
                    String directErr = runAccountLoginOnce(ctx, "direct",
                            username, password, totp);
                    return directErr == null ? null
                            : directErr + " | via WARP: " + err;
                }
                return err;
            } finally {
                CoreManager.releaseStandalone();
            }
        } finally {
            GUEST_SETUP_RUNNING.set(false);
        }
    }

    private static String runAccountLoginOnce(final Context ctx,
            final String upstream, String username, String password,
            String totp) {
        try {
            JSONObject input = new JSONObject();
            input.put("username", username);
            input.put("password", password);
            input.put("totp", totp == null ? "" : totp);
            List<String> cmd = new ArrayList<String>();
            cmd.add(new File(ctx.getApplicationInfo().nativeLibraryDir,
                    "libproton.so").getAbsolutePath());
            cmd.add("proton-login");
            cmd.add("--upstream"); cmd.add(upstream);
            cmd.add("--state-dir");
            cmd.add(accountDir(ctx).getAbsolutePath());
            cmd.add("--device-json"); cmd.add(deviceJson(ctx));
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(ctx.getFilesDir());
            pb.redirectErrorStream(true);
            pb.environment().put("HOME", ctx.getFilesDir().getAbsolutePath());
            pb.environment().put("TMPDIR", ctx.getCacheDir().getAbsolutePath());
            final boolean[] ok = {false};
            final String[] failure = {""};
            int code = HelperProcess.run(pb,
                    input.toString().getBytes("UTF-8"), 420_000,
                    new HelperProcess.LineHandler() {
                        @Override public void onLine(String line) {
                            State.log(line);
                            if (line.contains("verification-required")) {
                                Intent i = new Intent(ctx, VerifyActivity.class);
                                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                if (!"direct".equals(upstream)) {
                                    i.putExtra("socksPort",
                                            CoreManager.STANDALONE_PORT);
                                }
                                // HV files live in the account dir.
                                i.putExtra("stateDir",
                                        accountDir(ctx).getAbsolutePath());
                                ctx.startActivity(i);
                            }
                            if (line.contains("[proton-account]")) ok[0] = true;
                            int fi = line.indexOf("proton-login failed:");
                            if (fi >= 0) failure[0] = line.substring(fi).trim();
                        }
                    });
            if (code == HelperProcess.TIMEOUT) {
                return "ورود به حساب پروتون مهلتش تمام شد (" + upstream
                        + ") — دوباره تلاش کن";
            }
            if (ok[0] && code == 0 && accountExists(ctx)) return null;
            String detail = !failure[0].isEmpty() ? failure[0]
                    : "exit=" + code;
            return "ورود به حساب پروتون نشد (" + upstream + "): " + detail;
        } catch (Throwable t) {
            return "خطا در ورود به حساب پروتون (" + upstream + "): "
                    + t.getMessage();
        }
    }


    /** Distinct countries in the active session's cached server
     *  directory: {code, serverCount}. A paid account's directory
     *  carries its paid-tier countries, so location lists must come
     *  from here, not a static free-country list. Empty when no
     *  directory is cached yet (caller falls back). */
    public static List<String[]> activeCountries(Context ctx) {
        java.util.TreeMap<String, Integer> counts =
                new java.util.TreeMap<String, Integer>();
        try {
            File f = new File(activeStateDir(ctx), "proton-state.json");
            if (f.exists() && f.length() <= 16 * 1024 * 1024) {
                JSONObject o = cachedStateJson(f);
                org.json.JSONArray servers = o == null ? null
                        : o.optJSONArray("servers");
                if (servers != null) {
                    for (int i = 0; i < servers.length(); i++) {
                        JSONObject n = servers.optJSONObject(i);
                        if (n == null) continue;
                        String cc = n.optString("country", "")
                                .toUpperCase(Locale.US);
                        if (cc.length() == 2) {
                            Integer c = counts.get(cc);
                            counts.put(cc, c == null ? 1 : c + 1);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        List<String[]> out = new ArrayList<String[]>();
        for (java.util.Map.Entry<String, Integer> e : counts.entrySet()) {
            out.add(new String[]{e.getKey(), String.valueOf(e.getValue())});
        }
        return out;
    }

    /** Blocking; returns server JSON lines from the chain core cache. */
    public static List<JSONObject> listServers(Context ctx) {
        final List<JSONObject> out = new ArrayList<JSONObject>();
        try {
            List<String> cmd = new ArrayList<String>();
            cmd.add(new File(ctx.getApplicationInfo().nativeLibraryDir,
                    "libproton.so").getAbsolutePath());
            cmd.add("servers");
            cmd.add("--state-dir"); cmd.add(activeStateDir(ctx).getAbsolutePath());
            ProcessBuilder pb = new ProcessBuilder(cmd)
                    .directory(ctx.getFilesDir()).redirectErrorStream(true);
            HelperProcess.run(pb, null, 60_000,
                    new HelperProcess.LineHandler() {
                        @Override public void onLine(String line) {
                            if (line.startsWith("[proton-server] ")) {
                                try {
                                    out.add(new JSONObject(line.substring(16)));
                                } catch (Throwable ignored) {}
                            }
                        }
                    });
        } catch (Throwable ignored) {}
        return out;
    }
}
