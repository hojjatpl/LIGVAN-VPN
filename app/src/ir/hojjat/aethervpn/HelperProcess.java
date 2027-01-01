package ir.hojjat.aethervpn;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.util.concurrent.TimeUnit;

/**
 * M-05: one bounded way to run a helper core process. The stdout
 * reader starts BEFORE stdin is written (a chatty core + large
 * stdin JSON can otherwise fill both pipes and deadlock), stdin is
 * always closed, and a hung helper is destroyed, then forcibly
 * killed, at the timeout instead of blocking its caller forever.
 * Captcha/verify flows pass generous, user-visible timeouts.
 */
final class HelperProcess {
    private HelperProcess() {}

    interface LineHandler { void onLine(String line); }

    static final int TIMEOUT = -2;

    /** Returns exit code, or TIMEOUT. Handler runs on reader thread. */
    static int run(ProcessBuilder pb, byte[] stdin, long timeoutMs,
                   final LineHandler handler) throws Exception {
        final Process proc = pb.start();
        Thread reader = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    BufferedReader r = new BufferedReader(
                            new InputStreamReader(proc.getInputStream(), "UTF-8"));
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (handler != null) handler.onLine(line);
                    }
                } catch (Throwable ignored) {}
            }
        }, "helper-reader");
        reader.setDaemon(true);
        reader.start();
        try {
            OutputStream out = proc.getOutputStream();
            if (stdin != null) out.write(stdin);
            out.close();
        } catch (Throwable ignored) {}
        boolean done = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
        if (!done) {
            State.log("[app] helper process timed out after "
                    + (timeoutMs / 1000) + "s; destroying");
            proc.destroy();
            if (!proc.waitFor(3, TimeUnit.SECONDS)) {
                try { proc.destroyForcibly(); } catch (Throwable ignored) {}
                proc.waitFor(3, TimeUnit.SECONDS);
            }
            reader.join(2000);
            return TIMEOUT;
        }
        reader.join(5000);
        return proc.exitValue();
    }

    /** M-06: cancel-and-wait with escalation. */
    static void cancelAndWait(Process p, String what) {
        if (p == null) return;
        try {
            if (!CoreManager.isAlive(p)) return;
            p.destroy();
            if (!p.waitFor(3, TimeUnit.SECONDS)
                    && CoreManager.isAlive(p)) {
                State.log("[app] " + what + " did not stop; forcing");
                try { p.destroyForcibly(); } catch (Throwable ignored) {}
                p.waitFor(3, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable ignored) {}
    }
}
