package ir.hojjat.aethervpn.ui.home;

/**
 * Pure state decision + visibility alphas for the Home globe
 * light (v2.25 states, v2.26 visibility).
 *
 * Status meanings are shared with HomeScreen: 0 disconnected,
 * 1 connecting, 2 connected, 3 error. Only connected/error carry
 * a settled coloured glow (green/red respectively), and a splash
 * runs only on the transition into one of those states. Opening
 * Home already connected or already in error therefore shows the
 * settled glow without replaying a splash, manual disconnect and
 * connecting clear the light, and Reduced Motion never splashes.
 * Kept Android-free so the JVM harness can test every transition.
 *
 * v2.26: Hojjat tested v2.25 and saw no change. The arithmetic
 * agreed with him — the settled glow multiplied the globe alpha
 * (1.0 connected, only 0.62 in error) by a 0.30 draw alpha and a
 * 0.50/0.38 core alpha, for an effective centre alpha of about
 * 0.15 connected and 0.09 error in the dark theme. The alphas
 * below are the single source the canvas draws with, and the
 * glow never inherits the globe alpha, so the error state's
 * dimmed globe cannot dim its own red light. Tests pin the
 * effective centre alphas inside clearly-visible ranges so the
 * light cannot quietly fade back to invisible.
 *
 * v2.27: the light is drawn as stepped solid translucent
 * circles (outer/mid/inner), never a colour ramp. The three
 * step alphas composite to the same clearly-visible centre
 * alpha v2.26 proved arithmetically (~0.32 dark, ~0.24
 * light), identical for green and red.
 */
public final class GlobeLight {
    public static final int NONE = -1;
    public static final int CONNECTED = 2;
    public static final int ERROR = 3;

    /** Splash duration; long enough to notice, not slow. */
    public static final float SPLASH_SECONDS = 1.6f;

    // Stepped solid settled circles, outer -> inner. Radii are
    // fractions of the globe radius in GlobeCanvas; alphas
    // composite (SrcOver) to the centre alpha below.
    private static final float[] SETTLED_STEPS_DARK =
            {0.10f, 0.12f, 0.14f};
    private static final float[] SETTLED_STEPS_LIGHT =
            {0.08f, 0.09f, 0.10f};

    private GlobeLight() {}

    /** Settled step alphas, outer to inner, per theme. */
    public static float[] settledStepAlphas(boolean dark) {
        return dark ? SETTLED_STEPS_DARK : SETTLED_STEPS_LIGHT;
    }

    /** Splash solid-circle alpha at full fade, per theme. */
    public static float splashDrawAlpha(boolean dark) {
        return dark ? 0.66f : 0.53f;
    }

    /** Expanding ring alpha at full fade, per theme. */
    public static float ringAlpha(boolean dark) {
        return dark ? 0.55f : 0.45f;
    }

    /**
     * Peak of the splash fade curve fadeIn * (1-p)^1.1 with
     * fadeIn = min(1, 5p): full fade-in at p = 0.2, where the
     * decay term is 0.8^1.1.
     */
    public static float splashPeakFade() {
        return (float) Math.pow(0.8, 1.1);
    }

    /**
     * Effective settled centre alpha. Identical for connected
     * and error: the glow is drawn at full strength regardless
     * of the globe's own status alpha.
     */
    public static float settledCentreAlpha(boolean dark) {
        float remaining = 1f;
        for (float a : settledStepAlphas(dark)) {
            remaining *= 1f - a;
        }
        return 1f - remaining;
    }

    /** Effective splash centre alpha at its peak. */
    public static float splashPeakCentreAlpha(boolean dark) {
        return splashDrawAlpha(dark) * splashPeakFade();
    }

    /** Status whose settled glow should show, or {@link #NONE}. */
    public static int glowStatus(int status) {
        return status == CONNECTED || status == ERROR ? status : NONE;
    }

    /** True only when entering connected/error from another state. */
    public static boolean shouldSplash(
            int previousStatus, int status, boolean reducedMotion) {
        return !reducedMotion
                && glowStatus(status) != NONE
                && previousStatus != status;
    }
}
