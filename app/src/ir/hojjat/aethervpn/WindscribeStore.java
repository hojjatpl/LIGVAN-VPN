package ir.hojjat.aethervpn;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.io.File;
import java.io.FileWriter;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Windscribe state, encrypted at rest with an AndroidKeyStore AES-GCM key
 * that never leaves the device: the account session hash (from the
 * in-app login; the password itself is never stored) and, as a secondary
 * option, imported manual WireGuard configs.
 */
public class WindscribeStore {
    /** Up to ten Windscribe accounts; one active at a time. */
    public static final int MAX_ACCOUNTS = 10;
    private static final String KEY_ALIAS = "ligvan_windscribe";
    private static final String PREF = "windscribe_enc";

    public static class Entry {
        public String country;
        public String config;
    }

    /** One Windscribe account profile (session + plan + its countries). */
    public static class Profile {
        public String id;
        public String username;
        public String session;
        public String ikev2Session; // mobile type-4 session, beside extension session
        public JSONObject plan;
        public JSONArray countries;
        public boolean active;
        public boolean premium() {
            return plan != null && plan.optBoolean("premium", false);
        }
        public long used() { return plan == null ? 0 : plan.optLong("used", 0); }
        public long max() { return plan == null ? -1 : plan.optLong("max", -1); }
        public boolean exhausted() {
            return !premium() && max() > 0 && used() >= max();
        }
        public long remaining() {
            if (premium() || max() <= 0) return -1;
            return Math.max(0, max() - used());
        }
    }

    /** Migrate the legacy single session into the profiles array. */
    private static JSONArray profilesArray(JSONObject obj) {
        JSONArray arr = obj.optJSONArray("profiles");
        if (arr == null) arr = new JSONArray();
        String legacy = obj.optString("session", "");
        if (!legacy.isEmpty()) {
            boolean found = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && legacy.equals(o.optString("session", ""))) found = true;
            }
            if (!found) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("id", "p" + Math.abs(legacy.hashCode()));
                    o.put("username", obj.optString("username", ""));
                    o.put("session", legacy);
                    if (obj.optJSONObject("plan") != null) o.put("plan", obj.optJSONObject("plan"));
                    arr.put(o);
                    if (obj.optString("active_profile", "").isEmpty()) {
                        obj.put("active_profile", o.optString("id"));
                    }
                } catch (Throwable ignored) {}
            }
            obj.remove("session");
            obj.remove("plan");
        }
        try { obj.put("profiles", arr); } catch (Throwable ignored) {}
        return arr;
    }

    public static java.util.List<Profile> profiles(Context ctx) {
        JSONObject obj = loadJson(ctx);
        JSONArray arr = profilesArray(obj);
        String activeId = obj.optString("active_profile", "");
        java.util.List<Profile> out = new ArrayList<Profile>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null || o.optString("session", "").isEmpty()) continue;
            Profile pr = new Profile();
            pr.id = o.optString("id", "p" + i);
            pr.username = o.optString("username", "");
            pr.session = o.optString("session", "");
            pr.ikev2Session = o.optString("ikev2_session", "");
            pr.plan = o.optJSONObject("plan");
            pr.countries = o.optJSONArray("countries");
            pr.active = pr.id.equals(activeId) || (activeId.isEmpty() && out.isEmpty());
            out.add(pr);
        }
        return out;
    }

    public static Profile activeProfile(Context ctx) {
        for (Profile pr : profiles(ctx)) if (pr.active) return pr;
        return null;
    }

    public static boolean hasProfile(Context ctx) {
        return activeProfile(ctx) != null;
    }

    public static void setActiveProfile(Context ctx, String id) {
        JSONObject obj = loadJson(ctx);
        profilesArray(obj);
        try { obj.put("active_profile", id); } catch (Throwable ignored) {}
        saveJson(ctx, obj);
    }

    /** Per-profile chain cache (P2-H01): last-good/failed-hosts/
     *  cooldown of one account never leak into another. Legacy
     *  single cache migrates once to the active profile. */
    public static File cacheFile(Context ctx) {
        Profile pr = activeProfile(ctx);
        String suffix = pr == null ? "default"
                : pr.id.replaceAll("[^A-Za-z0-9_-]", "_");
        File f = new File(ctx.getFilesDir(),
                "windscribe-cache-" + suffix + ".json");
        File legacy = new File(ctx.getFilesDir(), "windscribe-cache.json");
        if (!f.exists() && legacy.exists() && pr != null) {
            try {
                java.nio.file.Files.copy(legacy.toPath(), f.toPath());
                legacy.delete();
                State.log("[windscribe] legacy cache migrated to active profile");
            } catch (Throwable ignored) {}
        }
        return f;
    }

    public static void removeProfile(Context ctx, String id) {
        JSONObject obj = loadJson(ctx);
        JSONArray arr = profilesArray(obj);
        JSONArray kept = new JSONArray();
        String nextActive = "";
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null || id.equals(o.optString("id", ""))) continue;
            kept.put(o);
            if (nextActive.isEmpty()) nextActive = o.optString("id", "");
        }
        try {
            obj.put("profiles", kept);
            if (id.equals(obj.optString("active_profile", ""))) {
                obj.put("active_profile", nextActive);
            }
        } catch (Throwable ignored) {}
        saveJson(ctx, obj);
        new File(ctx.getFilesDir(), "windscribe-cache-"
                + id.replaceAll("[^A-Za-z0-9_-]", "_") + ".json").delete();
    }

    public static JSONArray countries(Context ctx) {
        Profile pr = activeProfile(ctx);
        if (pr != null && pr.countries != null && pr.countries.length() > 0) {
            return pr.countries;
        }
        // Legacy global cache from before multi-profile.
        try {
            String legacy = ctx.getSharedPreferences(
                    AetherVpnService.PREFS, Context.MODE_PRIVATE)
                    .getString("ws_countries", "[]");
            return new JSONArray(legacy);
        } catch (Throwable t) {
            return new JSONArray();
        }
    }

    public static void saveCountries(Context ctx, JSONArray countries) {
        JSONObject obj = loadJson(ctx);
        JSONArray arr = profilesArray(obj);
        String activeId = obj.optString("active_profile", "");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && (activeId.isEmpty() || activeId.equals(o.optString("id", "")))) {
                try { o.put("countries", countries); } catch (Throwable ignored) {}
                break;
            }
        }
        saveJson(ctx, obj);
    }

    /**
     * If the active profile's quota is exhausted, switch to the next
     * profile that still has quota (or unknown/premium). Returns the
     * username switched to, or null when no switch happened.
     */
    public static String ensureUsableProfile(Context ctx) {
        java.util.List<Profile> list = profiles(ctx);
        Profile active = null;
        for (Profile pr : list) if (pr.active) active = pr;
        if (active == null || !active.exhausted()) return null;
        for (Profile pr : list) {
            if (!pr.id.equals(active.id) && !pr.exhausted()) {
                setActiveProfile(ctx, pr.id);
                State.log("[windscribe] active profile quota exhausted, "
                        + "switched to another profile");
                return pr.username;
            }
        }
        return null;
    }

    // H-14/M-10: locked fail-closed store (SecureStore); plaintext
    // cache kept for tab smoothness but TTL-bounded (60s) and
    // dropped on clear/logout, instead of living forever in heap.
    private static String cachedCipher;
    private static String cachedPlain;
    private static long cachedAtMs;
    private static final long CACHE_TTL_MS = 60_000;

    static void dropPlaintextCache() {
        synchronized (SecureStore.lockFor(KEY_ALIAS)) {
            cachedCipher = null; cachedPlain = null; cachedAtMs = 0;
        }
    }

    private static JSONObject loadJson(Context ctx) {
        synchronized (SecureStore.lockFor(KEY_ALIAS)) {
            String stored = ctx.getSharedPreferences(
                    AetherVpnService.PREFS, Context.MODE_PRIVATE)
                    .getString(PREF, "");
            if (stored != null && stored.equals(cachedCipher)
                    && cachedPlain != null
                    && System.currentTimeMillis() - cachedAtMs < CACHE_TTL_MS) {
                try { return new JSONObject(cachedPlain); }
                catch (Throwable ignored) { dropPlaintextCache(); }
            }
            String text = SecureStore.loadText(ctx, KEY_ALIAS, PREF);
            if (text == null || text.isEmpty()) {
                dropPlaintextCache();
                return new JSONObject();
            }
            try {
                JSONObject obj = new JSONObject(text);
                cachedCipher = stored;
                cachedPlain = text;
                cachedAtMs = System.currentTimeMillis();
                return obj;
            } catch (Throwable t) {
                dropPlaintextCache();
                return SecureStore.loadJson(ctx, KEY_ALIAS, PREF);
            }
        }
    }

    private static boolean saveJson(Context ctx, JSONObject obj) {
        synchronized (SecureStore.lockFor(KEY_ALIAS)) {
            boolean ok = SecureStore.saveJson(ctx, KEY_ALIAS, PREF, obj);
            if (ok) {
                cachedCipher = ctx.getSharedPreferences(
                        AetherVpnService.PREFS, Context.MODE_PRIVATE)
                        .getString(PREF, "");
                cachedPlain = obj.toString();
                cachedAtMs = System.currentTimeMillis();
            } else {
                dropPlaintextCache();
            }
            return ok;
        }
    }

    public static String username(Context ctx) {
        Profile pr = activeProfile(ctx);
        return pr == null ? loadJson(ctx).optString("username", "") : pr.username;
    }

    // ---- account session (session_auth_hash), same encrypted store ----

    /** Adds (or updates same-username) a profile and makes it active. */
    public static boolean saveSession(Context ctx, String username,
                                      String sessionHash, JSONObject plan) {
        JSONObject obj = loadJson(ctx);
        JSONArray arr = profilesArray(obj);
        try {
            JSONObject found = null;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && username != null
                        && username.equalsIgnoreCase(o.optString("username", ""))) {
                    found = o;
                    break;
                }
            }
            if (found == null) {
                if (arr.length() >= MAX_ACCOUNTS) return false;
                found = new JSONObject();
                found.put("id", "p" + System.currentTimeMillis());
                arr.put(found);
            }
            found.put("username", username);
            found.put("session", sessionHash);
            if (plan != null) found.put("plan", plan);
            obj.put("profiles", arr);
            obj.put("active_profile", found.optString("id"));
            obj.put("username", username);
        } catch (Throwable t) {
            return false;
        }
        return saveJson(ctx, obj);
    }

    public static String session(Context ctx) {
        Profile pr = activeProfile(ctx);
        return pr == null ? "" : pr.session;
    }

    /** Mobile (type 4) session for IKEv2, stored beside the
     *  extension session; empty until a mobile login exists. */
    public static String ikev2Session(Context ctx) {
        Profile pr = activeProfile(ctx);
        return pr == null || pr.ikev2Session == null ? "" : pr.ikev2Session;
    }

    public static boolean saveIkev2Session(Context ctx, String hash) {
        JSONObject obj = loadJson(ctx);
        JSONArray arr = profilesArray(obj);
        String activeId = obj.optString("active_profile", "");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && (activeId.isEmpty()
                    || activeId.equals(o.optString("id", "")))) {
                try { o.put("ikev2_session", hash); } catch (Throwable ignored) {}
                break;
            }
        }
        return saveJson(ctx, obj);
    }

    public static JSONObject plan(Context ctx) {
        Profile pr = activeProfile(ctx);
        return pr == null ? null : pr.plan;
    }

    public static void savePlan(Context ctx, JSONObject plan) {
        JSONObject obj = loadJson(ctx);
        JSONArray arr = profilesArray(obj);
        String activeId = obj.optString("active_profile", "");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && (activeId.isEmpty() || activeId.equals(o.optString("id", "")))) {
                try { o.put("plan", plan); } catch (Throwable ignored) {}
                break;
            }
        }
        saveJson(ctx, obj);
    }

    /** Removes the active profile (logout); others stay. */
    public static void clearSession(Context ctx) {
        dropPlaintextCache();
        Profile pr = activeProfile(ctx);
        if (pr != null) removeProfile(ctx, pr.id);
        // Legacy top-level WireGuard key (pre multi-profile) goes too.
        JSONObject obj = loadJson(ctx);
        if (obj.has("wg_private_key") || obj.has("wg_public_key")) {
            obj.remove("wg_private_key");
            obj.remove("wg_public_key");
            saveJson(ctx, obj);
        }
    }

    // ---- WireGuard device key (private key never leaves the device,
    //      never logged; same AndroidKeyStore-encrypted store) ----

    private static JSONObject activeProfileJson(JSONObject obj) {
        JSONArray arr = profilesArray(obj);
        String activeId = obj.optString("active_profile", "");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && (activeId.isEmpty()
                    || activeId.equals(o.optString("id", "")))) return o;
        }
        return null;
    }

    public static String wgPrivateKey(Context ctx) {
        JSONObject obj = loadJson(ctx);
        JSONObject pr = activeProfileJson(obj);
        String k = pr == null ? "" : pr.optString("wg_private_key", "");
        return k.isEmpty() ? obj.optString("wg_private_key", "") : k;
    }

    public static String wgPublicKey(Context ctx) {
        JSONObject obj = loadJson(ctx);
        JSONObject pr = activeProfileJson(obj);
        String k = pr == null ? "" : pr.optString("wg_public_key", "");
        return k.isEmpty() ? obj.optString("wg_public_key", "") : k;
    }

    public static boolean saveWgKey(Context ctx, String privateKey,
                                    String publicKey) {
        if (privateKey == null || privateKey.isEmpty()) return false;
        JSONObject obj = loadJson(ctx);
        JSONObject pr = activeProfileJson(obj);
        try {
            if (pr != null) {
                pr.put("wg_private_key", privateKey);
                if (publicKey != null) pr.put("wg_public_key", publicKey);
            } else {
                obj.put("wg_private_key", privateKey);
                if (publicKey != null) obj.put("wg_public_key", publicKey);
            }
        } catch (Throwable t) {
            return false;
        }
        return saveJson(ctx, obj);
    }

    /** Stable per-install device id sent on WireGuard key registration
     *  (official app sends a persisted random UUID). Not a secret. */
    public static String deviceId(Context ctx) {
        JSONObject obj = loadJson(ctx);
        String id = obj.optString("device_id", "");
        if (id.isEmpty()) {
            id = UUID.randomUUID().toString();
            try { obj.put("device_id", id); } catch (Throwable ignored) {}
            saveJson(ctx, obj);
        }
        return id;
    }

    public static List<Entry> entries(Context ctx) {
        List<Entry> out = new ArrayList<Entry>();
        JSONArray arr = loadJson(ctx).optJSONArray("configs");
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            Entry e = new Entry();
            e.country = o.optString("country", "");
            e.config = o.optString("config", "");
            if (!e.country.isEmpty() && e.config.contains("PrivateKey")) out.add(e);
        }
        return out;
    }

    /** Adds (or replaces same endpoint) one config. Returns error or null. */
    public static String add(Context ctx, String username, String country, String config) {
        country = country == null ? "" : country.trim().toUpperCase();
        if (!country.matches("[A-Z]{2}")) return "کد کشور دو حرفی لازم است (مثل CA یا NL)";
        if (config != null && config.length() > 64 * 1024) {
            return "کانفیگ بیش از حد بزرگ است";
        }
        if (entries(ctx).size() >= 50) return "تعداد کانفیگ‌ها به سقف رسیده است";
        if (config == null || !config.contains("PrivateKey") || !config.contains("Endpoint")) {
            return "کانفیگ کامل نیست — PrivateKey و Endpoint لازم است";
        }
        JSONObject obj = loadJson(ctx);
        try {
            if (username != null && !username.trim().isEmpty()) {
                obj.put("username", username.trim());
            }
            JSONArray arr = obj.optJSONArray("configs");
            if (arr == null) arr = new JSONArray();
            String endpoint = endpointOf(config);
            JSONArray kept = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && endpoint.equals(endpointOf(o.optString("config", "")))) {
                    continue; // replace same server
                }
                kept.put(o);
            }
            JSONObject e = new JSONObject();
            e.put("country", country);
            e.put("config", config.trim());
            kept.put(e);
            obj.put("configs", kept);
        } catch (Throwable t) {
            return "ذخیره نشد: " + t.getMessage();
        }
        return saveJson(ctx, obj) ? null : "ذخیره رمزنگاری‌شده نشد";
    }

    public static void removeCountry(Context ctx, String country) {
        JSONObject obj = loadJson(ctx);
        JSONArray arr = obj.optJSONArray("configs");
        if (arr == null) return;
        JSONArray kept = new JSONArray();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && !country.equalsIgnoreCase(o.optString("country", ""))) {
                kept.put(o);
            }
        }
        try { obj.put("configs", kept); } catch (Throwable ignored) {}
        saveJson(ctx, obj);
    }

    /** "Delete all configs" only (P2-H02 preview): account
     *  profiles/sessions stay; decrypted .conf dir goes. */
    public static boolean clearConfigs(Context ctx) {
        JSONObject obj = loadJson(ctx);
        obj.remove("configs");
        boolean ok = saveJson(ctx, obj);
        deleteTree(new File(ctx.getFilesDir(), "windscribe"));
        return ok;
    }

    /** L-09 full wipe: encrypted store + KeyStore key + plaintext
     *  cache + decrypted .conf dir + chain cache file. */
    public static boolean clear(Context ctx) {
        dropPlaintextCache();
        boolean ok = SecureStore.clear(ctx, KEY_ALIAS, PREF);
        deleteTree(new File(ctx.getFilesDir(), "windscribe"));
        File[] files = ctx.getFilesDir().listFiles();
        if (files != null) for (File f : files) {
            if (f.getName().startsWith("windscribe-cache")
                    && f.getName().endsWith(".json")) f.delete();
        }
        return ok;
    }

    static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        f.delete();
    }

    private static String endpointOf(String config) {
        for (String line : config.split("\n")) {
            String t = line.trim();
            if (t.toLowerCase().startsWith("endpoint")) {
                int eq = t.indexOf('=');
                if (eq >= 0) return t.substring(eq + 1).trim();
            }
        }
        return "";
    }

    /** Writes decrypted configs to a private dir for the chain core. */
    public static File writeConfigDir(Context ctx) throws Exception {
        File dir = new File(ctx.getFilesDir(), "windscribe");
        dir.mkdirs();
        dir.setReadable(false, false); dir.setReadable(true, true);
        dir.setWritable(false, false); dir.setWritable(true, true);
        dir.setExecutable(false, false); dir.setExecutable(true, true);
        File[] old = dir.listFiles();
        if (old != null) for (File f : old) f.delete();
        List<Entry> list = entries(ctx);
        for (int i = 0; i < list.size(); i++) {
            Entry e = list.get(i);
            File f = new File(dir, e.country + "-" + (i + 1) + ".conf");
            // 0600 BEFORE any secret content lands (H-02).
            f.createNewFile();
            f.setReadable(false, false); f.setReadable(true, true);
            f.setWritable(false, false); f.setWritable(true, true);
            FileWriter fw = new FileWriter(f);
            fw.write(e.config);
            fw.close();
        }
        return dir;
    }
}
