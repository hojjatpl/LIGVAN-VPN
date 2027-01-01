package ir.hojjat.aethervpn;

import ir.hojjat.aethervpn.ui.home.GlobeLight;

/** v2.25 globe light states, v2.26 visibility alphas. */
final class GlobeLightTests {
    private GlobeLightTests() {}

    static void run() {
        Check.section("globe light states");
        Check.eq("idle has no glow", GlobeLight.NONE,
                GlobeLight.glowStatus(0));
        Check.eq("connecting has no glow", GlobeLight.NONE,
                GlobeLight.glowStatus(1));
        Check.eq("connected glow is green state", 2,
                GlobeLight.glowStatus(2));
        Check.eq("error glow is red state", 3,
                GlobeLight.glowStatus(3));
        Check.eq("unknown status has no glow", GlobeLight.NONE,
                GlobeLight.glowStatus(4));

        // Every 0/1/2/3 transition: splash only when entering
        // connected (2) or error (3) from a different state.
        // This covers connected->error (red), error->connected
        // (green), error->connecting (clears, no splash) and
        // connected->manual disconnect (no red).
        for (int from = 0; from <= 3; from++) {
            for (int to = 0; to <= 3; to++) {
                boolean expected = (to == 2 || to == 3) && from != to;
                Check.eq("splash " + from + "->" + to, expected,
                        GlobeLight.shouldSplash(from, to, false));
                Check.eq("reduced motion splash " + from + "->" + to,
                        false, GlobeLight.shouldSplash(from, to, true));
            }
        }

        // v2.26: Hojjat saw no change in v2.25 because the
        // effective settled centre alpha was ~0.15 connected /
        // ~0.09 error (dark). Pin the new alphas inside
        // clearly-visible ranges, identical for green and red
        // (the glow must not inherit the error globe's 0.62
        // alpha), so the light cannot fade back to invisible.
        Check.that("settled centre alpha dark visible",
                GlobeLight.settledCentreAlpha(true) >= 0.25f
                        && GlobeLight.settledCentreAlpha(true) <= 0.32f,
                "was " + GlobeLight.settledCentreAlpha(true));
        Check.that("settled centre alpha light visible",
                GlobeLight.settledCentreAlpha(false) >= 0.20f
                        && GlobeLight.settledCentreAlpha(false) <= 0.26f,
                "was " + GlobeLight.settledCentreAlpha(false));
        Check.that("splash peak centre alpha dark visible",
                GlobeLight.splashPeakCentreAlpha(true) >= 0.45f
                        && GlobeLight.splashPeakCentreAlpha(true) <= 0.55f,
                "was " + GlobeLight.splashPeakCentreAlpha(true));
        Check.that("splash peak centre alpha light visible",
                GlobeLight.splashPeakCentreAlpha(false) >= 0.32f
                        && GlobeLight.splashPeakCentreAlpha(false) <= 0.42f,
                "was " + GlobeLight.splashPeakCentreAlpha(false));
        Check.that("rings clearly visible",
                GlobeLight.ringAlpha(true) >= 0.50f
                        && GlobeLight.ringAlpha(false) >= 0.40f);
        Check.that("splash long enough to notice",
                GlobeLight.SPLASH_SECONDS >= 1.5f
                        && GlobeLight.SPLASH_SECONDS <= 1.7f);
    }
}
