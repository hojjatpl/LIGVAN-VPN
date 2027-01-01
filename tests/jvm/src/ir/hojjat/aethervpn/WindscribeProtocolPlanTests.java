package ir.hojjat.aethervpn;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;

/**
 * v2.35 Auto fallback regression tests.
 *
 * These simulate the reported v2.33 failure shape at the decision
 * layer the service actually executes: IKEv2 ends FAILED (or with
 * consent missing), and the same serialized attempt must advance
 * exactly once to AmneziaWG, then TCP inside the chain core. It
 * must never restart at IKEv2. Source checks below pin the service
 * wiring so the tested table cannot drift away from production.
 */
final class WindscribeProtocolPlanTests {
    private WindscribeProtocolPlanTests() {}

    static void run(Path repoRoot) throws Exception {
        Check.section("Windscribe protocol plan / Auto fallback");

        // Exact stage order, each stage once, monotonic.
        Check.eq("auto stages ikev2->amnezia->tcp",
                Arrays.asList("ikev2", "amnezia", "tcp"),
                WindscribeProtocolPlan.stages("auto"));
        Check.eq("explicit ikev2 stages only ikev2",
                Arrays.asList("ikev2"),
                WindscribeProtocolPlan.stages("ikev2"));
        Check.eq("explicit amnezia stages amnezia->tcp",
                Arrays.asList("amnezia", "tcp"),
                WindscribeProtocolPlan.stages("amnezia"));
        Check.eq("explicit tcp stages only tcp",
                Arrays.asList("tcp"),
                WindscribeProtocolPlan.stages("tcp"));
        for (String setting : Arrays.asList(
                "auto", "ikev2", "amnezia", "tcp", "wireguard", null)) {
            Check.that("stages unique for " + setting,
                    new HashSet<String>(
                            WindscribeProtocolPlan.stages(setting)).size()
                            == WindscribeProtocolPlan.stages(setting).size());
            Check.that("plain wireguard never a stage for " + setting,
                    !WindscribeProtocolPlan.stages(setting)
                            .contains("wireguard"));
        }

        // Simulated FAILED IKEv2 in Auto: advance to AmneziaWG in
        // the same attempt. Consent-needed is the same non-abort
        // failure from the plan's point of view.
        Check.eq("auto + ikev2 FAILED advances to amnezia",
                "amnezia",
                WindscribeProtocolPlan.afterIkev2Failure("auto", false));
        Check.eq("auto + ikev2 consent-needed advances to amnezia",
                "amnezia",
                WindscribeProtocolPlan.afterIkev2Failure("auto", false));
        Check.eq("explicit ikev2 + FAILED ends attempt",
                null,
                WindscribeProtocolPlan.afterIkev2Failure("ikev2", false));
        Check.eq("auto + abort does not fall through",
                null,
                WindscribeProtocolPlan.afterIkev2Failure("auto", true));
        Check.eq("explicit ikev2 + abort ends attempt",
                null,
                WindscribeProtocolPlan.afterIkev2Failure("ikev2", true));

        // Recovery snapshot wins over live prefs: the loop fix.
        Check.eq("snapshot amnezia beats live auto",
                "amnezia",
                WindscribeProtocolPlan.effectiveSetting("amnezia", "auto"));
        Check.that("recovery amnezia does not re-enter ikev2",
                !WindscribeProtocolPlan.ikev2First(
                        WindscribeProtocolPlan.effectiveSetting(
                                "amnezia", "auto")));
        Check.eq("snapshot tcp beats live auto",
                "tcp",
                WindscribeProtocolPlan.effectiveSetting("tcp", "auto"));
        Check.eq("snapshot ikev2 beats live amnezia",
                "ikev2",
                WindscribeProtocolPlan.effectiveSetting("ikev2", "amnezia"));
        Check.eq("invalid snapshot falls back to preference",
                "amnezia",
                WindscribeProtocolPlan.effectiveSetting("wireguard", "amnezia"));
        Check.eq("missing snapshot uses preference",
                "tcp",
                WindscribeProtocolPlan.effectiveSetting(null, "tcp"));
        Check.eq("invalid both reads as auto",
                "auto",
                WindscribeProtocolPlan.effectiveSetting("wireguard", "junk"));

        // Chain door: only explicit TCP enters as TCP; every other
        // chain entry is AmneziaWG (core then owns TCP fallback).
        Check.eq("chain auto fallback enters amnezia",
                "amnezia", WindscribeProtocolPlan.chainProtocol("auto"));
        Check.eq("chain amnezia enters amnezia",
                "amnezia", WindscribeProtocolPlan.chainProtocol("amnezia"));
        Check.eq("chain ikev2 cursor cannot enter as wireguard",
                "amnezia", WindscribeProtocolPlan.chainProtocol("ikev2"));
        Check.eq("chain explicit tcp enters tcp",
                "tcp", WindscribeProtocolPlan.chainProtocol("tcp"));

        // Production wiring pins: service must execute this table,
        // freeze snapshot-first, and release the platform slot
        // before TUN establish. IKEv2 profile is one attempt with
        // host=Remote ID=node and username/password auth.
        String service = read(repoRoot,
                "app/src/ir/hojjat/aethervpn/AetherVpnService.java");
        Check.that("service freezes snapshot-first ws setting",
                service.contains("WindscribeProtocolPlan.effectiveSetting("));
        Check.that("service advances via afterIkev2Failure",
                service.contains("WindscribeProtocolPlan\n                        .afterIkev2Failure(wsSetting, ike.aborted)")
                        || service.contains("afterIkev2Failure(wsSetting, ike.aborted)"));
        Check.that("auto consent no longer throws before fallback",
                !service.contains("explicitIkev2 || ike.consentNeeded"));
        Check.that("service releases ike slot before TUN",
                service.contains("WindscribeIkev2.stopAndWait(this, 8000)"));
        Check.that("connect attempts stay serialized by CONNECT_LOCK",
                service.contains("synchronized (CONNECT_LOCK)"));

        String ike = read(repoRoot,
                "app/src/ir/hojjat/aethervpn/WindscribeIkev2.java");
        // Builder(serverAddr, identity): identity is OUR
        // ipsecIdentifier (Windscribe: IPSec identifier =
        // Username), never the node hostname (v2.35 bug).
        // v2.37: country gateway first (native guide), then the
        // official node-IP + remote-identification form; the
        // node-hostname-only profile (v2.36) is gone.
        Check.that("ike gateway forms, identity is ikev2 username",
                ike.contains("new Ikev2VpnProfile.Builder(gateway, user)")
                        && ike.contains("setRemoteIdentification(")
                        && ike.contains("new IkeFqdnIdentification(nodeHost)")
                        && !ike.contains("Builder(nodeHost, nodeHost)")
                        && !ike.contains("Builder(nodeHost, user)")
                        && ike.contains("local_id=ikev2-username"));
        Check.that("ike uses username/password EAP auth",
                ike.contains(".setAuthUsernamePassword(user, pass, null)"));
        Check.that("ike reads gateway + node ip from core",
                ike.contains("optString(\"gateway\"")
                        && ike.contains("optString(\"ikev2_ip\""));
        Check.that("ike failure waits for slot release",
                ike.contains("stopAndWait(ctx, 8000)"));

        String wsAccount = read(repoRoot, "chain/wsaccount.go");
        String wsIkev2 = read(repoRoot, "chain/wsikev2.go");
        Check.that("ike credential fetch asks type=ikev2",
                wsAccount.contains("wsServerCredsHost(upstream, \"\", session, \"ikev2\")")
                        || wsAccount.contains("\"ikev2\""));
        String ikeProfile = wsIkev2.substring(
                wsIkev2.indexOf("func runWSIkev2Profile"));
        Check.that("ike profile path uses ikev2 credential class",
                ikeProfile.contains("wsIkev2Creds(")
                        && !ikeProfile.contains("wsProxyCreds("));
        String main = read(repoRoot, "chain/main.go");
        Check.that("ike credential proof is separate boolean-only mode",
                main.contains("ws-ikev2-credential-proof")
                        && wsIkev2.contains("type wsCredentialProof struct")
                        && wsIkev2.contains("UsernameEqual bool")
                        && wsIkev2.contains("PasswordEqual bool")
                        && wsIkev2.contains("distinct mobile session"));
    }

    private static String read(Path repoRoot, String rel) throws Exception {
        return new String(Files.readAllBytes(repoRoot.resolve(rel)),
                StandardCharsets.UTF_8);
    }
}
