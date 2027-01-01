package ir.hojjat.aethervpn;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.security.KeyStore;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONObject;

/**
 * H-14: one locked, fail-closed AndroidKeyStore-encrypted store.
 * Format is unchanged from the per-helper copies (base64 of
 * IV||AES-GCM ciphertext in prefs), so existing accounts decrypt
 * as-is. Rules:
 *  - every load/save for an alias runs under that alias's lock;
 *  - key creation is synchronized (no alias overwrite race);
 *  - a decrypt/parse failure marks the alias corrupt and save()
 *    then REFUSES to overwrite the ciphertext (fail-closed) until
 *    an explicit clear() — a transient KeyStore error can no
 *    longer wipe every account on the next save;
 *  - credential saves commit() and report the real result.
 */
final class SecureStore {
    private SecureStore() {}

    private static final Map<String, Object> LOCKS = new HashMap<String, Object>();
    private static final Map<String, Boolean> CORRUPT = new HashMap<String, Boolean>();

    // v2.23 perf: sheet open/refresh called loadJson ~10x, each
    // paying an AndroidKeyStore load + AES-GCM decrypt. Cache the
    // SecretKey per alias and the decrypted text per alias+pref.
    // A text hit is only served when the pref's current ciphertext
    // is byte-for-byte the one that was decrypted, so any write
    // (ours or external) misses and re-decrypts; save()/clear()
    // also invalidate explicitly. ConcurrentHashMap because
    // different aliases run under different locks. Plaintext is
    // retained in memory only, never logged. loadJson still
    // parses a fresh JSONObject per call (callers mutate it).
    private static final Map<String, SecretKey> KEY_CACHE =
            new ConcurrentHashMap<String, SecretKey>();
    private static final Map<String, CachedText> TEXT_CACHE =
            new ConcurrentHashMap<String, CachedText>();

    private static final class CachedText {
        final String ciphertext;
        final String text;
        CachedText(String ciphertext, String text) {
            this.ciphertext = ciphertext;
            this.text = text;
        }
    }

    private static String textCacheKey(String alias, String pref) {
        return alias + '\0' + pref;
    }

    static Object lockFor(String alias) {
        synchronized (LOCKS) {
            Object l = LOCKS.get(alias);
            if (l == null) { l = new Object(); LOCKS.put(alias, l); }
            return l;
        }
    }

    private static SecretKey key(String alias) throws Exception {
        synchronized (lockFor(alias)) {
            SecretKey cached = KEY_CACHE.get(alias);
            if (cached != null) return cached;
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            SecretKey k;
            if (ks.containsAlias(alias)) {
                k = (SecretKey) ks.getKey(alias, null);
            } else {
                KeyGenerator gen = KeyGenerator.getInstance(
                        KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
                gen.init(new KeyGenParameterSpec.Builder(alias,
                        KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build());
                k = gen.generateKey();
            }
            // Never cache null: a present-but-null key must keep
            // failing at Cipher.init exactly as before.
            if (k != null) KEY_CACHE.put(alias, k);
            return k;
        }
    }

    /** Decrypted text, "" when absent, null when present-but-unreadable. */
    static String loadText(Context ctx, String alias, String pref) {
        synchronized (lockFor(alias)) {
            try {
                String enc = ctx.getSharedPreferences(
                        AetherVpnService.PREFS, Context.MODE_PRIVATE)
                        .getString(pref, "");
                if (enc == null || enc.isEmpty()) {
                    TEXT_CACHE.remove(textCacheKey(alias, pref));
                    return "";
                }
                CachedText hit = TEXT_CACHE.get(textCacheKey(alias, pref));
                if (hit != null && enc.equals(hit.ciphertext)) {
                    // Same ciphertext that already decrypted fine:
                    // same outcome as re-decrypting it.
                    CORRUPT.put(alias, Boolean.FALSE);
                    return hit.text;
                }
                byte[] raw = Base64.decode(enc, Base64.NO_WRAP);
                Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                c.init(Cipher.DECRYPT_MODE, key(alias),
                        new GCMParameterSpec(128, raw, 0, 12));
                String text = new String(
                        c.doFinal(raw, 12, raw.length - 12), "UTF-8");
                TEXT_CACHE.put(textCacheKey(alias, pref),
                        new CachedText(enc, text));
                CORRUPT.put(alias, Boolean.FALSE);
                return text;
            } catch (Throwable t) {
                // Fail-closed exactly as before; also drop both
                // caches so the next attempt reloads the key from
                // the KeyStore instead of trusting a stale handle.
                TEXT_CACHE.remove(textCacheKey(alias, pref));
                KEY_CACHE.remove(alias);
                CORRUPT.put(alias, Boolean.TRUE);
                State.log("[app] secure store " + alias
                        + " unreadable (" + t.getClass().getSimpleName()
                        + "); ciphertext preserved, saves refused");
                return null;
            }
        }
    }

    static boolean saveText(Context ctx, String alias, String pref, String text) {
        synchronized (lockFor(alias)) {
            if (Boolean.TRUE.equals(CORRUPT.get(alias))) {
                State.log("[app] secure store " + alias
                        + " save refused: existing ciphertext unreadable");
                return false;
            }
            try {
                Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                c.init(Cipher.ENCRYPT_MODE, key(alias));
                byte[] iv = c.getIV();
                byte[] body = c.doFinal(text.getBytes("UTF-8"));
                byte[] raw = new byte[iv.length + body.length];
                System.arraycopy(iv, 0, raw, 0, iv.length);
                System.arraycopy(body, 0, raw, iv.length, body.length);
                boolean ok = ctx.getSharedPreferences(
                        AetherVpnService.PREFS, Context.MODE_PRIVATE)
                        .edit()
                        .putString(pref, Base64.encodeToString(raw, Base64.NO_WRAP))
                        .commit();
                if (ok) {
                    // Ciphertext changed; next load re-decrypts
                    // (ciphertext-equality would miss anyway).
                    TEXT_CACHE.remove(textCacheKey(alias, pref));
                } else {
                    State.log("[app] secure store " + alias + " commit failed");
                }
                return ok;
            } catch (Throwable t) {
                KEY_CACHE.remove(alias);
                State.log("[app] secure store " + alias + " save failed ("
                        + t.getClass().getSimpleName() + ")");
                return false;
            }
        }
    }

    static JSONObject loadJson(Context ctx, String alias, String pref) {
        // Fresh parse per call even on a text-cache hit: callers
        // mutate the returned object before saveJson.
        String text = loadText(ctx, alias, pref);
        if (text == null || text.isEmpty()) return new JSONObject();
        try {
            return new JSONObject(text);
        } catch (Throwable t) {
            synchronized (lockFor(alias)) { CORRUPT.put(alias, Boolean.TRUE); }
            State.log("[app] secure store " + alias
                    + " JSON corrupt; ciphertext preserved, saves refused");
            return new JSONObject();
        }
    }

    static boolean saveJson(Context ctx, String alias, String pref, JSONObject obj) {
        return saveText(ctx, alias, pref, obj.toString());
    }

    /** Explicit wipe: the only way past a corrupt store. Also drops
     *  the KeyStore key so no orphan ciphertext/key pair remains. */
    static boolean clear(Context ctx, String alias, String pref) {
        synchronized (lockFor(alias)) {
            boolean ok = ctx.getSharedPreferences(
                    AetherVpnService.PREFS, Context.MODE_PRIVATE)
                    .edit().remove(pref).commit();
            // Drop cached plaintext and the key handle: the key
            // is deleted below, so a cached handle must never
            // encrypt new data no future process could decrypt.
            // Key deletion is alias-wide, so evict every pref
            // cached under this alias, not just the cleared one.
            for (String k : TEXT_CACHE.keySet()) {
                if (k.startsWith(alias + '\0')) TEXT_CACHE.remove(k);
            }
            KEY_CACHE.remove(alias);
            CORRUPT.put(alias, Boolean.FALSE);
            try {
                KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
                ks.load(null);
                if (ks.containsAlias(alias)) ks.deleteEntry(alias);
            } catch (Throwable ignored) {}
            return ok;
        }
    }
}
