package ir.hojjat.aethervpn;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;

/** v2.32 WARP cached-ring cap + dead eviction checks. */
final class WarpCacheTests {
    private WarpCacheTests() {}

    private static final String TOML =
            "peer = \"188.114.97.75:3138\"\n"
            + "profile = \"balanced\"\n"
            + "carrier = \"wireguard\"\n"
            + "recent = [\"188.114.97.75:3138\", \"162.159.195.234:7281\", "
            + "\"188.114.97.20:3138\", \"162.159.195.144:2371\"]\n";

    static void run() {
        Check.eq("ring order peer-first",
                Arrays.asList("188.114.97.75:3138", "162.159.195.234:7281",
                        "188.114.97.20:3138", "162.159.195.144:2371"),
                WarpCache.ringOf(TOML));

        String capped = WarpCache.prune(TOML, Collections.<String>emptySet());
        Check.that("ring capped at 2", capped != null
                && WarpCache.ringOf(capped).size() == 2);
        Check.that("cap keeps peer + next",
                capped != null && capped.contains(
                        "peer = \"188.114.97.75:3138\"")
                && WarpCache.ringOf(capped).get(1)
                        .equals("162.159.195.234:7281"));
        Check.that("prune preserves profile/carrier",
                capped != null && capped.contains("profile = \"balanced\"")
                && capped.contains("carrier = \"wireguard\""));
        Check.that("already-capped ring untouched",
                WarpCache.prune(capped, Collections.<String>emptySet()) == null);

        String evicted = WarpCache.prune(TOML,
                new HashSet<String>(Arrays.asList("188.114.97.75:3138")));
        Check.that("dead peer evicted, next promoted",
                evicted != null && evicted.contains(
                        "peer = \"162.159.195.234:7281\"")
                && !WarpCache.ringOf(evicted).contains("188.114.97.75:3138"));

        String allDead = WarpCache.prune(TOML, new HashSet<String>(
                WarpCache.ringOf(TOML)));
        Check.that("all-dead ring emptied for fresh scan",
                allDead != null && WarpCache.ringOf(allDead).isEmpty());

        String masque = TOML.replace("wireguard", "masque-h2");
        Check.that("other carrier untouched",
                WarpCache.prune(masque, Collections.<String>emptySet()) == null);

        Check.eq("dead log line parsed", "188.114.97.75:3138",
                WarpCache.parseCachedFailure(
                        "[-] cached endpoint 188.114.97.75:3138 no longer "
                        + "answers (dataplane timeout); trying the next one"));
        Check.eq("refused log line parsed", "162.159.195.234:7281",
                WarpCache.parseCachedFailure(
                        "[-] cached endpoint 162.159.195.234:7281 no longer "
                        + "answers (connection refused); trying the next one"));
        Check.that("success line is not a failure",
                WarpCache.parseCachedFailure(
                        "[+] cached endpoint 188.114.97.75:3138 still works "
                        + "(rtt 748ms); skipping scan") == null);
        Check.eq("success log line parsed", "188.114.97.75:3138",
                WarpCache.parseCachedSuccess(
                        "[+] cached endpoint 188.114.97.75:3138 still works "
                        + "(rtt 748ms); skipping scan"));

        long now = 1_700_000_000_000L;
        String stored = WarpCache.markDead("", "188.114.97.75:3138", now);
        Check.that("dead active inside window",
                WarpCache.activeDead(stored, now + 60_000)
                        .contains("188.114.97.75:3138"));
        Check.that("dead expires after 30m",
                WarpCache.activeDead(stored, now + 31L * 60_000).isEmpty());
        Check.that("clearDead removes mark",
                WarpCache.activeDead(
                        WarpCache.clearDead(stored, "188.114.97.75:3138"),
                        now).isEmpty());

        // v2.33 slow demotion.
        Check.eq("slow rtt parsed (s)", 5150L,
                WarpCache.parseCachedSuccessRttMs(
                        "[+] cached endpoint 188.114.97.75:3138 still works "
                        + "(rtt 5.15s); skipping scan"));
        Check.eq("fast rtt parsed (ms)", 748L,
                WarpCache.parseCachedSuccessRttMs(
                        "[+] cached endpoint 188.114.97.75:3138 still works "
                        + "(rtt 748ms); skipping scan"));
        String demoted = WarpCache.prune(TOML,
                Collections.<String>emptySet(),
                new HashSet<String>(Arrays.asList("188.114.97.75:3138")));
        Check.that("slow peer demoted behind alternative",
                demoted != null && WarpCache.ringOf(demoted).get(0)
                        .equals("162.159.195.234:7281"));
        String alone = "peer = \"188.114.97.75:3138\"\n"
                + "carrier = \"wireguard\"\n"
                + "recent = [\"188.114.97.75:3138\"]\n";
        Check.that("slow alone kept (beats fresh scan)",
                WarpCache.prune(alone, Collections.<String>emptySet(),
                        new HashSet<String>(
                                Arrays.asList("188.114.97.75:3138"))) == null);

    }
}
