package ir.hojjat.aethervpn;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Guards for Hojjat's Change IP screenshot feedback
 * (2027-01-01): clear on/off toggles, Proton controls only
 * while Change IP is on, ready-explainer deleted, path choice
 * as a labelled dropdown, and the create button morphing
 * spinner+stages -> re-create/delete pair -> (delete spins)
 * one big create button. Source-level guards like
 * HomeFeedbackTests; extraction failure is a failure.
 */
final class ChangeIpFeedbackTests {
    private ChangeIpFeedbackTests() {}

    private static String read(Path root, String rel) throws Exception {
        Path f = root.resolve(rel);
        Check.that("exists: " + rel, Files.exists(f));
        return new String(Files.readAllBytes(f), StandardCharsets.UTF_8);
    }

    static void run(Path root) throws Exception {
        Check.section("change ip feedback");
        String settings = read(root,
                "app/src/ir/hojjat/aethervpn/SettingsScreen.java");
        String soft = read(root,
                "app/src/ir/hojjat/aethervpn/SoftUi.java");
        String proton = read(root,
                "app/src/ir/hojjat/aethervpn/ProtonHelper.java");
        String i18n = read(root,
                "app/src/ir/hojjat/aethervpn/I18n.java");

        // 1. Toggles read by colour alone (Hojjat): opaque
        // emerald on-track, white/grey off-track, and NO
        // On/Off word chip beside any switch.
        Check.that("switch on-track opaque emerald",
                soft.contains("Color.parseColor(\"#0B7A6B\")")
                        && soft.contains("Color.parseColor(\"#2BD9B4\")")
                        && !soft.contains("#59075E52")
                        && !soft.contains("#592BD9B4"));
        Check.that("switch off-track white/grey",
                soft.contains("Color.parseColor(\"#E3E8E6\")")
                        && soft.contains("Color.parseColor(\"#3A4541\")"));
        Check.that("no on/off word chip beside switches",
                !settings.contains("stateChip"));
        Check.that("about credits Hojjat and Alireza",
                settings.contains(
                        "aboutLine(box, \"ساخته‌شده توسط حجت و علیرضا\")")
                        && i18n.contains("\"Made by Hojjat and Alireza\""));

        // 2. Body (create + path + manual config) only while on.
        Check.that("change ip body hidden while off",
                settings.contains("changeIpBody.setVisibility(View.GONE)")
                        && settings.contains(
                                "buildManualProtonSection(changeIpBody)"));

        // 3. Ready explainer deleted from the page.
        Check.that("ready explainer gone",
                !settings.contains("حساب مهمان پروتون آماده است")
                        && !settings.contains("protonStatusText"));

        // 4. Labelled dropdown instead of stacked path rows.
        Check.that("path dropdown label + field + panel",
                settings.contains("\"پروتون چجوری وصل شه\"")
                        && settings.contains("protonPathOpen")
                        && settings.contains("R.drawable.ic_chevron")
                        && i18n.contains(
                                "\"پروتون چجوری وصل شه\", "
                                        + "\"How should Proton connect\""));
        Check.that("old stacked path descriptions gone",
                !settings.contains("اول وارپ، بعد پروتون از داخلش")
                        && !settings.contains("بدون وارپ، مستقیم به پروتون"));

        // 5. Morphing actions: busy spinner pill naming real
        // stages, not clickable; pair after creation; delete
        // spins and the toggle stays on so the big create
        // button returns in place.
        Check.that("busy pill spinner + stage, not clickable",
                settings.contains("new android.widget.ProgressBar")
                        && settings.contains("pill.setClickable(false)")
                        && settings.contains("guestStageLabel(guestStage)"));
        Check.that("real stages wired from chain core",
                proton.contains("interface GuestStageListener")
                        && proton.contains("emitStage(listener, \"preparing\")")
                        && proton.contains("\"[proton] stage=\"")
                        && settings.contains("\"anonymous_session\"")
                        && settings.contains("\"credentialless\"")
                        && settings.contains("\"server_directory\""));
        Check.that("re-create + delete pair, full labels",
                settings.contains("filledButton(\"ساخت دوباره پروتون\")")
                        && settings.contains("errorButton(\"حذف پروتون\")")
                        && settings.contains("b.setEllipsize(null)"));
        Check.that("delete keeps toggle on, big create returns",
                settings.contains("startGuestDelete")
                        && settings.contains("guestDeleting = true")
                        && !settings.contains(
                                "putBoolean(\"change_ip_on\", false)"));
        Check.that("create success never enables exit while off",
                settings.contains("? \"proton\" : \"off\""));
        Check.that("touch targets at least 52dp in action area",
                settings.contains("plp.height = Ui.dp(SettingsScreen.this, 52)")
                        && settings.contains(
                                "clp.height = Ui.dp(SettingsScreen.this, 52)")
                        && settings.contains(
                                "flp.height = Ui.dp(SettingsScreen.this, 52)"));
    }
}
