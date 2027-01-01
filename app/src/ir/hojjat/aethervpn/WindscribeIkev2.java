package ir.hojjat.aethervpn;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.Ikev2VpnProfile;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.VpnManager;
import android.net.VpnProfileState;
import android.net.eap.EapSessionConfig;
import android.net.ipsec.ike.ChildSaProposal;
import android.net.ipsec.ike.IkeFqdnIdentification;
import android.net.ipsec.ike.IkeSaProposal;
import android.net.ipsec.ike.IkeSessionParams;
import android.net.ipsec.ike.IkeTunnelConnectionParams;
import android.net.ipsec.ike.SaProposal;
import android.net.ipsec.ike.TunnelModeChildSessionParams;
import android.os.Build;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import org.json.JSONObject;

/**
 * Windscribe IKEv2 through Android's built-in platform VPN
 * profile (API 30+): the OS runs IKEv2/IPsec itself on UDP 500,
 * falling back to NAT-T UDP 4500 — no strongSwan, no native
 * dependency, and no chain SOCKS exit. Plain WireGuard UDP was
 * removed from Windscribe by Alireza's decision (2026-12-28,
 * «WireGuard udp ... بردار اونم بجاش IKEv2 رو پیاده کنین»);
 * IKEv2 replaces it as the main/Auto-first Windscribe path,
 * AmneziaWG + TCP proxy remain behind it. WARP's WireGuard is
 * untouched.
 *
 * The platform profile owns the system VPN slot while it runs,
 * so the app must NOT establish its own TUN in this mode, and
 * split-tunnel routing / per-server ping do not apply to it
 * (said in Settings, not hidden). Credentials come from the
 * chain core (ws-ikev2-profile) on a tagged stdout line and are
 * never logged or stored by the app; the OS keeps them inside
 * the provisioned profile.
 *
 * «متصل» is claimed only after real traffic verifies: a
 * Cloudflare trace fetched over the platform VPN must return
 * an exit IP in the chosen server's country. Transport-up
 * alone can be another VPN app or a black-holed SA, and this
 * app never fake-connects.
 *
 * v2.35 credential root cause: v2.32/v2.33 fed IKEv2 the
 * no-type ServerCredentials pair — the browser-extension
 * HTTPS-proxy credential — and every variant was rejected
 * profile-state=FAILED. Windscribe's open-source wsnet asks
 * ServerCredentials?type=ikev2 for IKEv2 (type=openvpn for
 * OpenVPN). The chain core now fetches type=ikev2 only for
 * this path (proxy credential unchanged), and connect() makes
 * exactly one bounded attempt: host = node hostname,
 * EAP-MSCHAPv2 username/password via
 * setAuthUsernamePassword, system-trust CA (null), no
 * client cert, no PSK.
 *
 * v2.36 identity root cause: v2.35 passed the node hostname
 * as both builder arguments, reading the second argument as
 * a Remote ID. It is not: Android's Ikev2VpnProfile.Builder
 * (serverAddr, identity) takes the identity string used for
 * IKEv2 authentication, stored as ipsecIdentifier /
 * mUserIdentity — the phone presented the server hostname as
 * its own identity and the server rejected it. Windscribe's
 * official IKEv2 guide sets both IPSec identifier and
 * Username to the IKEv2 username, so the builder identity is
 * now the type=ikev2 username, same as the EAP username.
 * Failure releases the platform VPN slot
 * and waits (bounded) for observable teardown before returning,
 * so Auto's AmneziaWG TUN establish in the same serialized
 * attempt does not race a still-owned slot and loop back here.
 */
public class WindscribeIkev2 {

    public static class Result {
        public boolean connected;
        public boolean consentNeeded;
        public boolean aborted;
        public String country = "";
        public String hostname = "";
        public String exitInfo = "";
        public String error;
    }

    /** Checked while waiting; true = user/stop superseded us. */
    public interface AbortCheck {
        boolean aborted();
    }

    /** True only while a profile WE started may be running, so
     *  stop() never touches the system profile on unrelated
     *  disconnects. */
    private static volatile boolean started;

    /** Last platform error event, for the failure log line. */
    private static volatile String lastPlatformError = "";

    private static final long ATTEMPT_BUDGET_MS = 15_000;

    public static boolean supported(Context ctx) {
        return Build.VERSION.SDK_INT >= 30
                && ctx.getPackageManager().hasSystemFeature(
                        "android.software.ipsec_tunnels");
    }

    /** Blocking; call from a background thread. One bounded
     *  attempt only — Auto fallback is the caller's cursor. */
    public static Result connect(Context ctx, String country,
                                 String server, AbortCheck abort) {
        Result res = new Result();
        if (Build.VERSION.SDK_INT < 30) {
            res.error = "IKEv2 داخلی اندروید ۱۱ به بالا می‌خواهد";
            return res;
        }
        if (!supported(ctx)) {
            res.error = "این گوشی تونل IPsec داخلی ندارد";
            return res;
        }
        BroadcastReceiver events = registerEventLogger(ctx);
        try {
            JSONObject in = new JSONObject();
            String mobile = WindscribeStore.ikev2Session(ctx);
            in.put("session", mobile.isEmpty()
                    ? WindscribeStore.session(ctx) : mobile);
            in.put("country", country == null ? "" : country);
            in.put("server", server == null ? "" : server);
            in.put("cache_file", WindscribeStore.cacheFile(ctx).getAbsolutePath());
            State.log("[app] ikev2: fetching Windscribe profile via chain core"
                    + " (credential class type=ikev2)");
            WindscribeHelper.Result core =
                    WindscribeHelper.runCore(ctx, "ws-ikev2-profile", "ws-ikev2", in);
            if (core.data == null) {
                res.error = core.error != null ? core.error
                        : "پروفایل IKEv2 از Windscribe گرفته نشد";
                return res;
            }
            String nodeHost = core.data.optString("hostname", "");
            String user = core.data.optString("username", "");
            String pass = core.data.optString("password", "");
            res.country = core.data.optString("country", "");
            if (nodeHost.isEmpty() || user.isEmpty() || pass.isEmpty()) {
                res.error = "پروفایل IKEv2 ناقص برگشت";
                return res;
            }
            VpnManager vm = (VpnManager) ctx.getSystemService(
                    Context.VPN_MANAGEMENT_SERVICE);
            if (vm == null) {
                res.error = "VpnManager روی این گوشی نیست";
                return res;
            }
            // Clear any profile we left running and let the slot
            // empty, so transport/trace below cannot be a stale
            // tunnel (ours or a handover) faking success.
            if (started) stopAndWait(ctx, 5000);
            if (abort != null && abort.aborted()) {
                res.aborted = true;
                res.error = "IKEv2 لغو شد";
                return res;
            }
            String gateway = core.data.optString("gateway", "");
            String ikev2Ip = core.data.optString("ikev2_ip", "");
            // Two bounded, evidence-based forms (v2.37):
            // 1) country gateway of Windscribe's native guide
            //    (de.windscribe.com / uk.windscribe.com), simple
            //    profile, identity = username, system CA;
            // 2) official strongSwan fields via
            //    IkeTunnelConnectionParams (API 33+): gateway =
            //    node IP, remote identification = node hostname,
            //    local identification = username.
            // v2.36's node-hostname-only profile is gone: the
            // hostname does not resolve to the IKEv2 IP.
            String[] labels = new String[2];
            Ikev2VpnProfile[] profiles = new Ikev2VpnProfile[2];
            int n = 0;
            if (!gateway.isEmpty()) {
                labels[n] = "country-gateway " + gateway;
                profiles[n++] = new Ikev2VpnProfile.Builder(gateway, user)
                        .setAuthUsernamePassword(user, pass, null)
                        .setBypassable(false)
                        .build();
            }
            if (Build.VERSION.SDK_INT >= 33 && !ikev2Ip.isEmpty()) {
                labels[n] = "node-ip " + ikev2Ip
                        + " remote_id=" + nodeHost;
                profiles[n++] = nodeIpProfile(ikev2Ip, nodeHost, user, pass);
            }
            if (n == 0) {
                res.error = "برای IKEv2 گیت‌وی پیدا نشد";
                return res;
            }
            String lastError = null;
            for (int i = 0; i < n; i++) {
                if (abort != null && abort.aborted()) {
                    res.aborted = true;
                    res.error = "IKEv2 لغو شد";
                    return res;
                }
                Attempt a = tryProfile(ctx, vm, profiles[i], labels[i],
                        res, abort);
                if (a.connected) {
                    res.hostname = nodeHost;
                    return res;
                }
                if (a.consentNeeded) {
                    res.consentNeeded = true;
                    res.error = a.error;
                    return res;
                }
                if (a.aborted) {
                    res.aborted = true;
                    res.error = a.error;
                    return res;
                }
                lastError = a.error;
            }
            res.error = lastError != null ? lastError
                    : "IKEv2 احراز نشد — لاگ را بفرست";
            return res;
        } catch (Throwable t) {
            // Never leave a half-started profile owning the slot
            // behind a fallback attempt.
            try { stopAndWait(ctx, 4000); } catch (Throwable ignored) {}
            res.error = "IKEv2 خطا: " + t.getMessage();
            return res;
        } finally {
            if (events != null) {
                try { ctx.unregisterReceiver(events); }
                catch (Throwable ignored) {}
            }
        }
    }

    private static class Attempt {
        boolean connected;
        boolean consentNeeded;
        boolean aborted;
        String error;
    }

    /** Official strongSwan fields on the platform profile:
     *  gateway = node IP, remote identification = node
     *  hostname, local identification = IKEv2 username,
     *  EAP-MSCHAPv2, system-trust CA. Proposals mirror the
     *  official aes256gcm16-sha256 as far as the platform
     *  allows (no ECP-384 DH group exists in SaProposal, so
     *  curve25519 + MODP2048 stand in). API 33+ only. */
    private static Ikev2VpnProfile nodeIpProfile(
            String ikev2Ip, String nodeHost, String user, String pass) {
        IkeSaProposal ikeProposal = new IkeSaProposal.Builder()
                .addEncryptionAlgorithm(
                        SaProposal.ENCRYPTION_ALGORITHM_AES_GCM_16,
                        SaProposal.KEY_LEN_AES_256)
                .addPseudorandomFunction(
                        SaProposal.PSEUDORANDOM_FUNCTION_SHA2_256)
                .addDhGroup(SaProposal.DH_GROUP_CURVE_25519)
                .addDhGroup(SaProposal.DH_GROUP_2048_BIT_MODP)
                .build();
        ChildSaProposal childProposal = new ChildSaProposal.Builder()
                .addEncryptionAlgorithm(
                        SaProposal.ENCRYPTION_ALGORITHM_AES_GCM_16,
                        SaProposal.KEY_LEN_AES_256)
                .addDhGroup(SaProposal.DH_GROUP_CURVE_25519)
                .addDhGroup(SaProposal.DH_GROUP_2048_BIT_MODP)
                .addDhGroup(SaProposal.DH_GROUP_NONE)
                .build();
        IkeSessionParams ikeParams = new IkeSessionParams.Builder()
                .setServerHostname(ikev2Ip)
                .setLocalIdentification(new IkeFqdnIdentification(user))
                .setRemoteIdentification(
                        new IkeFqdnIdentification(nodeHost))
                .addIkeSaProposal(ikeProposal)
                .setAuthEap(null, new EapSessionConfig.Builder()
                        .setEapMsChapV2Config(user, pass)
                        .build())
                .build();
        TunnelModeChildSessionParams childParams =
                new TunnelModeChildSessionParams.Builder()
                        .addChildSaProposal(childProposal)
                        .addInternalAddressRequest(2) // AF_INET
                        .addInternalDnsServerRequest(2)
                        .build();
        return new Ikev2VpnProfile.Builder(
                new IkeTunnelConnectionParams(ikeParams, childParams))
                .setBypassable(false)
                .build();
    }

    /** One bounded platform-profile attempt. «متصل» only after
     *  trace verifies the chosen country; failure releases the
     *  slot observably before returning, so the next form (or
     *  Auto's AmneziaWG TUN) never races a held slot. */
    private static Attempt tryProfile(Context ctx, VpnManager vm,
            Ikev2VpnProfile profile, String label,
            Result res, AbortCheck abort) throws Exception {
        Attempt a = new Attempt();
        lastPlatformError = "";
        Intent consent = vm.provisionVpnProfile(profile);
        if (consent != null) {
            a.consentNeeded = true;
            a.error = "اجازه IKEv2 را در پنجره سیستم تأیید کن و دوباره وصل شو";
            try {
                consent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(consent);
                State.log("[app] ikev2: system consent dialog launched");
            } catch (Throwable t) {
                State.log("[app] ikev2: consent dialog failed: "
                        + t.getMessage());
            }
            return a;
        }
        State.log("[app] ikev2: attempt " + label
                + " local_id=ikev2-username"
                + " country=" + res.country
                + " auth=eap-mschapv2 credential=type-ikev2"
                + " (OS: UDP 500 -> NAT-T 4500)");
        vm.startProvisionedVpnProfile();
        started = true;
        long startAt = System.currentTimeMillis();
        long deadline = startAt + ATTEMPT_BUDGET_MS;
        String failWhy = "timeout";
        while (System.currentTimeMillis() < deadline) {
            if (abort != null && abort.aborted()) {
                a.aborted = true;
                a.error = "IKEv2 لغو شد";
                stopAndWait(ctx, 4000);
                return a;
            }
            if (transportUp(ctx)) {
                String info = fetchTrace(6000);
                if (info != null) {
                    String loc = SocksTrace.exitCountry(info);
                    if (res.country.isEmpty()
                            || res.country.equals(loc)) {
                        a.connected = true;
                        res.exitInfo = info;
                        State.log("[app] ikev2: traffic verified "
                                + info + " via " + label);
                        return a;
                    }
                    State.log("[app] ikev2: trace exit " + info
                            + " is not chosen country "
                            + res.country + " yet; waiting");
                }
            }
            int state = profileState(vm);
            if (state == VpnProfileState.STATE_FAILED) {
                failWhy = "profile-state=FAILED";
                break;
            }
            if (state == VpnProfileState.STATE_DISCONNECTED
                    && System.currentTimeMillis() > startAt + 4000) {
                failWhy = "profile-state=DISCONNECTED";
                break;
            }
            Thread.sleep(700);
        }
        String platErr = lastPlatformError;
        State.log("[app] ikev2: attempt failed " + label
                + " (" + failWhy
                + (platErr.isEmpty() ? "" : ", platform: " + platErr)
                + "); releasing platform VPN slot");
        stopAndWait(ctx, 8000);
        a.error = "IKEv2 احراز نشد (" + label + ", " + failWhy
                + (platErr.isEmpty() ? "" : " [" + platErr + "]")
                + ") — لاگ را بفرست تا علت دقیق معلوم شود";
        return a;
    }

    /** VpnProfileState state, or -1 when unavailable (<API 33
     *  or no provisioned profile). */
    private static int profileState(VpnManager vm) {
        if (Build.VERSION.SDK_INT < 33) return -1;
        try {
            VpnProfileState s = vm.getProvisionedVpnProfileState();
            return s == null ? -1 : s.getState();
        } catch (Throwable t) {
            return -1;
        }
    }

    /** Log VpnManager error events (IKE protocol error type /
     *  network error code) — the real system error instead of
     *  a bare "stopped". API 33+. */
    private static BroadcastReceiver registerEventLogger(
            final Context ctx) {
        if (Build.VERSION.SDK_INT < 33) return null;
        try {
            BroadcastReceiver r = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    try {
                        StringBuilder sb = new StringBuilder();
                        if (i.getCategories() != null) {
                            sb.append(i.getCategories());
                        }
                        int code = i.getIntExtra(
                                VpnManager.EXTRA_ERROR_CODE, -999);
                        int cls = i.getIntExtra(
                                VpnManager.EXTRA_ERROR_CLASS, -999);
                        if (code != -999) {
                            sb.append(" errorCode=").append(code)
                                    .append('(')
                                    .append(ikeErrorName(code))
                                    .append(')');
                        }
                        if (cls != -999) {
                            sb.append(" errorClass=").append(cls)
                                    .append(cls == VpnManager
                                            .ERROR_CLASS_NOT_RECOVERABLE
                                            ? "(not-recoverable)"
                                            : "(recoverable)");
                        }
                        lastPlatformError = sb.toString();
                        State.log("[app] ikev2 platform event: "
                                + lastPlatformError);
                    } catch (Throwable ignored) {}
                }
            };
            IntentFilter f = new IntentFilter(
                    VpnManager.ACTION_VPN_MANAGER_EVENT);
            f.addCategory(VpnManager.CATEGORY_EVENT_IKE_ERROR);
            f.addCategory(VpnManager.CATEGORY_EVENT_NETWORK_ERROR);
            f.addCategory(VpnManager.CATEGORY_EVENT_DEACTIVATED_BY_USER);
            ctx.registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED);
            return r;
        } catch (Throwable t) {
            State.log("[app] ikev2: event logger unavailable: "
                    + t.getMessage());
            return null;
        }
    }

    /** IkeProtocolException error-type names (RFC 7296 notify
     *  types) for the log; network codes share the extra. */
    static String ikeErrorName(int code) {
        switch (code) {
            case 0: return "NETWORK_UNKNOWN_HOST";
            case 1: return "UNSUPPORTED_CRITICAL_PAYLOAD-or-NETWORK_PROTOCOL_TIMEOUT";
            case 2: return "NETWORK_LOST";
            case 3: return "NETWORK_IO";
            case 4: return "INVALID_IKE_SPI";
            case 5: return "INVALID_MAJOR_VERSION";
            case 7: return "INVALID_SYNTAX";
            case 9: return "INVALID_MESSAGE_ID";
            case 14: return "NO_PROPOSAL_CHOSEN";
            case 17: return "INVALID_KE_PAYLOAD";
            case 24: return "AUTHENTICATION_FAILED";
            case 34: return "SINGLE_PAIR_REQUIRED";
            case 35: return "NO_ADDITIONAL_SAS";
            case 36: return "INTERNAL_ADDRESS_FAILURE";
            case 37: return "FAILED_CP_REQUIRED";
            case 38: return "TS_UNACCEPTABLE";
            case 39: return "INVALID_SELECTORS";
            case 43: return "TEMPORARY_FAILURE";
            case 44: return "CHILD_SA_NOT_FOUND";
            default: return "code-" + code;
        }
    }

    /** One Cloudflare trace over the current default network
     *  (the platform VPN while it runs). Returns the standard
     *  "IP • CC" exit-info shape, or null. */
    static String fetchTrace(int timeoutMs) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(
                    "https://www.cloudflare.com/cdn-cgi/trace")
                    .openConnection();
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setUseCaches(false);
            if (c.getResponseCode() != 200) return null;
            BufferedReader r = new BufferedReader(new InputStreamReader(
                    c.getInputStream(), "UTF-8"));
            String ip = null, loc = null, line;
            while ((line = r.readLine()) != null) {
                if (line.startsWith("ip=")) ip = line.substring(3).trim();
                else if (line.startsWith("loc=")) loc = line.substring(4).trim();
            }
            r.close();
            if (ip == null || ip.isEmpty()) return null;
            return loc == null || loc.isEmpty() ? ip : ip + " • " + loc;
        } catch (Throwable t) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    public static void stop(Context ctx) {
        if (Build.VERSION.SDK_INT < 30 || !started) return;
        started = false;
        try {
            VpnManager vm = (VpnManager) ctx.getSystemService(
                    Context.VPN_MANAGEMENT_SERVICE);
            if (vm != null) {
                vm.stopProvisionedVpnProfile();
                State.log("[app] ikev2: platform profile stopped");
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Stop our platform profile and wait, bounded, until the
     * system VPN slot is observably released: profile state
     * FAILED/DISCONNECTED (API 33+), or no VPN transport where
     * state is unavailable. A fixed sleep alone never proved
     * release; polling the observable state does, and the bound
     * keeps a stuck teardown from hanging Auto forever. Safe to
     * call when nothing of ours is running.
     */
    public static void stopAndWait(Context ctx, long budgetMs) {
        if (Build.VERSION.SDK_INT < 30) return;
        VpnManager vm = null;
        try {
            vm = (VpnManager) ctx.getSystemService(
                    Context.VPN_MANAGEMENT_SERVICE);
        } catch (Throwable ignored) {}
        boolean wasStarted = started;
        started = false;
        if (vm != null) {
            try {
                vm.stopProvisionedVpnProfile();
                if (wasStarted) {
                    State.log("[app] ikev2: platform profile stopped");
                }
            } catch (Throwable ignored) {}
        }
        long deadline = System.currentTimeMillis() + Math.max(0, budgetMs);
        while (true) {
            int state = vm == null ? -1 : profileState(vm);
            boolean released = state == VpnProfileState.STATE_FAILED
                    || state == VpnProfileState.STATE_DISCONNECTED
                    || (state == -1 && !transportUp(ctx));
            if (released) {
                State.log("[app] ikev2: platform VPN slot released"
                        + " state=" + profileStateName(state));
                return;
            }
            if (System.currentTimeMillis() >= deadline) {
                State.log("[app] ikev2: platform VPN slot still held"
                        + " after " + budgetMs + "ms state="
                        + profileStateName(state)
                        + " transport=" + transportUp(ctx)
                        + "; continuing bounded fallback");
                return;
            }
            try { Thread.sleep(200); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static String profileStateName(int state) {
        if (Build.VERSION.SDK_INT >= 33) {
            if (state == VpnProfileState.STATE_CONNECTED) return "CONNECTED";
            if (state == VpnProfileState.STATE_CONNECTING) return "CONNECTING";
            if (state == VpnProfileState.STATE_DISCONNECTED) return "DISCONNECTED";
            if (state == VpnProfileState.STATE_FAILED) return "FAILED";
        }
        return "unknown";
    }

    public static boolean transportUp(Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                if (caps != null && caps.hasTransport(
                        NetworkCapabilities.TRANSPORT_VPN)) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }
}
