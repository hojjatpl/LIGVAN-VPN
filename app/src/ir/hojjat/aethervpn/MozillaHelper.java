package ir.hojjat.aethervpn;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.net.HttpURLConnection;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Mozilla (Firefox VPN) account side, researched from
 * 120hdd/ovpn-pin (Relay, MIT). Sign-in happens only on Mozilla's
 * own page in a WebView (Settings); the session token it leaves is
 * traded here for an OAuth refresh token for the VPN scope and then
 * spent. Only refresh/access tokens are kept, encrypted with an
 * AndroidKeyStore AES-GCM key; the password never reaches this app.
 * Fastly answers Mozilla account calls from the bare line with an
 * empty 406 (v1.68-v1.71, every route). Root cause: our package
 * bypasses the TUN, so the sign-in WebView and platform HTTPS
 * left direct even while Proton/WARP was connected, and Android
 * HttpURLConnection ignores Proxy.Type.SOCKS for HTTPS. Relay
 * works because it lends the live connection to both the page
 * (ProxyController override to a loopback HTTP proxy) and the
 * token API (Proxy.Type.HTTP to the same kind of proxy). v1.72
 * lent the page too, but still 406ed with Proton/Switzerland in
 * both apps while Relay added the account easily, so v1.73
 * eliminates every remaining request difference: the token trade
 * is Relay's platform HttpURLConnection through LoopbackProxy
 * first (exact UA/Accept/Content-Type and Go-marshal alphabetical
 * JSON), direct platform second, WebView fetch() only last.
 * Java computes the HAWK header; the session token itself never
 * enters JS.
 * The exit itself is a separate DIRECT path in the chain core
 * (mozilla-connect): never through Aether/WARP, never chained.
 */
public class MozillaHelper {
    private static final String KEY_ALIAS = "ligvan_mozilla";
    private static final String PREF = "mozilla_enc";
    private static final String FX_API = "https://api.accounts.firefox.com";
    private static final String FX_API_HOST = "api.accounts.firefox.com";
    private static final String GUARDIAN = "https://vpn.mozilla.org";
    private static final String SERVER_LIST =
            "https://firefox.settings.services.mozilla.com/v1/buckets/main"
            + "/collections/vpn-serverlist/records";
    // Firefox's own OAuth client and the scope its VPN asks for.
    private static final String CLIENT_ID = "5882386c6d801776";
    // Firefox Android client (Alireza 177-fix Fix A, mirroring the
    // real Firefox Android VPN flow: /oauth path, entrypoint
    // vpn_integration_android_menu, keys_jwk, no redirect_uri).
    private static final String ANDROID_CLIENT_ID = "a2270f727f45f648";
    // Primary OAuth token host (Relay/Foxy); api host is fallback.
    private static final String OAUTH_API =
            "https://oauth.accounts.firefox.com";
    private static final String OAUTH_API_HOST =
            "oauth.accounts.firefox.com";
    private static final String SCOPE =
            "profile https://identity.mozilla.com/apps/vpn";
    // Sign-in WebView sends the default Android WebView UA with no
    // override (v1.94, Relay parity): the old spoofed Firefox/Gecko
    // UA inside Chromium mismatched the real engine/TLS identity
    // and FxA blocked account/create with 406 on an IP where
    // Relay's stock UA worked.
    // Platform OAuth/control-plane UA (Relay/Foxy parity,
    // relay-correction patch): scripted platform calls identify as Mozilla VPN,
    // Accept */*, Accept-Encoding identity. Do not mix the two.
    private static String platformUa() {
        return "MozillaVPN/2.24.0 (sys:android "
                + android.os.Build.VERSION.RELEASE + ")";
    }
    // Registered redirect for this Firefox OAuth client (FxA
    // webchannel flow): the page navigates to this urn with
    // ?code=&state= and the WebView intercepts it before load.
    static final String OAUTH_REDIRECT =
            "urn:ietf:wg:oauth:2.0:oob:oauth-redirect-webchannel";
    private static final String PROFILE_API =
            "https://profile.accounts.firefox.com/v1/profile";

    /** One OAuth authorization-code + PKCE attempt (v1.77). */
    public static class OAuthAttempt {
        public String verifier;
        public String state;
        public String authorizeUrl;
        public String clientId;
        public boolean androidClient;
        public String paramNames;
    }

    private static String b64Url(byte[] raw) {
        return Base64.encodeToString(raw,
                Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    /** EC P-256 public JWK, base64url, for keys_jwk (Fix A). */
    private static String keysJwk() throws Exception {
        java.security.KeyPairGenerator gen =
                java.security.KeyPairGenerator.getInstance("EC");
        gen.initialize(new java.security.spec.ECGenParameterSpec(
                "secp256r1"));
        java.security.interfaces.ECPublicKey pub =
                (java.security.interfaces.ECPublicKey)
                        gen.generateKeyPair().getPublic();
        java.security.spec.ECPoint w = pub.getW();
        byte[] x = new byte[32], y = new byte[32];
        byte[] xb = w.getAffineX().toByteArray();
        byte[] yb = w.getAffineY().toByteArray();
        System.arraycopy(xb, Math.max(0, xb.length - 32), x,
                Math.max(0, 32 - xb.length), Math.min(32, xb.length));
        System.arraycopy(yb, Math.max(0, yb.length - 32), y,
                Math.max(0, 32 - yb.length), Math.min(32, yb.length));
        String jwk = "{\"kty\":\"EC\",\"crv\":\"P-256\",\"x\":\""
                + b64Url(x) + "\",\"y\":\"" + b64Url(y) + "\"}";
        return b64Url(jwk.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Fresh PKCE verifier/state + Mozilla authorize URL (v1.79,
     * Alireza patches). Primary mirrors Firefox Android exactly
     * (177-fix Fix A): /oauth path, Android client, entrypoint
     * vpn_integration_android_menu, scope apps/vpn+profile+
     * oldsync, keys_jwk, context=oauth_webchannel_v1 last, NO
     * redirect_uri. Fallback is the desktop client done right
     * (Fix B / PKCE patch): /authorization, explicit scope,
     * entrypoint, still no redirect_uri. Result returns via the
     * WebChannel fxaccounts:oauth_login message (SettingsScreen
     * bridge), not a redirect navigation or session scrape.
     * Verifier 43 random bytes, state 16 (app-services sizes).
     */
    public static OAuthAttempt newOAuthAttempt(boolean androidClient)
            throws Exception {
        SecureRandom rnd = new SecureRandom();
        byte[] v = new byte[43]; rnd.nextBytes(v);
        byte[] st = new byte[16]; rnd.nextBytes(st);
        OAuthAttempt a = new OAuthAttempt();
        a.verifier = b64Url(v);
        a.state = b64Url(st);
        a.androidClient = androidClient;
        java.security.MessageDigest sha =
                java.security.MessageDigest.getInstance("SHA-256");
        String challenge = b64Url(sha.digest(
                a.verifier.getBytes(StandardCharsets.UTF_8)));
        if (androidClient) {
            a.clientId = ANDROID_CLIENT_ID;
            a.paramNames = "action,response_type,entrypoint,service,"
                    + "client_id,scope,state,code_challenge_method,"
                    + "code_challenge,access_type,keys_jwk,context";
            a.authorizeUrl = "https://accounts.firefox.com/oauth"
                    + "?action=email&response_type=code"
                    + "&entrypoint=vpn_integration_android_menu"
                    + "&service=vpn"
                    + "&client_id=" + ANDROID_CLIENT_ID
                    + "&scope=https%3A%2F%2Fidentity.mozilla.com"
                    + "%2Fapps%2Fvpn%2Bprofile%2Bhttps%3A%2F%2F"
                    + "identity.mozilla.com%2Fapps%2Foldsync"
                    + "&state=" + a.state
                    + "&code_challenge_method=S256"
                    + "&code_challenge=" + challenge
                    + "&access_type=offline"
                    + "&keys_jwk=" + keysJwk()
                    + "&context=oauth_webchannel_v1";
        } else {
            a.clientId = CLIENT_ID;
            a.paramNames = "action,response_type,entrypoint,service,"
                    + "client_id,state,code_challenge_method,"
                    + "code_challenge,access_type,scope,context";
            a.authorizeUrl = "https://accounts.firefox.com/authorization"
                    + "?action=email&response_type=code"
                    + "&entrypoint=ligvan_mozilla"
                    + "&service=vpn"
                    + "&client_id=" + CLIENT_ID
                    + "&state=" + a.state
                    + "&code_challenge_method=S256"
                    + "&code_challenge=" + challenge
                    + "&access_type=offline"
                    + "&scope=profile%20https%3A%2F%2F"
                    + "identity.mozilla.com%2Fapps%2Fvpn"
                    + "&context=oauth_webchannel_v1";
        }
        return a;
    }

    /**
     * Exchange the authorization code for VPN tokens (PKCE).
     * Order matters for Fastly 406 (Alireza PKCE patch): in-page
     * fetch FIRST, while the WebView is still on
     * accounts.firefox.com with the same route + cookies +
     * challenge state that just completed login
     * (credentials:include, no custom headers beyond
     * Content-Type). The code is single-use: if any attempt gets
     * an HTTP response (even 406) the same code is never retried
     * on another route; platform HTTPS (oauth host primary) is
     * only for a fetch that threw before any response. Body has
     * no redirect_uri/scope/ttl (app-services UsingCode shape).
     * If the code path fails and the WebChannel also handed us a
     * sessionToken, fall back to the Relay/Foxy sequence
     * (verified poll + fxa-credentials, oauth host primary).
     * Scope must contain apps/vpn. Code/verifier/tokens/session
     * are never logged.
     */
    public static void exchangeOAuthCode(Context ctx, String code,
                                         String verifier,
                                         String clientId,
                                         WebFetch web,
                                         String sessionFallback,
                                         String email)
            throws Exception {
        String payload = "{\"client_id\":\"" + clientId
                + "\",\"code\":" + JSONObject.quote(code)
                + ",\"code_verifier\":" + JSONObject.quote(verifier)
                + ",\"grant_type\":\"authorization_code\"}";
        Resp r = null;
        String route = "none";
        if (web != null) {
            // Sanitized stage log BEFORE the fetch (v1.82): the
            // v1.81 log could not distinguish "exchange never
            // started" from "fetch hung", because only the
            // post-response stage was logged.
            State.log("[mozilla] oauth stage=token-fetch route=webview");
            WebResult w = web.post(FX_API + "/v1/oauth/token", null,
                    payload);
            if (w != null && w.status > 0) {
                r = respOf(w);
                r.route = "webview";
                r.bodyLen = w.body == null ? 0 : w.body.length();
                route = "webview";
            } else {
                State.log("[mozilla] oauth stage=token-fetch"
                        + " route=webview-failed");
            }
        }
        if (r == null) {
            // Fetch threw / no WebView: no HTTP response seen, so
            // the code is unspent; platform primary host only.
            r = https("POST", OAUTH_API + "/v1/token", payload, null,
                    null, "/v1/token", OAUTH_API_HOST);
            route = "platform";
        }
        logStage("token", route, r);
        if (r.status < 400) {
            String scope = r.json.optString("scope", "");
            boolean scopeOk = false;
            for (String tok : scope.split("\\s+")) {
                if (tok.equals("https://identity.mozilla.com/apps/vpn")
                        || tok.equals("identity.mozilla.com/apps/vpn")) {
                    scopeOk = true;
                }
            }
            if (!scopeOk) {
                throw new Exception(
                        "موزیلا دسترسی VPN نداد (scope) — دوباره تلاش کن");
            }
            String access = r.json.optString("access_token", "");
            String mail = email == null ? "" : email;
            if (mail.isEmpty()) {
                try {
                    Resp pr = https("GET", PROFILE_API, null,
                            "Bearer " + access, null, null);
                    if (pr.status == 200) {
                        mail = pr.json.optString("email", "");
                    }
                } catch (Throwable ignored) {}
            }
            storeTokens(ctx, r.json, "", mail, clientId);
            return;
        }
        // Code spent or rejected. Relay/Foxy fallback only with a
        // WebChannel sessionToken (never scraped here).
        if (sessionFallback != null
                && sessionFallback.matches("[0-9a-f]{64}")) {
            completeSignIn(ctx, sessionFallback,
                    email == null ? "" : email, web);
            return;
        }
        throw new Exception(any406(r)
                ? "ورود موزیلا کامل نشد — موزیلا این مسیر را رد کرد (406)؛ دوباره وارد شو ("
                        + detailOf(r, "oauth") + ")"
                : "ورود موزیلا کامل نشد — دوباره تلاش کن ("
                        + detailOf(r, "oauth") + ")");
    }

    public static class Server {
        public String country, name, city, host;
        public int port;
    }

    /** Result of one fetch() inside the sign-in WebView. */
    public static class WebResult {
        public int status;      // 0 when the fetch itself failed
        public String body = "";
        public String error = "";
    }

    /**
     * Runs one FxA POST as fetch() in the sign-in page (Chromium
     * TLS). Only the HAWK Authorization header and the JSON payload
     * cross into JS — never the session token. Blocking; called off
     * the main thread.
     */
    public interface WebFetch {
        WebResult post(String url, String authorization, String payload);
    }

    // ------------------------------------------------------------ store

    // H-14: locked fail-closed store; format unchanged.
    private static JSONObject loadJson(Context ctx) {
        return SecureStore.loadJson(ctx, KEY_ALIAS, PREF);
    }

    private static boolean saveJson(Context ctx, JSONObject obj) {
        return SecureStore.saveJson(ctx, KEY_ALIAS, PREF, obj);
    }

    /** Up to ten Mozilla accounts; one active at a time. */
    public static final int MAX_ACCOUNTS = 10;

    /** One Mozilla account (tokens only; password never reaches us). */
    public static class Account {
        public String id;
        public String email;
        public boolean active;
        public String exhaustedMonth = "";
        // v2.31 Guardian quota (bytes); -1 = unknown yet.
        public long quotaMax = -1;
        public long quotaRemaining = -1;
        public String quotaReset = "";
        public long quotaAt = 0;
        public boolean exhausted() {
            return currentMonth().equals(exhaustedMonth);
        }
    }

    private static String currentMonth() {
        java.text.SimpleDateFormat f =
                new java.text.SimpleDateFormat("yyyy-MM",
                        java.util.Locale.US);
        f.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        return f.format(new java.util.Date());
    }

    /** Migrate the legacy single account into the accounts array.
     *  The server list stays global (same for every account). */
    private static JSONArray accountsArray(JSONObject obj) {
        JSONArray arr = obj.optJSONArray("accounts");
        if (arr == null) arr = new JSONArray();
        String legacy = obj.optString("refresh", "");
        if (!legacy.isEmpty()) {
            boolean found = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && legacy.equals(
                        o.optString("refresh", ""))) found = true;
            }
            if (!found) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("id", "m" + Math.abs(legacy.hashCode()));
                    o.put("email", obj.optString("email", ""));
                    o.put("refresh", legacy);
                    o.put("access", obj.optString("access", ""));
                    o.put("access_exp", obj.optLong("access_exp", 0));
                    o.put("client_id", obj.optString("client_id", ""));
                    arr.put(o);
                    if (obj.optString("active_mozilla", "").isEmpty()) {
                        obj.put("active_mozilla", o.optString("id"));
                    }
                } catch (Throwable ignored) {}
            }
            obj.remove("refresh");
            obj.remove("access");
            obj.remove("access_exp");
            obj.remove("email");
            obj.remove("client_id");
            obj.remove("pass");
            obj.remove("pass_exp");
        }
        try { obj.put("accounts", arr); } catch (Throwable ignored) {}
        return arr;
    }

    private static JSONObject activeAccountJson(JSONObject obj) {
        JSONArray arr = accountsArray(obj);
        String activeId = obj.optString("active_mozilla", "");
        JSONObject first = null;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null || o.optString("refresh", "").isEmpty()) continue;
            if (first == null) first = o;
            if (o.optString("id", "").equals(activeId)) return o;
        }
        return first;
    }

    public static List<Account> accounts(Context ctx) {
        JSONObject obj = loadJson(ctx);
        JSONArray arr = accountsArray(obj);
        JSONObject active = activeAccountJson(obj);
        String activeId = active == null ? "" : active.optString("id", "");
        List<Account> out = new ArrayList<Account>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null || o.optString("refresh", "").isEmpty()) continue;
            Account a = new Account();
            a.id = o.optString("id", "m" + i);
            a.email = o.optString("email", "");
            a.exhaustedMonth = o.optString("exhausted_month", "");
            a.quotaMax = o.optLong("quota_max", -1);
            a.quotaRemaining = o.optLong("quota_remaining", -1);
            a.quotaReset = o.optString("quota_reset", "");
            a.quotaAt = o.optLong("quota_at", 0);
            a.active = a.id.equals(activeId);
            out.add(a);
        }
        return out;
    }

    public static void setActiveAccount(Context ctx, String id) {
        JSONObject obj = loadJson(ctx);
        accountsArray(obj);
        try { obj.put("active_mozilla", id); } catch (Throwable ignored) {}
        saveJson(ctx, obj);
    }

    /**
     * If the active account's monthly quota is exhausted, switch
     * to the next account that still has quota. Returns the email
     * switched to, or null when no switch happened.
     */
    public static String ensureUsableAccount(Context ctx) {
        List<Account> list = accounts(ctx);
        Account active = null;
        for (Account a : list) if (a.active) active = a;
        if (active == null || !active.exhausted()) return null;
        for (Account a : list) {
            if (!a.id.equals(active.id) && !a.exhausted()) {
                setActiveAccount(ctx, a.id);
                State.log("[mozilla] active account quota exhausted, "
                        + "switched to another account");
                return a.email;
            }
        }
        return null;
    }

    /** Mark the active account exhausted for this month and switch
     *  to the next usable one. Returns its email, or null. */
    private static String markExhaustedAndSwitch(Context ctx) {
        JSONObject obj = loadJson(ctx);
        JSONObject active = activeAccountJson(obj);
        if (active == null) return null;
        try {
            active.put("exhausted_month", currentMonth());
        } catch (Throwable ignored) {}
        saveJson(ctx, obj);
        State.log("[mozilla] monthly quota exhausted for active account");
        return ensureUsableAccount(ctx);
    }

    public static boolean signedIn(Context ctx) {
        JSONObject obj = loadJson(ctx);
        JSONObject active = activeAccountJson(obj);
        return active != null
                && !active.optString("refresh", "").isEmpty();
    }

    public static String email(Context ctx) {
        JSONObject obj = loadJson(ctx);
        JSONObject active = activeAccountJson(obj);
        return active == null ? "" : active.optString("email", "");
    }

    /** Remove one account; the next usable one becomes active.
     *  Server-side revoke is best-effort in the background. */
    public static boolean removeAccount(final Context ctx, String id) {
        JSONObject obj = loadJson(ctx);
        JSONArray arr = accountsArray(obj);
        JSONArray kept = new JSONArray();
        String refresh = "", access = "";
        boolean wasActive = id.equals(
                obj.optString("active_mozilla", ""));
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            if (id.equals(o.optString("id", ""))) {
                refresh = o.optString("refresh", "");
                access = o.optString("access", "");
                continue;
            }
            kept.put(o);
        }
        try {
            obj.put("accounts", kept);
            if (wasActive) {
                // Prefer the next account that still has quota.
                String next = "";
                for (int i = 0; i < kept.length(); i++) {
                    JSONObject o = kept.optJSONObject(i);
                    if (o == null) continue;
                    if (next.isEmpty()) next = o.optString("id", "");
                    if (!currentMonth().equals(
                            o.optString("exhausted_month", ""))) {
                        next = o.optString("id", "");
                        break;
                    }
                }
                obj.put("active_mozilla", next);
            }
            if (kept.length() == 0) obj.remove("servers");
        } catch (Throwable ignored) {}
        boolean ok = saveJson(ctx, obj);
        final String fRefresh = refresh, fAccess = access;
        if (!fRefresh.isEmpty() || !fAccess.isEmpty()) {
            new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        String token = !fRefresh.isEmpty()
                                ? fRefresh : fAccess;
                        if (!token.isEmpty()) {
                            JSONObject body = new JSONObject();
                            body.put("token", token);
                            https("POST", FX_API + "/v1/oauth/destroy",
                                    body.toString(),
                                    fAccess.isEmpty() ? null
                                            : "Bearer " + fAccess,
                                    null, "/v1/oauth/destroy");
                        }
                    } catch (Throwable ignored) {}
                }
            }, "mozilla-revoke").start();
        }
        if (kept.length() == 0) {
            try {
                android.webkit.CookieManager cm =
                        android.webkit.CookieManager.getInstance();
                cm.removeAllCookies(null);
                cm.flush();
            } catch (Throwable ignored) {}
        }
        return ok;
    }

    /** Sign out the active account; other accounts stay. */
    public static boolean signOut(final Context ctx) {
        JSONObject obj = loadJson(ctx);
        JSONObject active = activeAccountJson(obj);
        if (active == null) return true;
        return removeAccount(ctx, active.optString("id", ""));
    }

    public static List<Server> cachedServers(Context ctx) {
        List<Server> out = new ArrayList<Server>();
        JSONArray arr = loadJson(ctx).optJSONArray("servers");
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            Server s = new Server();
            s.country = o.optString("country", "");
            s.name = o.optString("name", "");
            s.city = o.optString("city", "");
            s.host = o.optString("host", "");
            s.port = o.optInt("port", 2499);
            if (s.country.length() == 2 && !s.host.isEmpty()) out.add(s);
        }
        return out;
    }

    /** Distinct countries in the cached list, in list order. */
    public static List<Server> cachedCountries(Context ctx) {
        List<Server> out = new ArrayList<Server>();
        java.util.Set<String> seen = new java.util.HashSet<String>();
        for (Server s : cachedServers(ctx)) {
            if (seen.add(s.country)) out.add(s);
        }
        return out;
    }

    // ------------------------------------------------------------ HTTPS

    private static class Resp {
        int status;
        JSONObject json = new JSONObject();
        String route = "";
        String error = "";
        int bodyLen;
        boolean challenge;
        // Response headers, lower-cased names (quota lives here).
        java.util.Map<String, String> headers =
                new java.util.HashMap<String, String>();
        // Every route tried, in order, so an error never overwrites
        // the exit attempt with the direct fallback (v1.72 did).
        java.util.List<Resp> attempts;
    }

    /** One account call, Relay-shaped; authorization is computed
     *  fresh for every route (a HAWK header is never replayed). */
    private interface Auth {
        String header() throws Exception;
    }

    private static Resp https(String method, String url, String payload,
                              final String authorization,
                              final String session, final String hawkPath)
            throws Exception {
        return https(method, url, payload, authorization, session,
                hawkPath, false, FX_API_HOST);
    }

    private static Resp https(String method, String url, String payload,
                              final String authorization,
                              final String session, final String hawkPath,
                              final String hawkHost) throws Exception {
        return https(method, url, payload, authorization, session,
                hawkPath, false, hawkHost);
    }

    private static Resp https(String method, String url, String payload,
                              final String authorization,
                              final String session, final String hawkPath,
                              boolean guardianHeaders,
                              final String hawkHost) throws Exception {
        Auth auth = new Auth() {
            @Override public String header() throws Exception {
                if (session != null && !session.isEmpty()) {
                    return hawk(session, method, hawkPath,
                            payload == null ? "" : payload, hawkHost);
                }
                return authorization;
            }
        };
        java.util.List<Resp> attempts = new ArrayList<Resp>();
        // Relay routing (fxhttps.go + PlatformHttps.kt): when a
        // connection is up, the account call rides it through a
        // loopback HTTP proxy (Proxy.Type.HTTP — Android ignores
        // Proxy.Type.SOCKS for HTTPS). Direct is only the fallback,
        // and both results are kept for the error detail.
        if (State.status() == State.Status.CONNECTED) {
            LoopbackProxy proxy = new LoopbackProxy(
                    AetherVpnService.liveSocksPort());
            int port = proxy.start();
            if (port > 0) {
                try {
                    Resp r = httpsOnce(method, url, payload, auth, port,
                            guardianHeaders);
                    r.route = "exit";
                    attempts.add(r);
                    r.attempts = attempts;
                    // Any 406 on the exit falls through to direct
                    // (Alireza patch: a 406 with a JSON body used to
                    // return immediately, direct never tried).
                    if (r.status != 406) {
                        return r;
                    }
                } catch (Exception e) {
                    Resp r = new Resp();
                    r.status = 0;
                    r.route = "exit";
                    r.error = e.getMessage() == null
                            ? e.getClass().getSimpleName() : e.getMessage();
                    attempts.add(r);
                } finally {
                    proxy.close();
                }
            }
        }
        Resp direct = httpsOnce(method, url, payload, auth, 0,
                guardianHeaders);
        direct.route = "direct";
        attempts.add(direct);
        direct.attempts = attempts;
        return direct;
    }

    private static Resp httpsOnce(String method, String url, String payload,
                              Auth auth, int httpProxyPort,
                              boolean guardianHeaders) throws Exception {
        URL u = new URL(url);
        // Relay PlatformHttps.kt casts to HttpURLConnection, not
        // HttpsURLConnection; match it exactly.
        HttpURLConnection conn = (HttpURLConnection) (httpProxyPort > 0
                ? u.openConnection(new java.net.Proxy(java.net.Proxy.Type.HTTP,
                        new java.net.InetSocketAddress("127.0.0.1",
                                httpProxyPort)))
                : u.openConnection());
        try {
            conn.setRequestMethod(method);
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(20000);
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            // Relay/Foxy platform parity: MozillaVPN UA, Accept
            // */*, identity encoding; shared cookie jar with the
            // WebView (Fastly challenge cookies are IP-bound, so
            // page and platform call must share route + cookies).
            // Cookie values are never logged.
            conn.setRequestProperty("User-Agent", platformUa());
            conn.setRequestProperty("Accept", "*/*");
            conn.setRequestProperty("Accept-Encoding", "identity");
            try {
                String cookies = android.webkit.CookieManager
                        .getInstance().getCookie(url);
                if (cookies != null && !cookies.isEmpty()) {
                    conn.setRequestProperty("Cookie", cookies);
                }
            } catch (Throwable ignored) {}
            String authorization = auth == null ? null : auth.header();
            if (authorization != null) {
                conn.setRequestProperty("Authorization", authorization);
            }
            if (guardianHeaders) {
                // Relay guardian call: Content-Type + Cache-Control
                // even on the bodyless GET.
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("Cache-Control", "max-age=0");
            }
            if (payload != null && !payload.isEmpty()) {
                byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setFixedLengthStreamingMode(bytes.length);
                OutputStream os = conn.getOutputStream();
                os.write(bytes);
                os.close();
            }
            Resp r = new Resp();
            r.status = conn.getResponseCode();
            try {
                for (java.util.Map.Entry<String, java.util.List<String>> e
                        : conn.getHeaderFields().entrySet()) {
                    if (e.getKey() == null || e.getValue() == null
                            || e.getValue().isEmpty()) continue;
                    r.headers.put(e.getKey().toLowerCase(
                            java.util.Locale.US), e.getValue().get(0));
                }
            } catch (Throwable ignored) {}
            try {
                java.util.List<String> setCookies =
                        conn.getHeaderFields().get("Set-Cookie");
                if (setCookies != null) {
                    android.webkit.CookieManager cm =
                            android.webkit.CookieManager.getInstance();
                    for (String sc : setCookies) {
                        cm.setCookie(url, sc);
                    }
                    cm.flush();
                }
            } catch (Throwable ignored) {}
            InputStream in = r.status >= 400 ? conn.getErrorStream()
                    : conn.getInputStream();
            StringBuilder sb = new StringBuilder();
            if (in != null) {
                BufferedReader br = new BufferedReader(
                        new InputStreamReader(in, StandardCharsets.UTF_8));
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                br.close();
            }
            r.bodyLen = sb.length();
            String low = sb.toString().toLowerCase(java.util.Locale.US);
            r.challenge = low.contains("fs-challenge")
                    || low.contains("fastly") && low.contains("challenge")
                    || low.contains("_fs_challenge")
                    || low.contains("pow") && r.status == 406;
            try {
                r.json = new JSONObject(sb.toString());
            } catch (Throwable t) {
                r.json = new JSONObject();
            }
            return r;
        } finally {
            conn.disconnect();
        }
    }

    // ------------------------------------------------------------ HAWK

    private static byte[] hmac(byte[] key, byte[] data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data);
    }

    private static byte[] hkdf(byte[] key, byte[] info, int size) throws Exception {
        byte[] prk = hmac(new byte[32], key);
        byte[] out = new byte[size];
        byte[] block = new byte[0];
        int done = 0;
        for (int i = 1; done < size; i++) {
            byte[] input = new byte[block.length + info.length + 1];
            System.arraycopy(block, 0, input, 0, block.length);
            System.arraycopy(info, 0, input, block.length, info.length);
            input[input.length - 1] = (byte) i;
            block = hmac(prk, input);
            int take = Math.min(block.length, size - done);
            System.arraycopy(block, 0, out, done, take);
            done += take;
        }
        return out;
    }

    private static byte[] hexDecode(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static String hexEncode(byte[] raw) {
        StringBuilder sb = new StringBuilder();
        for (byte b : raw) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    /** Hawk Authorization header; the session token itself is never sent. */
    static String hawk(String sessionHex, String method, String path,
                       String payload) throws Exception {
        return hawk(sessionHex, method, path, payload, FX_API_HOST);
    }

    static String hawk(String sessionHex, String method, String path,
                       String payload, String host) throws Exception {
        byte[] material = hkdf(hexDecode(sessionHex),
                "identity.mozilla.com/picl/v1/sessionToken"
                        .getBytes(StandardCharsets.UTF_8), 96);
        String id = hexEncode(java.util.Arrays.copyOfRange(material, 0, 32));
        byte[] key = java.util.Arrays.copyOfRange(material, 32, 64);
        String ts = String.valueOf(System.currentTimeMillis() / 1000);
        byte[] nonceRaw = new byte[4];
        new SecureRandom().nextBytes(nonceRaw);
        String nonce = hexEncode(nonceRaw);
        java.security.MessageDigest sha =
                java.security.MessageDigest.getInstance("SHA-256");
        String hash = Base64.encodeToString(sha.digest(
                ("hawk.1.payload\napplication/json\n" + payload + "\n")
                        .getBytes(StandardCharsets.UTF_8)), Base64.NO_WRAP);
        String base = "hawk.1.header\n" + ts + "\n" + nonce + "\n" + method
                + "\n" + path + "\n" + host + "\n443\n" + hash + "\n\n";
        String mac = Base64.encodeToString(
                hmac(key, base.getBytes(StandardCharsets.UTF_8)), Base64.NO_WRAP);
        return "Hawk id=\"" + id + "\", ts=\"" + ts + "\", nonce=\"" + nonce
                + "\", hash=\"" + hash + "\", mac=\"" + mac + "\"";
    }

    // ------------------------------------------------------------ account

    /** FxA call with an exact, pre-built payload string: the bytes
     *  HAWK signs are the bytes sent, on every route. */
    /**
     * Token calls go to the primary oauth host first
     * (oauth.accounts.firefox.com/v1/token, Relay/Foxy), api host
     * only if the primary answers 406/5xx or throws. Other FxA
     * paths (recovery_email, session/destroy) stay on api host.
     * HAWK signs the actual host on each attempt.
     */
    private static Resp fxa(String method, String path, String payload,
                            String session) throws Exception {
        // Relay-exact for the session trade (v1.97): Relay's fxa()
        // posts fxa-credentials ONLY to api.accounts.firefox.com
        // /v1/oauth/token, HAWK host api.accounts.firefox.com.
        // Our oauth-host-first attempt answered 400 errno 109
        // (invalid request parameter) on Hojjat's phone after the
        // Relay-style sign-in captured a session (v1.96), and the
        // old "return unless 406/5xx" rule never tried the api
        // host Relay uses. Session calls skip the oauth host.
        if ("/oauth/token".equals(path)
                && (session == null || session.isEmpty())) {
            try {
                Resp r = https(method, OAUTH_API + "/v1/token", payload,
                        null, session, "/v1/token", OAUTH_API_HOST);
                logStage("token", "oauth-host", r);
                if (r.status < 400) return r;
                // Any refusal falls through to the api host below;
                // refresh tokens are reusable until one succeeds.
            } catch (Exception ignored) {}
        }
        Resp r = https(method, FX_API + "/v1" + path, payload, null,
                session, "/v1" + path);
        if ("/oauth/token".equals(path)) {
            logStage("token", "api-host", r);
        }
        return r;
    }

    /** Sanitized stage log; never body/cookies/token/session. */
    private static void logStage(String stage, String route, Resp r) {
        if (r == null) return;
        State.log("[mozilla] oauth stage=" + stage
                + " route=" + route
                + " http=" + r.status
                + " errno=" + r.json.optInt("errno", 0)
                + " body_len=" + r.bodyLen
                + " challenge=" + r.challenge
                + " connected="
                + (State.status() == State.Status.CONNECTED));
    }

    /** Go json.Marshal of Relay's sign-in map: keys alphabetical. */
    private static String signInPayload() {
        return "{\"access_type\":\"offline\",\"client_id\":\""
                + CLIENT_ID
                + "\",\"grant_type\":\"fxa-credentials\",\"scope\":\""
                + SCOPE + "\"}";
    }

    /** Go json.Marshal of Relay's refresh map: keys alphabetical. */
    private static String refreshPayload(String refresh, String clientId) {
        return "{\"client_id\":\"" + clientId
                + "\",\"grant_type\":\"refresh_token\",\"refresh_token\":"
                + JSONObject.quote(refresh)
                + ",\"scope\":\"" + SCOPE + "\"}";
    }

    private static void storeTokens(Context ctx, JSONObject got,
                                    String keepRefresh, String email)
            throws Exception {
        storeTokens(ctx, got, keepRefresh, email, null);
    }

    /**
     * Store tokens into the right account: a refresh updates the
     * account holding that refresh token; a sign-in updates the
     * account with the same email or adds a new one (max ten) and
     * makes it active. Other accounts are never touched.
     */
    private static void storeTokens(Context ctx, JSONObject got,
                                    String keepRefresh, String email,
                                    String clientId)
            throws Exception {
        String access = got.optString("access_token", "");
        String refresh = got.optString("refresh_token", "");
        if (refresh.isEmpty()) refresh = keepRefresh == null ? "" : keepRefresh;
        if (access.isEmpty() || refresh.isEmpty()) {
            throw new Exception("موزیلا برای VPN توکنی نداد");
        }
        long life = got.optLong("expires_in", 3600);
        if (life <= 0) life = 3600;
        if (life > 86400) life = 86400;
        JSONObject obj = loadJson(ctx);
        JSONArray arr = accountsArray(obj);
        JSONObject target = null;
        boolean isRefresh = keepRefresh != null && !keepRefresh.isEmpty();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            if (isRefresh && keepRefresh.equals(
                    o.optString("refresh", ""))) { target = o; break; }
            if (!isRefresh && email != null && !email.isEmpty()
                    && email.equalsIgnoreCase(
                            o.optString("email", ""))) { target = o; break; }
            if (!isRefresh && refresh.equals(
                    o.optString("refresh", ""))) { target = o; break; }
        }
        if (target == null) {
            if (arr.length() >= MAX_ACCOUNTS) {
                throw new Exception(
                        "حداکثر ۱۰ حساب موزیلا می‌شود اضافه کرد — اول یکی را حذف کن");
            }
            target = new JSONObject();
            target.put("id", "m" + System.currentTimeMillis());
            arr.put(target);
        }
        target.put("access", access);
        target.put("refresh", refresh);
        target.put("access_exp", System.currentTimeMillis() / 1000 + life);
        if (email != null && !email.isEmpty()) target.put("email", email);
        if (clientId != null && !clientId.isEmpty()) {
            target.put("client_id", clientId);
        }
        if (!isRefresh) {
            // Fresh sign-in: this account becomes the active one,
            // and any old exhausted mark for it is cleared.
            target.remove("exhausted_month");
            obj.put("active_mozilla", target.optString("id"));
        }
        obj.put("accounts", arr);
        if (!saveJson(ctx, obj)) throw new Exception("ذخیره رمزنگاری‌شده نشد");
    }

    private static String detailOne(Resp r, String route) {
        if (r == null) return "";
        String msg = r.json.optString("message", "");
        if (msg.isEmpty()) msg = r.json.optString("error", "");
        return route + (r.route == null || r.route.isEmpty()
                        ? "" : "/" + r.route)
                + (r.status > 0 ? " HTTP " + r.status : " failed")
                + (r.json.optInt("errno", 0) != 0
                        ? ", errno " + r.json.optInt("errno", 0) : "")
                + (msg.isEmpty() ? "" : ", " + msg)
                + (r.error == null || r.error.isEmpty()
                        ? "" : ", " + r.error);
    }

    /** Every route tried, separately: platform/exit, platform/direct. */
    private static String detailOf(Resp r, String route) {
        if (r == null) return "";
        if (r.attempts == null || r.attempts.size() <= 1) {
            return detailOne(r, route);
        }
        StringBuilder sb = new StringBuilder();
        for (Resp a : r.attempts) {
            if (sb.length() > 0) sb.append("; ");
            sb.append(detailOne(a, route));
        }
        return sb.toString();
    }

    private static Resp respOf(WebResult w) {
        Resp r = new Resp();
        r.status = w.status;
        try {
            r.json = new JSONObject(w.body == null ? "" : w.body);
        } catch (Throwable t) {
            r.json = new JSONObject();
        }
        return r;
    }

    private static boolean any406(Resp r) {
        if (r == null) return false;
        if (r.status == 406) return true;
        if (r.attempts != null) {
            for (Resp a : r.attempts) if (a.status == 406) return true;
        }
        return false;
    }

    /** Sanitized one-line result; never token/session/email. */
    private static void logTokenResult(Resp platform, Resp web) {
        StringBuilder sb = new StringBuilder("[mozilla] oauth/token platform=");
        if (platform == null) {
            sb.append("none");
        } else if (platform.attempts != null
                && platform.attempts.size() > 1) {
            for (int i = 0; i < platform.attempts.size(); i++) {
                Resp a = platform.attempts.get(i);
                if (i > 0) sb.append(",");
                sb.append(a.route).append(":").append(a.status)
                        .append("/").append(a.json.optInt("errno", 0));
            }
        } else {
            sb.append(platform.route == null ? "?" : platform.route)
                    .append(":").append(platform.status)
                    .append("/").append(platform.json.optInt("errno", 0));
        }
        sb.append(" webview=").append(web == null ? "none"
                : web.status + "/" + web.json.optInt("errno", 0));
        sb.append(" connected=")
                .append(State.status() == State.Status.CONNECTED);
        State.log(sb.toString());
    }

    /**
     * Trade the WebView session for VPN tokens, then spend the
     * session. Relay-exact platform HTTPS through the live exit is
     * primary, direct platform second, and fetch() inside the
     * sign-in WebView only the last fallback (its Origin/Referer/
     * Sec-Fetch + CORS preflight are exactly what Relay avoids).
     * Retries briefly while FxA still says the session is
     * unconfirmed (errno 104/138, the emailed-code window); every
     * route and attempt signs a fresh HAWK header over the same
     * exact payload string.
     */
    public static void completeSignIn(Context ctx, String session,
                                      String email, WebFetch web)
            throws Exception {
        // Relay/Foxy: poll verified session before token exchange
        // (waits out email/TOTP confirmation), HAWK-signed.
        for (int i = 0; i < 20; i++) {
            try {
                Resp v = fxa("GET", "/recovery_email/status", null,
                        session);
                if (v.status == 200
                        && v.json.optBoolean("verified", false)) {
                    logStage("verified", "platform", v);
                    break;
                }
                if (v.status == 406) {
                    logStage("verified", "platform", v);
                    break;
                }
                // A 4xx other than 429 (bad/expired session) will
                // not heal by polling; go straight to the token
                // attempt so it fails fast and visibly instead of
                // stalling ~60s here (v1.82).
                if (v.status >= 400 && v.status < 500
                        && v.status != 429) {
                    logStage("verified", "platform", v);
                    break;
                }
            } catch (Throwable ignored) {
                break;
            }
            Thread.sleep(3000);
        }
        String payload = signInPayload();
        String url = FX_API + "/v1/oauth/token";
        Resp lastWeb = null, lastPlatform = null;
        String webError = "";
        for (int attempt = 0; attempt < 5; attempt++) {
            Resp r = null;
            String route = "";
            // 1) Platform HTTPS: exit first, direct fallback, both
            //    results preserved in r.attempts.
            try {
                Resp pr = fxa("POST", "/oauth/token", payload, session);
                lastPlatform = pr;
                r = pr;
                route = "platform";
            } catch (Exception e) {
                if (web == null) throw e;
            }
            int errno = r == null ? 0 : r.json.optInt("errno", 0);
            // 2) WebView fetch only if platform failed outright and
            //    FxA is not merely asking us to wait for confirmation.
            if ((r == null || r.status >= 400)
                    && errno != 104 && errno != 138 && web != null) {
                WebResult w = web.post(url,
                        hawk(session, "POST", "/v1/oauth/token", payload),
                        payload);
                if (w != null && w.status > 0) {
                    Resp wr = respOf(w);
                    lastWeb = wr;
                    if (wr.status < 400 || r == null) {
                        r = wr;
                        route = "webview";
                    }
                } else if (w != null && w.error != null
                        && !w.error.isEmpty()) {
                    webError = w.error;
                }
            }
            if (r != null && r.status < 400) {
                logTokenResult(lastPlatform, lastWeb);
                storeTokens(ctx, r.json, "", email);
                // Spend the session, best-effort, Relay's way first:
                // platform POST {} HAWK-signed.
                try {
                    Resp d = fxa("POST", "/session/destroy", "{}", session);
                    if (d.status >= 400 && web != null
                            && "webview".equals(route)) {
                        web.post(FX_API + "/v1/session/destroy",
                                hawk(session, "POST",
                                        "/v1/session/destroy", "{}"),
                                "{}");
                    }
                } catch (Throwable ignored) {}
                return;
            }
            errno = r == null ? 0 : r.json.optInt("errno", 0);
            if ((errno == 104 || errno == 138) && attempt < 4) {
                Thread.sleep(3000);
                continue;
            }
            break;
        }
        StringBuilder detail = new StringBuilder(" (");
        if (lastPlatform != null) {
            detail.append(detailOf(lastPlatform, "platform"));
        }
        if (lastWeb != null) {
            if (detail.length() > 2) detail.append("; ");
            detail.append(detailOf(lastWeb, "webview"));
        } else if (!webError.isEmpty()) {
            if (detail.length() > 2) detail.append("; ");
            detail.append("webview ").append(webError);
        }
        detail.append(")");
        logTokenResult(lastPlatform, lastWeb);
        boolean challenged = (lastWeb != null && lastWeb.status == 406)
                || any406(lastPlatform);
        throw new Exception(challenged
                ? "ورود موزیلا کامل نشد — موزیلا این مسیر را رد کرد (406)؛ شبکه را عوض کن و دوباره تلاش کن"
                        + detail
                : "ورود موزیلا کامل نشد — دوباره تلاش کن" + detail);
    }

    /**
     * v2.31 Mozilla quota. Evidence: Guardian sends usage
     * headers on the Proxy-Pass (/api/v1/fpn/token) response;
     * Firefox parses max/remaining/reset from them (Bugzilla
     * 2005026, 2046669: 50 GB account max = 53687091200,
     * unlimited accounts report no cap). Exact header names
     * are parsed defensively (x-quota-* variants + any
     * quota/entitlement header) and only header NAMES are
     * logged, never values with tokens/email, so a phone log
     * can prove the names if parsing ever misses.
     */
    private static long headerLong(Resp r, String... names) {
        for (String n : names) {
            String v = r.headers.get(n);
            if (v == null) continue;
            try {
                return Long.parseLong(v.trim());
            } catch (Throwable ignored) {}
        }
        return -1;
    }

    /** Parse + store quota for one account; true if stored. */
    private static boolean captureQuota(Context ctx, String id,
                                        Resp r) {
        long max = headerLong(r, "x-quota-max", "x-quota-limit",
                "x-quota-total", "x-entitlement-max",
                "x-data-max");
        long remaining = headerLong(r, "x-quota-remaining",
                "x-quota-left", "x-entitlement-remaining",
                "x-data-remaining");
        long used = headerLong(r, "x-quota-used",
                "x-entitlement-used", "x-data-used");
        String reset = "";
        for (String n : new String[]{"x-quota-reset",
                "x-quota-reset-date", "x-entitlement-reset",
                "x-data-reset"}) {
            String v = r.headers.get(n);
            if (v != null && !v.trim().isEmpty()) {
                reset = v.trim();
                break;
            }
        }
        if (max < 0 && remaining >= 0 && used >= 0) {
            max = remaining + used;
        }
        if (remaining < 0 && max >= 0 && used >= 0) {
            remaining = Math.max(0, max - used);
        }
        if (max < 0 && remaining < 0) {
            StringBuilder names = new StringBuilder();
            for (String k : r.headers.keySet()) {
                if (k.contains("quota") || k.contains("entitle")
                        || k.contains("data")) {
                    names.append(k).append(' ');
                }
            }
            State.log("[mozilla] quota headers not recognised; "
                    + "candidate names: " + names);
            return false;
        }
        if (max < 0) max = 53687091200L; // documented 50 GB cap
        if (remaining < 0) return false; // unknown stays unknown, never fabricated
        storeQuota(ctx, id, max, remaining, reset);
        return true;
    }

    private static synchronized void storeQuota(Context ctx,
            String id, long max, long remaining, String reset) {
        JSONObject obj = loadJson(ctx);
        JSONArray arr = accountsArray(obj);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null || !id.equals(o.optString("id", ""))) {
                continue;
            }
            try {
                o.put("quota_max", max);
                o.put("quota_remaining", remaining);
                o.put("quota_reset", reset == null ? "" : reset);
                o.put("quota_at", System.currentTimeMillis());
                if (remaining <= 0) {
                    o.put("exhausted_month", currentMonth());
                }
            } catch (Throwable ignored) {}
        }
        saveJson(ctx, obj);
    }

    private static synchronized String freshAccessFor(
            Context ctx, String id) throws Exception {
        JSONObject obj = loadJson(ctx);
        JSONArray arr = accountsArray(obj);
        JSONObject acct = null;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && id.equals(o.optString("id", ""))) {
                acct = o;
            }
        }
        if (acct == null) throw new Exception("no account");
        String access = acct.optString("access", "");
        long exp = acct.optLong("access_exp", 0);
        if (!access.isEmpty()
                && exp - System.currentTimeMillis() / 1000 > 120) {
            return access;
        }
        String refresh = acct.optString("refresh", "");
        if (refresh.isEmpty()) throw new Exception("no refresh");
        String clientId = acct.optString("client_id", CLIENT_ID);
        if (clientId.isEmpty()) clientId = CLIENT_ID;
        Resp r = fxa("POST", "/oauth/token",
                refreshPayload(refresh, clientId), null);
        if (r.status >= 400) {
            throw new Exception("refresh " + r.status);
        }
        storeTokens(ctx, r.json, refresh, null, clientId);
        JSONObject after = loadJson(ctx);
        JSONArray arr2 = accountsArray(after);
        for (int i = 0; i < arr2.length(); i++) {
            JSONObject o = arr2.optJSONObject(i);
            if (o != null && id.equals(o.optString("id", ""))) {
                return o.optString("access", "");
            }
        }
        return "";
    }

    /**
     * Refresh every account's quota from Guardian in the
     * background (page-open). 429 stores remaining = 0 and
     * marks the month exhausted, keeping auto-switch correct.
     * Failures keep the cached values (honest stale state).
     */
    public static void refreshQuotas(final Context ctx,
                                     final Runnable done) {
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    for (Account a : accounts(ctx)) {
                        try {
                            String access = freshAccessFor(ctx, a.id);
                            Resp r = https("GET",
                                    GUARDIAN + "/api/v1/fpn/token",
                                    null, "Bearer " + access, null,
                                    null, true, FX_API_HOST);
                            if (r.status == 429) {
                                long max = a.quotaMax > 0
                                        ? a.quotaMax : 53687091200L;
                                storeQuota(ctx, a.id, max, 0,
                                        a.quotaReset);
                            } else if (r.status == 200) {
                                captureQuota(ctx, a.id, r);
                            }
                        } catch (Throwable ignored) {}
                    }
                } catch (Throwable ignored) {}
                if (done != null) done.run();
            }
        }, "moz-quota").start();
    }

    /** Fresh access token, refreshing via the stored refresh token. */
    public static synchronized String freshAccess(Context ctx) throws Exception {
        JSONObject obj = loadJson(ctx);
        JSONObject active = activeAccountJson(obj);
        String access = active == null ? "" : active.optString("access", "");
        long exp = active == null ? 0 : active.optLong("access_exp", 0);
        if (!access.isEmpty()
                && exp - System.currentTimeMillis() / 1000 > 120) {
            return access;
        }
        String refresh = active == null ? ""
                : active.optString("refresh", "");
        if (refresh.isEmpty()) {
            throw new Exception("به موزیلا وارد نشده‌ای — از تنظیمات وارد شو");
        }
        String clientId = active.optString("client_id", CLIENT_ID);
        if (clientId.isEmpty()) clientId = CLIENT_ID;
        Resp r = fxa("POST", "/oauth/token",
                refreshPayload(refresh, clientId), null);
        if (r.status >= 400) {
            throw new Exception("نشست موزیلا منقضی شده — دوباره وارد شو ("
                    + detailOf(r, "platform") + ")");
        }
        storeTokens(ctx, r.json, refresh, null, clientId);
        JSONObject after = loadJson(ctx);
        JSONObject now = activeAccountJson(after);
        return now == null ? "" : now.optString("access", "");
    }

    /**
     * One guardian pass (~10 min); 403 = activate once, ask again.
     * 429 means this account's monthly quota is gone: mark it,
     * switch to the next account automatically and retry there,
     * so one exhausted account never blocks the others.
     */
    public static String fetchPass(Context ctx) throws Exception {
        ensureUsableAccount(ctx);
        int tries = Math.max(1, accounts(ctx).size());
        for (int attempt = 0; attempt < tries; attempt++) {
            String access = freshAccess(ctx);
            Resp r = https("GET", GUARDIAN + "/api/v1/fpn/token", null,
                    "Bearer " + access, null, null, true, FX_API_HOST);
            if (r.status == 403) {
                try {
                    https("POST", GUARDIAN + "/api/v1/fpn/activate",
                            null, "Bearer " + access, null, null, true,
                            FX_API_HOST);
                } catch (Throwable ignored) {}
                r = https("GET", GUARDIAN + "/api/v1/fpn/token", null,
                        "Bearer " + access, null, null, true, FX_API_HOST);
            }
            if (r.status == 429) {
                String switched = markExhaustedAndSwitch(ctx);
                if (switched != null) continue;
                throw new Exception(accounts(ctx).size() > 1
                        ? "حجم ماهانه همه حساب‌های موزیلا تمام شده"
                        : "حجم ۵۰ گیگ ماهانه موزیلا تمام شده");
            }
            if (r.status != 200) {
                throw new Exception("سرویس VPN موزیلا پاسخ " + r.status
                        + " داد — دوباره وارد شو");
            }
            try {
                JSONObject act = activeAccountJson(loadJson(ctx));
                if (act != null) {
                    captureQuota(ctx, act.optString("id", ""), r);
                }
            } catch (Throwable ignored) {}
            String pass = r.json.optString("token", "");
            if (pass.isEmpty()) throw new Exception("موزیلا گذرنامه‌ای نفرستاد");
            return pass;
        }
        throw new Exception("حجم ماهانه همه حساب‌های موزیلا تمام شده");
    }

    /** Published server list; cached encrypted for connect time. */
    public static List<Server> fetchServers(Context ctx) throws Exception {
        Resp r = https("GET", SERVER_LIST, null, null, null, null);
        if (r.status != 200) {
            throw new Exception("لیست سرورهای موزیلا پاسخ " + r.status + " داد");
        }
        JSONArray data = r.json.optJSONArray("data");
        if (data == null) throw new Exception("لیست سرورهای موزیلا خوانده نشد");
        List<Server> out = new ArrayList<Server>();
        java.util.Set<String> seen = new java.util.HashSet<String>();
        for (int i = 0; i < data.length(); i++) {
            JSONObject row = data.optJSONObject(i);
            if (row == null) continue;
            String code = row.optString("code", "").toUpperCase(java.util.Locale.US);
            if (code.length() != 2) continue; // REC is a test pool
            JSONArray cities = row.optJSONArray("cities");
            if (cities == null) continue;
            for (int j = 0; j < cities.length(); j++) {
                JSONObject city = cities.optJSONObject(j);
                if (city == null) continue;
                JSONArray servers = city.optJSONArray("servers");
                if (servers == null) continue;
                for (int k = 0; k < servers.length(); k++) {
                    JSONObject s = servers.optJSONObject(k);
                    if (s == null || s.optBoolean("quarantined", false)) continue;
                    String host = s.optString("hostname", "")
                            .toLowerCase(java.util.Locale.US);
                    if (!host.endsWith(".fastly-masque.net") || !seen.add(host)) {
                        continue;
                    }
                    Server srv = new Server();
                    srv.country = code;
                    srv.name = row.optString("name", code);
                    srv.city = city.optString("name", srv.name);
                    srv.host = host;
                    srv.port = s.optInt("port", 2499);
                    if (srv.port == 0) srv.port = 2499;
                    out.add(srv);
                }
            }
        }
        if (out.isEmpty()) throw new Exception("موزیلا سرور قابل‌استفاده‌ای منتشر نکرده");
        JSONObject obj = loadJson(ctx);
        JSONArray arr = new JSONArray();
        for (Server s : out) {
            JSONObject o = new JSONObject();
            o.put("country", s.country);
            o.put("name", s.name);
            o.put("city", s.city);
            o.put("host", s.host);
            o.put("port", s.port);
            arr.put(o);
        }
        obj.put("servers", arr);
        saveJson(ctx, obj);
        return out;
    }

    /** Stdin payload for the chain core; tokens never touch argv/log. */
    public static String connectInput(Context ctx, String country, String server)
            throws Exception {
        List<Server> servers = cachedServers(ctx);
        if (servers.isEmpty()) servers = fetchServers(ctx);
        String pass = fetchPass(ctx);
        String access = freshAccess(ctx);
        JSONObject in = new JSONObject();
        in.put("pass", pass);
        in.put("access_token", access);
        in.put("country", country == null ? "" : country);
        in.put("server", server == null ? "" : server);
        JSONArray arr = new JSONArray();
        for (Server s : servers) {
            JSONObject o = new JSONObject();
            o.put("country", s.country);
            o.put("name", s.name);
            o.put("city", s.city);
            o.put("host", s.host);
            o.put("port", s.port);
            arr.put(o);
        }
        in.put("servers", arr);
        return in.toString();
    }
}
