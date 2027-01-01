package ir.hojjat.aethervpn;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Windscribe protocol order for ONE serialized connect attempt.
 *
 * Auto is a monotonic cursor, never a restart: IKEv2 (one bounded
 * platform-profile attempt) -> AmneziaWG -> TCP (the chain core
 * owns the AmneziaWG -> TCP step). A failed IKEv2 variant advances
 * the cursor inside the same attempt; it must never dispatch a
 * fresh connect, which is how Auto could appear to loop IKEv2
 * instead of reaching AmneziaWG.
 *
 * The effective setting is frozen at attempt start. A recovery
 * snapshot wins over live preferences: if AmneziaWG is the path
 * that verified, recovery resumes AmneziaWG even when the live
 * preference still says Auto/IKEv2. Live preferences apply only
 * to the next manual attempt.
 *
 * Pure Java (no Android types) so the JVM tests execute the real
 * decision table, including simulated FAILED IKEv2 variants.
 */
final class WindscribeProtocolPlan {
    static final String AUTO = "auto";
    static final String IKEV2 = "ikev2";
    static final String AMNEZIA = "amnezia";
    static final String TCP = "tcp";

    private WindscribeProtocolPlan() {}

    /** Snapshot (recovery) wins; invalid values read as Auto. */
    static String effectiveSetting(String snapshotSetting,
                                   String preferenceSetting) {
        String chosen = isValid(snapshotSetting)
                ? snapshotSetting : preferenceSetting;
        return isValid(chosen) ? chosen : AUTO;
    }

    static boolean isValid(String setting) {
        return AUTO.equals(setting) || IKEV2.equals(setting)
                || AMNEZIA.equals(setting) || TCP.equals(setting);
    }

    /** Auto and explicit IKEv2 start on the platform profile. */
    static boolean ikev2First(String setting) {
        return AUTO.equals(setting) || IKEV2.equals(setting);
    }

    static boolean explicitIkev2(String setting) {
        return IKEV2.equals(setting);
    }

    /**
     * Next stage after the IKEv2 attempt did not verify.
     * Returns AMNEZIA when the same attempt must fall through,
     * or null when the attempt ends here: explicit IKEv2 (the
     * user's choice is honoured, no silent substitute) or a
     * user/stop abort. Consent-needed in Auto still falls
     * through: the system dialog was launched for next time,
     * and AmneziaWG needs no platform-profile consent.
     */
    static String afterIkev2Failure(String setting, boolean aborted) {
        if (aborted) return null;
        if (AUTO.equals(setting)) return AMNEZIA;
        return null;
    }

    /**
     * Protocol handed to the chain core. TCP only for an explicit
     * TCP choice; every other chain entry is AmneziaWG, whose
     * core falls to TCP only after documented AmneziaWG failure.
     * Plain WireGuard UDP never re-enters through this door.
     */
    static String chainProtocol(String setting) {
        return TCP.equals(setting) ? TCP : AMNEZIA;
    }

    /** Full ordered stage list for a setting, each stage once. */
    static List<String> stages(String setting) {
        List<String> out = new ArrayList<String>();
        if (ikev2First(setting)) out.add(IKEV2);
        if (AUTO.equals(setting) || AMNEZIA.equals(setting)) {
            out.add(AMNEZIA);
            out.add(TCP);
        } else if (TCP.equals(setting)) {
            out.add(TCP);
        }
        return Collections.unmodifiableList(out);
    }
}
