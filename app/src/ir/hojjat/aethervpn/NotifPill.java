package ir.hojjat.aethervpn;

/**
 * v2.30 status-bar pill direction picker (pure, JVM-tested).
 *
 * The pill shows ONE speed with ONE arrow: download with a down
 * arrow while downloading, upload with an up arrow while
 * uploading (Hojjat 2026-12-28). The dominant direction wins,
 * with hysteresis so the arrow does not flicker when both
 * directions are similar: the other direction must clearly
 * exceed the current one (1.5x + 1 KB/s) for two consecutive
 * one-second samples before the arrow flips. Idle/near-zero
 * defaults to download, like the reference «↓ 0 B/s».
 */
final class NotifPill {
    /** Below this both ways counts as idle. */
    static final double IDLE_BPS = 512;
    /** Absolute margin the challenger must also clear. */
    static final double MARGIN_BPS = 1024;
    /** Ratio the challenger must clear. */
    static final double RATIO = 1.5;
    /** Consecutive winning samples before flipping. */
    static final int CONFIRM_SAMPLES = 2;

    private boolean down = true;
    private int pending;

    /** Feed one sample; returns true = show download (↓). */
    boolean update(double rxBps, double txBps) {
        if (rxBps < IDLE_BPS && txBps < IDLE_BPS) {
            down = true;
            pending = 0;
            return down;
        }
        Boolean candidate = null;
        if (txBps > rxBps * RATIO + MARGIN_BPS) candidate = Boolean.FALSE;
        else if (rxBps > txBps * RATIO + MARGIN_BPS) candidate = Boolean.TRUE;
        if (candidate == null || candidate.booleanValue() == down) {
            pending = 0;
            return down;
        }
        if (++pending >= CONFIRM_SAMPLES) {
            down = candidate.booleanValue();
            pending = 0;
        }
        return down;
    }

    boolean isDown() { return down; }

    void reset() {
        down = true;
        pending = 0;
    }
}
