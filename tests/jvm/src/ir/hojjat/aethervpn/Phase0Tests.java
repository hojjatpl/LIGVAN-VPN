package ir.hojjat.aethervpn;

import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Phase 0 (ROADMAP-FIXES) pure-JVM test harness. No Android runtime,
 * no network, no JUnit (none in toolchain/m2 — only BOM POMs; the
 * Gradle-bundled junit jar is a build-internal artifact, so this is a
 * plain main-based harness instead).
 *
 * Usage: Phase0Tests <repo-root> [--strict-i18n]
 * Exit code 0 = all checks passed, 1 = failures (listed on stdout).
 */
public final class Phase0Tests {
    private Phase0Tests() {}

    public static void main(String[] args) throws Exception {
        Path repoRoot = Paths.get(args.length > 0 ? args[0] : ".")
                .toAbsolutePath().normalize();
        boolean strict = false;
        for (String a : args) if ("--strict-i18n".equals(a)) strict = true;

        I18nTests.run(repoRoot, strict);
        StateTests.run();
        ExitModeTests.run(repoRoot);
        ExitCountryTests.run();
        GlobeLightTests.run();
        NotifPillTests.run();
        WarpCacheTests.run();
        WindscribeProtocolPlanTests.run(repoRoot);
        HomeFeedbackTests.run(repoRoot);
        ChangeIpFeedbackTests.run(repoRoot);

        System.out.println("== summary: " + Check.passed + " passed, "
                + Check.failures.size() + " failed"
                + (strict ? " (strict i18n)" : ""));
        if (!Check.failures.isEmpty()) {
            System.out.println("failures:");
            for (String f : Check.failures) System.out.println("  - " + f);
            System.exit(1);
        }
    }
}
