package ir.hojjat.aethervpn;

import android.content.SharedPreferences;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

/**
 * Phase 0 guard: exit_mode transitions (ROADMAP-FIXES Phase 0 step 2).
 *
 * exitMode()/setExitMode() live in AetherVpnService, which cannot be
 * compiled on a plain JVM (whole Android service). Instead the two
 * method bodies are extracted verbatim from the real source file,
 * compiled against the SharedPreferences stub, and executed. If the
 * signatures move or change shape, extraction fails loudly — this
 * test must never silently skip the real code.
 *
 * Valid modes: off (plain WARP), proton, windscribe, mozilla
 * (the last two fully separate direct paths). setExitMode also keeps
 * the legacy proton_enabled/exit_provider pair in sync.
 */
final class ExitModeTests {
    private ExitModeTests() {}

    private static final List<String> MODES =
            Arrays.asList("off", "proton", "windscribe", "mozilla");

    private static Method exitMode;
    private static Method setExitMode;

    static void run(Path repoRoot) throws Exception {
        Check.section("exit_mode");
        loadRealMethods(repoRoot);
        if (exitMode == null) return; // load failure already recorded
        storedModeWins();
        legacyMigration();
        setAndRoundTrip();
        allTransitions();
        characterization();
    }

    private static void loadRealMethods(Path repoRoot) throws Exception {
        Path service = repoRoot.resolve(
                "app/src/ir/hojjat/aethervpn/AetherVpnService.java");
        String src = new String(Files.readAllBytes(service), StandardCharsets.UTF_8);

        // The PREFS stub used to compile I18n/State must match reality.
        Matcher m = Pattern.compile("String PREFS = \"([^\"]*)\"").matcher(src);
        Check.that("exit_mode: PREFS constant found in real source", m.find());
        if (m.reset().find()) {
            Check.eq("exit_mode: stub PREFS matches real PREFS",
                    m.group(1), AetherVpnService.PREFS);
        }

        String get = SourceScan.extractMethod(src,
                "static String exitMode(SharedPreferences p)");
        String set = SourceScan.extractMethod(src,
                "static void setExitMode(SharedPreferences p, String mode)");
        Check.that("exit_mode: exitMode() extracted from real source", get != null);
        Check.that("exit_mode: setExitMode() extracted from real source", set != null);
        if (get == null || set == null) return;

        Path dir = Files.createTempDirectory("ligvan-exitmode-test");
        Path pkg = dir.resolve("ir/hojjat/aethervpn");
        Files.createDirectories(pkg);
        Path file = pkg.resolve("ExitModeUnderTest.java");
        Files.write(file, ("package ir.hojjat.aethervpn;\n"
                + "import android.content.SharedPreferences;\n"
                + "final class ExitModeUnderTest {\n"
                + get + "\n" + set + "\n}\n").getBytes(StandardCharsets.UTF_8));
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        Check.that("exit_mode: JDK compiler available", compiler != null);
        if (compiler == null) return;
        int rc = compiler.run(null, System.out, System.err,
                "-encoding", "UTF-8",
                "-classpath", System.getProperty("java.class.path"),
                "-d", dir.toString(), file.toString());
        Check.eq("exit_mode: extracted methods compile", 0, rc);
        if (rc != 0) return;
        Class<?> cls = Class.forName("ir.hojjat.aethervpn.ExitModeUnderTest", true,
                new java.net.URLClassLoader(
                        new java.net.URL[] { dir.toUri().toURL() },
                        ExitModeTests.class.getClassLoader()));
        exitMode = cls.getDeclaredMethod("exitMode", SharedPreferences.class);
        setExitMode = cls.getDeclaredMethod("setExitMode",
                SharedPreferences.class, String.class);
        exitMode.setAccessible(true);
        setExitMode.setAccessible(true);
    }

    private static String get(FakeSharedPreferences p) throws Exception {
        return (String) exitMode.invoke(null, p);
    }

    private static void set(FakeSharedPreferences p, String mode) throws Exception {
        setExitMode.invoke(null, p, mode);
    }

    /** A valid stored exit_mode always wins over the legacy pair. */
    private static void storedModeWins() throws Exception {
        for (String mode : MODES) {
            FakeSharedPreferences p = new FakeSharedPreferences();
            p.edit().putString("exit_mode", mode)
                    .putBoolean("proton_enabled", !"off".equals(mode))
                    .putString("exit_provider", "proton").apply();
            Check.eq("exit_mode: stored '" + mode + "' returned", mode, get(p));
        }
        // Even a contradictory legacy pair must not leak back in
        // (the original proton_enabled/exit_provider leak).
        FakeSharedPreferences p = new FakeSharedPreferences();
        p.edit().putString("exit_mode", "off")
                .putBoolean("proton_enabled", true)
                .putString("exit_provider", "windscribe").apply();
        Check.eq("exit_mode: stored off beats legacy windscribe", "off", get(p));
        p.edit().putString("exit_mode", "mozilla")
                .putString("exit_provider", "windscribe").apply();
        Check.eq("exit_mode: stored mozilla beats legacy windscribe",
                "mozilla", get(p));
        p.edit().putString("exit_mode", "proton")
                .putString("exit_provider", "windscribe").apply();
        Check.eq("exit_mode: stored proton beats legacy windscribe",
                "proton", get(p));
    }

    /** Missing/invalid exit_mode migrates from the legacy pair. */
    private static void legacyMigration() throws Exception {
        String[] invalid = { null, "", "garbage", "PROTON", " proton", "warp" };
        for (String bad : invalid) {
            FakeSharedPreferences p = new FakeSharedPreferences();
            if (bad != null) p.edit().putString("exit_mode", bad).apply();
            Check.eq("exit_mode: invalid <" + bad + "> + no legacy -> off",
                    "off", get(p));

            p.edit().putBoolean("proton_enabled", true)
                    .putString("exit_provider", "windscribe").apply();
            Check.eq("exit_mode: invalid <" + bad + "> + legacy windscribe",
                    "windscribe", get(p));

            p.edit().putString("exit_provider", "proton").apply();
            Check.eq("exit_mode: invalid <" + bad + "> + legacy proton",
                    "proton", get(p));
        }
        FakeSharedPreferences p = new FakeSharedPreferences();
        p.edit().putBoolean("proton_enabled", true).apply(); // no provider
        Check.eq("exit_mode: legacy enabled, provider missing -> proton",
                "proton", get(p));
        p.edit().putBoolean("proton_enabled", false)
                .putString("exit_provider", "windscribe").apply();
        Check.eq("exit_mode: legacy disabled beats provider -> off",
                "off", get(p));
    }

    private static String expectedProvider(String mode) {
        return "windscribe".equals(mode) ? "windscribe"
                : "mozilla".equals(mode) ? "mozilla" : "proton";
    }

    private static void assertConsistent(String label, FakeSharedPreferences p,
                                         String mode) throws Exception {
        Check.eq(label + ": exit_mode stored", mode,
                p.getString("exit_mode", null));
        Check.eq(label + ": proton_enabled synced", !"off".equals(mode),
                p.getBoolean("proton_enabled", false));
        Check.eq(label + ": exit_provider synced", expectedProvider(mode),
                p.getString("exit_provider", null));
        Check.eq(label + ": round-trip exitMode()", mode, get(p));
    }

    private static void setAndRoundTrip() throws Exception {
        for (String mode : MODES) {
            FakeSharedPreferences p = new FakeSharedPreferences();
            set(p, mode);
            assertConsistent("exit_mode set '" + mode + "'", p, mode);
        }
    }

    /** Every ordered pair A->B ends fully in B, legacy fields included. */
    private static void allTransitions() throws Exception {
        for (String from : MODES) {
            for (String to : MODES) {
                FakeSharedPreferences p = new FakeSharedPreferences();
                set(p, from);
                set(p, to);
                assertConsistent("exit_mode " + from + "->" + to, p, to);
            }
        }
    }

    /**
     * Characterization of current behavior, NOT a spec: the setter
     * does not validate (all current callers pass literals or a
     * snapshot taken from exitMode()). If a later phase hardens it,
     * these checks are supposed to turn red and be updated there.
     */
    private static void characterization() throws Exception {
        FakeSharedPreferences p = new FakeSharedPreferences();
        set(p, "garbage");
        Check.eq("exit_mode CHARACTERIZATION: invalid set stored verbatim",
                "garbage", p.getString("exit_mode", null));
        Check.eq("exit_mode CHARACTERIZATION: invalid set reads back via legacy",
                "proton", get(p));

        FakeSharedPreferences q = new FakeSharedPreferences();
        set(q, null);
        Check.that("exit_mode CHARACTERIZATION: null set removes exit_mode",
                !q.contains("exit_mode"));
        Check.eq("exit_mode CHARACTERIZATION: null set reads back via legacy",
                "proton", get(q));

        // Legacy pair predates Mozilla: provider=mozilla collapses to
        // proton if exit_mode itself is ever lost.
        FakeSharedPreferences r = new FakeSharedPreferences();
        r.edit().putBoolean("proton_enabled", true)
                .putString("exit_provider", "mozilla").apply();
        Check.eq("exit_mode CHARACTERIZATION: legacy mozilla provider -> proton",
                "proton", get(r));
    }
}
