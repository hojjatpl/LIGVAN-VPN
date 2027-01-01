package ir.hojjat.aethervpn;

import android.content.Context;
import android.net.ConnectivityManager;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Phase 0 guard: State transitions, above all the paid-for
 * no-downgrade rule — CONNECTED must never fall back to CONNECTING
 * except through the explicit setRecovering() path (v1.22 bug).
 *
 * Order matters: guard/log tests run before State.init (no app
 * context, persist is a no-op); restore/persist runs last because
 * restore is one-shot per process.
 */
final class StateTests {
    private StateTests() {}

    static void run() throws Exception {
        Check.section("State");
        transitionsAndGuard();
        logRing();
        restoreAndPersist();
        phase1Guards();
        logRedaction();
    }

    private static void transitionsAndGuard() {
        AtomicInteger notified = new AtomicInteger();
        State.Listener listener = new State.Listener() {
            @Override public void onStateChanged() { notified.incrementAndGet(); }
        };
        State.addListener(listener);
        try {
            State.setStatus(State.Status.DISCONNECTED, "");
            Check.eq("state: starts disconnected",
                    State.Status.DISCONNECTED, State.status());

            State.setStatus(State.Status.CONNECTING, "در حال اتصال…");
            Check.eq("state: DISCONNECTED->CONNECTING",
                    State.Status.CONNECTING, State.status());
            Check.eq("state: connecting message", "در حال اتصال…", State.message());
            Check.that("state: connectingSince set", State.connectingSince() > 0);
            Check.eq("state: connectedSince cleared while connecting",
                    0L, State.connectedSince());
            long connectingSince = State.connectingSince();

            State.setStatus(State.Status.CONNECTING, "در حال اتصال…");
            Check.eq("state: CONNECTING->CONNECTING keeps connectingSince",
                    connectingSince, State.connectingSince());

            State.setStatus(State.Status.CONNECTED, "متصل");
            Check.eq("state: CONNECTING->CONNECTED",
                    State.Status.CONNECTED, State.status());
            Check.that("state: connectedSince set", State.connectedSince() > 0);
            Check.eq("state: connectingSince cleared once connected",
                    0L, State.connectingSince());
            long connectedSince = State.connectedSince();
            int notifiedAtConnected = notified.get();

            // THE guard: agent log spam must not downgrade a verified tunnel.
            State.setStatus(State.Status.CONNECTING, "در حال اتصال…");
            Check.eq("state GUARD: CONNECTED->CONNECTING blocked",
                    State.Status.CONNECTED, State.status());
            Check.eq("state GUARD: message untouched by blocked downgrade",
                    "متصل", State.message());
            Check.eq("state GUARD: connectedSince untouched by blocked downgrade",
                    connectedSince, State.connectedSince());
            Check.eq("state GUARD: listeners not notified by blocked downgrade",
                    notifiedAtConnected, notified.get());

            State.setStatus(State.Status.CONNECTED, "متصل شد");
            Check.eq("state: CONNECTED->CONNECTED keeps connectedSince",
                    connectedSince, State.connectedSince());
            Check.eq("state: CONNECTED->CONNECTED updates message",
                    "متصل شد", State.message());

            // Explicit recovery is the one legal CONNECTED->CONNECTING.
            State.setRecovering("در حال بازیابی اتصال…");
            Check.eq("state: setRecovering allows CONNECTED->CONNECTING",
                    State.Status.CONNECTING, State.status());
            Check.eq("state: recovery clears connectedSince",
                    0L, State.connectedSince());
            Check.that("state: recovery sets connectingSince",
                    State.connectingSince() > 0);

            // Recovering flag must not leak: guard is armed again after.
            State.setStatus(State.Status.CONNECTED, "متصل");
            State.setStatus(State.Status.CONNECTING, "در حال اتصال…");
            Check.eq("state GUARD: re-armed after recovery completes",
                    State.Status.CONNECTED, State.status());

            State.setStatus(State.Status.DISCONNECTED, "قطع شد");
            Check.eq("state: CONNECTED->DISCONNECTED",
                    State.Status.DISCONNECTED, State.status());
            Check.eq("state: disconnect clears connectedSince",
                    0L, State.connectedSince());
            Check.eq("state: disconnect clears connectingSince",
                    0L, State.connectingSince());

            State.setStatus(State.Status.CONNECTED, null);
            Check.eq("state: DISCONNECTED->CONNECTED direct (restore shape)",
                    State.Status.CONNECTED, State.status());
            Check.eq("state: null message becomes empty", "", State.message());
            State.setStatus(State.Status.DISCONNECTED, "");

            State.setProtocol("gool");
            Check.eq("state: protocol round-trip", "gool", State.protocol());
            State.setWsProtocol("amnezia");
            Check.eq("state: wsProtocol round-trip", "amnezia", State.wsProtocol());
            State.setWsProtocol(null);
            Check.eq("state: wsProtocol null -> empty", "", State.wsProtocol());
            State.setExitInfo("NL");
            Check.eq("state: exitInfo round-trip", "NL", State.exitInfo());
            State.setExitInfo(null);
            Check.eq("state: exitInfo null -> empty", "", State.exitInfo());
        } finally {
            State.removeListener(listener);
            State.setStatus(State.Status.DISCONNECTED, "");
        }
    }

    private static void logRing() {
        State.clearLog();
        State.log(null);
        Check.eq("state: log(null) ignored", "", State.logText());
        for (int i = 0; i < 605; i++) State.log("line-" + i);
        String text = State.logText();
        String[] lines = text.split("\n");
        Check.eq("state: log ring capped at 600", 600, lines.length);
        Check.eq("state: log ring drops oldest", "line-5", lines[0]);
        Check.eq("state: log ring keeps newest", "line-604", lines[599]);
        State.clearLog();
        Check.eq("state: clearLog empties ring", "", State.logText());
    }

    private static void restoreAndPersist() throws Exception {
        File dir = Files.createTempDirectory("ligvan-state-test").toFile();
        FakeSharedPreferences prefs = new FakeSharedPreferences();
        prefs.edit()
                .putString("state_phase", "connected")
                .putLong("state_heartbeat", System.currentTimeMillis())
                .putLong("state_connected_since", 123456789L)
                .putString("state_exit_info", "DE")
                .putString("state_protocol", "gool")
                .putString("state_ws_protocol", "tcp")
                .apply();
        ConnectivityManager cm = new ConnectivityManager();
        cm.vpnActive = true;
        Context ctx = new Context();
        ctx.prefs = prefs;
        ctx.filesDir = dir;
        ctx.systemService = cm;

        State.setStatus(State.Status.DISCONNECTED, "");
        State.init(ctx);
        Check.eq("state: restore with live VPN transport -> CONNECTED",
                State.Status.CONNECTED, State.status());
        Check.eq("state: restore connectedSince", 123456789L, State.connectedSince());
        Check.eq("state: restore exitInfo", "DE", State.exitInfo());
        Check.eq("state: restore protocol", "gool", State.protocol());
        Check.eq("state: restore wsProtocol", "tcp", State.wsProtocol());

        State.setStatus(State.Status.DISCONNECTED, "");
        Check.eq("state: disconnect persists phase", "disconnected",
                prefs.getString("state_phase", null));
        Check.that("state: disconnect removes persisted connected record",
                !prefs.contains("state_connected_since")
                        && !prefs.contains("state_exit_info"));

        State.setStatus(State.Status.CONNECTED, "متصل");
        Check.eq("state: connect persists connectedSince",
                State.connectedSince(), prefs.getLong("state_connected_since", -1));
        Check.eq("state: connect persists phase", "connected",
                prefs.getString("state_phase", null));
        // H-07: CONNECTING must clear the connected record so process
        // death mid-connect/recovery cannot resurrect fake CONNECTED.
        State.setRecovering("در حال بازیابی اتصال…");
        Check.eq("state: connecting persists phase", "connecting",
                prefs.getString("state_phase", null));
        Check.that("state: connecting clears connected record",
                !prefs.contains("state_connected_since"));
        State.setStatus(State.Status.CONNECTED, "متصل");
        State.setExitInfo("FR");
        Check.eq("state: exitInfo persisted while connected",
                "FR", prefs.getString("state_exit_info", null));
        State.setStatus(State.Status.DISCONNECTED, "");

        // Restore is one-shot: a second init must not resurrect state.
        prefs.edit().putLong("state_connected_since", 999L).apply();
        State.init(ctx);
        Check.eq("state: second init does not re-restore",
                State.Status.DISCONNECTED, State.status());

        State.log("persisted-line");
        File logFile = new File(dir, "aether.log");
        for (int i = 0; i < 50 && !(logFile.isFile()
                && logFile.length() > 0); i++) Thread.sleep(100);
        Check.that("state: log written to filesDir/aether.log",
                logFile.isFile()
                        && new String(Files.readAllBytes(logFile.toPath()),
                                StandardCharsets.UTF_8).contains("persisted-line"));
        State.clearLog();
        Check.eq("state: clearLog truncates log file", 0L, logFile.length());
    }

    private static void phase1Guards() {
        long now = 1_000_000L;
        Check.that("H-07 restore: fresh heartbeat + phase + transport",
                State.shouldRestore("connected", 123L, now - 1000, now, true));
        Check.that("H-07 restore: stale heartbeat rejected (dead service)",
                !State.shouldRestore("connected", 123L, now - 999_999, now, true));
        Check.that("H-07 restore: connecting phase rejected",
                !State.shouldRestore("connecting", 123L, now, now, true));
        Check.that("H-07 restore: no transport rejected",
                !State.shouldRestore("connected", 123L, now, now, false));
        Check.that("H-07 restore: legacy record without phase rejected",
                !State.shouldRestore(null, 123L, now, now, true));
        Check.that("H-03 cleanup owns older/equal generation",
                State.generationOwns(3, 5) && State.generationOwns(5, 5));
        Check.that("H-03 cleanup must not touch newer generation",
                !State.generationOwns(6, 5));
        Check.that("H-03 cleanup all (onDestroy) owns any",
                State.generationOwns(99, Integer.MAX_VALUE));
    }

    private static void logRedaction() {
        Check.eq("M-11 redact: private key line",
                "[ws-wg-key] <redacted>",
                State.redactLogLine("[ws-wg-key] {\"private_key\":\"abc\"}"));
        Check.that("M-11 redact: token= value",
                !State.redactLogLine("auth token=secret123 ok").contains("secret123"));
        Check.that("M-11 redact: Bearer value",
                !State.redactLogLine("Authorization: Bearer abc.def").contains("abc.def"));
        Check.that("M-11 redact: PrivateKey = value",
                !State.redactLogLine("PrivateKey = abc123=").contains("abc123"));
        Check.that("M-11 redact: long hex",
                !State.redactLogLine("hash " + "a".repeat(64)).contains("a".repeat(64)));
        Check.eq("M-11 redact: diagnostic line untouched",
                "[proton] stage=server_directory ok",
                State.redactLogLine("[proton] stage=server_directory ok"));
        Check.that("M-11 cap: line length bounded",
                State.redactLogLine("x".repeat(5000)).length() <= 2100);
    }
}
