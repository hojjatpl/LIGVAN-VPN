package ir.hojjat.aethervpn;

/**
 * Test-only stand-in so I18n.java/State.java compile on a plain JVM:
 * they reference only PREFS. The value is asserted against the real
 * AetherVpnService.java source by Phase0Tests, and the real
 * exitMode/setExitMode methods are extracted from that source and
 * executed directly (see ExitModeTests) — this stub never stands in
 * for exit-mode logic.
 */
public class AetherVpnService {
    public static final String PREFS = "settings";
}
