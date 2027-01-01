package ir.hojjat.aethervpn;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * WARP cached-endpoint ring hygiene (v2.32).
 *
 * The Aether core verifies its last-connection ring SERIALLY,
 * 6s per dead endpoint, before it starts scanning (core
 * wireguard.rs: verify_endpoint with a 6s budget per ring peer).
 * Alireza's v2.31 log: 4 cached endpoints failed in sequence
 * (~24s burned) before the fresh scan even started. The core is
 * a binary we do not rebuild, so the app bounds the ring it
 * hands the core:
 *
 *  - ring capped at {@link #RING_CAP} endpoints (peer + 1), so a
 *    fully dead cache costs at most ~12s before the scan, while
 *    a live cached endpoint still reconnects in seconds;
 *  - an endpoint the core logs as dead
 *    ("[-] cached endpoint X no longer answers (...)") is
 *    evicted from aether-lastconn.toml immediately and excluded
 *    for 30 minutes, so the next connect never re-burns 6s on it
 *    (connection-refused evicts the same way, at once).
 *
 * Pure functions over the TOML text so JVM tests cover them.
 * Unknown keys (profile/carrier/sni/opener) are preserved
 * verbatim; a ring saved for another carrier is left untouched.
 */
final class WarpCache {
    private WarpCache() {}

    /** Max endpoints handed to the core's serial verifier. */
    static final int RING_CAP = 2;
    /** Dead-endpoint exclusion window. */
    static final long DEAD_EXCLUDE_MS = 30L * 60L * 1000L;
    /** A cached endpoint that answered slower than this is
     *  demoted behind any non-slow ring alternative (v2.33:
     *  Alireza's log had a 5.15s-RTT "still works" after a 6s
     *  dead verify). It is NOT evicted: alone in the ring it
     *  still beats a 1-2 minute fresh scan. */
    static final long SLOW_RTT_MS = 2500L;
    static final long SLOW_DEMOTE_MS = 30L * 60L * 1000L;

    private static final Pattern PEER_LINE =
            Pattern.compile("(?m)^peer\\s*=\\s*\"([^\"]*)\"\\s*$");
    private static final Pattern RECENT_LINE =
            Pattern.compile("(?m)^recent\\s*=\\s*\\[(.*)]\\s*$");
    private static final Pattern CARRIER_LINE =
            Pattern.compile("(?m)^carrier\\s*=\\s*\"([^\"]*)\"\\s*$");
    private static final Pattern QUOTED =
            Pattern.compile("\"([^\"]+)\"");
    private static final Pattern ENDPOINT =
            Pattern.compile("\\d+\\.\\d+\\.\\d+\\.\\d+:\\d+");
    private static final String DEAD_MARKER =
            "cached endpoint ";
    private static final String DEAD_SUFFIX = " no longer answers";

    /** Endpoint from a core dead-cache log line, or null. */
    static String parseCachedFailure(String line) {
        if (line == null) return null;
        int i = line.indexOf(DEAD_MARKER);
        if (i < 0) return null;
        int j = line.indexOf(DEAD_SUFFIX, i);
        if (j < 0) return null;
        String ep = line.substring(i + DEAD_MARKER.length(), j).trim();
        return ENDPOINT.matcher(ep).matches() ? ep : null;
    }

    /** Endpoint from a core cached-success log line, or null. */
    static String parseCachedSuccess(String line) {
        if (line == null) return null;
        int i = line.indexOf(DEAD_MARKER);
        if (i < 0) return null;
        int j = line.indexOf(" still works", i);
        if (j < 0) return null;
        String ep = line.substring(i + DEAD_MARKER.length(), j).trim();
        return ENDPOINT.matcher(ep).matches() ? ep : null;
    }

    /** Ring endpoints in core order (peer first, then recent). */
    static List<String> ringOf(String toml) {
        List<String> out = new ArrayList<String>();
        if (toml == null) return out;
        Set<String> seen = new LinkedHashSet<String>();
        Matcher pm = PEER_LINE.matcher(toml);
        if (pm.find() && ENDPOINT.matcher(pm.group(1)).matches()
                && seen.add(pm.group(1))) {
            out.add(pm.group(1));
        }
        Matcher rm = RECENT_LINE.matcher(toml);
        if (rm.find()) {
            Matcher q = QUOTED.matcher(rm.group(1));
            while (q.find()) {
                String ep = q.group(1);
                if (ENDPOINT.matcher(ep).matches() && seen.add(ep)) {
                    out.add(ep);
                }
            }
        }
        return out;
    }

    /** RTT ms from a cached-success line "(rtt 748ms)" /
     *  "(rtt 5.15s)", or -1. */
    static long parseCachedSuccessRttMs(String line) {
        if (parseCachedSuccess(line) == null) return -1;
        int i = line.indexOf("(rtt ");
        if (i < 0) return -1;
        int j = line.indexOf(')', i);
        if (j < 0) return -1;
        String v = line.substring(i + 5, j).trim();
        try {
            if (v.endsWith("ms")) {
                return Math.round(Double.parseDouble(
                        v.substring(0, v.length() - 2)));
            }
            if (v.endsWith("s")) {
                return Math.round(Double.parseDouble(
                        v.substring(0, v.length() - 1)) * 1000);
            }
        } catch (NumberFormatException ignored) {}
        return -1;
    }

    static String carrierOf(String toml) {
        if (toml == null) return "";
        Matcher cm = CARRIER_LINE.matcher(toml);
        return cm.find() ? cm.group(1) : "";
    }

    /**
     * Prune the ring: drop excluded (dead) endpoints, cap at
     * {@link #RING_CAP}. Returns the new TOML text, or null when
     * nothing changes or the ring belongs to another carrier.
     * An all-dead ring becomes empty peer/recent so the core
     * scans fresh at once instead of verifying corpses.
     */
    static String prune(String toml, Set<String> excluded) {
        return prune(toml, excluded, null);
    }

    static String prune(String toml, Set<String> excluded,
                        Set<String> slow) {
        if (toml == null || toml.isEmpty()) return null;
        String carrier = carrierOf(toml);
        if (!carrier.isEmpty() && !"wireguard".equals(carrier)) {
            return null; // core ignores it for WG anyway; don't touch
        }
        List<String> ring = ringOf(toml);
        if (ring.isEmpty()) return null;
        // Non-slow first (stable), slow demoted behind them but
        // kept when no alternative exists.
        List<String> ordered = new ArrayList<String>();
        for (String ep : ring) {
            if (excluded != null && excluded.contains(ep)) continue;
            if (slow == null || !slow.contains(ep)) ordered.add(ep);
        }
        for (String ep : ring) {
            if (excluded != null && excluded.contains(ep)) continue;
            if (slow != null && slow.contains(ep)) ordered.add(ep);
        }
        List<String> kept = new ArrayList<String>();
        for (String ep : ordered) {
            if (kept.size() >= RING_CAP) break;
            kept.add(ep);
        }
        if (kept.equals(ring)) return null;
        String peer = kept.isEmpty() ? "" : kept.get(0);
        StringBuilder recent = new StringBuilder("recent = [");
        for (int i = 0; i < kept.size(); i++) {
            if (i > 0) recent.append(", ");
            recent.append('"').append(kept.get(i)).append('"');
        }
        recent.append(']');
        String out = toml;
        Matcher pm = PEER_LINE.matcher(out);
        if (pm.find()) {
            out = pm.replaceFirst(Matcher.quoteReplacement(
                    "peer = \"" + peer + "\""));
        } else {
            out = "peer = \"" + peer + "\"\n" + out;
        }
        Matcher rm = RECENT_LINE.matcher(out);
        if (rm.find()) {
            out = rm.replaceFirst(Matcher.quoteReplacement(
                    recent.toString()));
        } else {
            out = out + recent + "\n";
        }
        return out;
    }

    /** Parse the persisted dead list "ep@ts,ep@ts" into the set
     *  still inside the exclusion window. */
    static Set<String> activeDead(String stored, long nowMs) {
        Set<String> out = new LinkedHashSet<String>();
        if (stored == null || stored.isEmpty()) return out;
        for (String part : stored.split(",")) {
            int at = part.lastIndexOf('@');
            if (at <= 0) continue;
            String ep = part.substring(0, at).trim();
            try {
                long ts = Long.parseLong(part.substring(at + 1).trim());
                if (ENDPOINT.matcher(ep).matches()
                        && nowMs - ts < DEAD_EXCLUDE_MS) {
                    out.add(ep);
                }
            } catch (NumberFormatException ignored) {}
        }
        return out;
    }

    /** Stored dead list with {@code endpoint} marked dead now,
     *  expired entries dropped. */
    static String markDead(String stored, String endpoint, long nowMs) {
        StringBuilder sb = new StringBuilder();
        if (stored != null) {
            for (String part : stored.split(",")) {
                int at = part.lastIndexOf('@');
                if (at <= 0) continue;
                String ep = part.substring(0, at).trim();
                if (ep.equals(endpoint)) continue;
                try {
                    long ts = Long.parseLong(
                            part.substring(at + 1).trim());
                    if (nowMs - ts < DEAD_EXCLUDE_MS) {
                        if (sb.length() > 0) sb.append(',');
                        sb.append(ep).append('@').append(ts);
                    }
                } catch (NumberFormatException ignored) {}
            }
        }
        if (sb.length() > 0) sb.append(',');
        sb.append(endpoint).append('@').append(nowMs);
        return sb.toString();
    }

    /** Stored dead list with {@code endpoint} cleared (it proved
     *  itself alive again). */
    static String clearDead(String stored, String endpoint) {
        if (stored == null || stored.isEmpty()) return stored;
        StringBuilder sb = new StringBuilder();
        for (String part : stored.split(",")) {
            int at = part.lastIndexOf('@');
            if (at <= 0) continue;
            String ep = part.substring(0, at).trim();
            if (ep.equals(endpoint)) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(part.trim());
        }
        return sb.toString();
    }
}
