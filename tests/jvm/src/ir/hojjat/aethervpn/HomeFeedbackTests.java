package ir.hojjat.aethervpn;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * v2.49 guards for Hojjat's v2.48 phone feedback (2027-01-01):
 * 1. Home flag must follow the selected country immediately —
 *    AssetBitmap is keyed by path, so a previous country's
 *    bitmap can never survive a selection change.
 * 2. Location sheet servers expand only on the explicit
 *    expand arrow — the expanded set starts empty and is
 *    never seeded from the selected country.
 * 3. No light/dark toggle on Home; Settings button only,
 *    theme stays reachable from Settings (Ui.toggleTheme).
 * 4. No logo icon beside the LIGVAN wordmark (12:15 shot).
 * 5. Bottom card = session average speed (faint chart) +
 *    session data volume (no chart at all), real counters.
 * 6. Vazirmatn is the only UI font, numbers included.
 * 7. Emerald-teal + apricot palette (approved 2027-01-01):
 *    icy/soft-black canvases, no brat/amber left, connected
 *    country low-opacity apricot wash, globe zooms to the
 *    verified country, minimal double-ring power button.
 * Source-level guards (no Compose runtime on the JVM harness);
 * extraction failure is a failure, never a skip.
 */
final class HomeFeedbackTests {
    private HomeFeedbackTests() {}

    private static String read(Path root, String rel) throws Exception {
        Path f = root.resolve(rel);
        Check.that("exists: " + rel, Files.exists(f));
        return new String(Files.readAllBytes(f), StandardCharsets.UTF_8);
    }

    static void run(Path root) throws Exception {
        Check.section("home feedback v2.49");
        String home = read(root,
                "app/src/ir/hojjat/aethervpn/ui/home/HomeScreen.kt");
        String sheet = read(root,
                "app/src/ir/hojjat/aethervpn/ui/home/LocationSheet.kt");
        String main = read(root,
                "app/src/ir/hojjat/aethervpn/MainActivity.java");
        String ui = read(root,
                "app/src/ir/hojjat/aethervpn/Ui.java");

        // 1. Flag follows selection: bitmap state keyed by path.
        Check.that("AssetBitmap keyed by path",
                home.contains("val state = key(path)"));
        Check.that("flag path built from selected code",
                home.contains("\"flags/\" + code.lowercase() + \".webp\""));
        Check.that("home flag from selected country pref",
                main.contains("String flag = selectedFlag(p, mode);")
                        && main.contains("ui.setFlag(flag);"));

        // 2. No auto-expand: starts empty, not seeded by selection.
        Check.that("sheet expanded starts empty",
                sheet.contains("mutableStateOf(emptySet<String>())"));
        Check.that("sheet never seeds expanded from selected row",
                !sheet.contains("selectedRowId?.let { setOf(it) }"));
        Check.that("expand arrow is the manual toggle",
                sheet.contains("onToggleExpand = {")
                        && sheet.contains("expanded + row.id")
                        && sheet.contains("expanded - row.id"));

        // 3. Home corner is Settings only; theme stays in Settings.
        Check.that("no theme callback on Home",
                !home.contains("onTheme") && !main.contains("onTheme"));
        Check.that("no moon/sun toggle icon on Home",
                !home.contains("LigvanIcons.Moon")
                        && !home.contains("LigvanIcons.Sun"));
        Check.that("settings button on Home top bar",
                home.contains("LigvanIcons.SettingsRegular")
                        && home.contains("onClick = onSettings"));
        Check.that("theme toggle still reachable via Ui (Settings)",
                ui.contains("static void toggleTheme"));

        // 4. Top logo icon removed; wordmark + Settings remain.
        Check.that("no logo-wave on Home",
                !home.contains("logo-wave"));
        Check.that("wordmark remains", home.contains("\"LIGVAN\""));

        // 5. Average speed + volume, volume chartless.
        String soft = read(root,
                "app/src/ir/hojjat/aethervpn/ui/components/SoftComponents.kt");
        Check.that("average/volume labels wired",
                main.contains("setAverageLabel")
                        && main.contains("setVolumeLabel")
                        && main.contains("میانگین سرعت")
                        && main.contains("حجم مصرفی"));
        Check.that("volume half has no chart",
                home.contains("showChart = false")
                        && home.contains("if (showChart)"));
        Check.that("average chart faint and short",
                home.contains("opacity = 0.30f")
                        && soft.contains("opacity: Float = 1f")
                        && soft.contains("0.18f * opacity"));
        Check.that("volume from real counter baseline",
                main.contains("sessionTrafficBase(rx, tx, ikev2)")
                        && main.contains("session_traffic_base")
                        && main.contains("double averageBps = volume / elapsed"));
        Check.that("no download/upload halves left on Home",
                !home.contains("downloadLabel")
                        && !home.contains("uploadLabel"));

        // 6. Vazirmatn everywhere in Compose UI.
        String theme = read(root,
                "app/src/ir/hojjat/aethervpn/ui/theme/LigvanTheme.kt");
        Check.that("no Inter/Space Grotesk families",
                !theme.contains("InterFamily")
                        && !theme.contains("SpaceGroteskFamily"));
        Check.that("speed number is Vazirmatn",
                theme.contains("fun speedNumber")
                        && theme.indexOf("VazirmatnFamily",
                                theme.indexOf("fun speedNumber")) > 0);
        Check.that("views font is Vazirmatn asset",
                ui.contains("fonts/Vazirmatn-Regular.ttf")
                        && ui.contains("fonts/Vazirmatn-Bold.ttf"));

        // 7. Emerald + apricot palette, zoom, wash, power ring.
        String tokensKt = read(root,
                "app/src/ir/hojjat/aethervpn/ui/theme/DesignTokens.kt");
        String tokensJava = read(root,
                "app/src/ir/hojjat/aethervpn/DesignTokens.java");
        String globe = read(root,
                "app/src/ir/hojjat/aethervpn/ui/home/GlobeCanvas.kt");
        Check.that("icy light / soft-black dark canvas",
                tokensKt.contains("canvas = Color(0xFFF2F7F7)")
                        && tokensKt.contains("canvas = Color(0xFF0B100F)"));
        Check.that("emerald primary both token tables",
                tokensKt.contains("accent = Color(0xFF0B7A6B)")
                        && tokensKt.contains("accent = Color(0xFF2BD9B4)")
                        && tokensJava.contains("#0B7A6B")
                        && tokensJava.contains("#2BD9B4"));
        Check.that("apricot secondary present",
                tokensKt.contains("0xFFFFB59E")
                        && tokensJava.contains("#FFB59E"));
        Check.that("no brat/amber hex left in tokens/globe/home",
                !tokensKt.contains("EDFF00") && !tokensJava.contains("EDFF00")
                        && !globe.contains("EDFF00") && !home.contains("EDFF00")
                        && !tokensKt.contains("F2A33A")
                        && !globe.contains("F2A33A"));
        Check.that("connected zoom only with known country",
                globe.contains("CONNECTED_ZOOM = 1.28f")
                        && globe.contains("status == 2 && home != null")
                        && globe.contains("zoomState.floatValue"));
        Check.that("apricot wash is low opacity",
                globe.contains("Color(0xFFFFB59E)")
                        && globe.contains("alpha * 0.20f")
                        && globe.contains("alpha * 0.48f"));
        Check.that("power is minimal double ring, no tick dial",
                home.contains("Minimal double ring")
                        && !home.contains("Static survey ticks"));
    }
}
