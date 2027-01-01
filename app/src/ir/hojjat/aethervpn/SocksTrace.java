package ir.hojjat.aethervpn;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.Charset;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Minimal SOCKS5 client used to prove real traffic THROUGH the local
 * core SOCKS5 proxy. Needed because our own app bypasses the VPN
 * (addDisallowedApplication), so a plain request would show the real IP.
 *
 * Primary proof: Cloudflare /cdn-cgi/trace via a DOMAIN connect to
 * www.cloudflare.com (the core/chain resolves it inside the tunnel).
 * v1.38 connected to 1.1.1.1:80 by IP instead, hoping to skip DNS —
 * but 1.1.1.1 is Cloudflare's DNS service address and does not serve
 * www.cloudflare.com's trace; the reply carried no ip=, so every
 * verify on the WARP-only and Proton paths failed ("trace carried
 * no ip") and tore down healthy tunnels. Never connect trace by IP.
 *
 * Fallback proof: a plain-IP echo service (api.ipify.org) over the
 * same SOCKS5, so a trace hiccup alone never kills a tunnel whose
 * traffic demonstrably flows. "متصل" still requires a real reply
 * through the tunnel either way.
 */
final class SocksTrace {
    static volatile String lastError = "";
    // M-45: per-thread error (race/health no longer overwrite each
    // other) + loser-socket registry for fetchRace.
    private static final ThreadLocal<String> ERR = new ThreadLocal<String>();
    private static final ThreadLocal<java.util.Set<Socket>> RACE_SET =
            new ThreadLocal<java.util.Set<Socket>>();

    private static void setError(String e) {
        ERR.set(e);
        lastError = e;
    }

    private static String error() {
        String e = ERR.get();
        return e == null ? lastError : e;
    }

    private SocksTrace() {}

    /** Country code carried by an exit-info string, or null.
     *  The plain-IP fallback proves traffic but carries no
     *  country; when it wins the verify race the globe has no
     *  verified destination to highlight (v2.14 intermittent
     *  missing arc/country). Pure, JVM-tested. */
    static String exitCountry(String info) {
        if (info == null) return null;
        String[] parts = info.split("•");
        if (parts.length < 2) return null;
        String cc = parts[1].trim().toUpperCase(java.util.Locale.US);
        return cc.length() == 2
                && cc.charAt(0) >= 'A' && cc.charAt(0) <= 'Z'
                && cc.charAt(1) >= 'A' && cc.charAt(1) <= 'Z' ? cc : null;
    }

    static boolean exitHasCountry(String info) {
        return exitCountry(info) != null;
    }

    /** Trace only (carries loc=), for enriching a plain-IP exit
     *  info after connect without delaying the data plane. */
    static String fetchTraceOnly(int socksPort, int timeoutMs) {
        return fetchTrace(socksPort, timeoutMs);
    }

    /** Returns e.g. "203.0.113.7 • DE • warp=on", or null on failure. */
    static String fetch(int socksPort) {
        return fetch(socksPort, 8000);
    }

    static String fetch(int socksPort, int timeoutMs) {
        // Race, never serial: the old trace-then-ip walk cost up to
        // 2x timeoutMs per health check (16s at the default), which
        // is exactly how a dead tunnel stayed «متصل» for over a
        // minute before recovery even started counting failures.
        return fetchRace(socksPort, timeoutMs);
    }

    /** Winner + duration of the last fetchRace, for stage timing
     *  logs ("trace 812ms" / "ip-echo 640ms"). */
    static volatile String lastRaceInfo = "";

    /**
     * Race trace and the plain-IP fallback in parallel; first real
     * reply wins. A cold tunnel's first connection can time out while
     * the second sails through (v1.38 Amnezia verify: attempt 1 timed
     * out after 8s, attempt 2 succeeded — 11s to data plane). Racing
     * turns that into one short wait instead of a serial timeout.
     */
    static String fetchRace(final int socksPort, final int timeoutMs) {
        final java.util.Set<Socket> raceSockets =
                java.util.Collections.newSetFromMap(
                        new java.util.concurrent.ConcurrentHashMap<Socket, Boolean>());
        final AtomicReference<String> winner = new AtomicReference<String>(null);
        final AtomicReference<String> winnerName = new AtomicReference<String>("");
        final AtomicReference<String> traceError = new AtomicReference<String>("");
        final AtomicReference<String> ipError = new AtomicReference<String>("");
        final long raceStart = System.currentTimeMillis();
        Thread t1 = new Thread(new Runnable() {
            @Override public void run() {
                RACE_SET.set(raceSockets);
                String r = fetchTrace(socksPort, timeoutMs);
                if (r != null) {
                    if (winner.compareAndSet(null, r)) winnerName.set("trace");
                } else traceError.set(error());
            }
        }, "verify-trace");
        Thread t2 = new Thread(new Runnable() {
            @Override public void run() {
                RACE_SET.set(raceSockets);
                String r = fetchPlainIp(socksPort, timeoutMs);
                if (r != null) {
                    if (winner.compareAndSet(null, r)) winnerName.set("ip-echo");
                } else ipError.set(error());
            }
        }, "verify-ip");
        t1.setDaemon(true);
        t2.setDaemon(true);
        t1.start();
        t2.start();
        // Both racers carry their own absolute deadline of
        // timeoutMs; the old +2000 slack only ever added dead time
        // when a racer thread was stuck past its deadline.
        long deadline = raceStart + timeoutMs + 750;
        while (winner.get() == null && System.currentTimeMillis() < deadline) {
            if (!t1.isAlive() && !t2.isAlive()) break;
            try { Thread.sleep(25); } catch (InterruptedException e) { break; }
        }
        String r = winner.get();
        lastRaceInfo = (r != null ? winnerName.get() : "none") + " "
                + (System.currentTimeMillis() - raceStart) + "ms";
        // M-45: close loser sockets instead of letting them dribble.
        for (Socket s : raceSockets) {
            try { s.close(); } catch (Throwable ignored) {}
        }
        if (r == null) {
            setError(traceError.get() + "; fallback: " + ipError.get());
        }
        return r;
    }

    private static String fetchTrace(int socksPort, int timeoutMs) {
        String text = httpGet(socksPort, "www.cloudflare.com", "/cdn-cgi/trace", timeoutMs, 1);
        if (text == null) return null;
        String ip = field(text, "ip=");
        if (ip == null || !looksLikeIp(ip)) {
            setError("trace carried no ip (" + statusLine(text) + ")");
            return null;
        }
        String loc = field(text, "loc=");
        String warp = field(text, "warp=");
        StringBuilder sb = new StringBuilder(ip);
        if (loc != null) sb.append("  •  ").append(loc);
        if (warp != null) sb.append("  •  warp=").append(warp);
        return sb.toString();
    }

    private static String fetchPlainIp(int socksPort, int timeoutMs) {
        String text = httpGet(socksPort, "api.ipify.org", "/", timeoutMs, 2);
        if (text == null) return null;
        int split = text.indexOf("\r\n\r\n");
        String body = (split >= 0 ? text.substring(split + 4) : text).trim();
        if (!looksLikeIp(body)) {
            setError("ip echo carried no ip (" + statusLine(text) + ")");
            return null;
        }
        return body;
    }

    /** True once the proof we need is already in the bytes read:
     *  mode 1 (trace) needs a complete ip= line, mode 2 (ip echo)
     *  a complete IP body. Waiting for EOF instead paid a full
     *  extra tunnel RTT (FIN through a 500-1000ms path) on every
     *  verify/health check for bytes nobody reads. Pure, so the
     *  rule is testable without a socket. */
    static boolean proofComplete(String text, int mode) {
        if (text == null) return false;
        int split = text.indexOf("\r\n\r\n");
        if (split < 0) return false;
        String body = text.substring(split + 4);
        if (mode == 1) {
            // ip= proves traffic, loc= carries the exit country
            // the globe needs; both complete lines, then stop.
            // A reply without loc= simply reads to EOF as before.
            int at = body.indexOf("ip=");
            if (at < 0) return false;
            int end = body.indexOf('\n', at);
            if (end < 0) return false;
            if (!looksLikeIp(body.substring(at + 3, end).trim())) return false;
            int loc = body.indexOf("loc=");
            return loc >= 0 && body.indexOf('\n', loc) >= 0;
        }
        if (mode == 2) {
            // Require the terminating newline: a partial body like
            // "203.0.113." already passes looksLikeIp and must not
            // be returned as the exit address.
            return body.endsWith("\n") && looksLikeIp(body.trim());
        }
        return false;
    }

    /** HTTP/1.0 GET through SOCKS5 with a DOMAIN connect (atyp=3), so
     *  name resolution happens inside the tunnel, never on the real
     *  network and never via a hard-coded service IP. Returns as
     *  soon as proofComplete() is satisfied; EOF/timeout otherwise. */
    private static String httpGet(int socksPort, String host, String path, int timeoutMs, int proofMode) {
        Socket s = new Socket();
        java.util.Set<Socket> race = RACE_SET.get();
        if (race != null) race.add(s);
        // M-45: one absolute deadline for connect+greeting+reply+body.
        final long deadline = System.currentTimeMillis() + timeoutMs;
        try {
            s.connect(new InetSocketAddress("127.0.0.1", socksPort),
                    remaining(deadline));
            s.setSoTimeout(remaining(deadline));
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();

            out.write(new byte[]{0x05, 0x01, 0x00});
            out.flush();
            byte[] greet = readN(in, 2);
            if (greet[0] != 0x05 || greet[1] != 0x00) { setError("socks greeting refused"); return null; }

            byte[] hostBytes = host.getBytes(Charset.forName("US-ASCII"));
            ByteArrayOutputStream req = new ByteArrayOutputStream();
            req.write(new byte[]{0x05, 0x01, 0x00, 0x03, (byte) hostBytes.length});
            req.write(hostBytes);
            req.write(new byte[]{0x00, 0x50}); // port 80
            out.write(req.toByteArray());
            out.flush();

            byte[] head = readN(in, 4);
            if (head[1] != 0x00) { setError("socks connect reply=" + (head[1] & 0xff)); return null; }
            int atyp = head[3] & 0xff;
            if (atyp == 0x01) readN(in, 4 + 2);
            else if (atyp == 0x03) { int len = in.read(); if (len < 0) return null; readN(in, len + 2); }
            else if (atyp == 0x04) readN(in, 16 + 2);
            else return null;

            String http = "GET " + path + " HTTP/1.0\r\nHost: " + host + "\r\n"
                    + "User-Agent: AetherVPN\r\nConnection: close\r\n\r\n";
            out.write(http.getBytes(Charset.forName("US-ASCII")));
            out.flush();

            ByteArrayOutputStream body = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while (true) {
                s.setSoTimeout(remaining(deadline));
                n = in.read(buf);
                if (n <= 0) break;
                body.write(buf, 0, n);
                if (body.size() > 65536) break;
                if (proofComplete(new String(body.toByteArray(),
                        Charset.forName("UTF-8")), proofMode)) break;
            }
            return new String(body.toByteArray(), Charset.forName("UTF-8"));
        } catch (Throwable t) {
            setError(String.valueOf(t));
            return null;
        } finally {
            if (race != null) race.remove(s);
            try { s.close(); } catch (Throwable ignored) {}
        }
    }

    private static int remaining(long deadlineMs) {
        long left = deadlineMs - System.currentTimeMillis();
        if (left <= 0) throw new IllegalStateException("overall deadline exceeded");
        return (int) Math.min(left, Integer.MAX_VALUE);
    }

    /**
     * Steady-state download measurement through SOCKS5, mirroring
     * the chain core's [speed] line: connect+TLS timed separately,
     * slow-start warmup uncounted, bytes counted only inside a
     * shared window (4s / 1MB-per-flow cap). The old 1MB-total
     * meter mostly measured handshakes and reported ~4Mbps on
     * every path. Runs on its own thread; failure only logs.
     */
    interface SpeedCallback {
        void onResult(double mbps, long connectMs);
        void onFail(String why);
    }

    static void measureSpeedAsync(final int socksPort, final String label) {
        measureSpeedAsync(socksPort, label, null);
    }

    static void measureSpeedAsync(final int socksPort, final String label,
                                  final SpeedCallback cb) {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    final int flows = 4;
                    final SSLSocket[] socks = new SSLSocket[flows];
                    final AtomicLong connectMs = new AtomicLong(0);
                    Thread[] openers = new Thread[flows];
                    for (int i = 0; i < flows; i++) {
                        final int idx = i;
                        openers[i] = new Thread(new Runnable() {
                            @Override public void run() {
                                try {
                                    long start = System.currentTimeMillis();
                                    Socket raw = socksConnect(socksPort,
                                            "speed.cloudflare.com", 443, 15000);
                                    if (raw == null) return;
                                    SSLSocketFactory f = (SSLSocketFactory)
                                            SSLSocketFactory.getDefault();
                                    SSLSocket tls = (SSLSocket) f.createSocket(
                                            raw, "speed.cloudflare.com", 443, true);
                                    tls.setSoTimeout(20000);
                                    tls.startHandshake();
                                    long ms = System.currentTimeMillis() - start;
                                    long prev;
                                    do {
                                        prev = connectMs.get();
                                    } while (ms > prev
                                            && !connectMs.compareAndSet(prev, ms));
                                    OutputStream out = tls.getOutputStream();
                                    out.write(("GET /__down?bytes=16777216 HTTP/1.1\r\n"
                                            + "Host: speed.cloudflare.com\r\n"
                                            + "Connection: close\r\n\r\n")
                                            .getBytes(Charset.forName("US-ASCII")));
                                    out.flush();
                                    // Warmup must not hold the whole
                                    // measurement (and its no-steady
                                    // failover signal) for the 20s
                                    // handshake timeout.
                                    tls.setSoTimeout(6000);
                                    InputStream in = tls.getInputStream();
                                    byte[] buf = new byte[65536];
                                    int warm = 0;
                                    while (warm < 131072) {
                                        int n = in.read(buf);
                                        if (n < 0) break;
                                        warm += n;
                                    }
                                    socks[idx] = tls;
                                } catch (Throwable ignored) {}
                            }
                        }, "speed-open-" + i);
                        openers[i].setDaemon(true);
                        openers[i].start();
                    }
                    for (Thread o : openers) o.join(12000);
                    int live = 0;
                    for (SSLSocket s : socks) if (s != null) live++;
                    if (live == 0) {
                        State.log("[speed] " + label + " measurement got no connection");
                        if (cb != null) cb.onFail("no connection");
                        return;
                    }
                    final AtomicLong total = new AtomicLong(0);
                    final long deadline = System.currentTimeMillis() + 4000;
                    Thread[] readers = new Thread[flows];
                    for (int i = 0; i < flows; i++) {
                        final SSLSocket tls = socks[i];
                        if (tls == null) continue;
                        readers[i] = new Thread(new Runnable() {
                            @Override public void run() {
                                try {
                                    tls.setSoTimeout(4500);
                                    InputStream in = tls.getInputStream();
                                    byte[] buf = new byte[65536];
                                    long mine = 0;
                                    while (mine < 1048576
                                            && System.currentTimeMillis() < deadline) {
                                        int n = in.read(buf);
                                        if (n < 0) break;
                                        mine += n;
                                        total.addAndGet(n);
                                    }
                                } catch (Throwable ignored) {
                                } finally {
                                    try { tls.close(); } catch (Throwable ignored) {}
                                }
                            }
                        }, "speed-read-" + i);
                        readers[i].setDaemon(true);
                    }
                    long windowStart = System.currentTimeMillis();
                    for (Thread r : readers) if (r != null) r.start();
                    // Zero bytes 2.5s into the window is already
                    // "no steady data": report it now (the failover
                    // confirm starts seconds sooner) instead of
                    // waiting out every reader's timeout.
                    while (System.currentTimeMillis() - windowStart < 6000) {
                        boolean anyAlive = false;
                        for (Thread r : readers) {
                            if (r != null && r.isAlive()) anyAlive = true;
                        }
                        if (!anyAlive) break;
                        if (total.get() == 0
                                && System.currentTimeMillis() - windowStart > 2500) {
                            for (SSLSocket s : socks) {
                                if (s != null) {
                                    try { s.close(); } catch (Throwable ignored) {}
                                }
                            }
                            break;
                        }
                        Thread.sleep(100);
                    }
                    for (Thread r : readers) if (r != null) r.join(1000);
                    long elapsed = System.currentTimeMillis() - windowStart;
                    long bytes = total.get();
                    if (bytes == 0 || elapsed <= 0) {
                        State.log("[speed] " + label + " measurement got no steady data");
                        if (cb != null) cb.onFail("no steady data");
                        return;
                    }
                    double mbps = bytes * 8.0 / (elapsed / 1000.0) / 1e6;
                    State.log(String.format(java.util.Locale.US,
                            "[speed] %s down=%.1f Mbps steady (%d KB in %dms window, %d flows, connect ~%dms)",
                            label, mbps, bytes >> 10, elapsed, live, connectMs.get()));
                    if (cb != null) cb.onResult(mbps, connectMs.get());
                } catch (Throwable t) {
                    State.log("[speed] " + label + " measurement failed: " + t);
                    if (cb != null) cb.onFail(String.valueOf(t));
                }
            }
        }, "speed-measure");
        t.setDaemon(true);
        t.start();
    }

    /** SOCKS5 domain connect; returns the raw socket or null. */
    private static Socket socksConnect(int socksPort, String host, int port,
                                       int timeoutMs) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress("127.0.0.1", socksPort), timeoutMs);
            s.setSoTimeout(timeoutMs);
            s.setTcpNoDelay(true);
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();
            out.write(new byte[]{0x05, 0x01, 0x00});
            out.flush();
            byte[] greet = readN(in, 2);
            if (greet[0] != 0x05 || greet[1] != 0x00) { s.close(); return null; }
            byte[] hostBytes = host.getBytes(Charset.forName("US-ASCII"));
            ByteArrayOutputStream req = new ByteArrayOutputStream();
            req.write(new byte[]{0x05, 0x01, 0x00, 0x03, (byte) hostBytes.length});
            req.write(hostBytes);
            req.write(new byte[]{(byte) (port >> 8), (byte) port});
            out.write(req.toByteArray());
            out.flush();
            byte[] head = readN(in, 4);
            if (head[1] != 0x00) { s.close(); return null; }
            int atyp = head[3] & 0xff;
            if (atyp == 0x01) readN(in, 4 + 2);
            else if (atyp == 0x03) { int len = in.read(); if (len < 0) { s.close(); return null; } readN(in, len + 2); }
            else if (atyp == 0x04) readN(in, 16 + 2);
            else { s.close(); return null; }
            return s;
        } catch (Throwable t) {
            try { s.close(); } catch (Throwable ignored) {}
            return null;
        }
    }

    static boolean looksLikeIp(String v) {
        if (v == null) return false;
        v = v.trim();
        if (v.isEmpty() || v.length() > 45) return false;
        boolean dot = false, colon = false;
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c == '.') dot = true;
            else if (c == ':') colon = true;
            else if (!Character.isDigit(c)
                    && !(c >= 'a' && c <= 'f') && !(c >= 'A' && c <= 'F')) return false;
        }
        return dot || colon;
    }

    private static String statusLine(String text) {
        if (text == null || text.isEmpty()) return "empty reply";
        int end = text.indexOf('\n');
        String first = (end > 0 ? text.substring(0, end) : text).trim();
        return first.length() > 60 ? first.substring(0, 60) : first;
    }

    private static byte[] readN(InputStream in, int n) throws Exception {
        byte[] b = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(b, off, n - off);
            if (r < 0) throw new Exception("eof");
            off += r;
        }
        return b;
    }

    private static String field(String text, String key) {
        for (String line : text.split("\n")) {
            line = line.trim();
            if (line.startsWith(key)) return line.substring(key.length()).trim();
        }
        return null;
    }
}
