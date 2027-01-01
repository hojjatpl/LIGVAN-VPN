package ir.hojjat.aethervpn;

import android.content.Context;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Phase 0 guard: every Persian literal in the UI sources resolves to
 * non-Persian text in English mode (ROADMAP-FIXES Phase 0 step 2).
 *
 * Scope: string literals in app/src/**.java and **.kt, excluding
 * I18n.java itself (its table is checked separately via MAP). That
 * includes error/exception strings, which surface in toasts/status.
 *
 * KNOWN_UNRESOLVED is the exact Phase 0 baseline finding on v1.85:
 * 12 literals that do NOT fully resolve today. The default run fails
 * if any *other* literal stops resolving, and also fails if a listed
 * literal starts resolving (stale baseline — remove it then, in the
 * phase that fixes it). `--strict-i18n` ignores the baseline and
 * shows the raw red result.
 */
final class I18nTests {
    private I18nTests() {}

    private static final Set<String> KNOWN_UNRESOLVED = new LinkedHashSet<String>();
    static {
        // Phase 7: all 12 Phase 0 baseline literals now resolve.
    }

    static void run(Path repoRoot, boolean strict) throws Exception {
        Check.section("I18n");
        uninitializedGate();
        tableIntegrity();
        literalCoverage(repoRoot, strict);
        translationBehavior();
        languageResolution();
    }

    /** Must run before any I18n.init in this JVM. */
    private static void uninitializedGate() {
        Check.that("i18n: not english before init", !I18n.english());
        Check.eq("i18n: tr passes through before init", "متصل", I18n.tr("متصل"));
    }

    @SuppressWarnings("unchecked")
    private static void tableIntegrity() throws Exception {
        Field f = I18n.class.getDeclaredField("MAP");
        f.setAccessible(true);
        Map<String, String> map = (Map<String, String>) f.get(null);
        Check.that("i18n: table size sanity (>=400)", map.size() >= 400,
                "size=" + map.size());
        List<String> bad = new ArrayList<String>();
        for (Map.Entry<String, String> e : map.entrySet()) {
            if (e.getKey().isEmpty()) bad.add("empty key");
            if (SourceScan.hasPersianScript(I18n.trForce(e.getKey()))) {
                bad.add("key does not resolve: <" + e.getKey() + ">");
            }
            if (SourceScan.hasPersianScript(e.getValue())) {
                bad.add("value still Persian: <" + e.getKey() + "> -> <" + e.getValue() + ">");
            }
        }
        Check.that("i18n: every table key resolves, no Persian values",
                bad.isEmpty(), String.join("; ", bad));
    }

    private static void literalCoverage(Path repoRoot, boolean strict) throws IOException {
        Path srcRoot = repoRoot.resolve("app/src");
        Map<String, List<String>> byLiteral = new LinkedHashMap<String, List<String>>();
        int occurrences = 0;
        try (Stream<Path> walk = Files.walk(srcRoot)) {
            for (Path file : (Iterable<Path>) walk.filter(Files::isRegularFile)::iterator) {
                String name = file.getFileName().toString();
                if (!(name.endsWith(".java") || name.endsWith(".kt"))) continue;
                if (name.equals("I18n.java")) continue;
                String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
                for (String literal : SourceScan.stringLiterals(text)) {
                    if (!SourceScan.hasPersianScript(literal)) continue;
                    occurrences++;
                    List<String> files = byLiteral.get(literal);
                    if (files == null) {
                        files = new ArrayList<String>();
                        byLiteral.put(literal, files);
                    }
                    String rel = srcRoot.relativize(file).toString();
                    if (!files.contains(rel)) files.add(rel);
                }
            }
        }
        System.out.println("i18n scan: " + occurrences + " Persian literal occurrences, "
                + byLiteral.size() + " unique (excluding I18n.java)");
        // Scanner-regression tripwire, not an exact count.
        Check.that("i18n: scan found a plausible number of literals (>=300 unique)",
                byLiteral.size() >= 300, "unique=" + byLiteral.size());

        List<String> unresolved = new ArrayList<String>();
        for (Map.Entry<String, List<String>> e : byLiteral.entrySet()) {
            String out = I18n.trForce(e.getKey());
            if (SourceScan.hasPersianScript(out)) {
                unresolved.add("<" + e.getKey() + "> -> <" + out + "> in " + e.getValue());
            }
        }
        if (strict) {
            Check.that("i18n STRICT: every Persian UI literal resolves in EN",
                    unresolved.isEmpty(),
                    unresolved.size() + " unresolved:\n  " + String.join("\n  ", unresolved));
            return;
        }
        List<String> unexpected = new ArrayList<String>();
        for (Map.Entry<String, List<String>> e : byLiteral.entrySet()) {
            if (KNOWN_UNRESOLVED.contains(e.getKey())) continue;
            String out = I18n.trForce(e.getKey());
            if (SourceScan.hasPersianScript(out)) {
                unexpected.add("<" + e.getKey() + "> -> <" + out + "> in " + e.getValue());
            }
        }
        Check.that("i18n: no unresolved Persian UI literal beyond the Phase 0 baseline ("
                        + KNOWN_UNRESOLVED.size() + " known)",
                unexpected.isEmpty(),
                unexpected.size() + " new unresolved:\n  " + String.join("\n  ", unexpected));
        // Baseline must stay exact: a listed literal that now resolves,
        // or no longer exists in the sources, means the list is stale.
        List<String> stale = new ArrayList<String>();
        for (String known : KNOWN_UNRESOLVED) {
            if (!byLiteral.containsKey(known)) {
                stale.add("no longer in sources: <" + known + ">");
            } else if (!SourceScan.hasPersianScript(I18n.trForce(known))) {
                stale.add("now resolves, remove from baseline: <" + known + ">");
            }
        }
        Check.that("i18n: known-unresolved baseline is exact (not stale)",
                stale.isEmpty(), String.join("; ", stale));
        System.out.println("i18n baseline: " + unresolved.size()
                + " known-unresolved literals (finding, see README/--strict-i18n)");
    }

    private static void translationBehavior() {
        Check.eq("i18n: exact match", "Connected", I18n.trForce("متصل"));
        // Home helper matches the power button; no light-slit copy.
        Check.eq("i18n: home tap-to-connect", "TAP TO CONNECT",
                I18n.trForce("برای اتصال بزن"));
        Check.eq("i18n: average speed label", "AVERAGE SPEED",
                I18n.trForce("میانگین سرعت"));
        Check.eq("i18n: data used label", "DATA USED",
                I18n.trForce("حجم مصرفی"));
        Check.eq("i18n: null passes through", null, I18n.trForce(null));
        Check.eq("i18n: empty passes through", "", I18n.trForce(""));
        Check.eq("i18n: English unchanged", "WireGuard", I18n.trForce("WireGuard"));
        Check.eq("i18n: bidi marks stripped", "Connected",
                I18n.trForce("⁦متصل⁩"));
        Check.eq("i18n: Persian digits + unit", "50 GB", I18n.trForce("۵۰ گیگ"));
        Check.eq("i18n: Arabic-script digits", "50 GB", I18n.trForce("٥٠ گیگ"));
        Check.eq("i18n: singular after 1", "1 profile", I18n.trForce("۱ پروفایل‌ها"));
        // Arabic ي/ك variants normalize onto the Persian table keys.
        Check.eq("i18n: Arabic letter variants", "Settings", I18n.trForce("تنظيمات"));
        String concat = I18n.trForce("متصل شد • WireGuard");
        Check.that("i18n: concatenated string resolves",
                !SourceScan.hasPersianScript(concat), "<" + concat + ">");
        Check.eq("i18n: latinDigits null -> empty", "", I18n.latinDigits(null));
    }

    private static Context ctx(String uiLanguage, Locale locale) {
        Context c = new Context();
        FakeSharedPreferences p = new FakeSharedPreferences();
        if (uiLanguage != null) {
            p.edit().putString("ui_language", uiLanguage).apply();
        }
        c.prefs = p;
        c.locale = locale;
        return c;
    }

    private static void languageResolution() {
        Locale fa = new Locale("fa");
        Check.that("i18n: ui_language=en forces English",
                I18n.resolveEnglish(ctx("en", fa)));
        Check.that("i18n: ui_language=fa forces Persian",
                !I18n.resolveEnglish(ctx("fa", Locale.ENGLISH)));
        Check.that("i18n: system + fa locale -> Persian",
                !I18n.resolveEnglish(ctx("system", fa)));
        Check.that("i18n: system + en locale -> English",
                I18n.resolveEnglish(ctx("system", Locale.ENGLISH)));
        Check.that("i18n: system + other locale -> English",
                I18n.resolveEnglish(ctx("system", Locale.GERMAN)));
        Check.that("i18n: missing pref + fa locale -> Persian",
                !I18n.resolveEnglish(ctx(null, fa)));
        Check.that("i18n: garbage pref falls back to locale (fa)",
                !I18n.resolveEnglish(ctx("xx", fa)));
        Check.that("i18n: garbage pref falls back to locale (en)",
                I18n.resolveEnglish(ctx("xx", Locale.ENGLISH)));

        I18n.init(ctx("fa", Locale.ENGLISH));
        Check.that("i18n: fa mode not english", !I18n.english());
        Check.eq("i18n: fa mode tr untouched", "متصل", I18n.tr("متصل"));
        Check.eq("i18n: fa mode dir RTL", 1, I18n.dir());
        Check.eq("i18n: fa mode textDir RTL", 4, I18n.textDir());

        I18n.init(ctx("en", fa));
        Check.that("i18n: en mode english", I18n.english());
        Check.eq("i18n: en mode tr translates", "Connected", I18n.tr("متصل"));
        Check.eq("i18n: en mode dir LTR", 0, I18n.dir());
        Check.eq("i18n: en mode textDir LTR", 3, I18n.textDir());
        Check.eq("i18n: en mode tr null", null, I18n.tr(null));
    }
}
