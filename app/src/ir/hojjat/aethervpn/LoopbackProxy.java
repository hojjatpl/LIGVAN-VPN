package ir.hojjat.aethervpn;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Loopback HTTP proxy onto the live exit, Relay-style (PageProxy /
 * StartPageProxy in 120hdd/ovpn-pin, MIT). Our own package bypasses
 * the TUN (addDisallowedApplication), so a WebView page and plain
 * platform HTTPS leave on the bare line — the line Fastly answers
 * with an empty 406 for Mozilla sign-in. This proxy listens on
 * 127.0.0.1 only, accepts HTTP CONNECT (and plain absolute-URI
 * HTTP), and forwards each connection through the live exit's
 * local SOCKS5 (1819 WARP, 1820 chain: Proton/Windscribe/Mozilla)
 * with a domain-name CONNECT, no auth. Opened only while a
 * sign-in window or account call needs it, then closed.
 */
public class LoopbackProxy {
    private final int socksPort;
    private ServerSocket server;
    private Thread acceptThread;
    private volatile boolean open;
    // L-08: bounded handlers + tracked sockets closed with proxy.
    private final java.util.concurrent.ExecutorService handlers =
            java.util.concurrent.Executors.newFixedThreadPool(32,
                    new java.util.concurrent.ThreadFactory() {
                        @Override public Thread newThread(Runnable r) {
                            Thread t = new Thread(r, "ligvan-loopback-conn");
                            t.setDaemon(true);
                            return t;
                        }
                    });
    private final java.util.Set<Socket> tracked =
            java.util.Collections.newSetFromMap(
                    new java.util.concurrent.ConcurrentHashMap<Socket, Boolean>());

    public LoopbackProxy(int socksPort) {
        this.socksPort = socksPort;
    }

    /** Starts listening; returns the loopback port, or -1. */
    public synchronized int start() {
        if (open) return server.getLocalPort();
        try {
            server = new ServerSocket(0, 16,
                    InetAddress.getByName("127.0.0.1"));
        } catch (IOException e) {
            return -1;
        }
        open = true;
        acceptThread = new Thread(new Runnable() {
            @Override public void run() { acceptLoop(); }
        }, "ligvan-loopback-proxy");
        acceptThread.setDaemon(true);
        acceptThread.start();
        return server.getLocalPort();
    }

    public synchronized void close() {
        open = false;
        if (server != null) {
            try { server.close(); } catch (IOException ignored) {}
            server = null;
        }
        for (Socket s : tracked) closeQuiet(s);
        tracked.clear();
        handlers.shutdownNow();
    }

    private void acceptLoop() {
        while (open) {
            final Socket client;
            try {
                client = server.accept();
            } catch (IOException e) {
                return;
            }
            tracked.add(client);
            try {
                handlers.execute(new Runnable() {
                    @Override public void run() { handle(client); }
                });
            } catch (java.util.concurrent.RejectedExecutionException e) {
                tracked.remove(client);
                closeQuiet(client);
            }
        }
    }

    private void handle(Socket client) {
        Socket upstream = null;
        try {
            client.setSoTimeout(30000);
            BufferedInputStream in = new BufferedInputStream(
                    client.getInputStream());
            String head = readHead(in);
            if (head == null) return;
            String[] lines = head.split("\r\n");
            if (lines.length == 0) return;
            String[] parts = lines[0].split(" ");
            if (parts.length < 2) return;
            String method = parts[0].toUpperCase(Locale.US);
            String target = parts[1];
            String host;
            int port;
            byte[] prefix = null;
            if ("CONNECT".equals(method)) {
                String[] hp = parseAuthority(target);
                if (hp == null) return;
                host = hp[0];
                port = parsePort(hp[1], -1);
                if (port <= 0) return;
            } else {
                // Plain HTTP, absolute URI: http://host[:port]/path
                if (!target.toLowerCase(Locale.US).startsWith("http://")) {
                    return;
                }
                String rest = target.substring(7);
                int slash = rest.indexOf('/');
                String authority = slash < 0 ? rest : rest.substring(0, slash);
                String path = slash < 0 ? "/" : rest.substring(slash);
                String[] hp = parseAuthority(authority);
                if (hp == null) return;
                host = hp[0];
                port = hp[1] == null ? 80 : parsePort(hp[1], -1);
                if (port <= 0) return;
                StringBuilder req = new StringBuilder();
                req.append(method).append(' ').append(path)
                        .append(" HTTP/1.1\r\n");
                for (int i = 1; i < lines.length; i++) {
                    String l = lines[i];
                    String low = l.toLowerCase(Locale.US);
                    if (low.startsWith("proxy-connection:")
                            || low.startsWith("proxy-authorization:")) {
                        continue;
                    }
                    req.append(l).append("\r\n");
                }
                req.append("\r\n");
                prefix = req.toString().getBytes(StandardCharsets.UTF_8);
            }
            if (host.isEmpty() || port <= 0 || !validHost(host)) return;
            upstream = socksConnect(host, port);
            if (upstream != null) tracked.add(upstream);
            if (upstream == null) {
                writeStatus(client, "502 Bad Gateway");
                return;
            }
            if ("CONNECT".equals(method)) {
                OutputStream out = client.getOutputStream();
                out.write(("HTTP/1.1 200 Connection Established\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.flush();
            } else if (prefix != null) {
                upstream.getOutputStream().write(prefix);
                upstream.getOutputStream().flush();
            }
            pipe(client, in, upstream);
        } catch (IOException ignored) {
        } finally {
            tracked.remove(client);
            if (upstream != null) tracked.remove(upstream);
            closeQuiet(client);
            closeQuiet(upstream);
        }
    }

    /** SOCKS5 CONNECT with domain name through the live exit. */
    private Socket socksConnect(String host, int port) {
        Socket s = new Socket();
        try {
            s.connect(new java.net.InetSocketAddress("127.0.0.1", socksPort),
                    15000);
            s.setSoTimeout(30000);
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();
            out.write(new byte[]{0x05, 0x01, 0x00});
            out.flush();
            byte[] greet = readN(in, 2);
            if (greet == null || greet[0] != 0x05 || greet[1] != 0x00) {
                closeQuiet(s);
                return null;
            }
            byte[] name = host.getBytes(StandardCharsets.UTF_8);
            if (name.length > 255) { closeQuiet(s); return null; }
            ByteArrayOutputStream req = new ByteArrayOutputStream();
            req.write(0x05); req.write(0x01); req.write(0x00);
            req.write(0x03); req.write(name.length);
            req.write(name, 0, name.length);
            req.write((port >> 8) & 0xff); req.write(port & 0xff);
            out.write(req.toByteArray());
            out.flush();
            byte[] head = readN(in, 4);
            if (head == null || head[0] != 0x05 || head[1] != 0x00) {
                closeQuiet(s);
                return null;
            }
            int atyp = head[3] & 0xff;
            int skip = atyp == 0x01 ? 4 : atyp == 0x04 ? 16 : -1;
            if (atyp == 0x03) {
                byte[] len = readN(in, 1);
                if (len == null) { closeQuiet(s); return null; }
                skip = len[0] & 0xff;
            }
            if (skip < 0 || readN(in, skip + 2) == null) {
                closeQuiet(s);
                return null;
            }
            s.setSoTimeout(0);
            return s;
        } catch (IOException e) {
            closeQuiet(s);
            return null;
        }
    }

    private void pipe(final Socket client, final InputStream clientIn,
                      final Socket upstream) {
        Thread up = new Thread(new Runnable() {
            @Override public void run() {
                copy(clientIn, upstream);
                closeQuiet(upstream);
                closeQuiet(client);
            }
        }, "ligvan-loopback-up");
        up.setDaemon(true);
        up.start();
        try {
            copy(upstream.getInputStream(), client);
        } catch (IOException ignored) {}
        closeQuiet(client);
        closeQuiet(upstream);
    }

    private static void copy(InputStream in, Socket to) {
        try {
            OutputStream out = to.getOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException ignored) {}
    }

    private static String readHead(BufferedInputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int matched = 0;
        int b;
        while ((b = in.read()) >= 0) {
            buf.write(b);
            if (buf.size() > 65536) return null;
            if ((matched == 0 || matched == 2) && b == '\r') matched++;
            else if ((matched == 1 || matched == 3) && b == '\n') {
                matched++;
                if (matched == 4) {
                    return new String(buf.toByteArray(),
                            StandardCharsets.UTF_8)
                            .replace("\r\n", "\n").replace("\n", "\r\n");
                }
            } else if (b == '\n' && buf.size() >= 2
                    && buf.toByteArray()[buf.size() - 2] == '\n') {
                // LF-only head terminator.
                return new String(buf.toByteArray(),
                        StandardCharsets.UTF_8)
                        .replace("\n", "\r\n");
            } else {
                matched = b == '\r' ? 1 : 0;
            }
        }
        return null;
    }

    private static byte[] readN(InputStream in, int n) throws IOException {
        byte[] buf = new byte[n];
        int got = 0;
        while (got < n) {
            int r = in.read(buf, got, n - got);
            if (r < 0) return null;
            got += r;
        }
        return buf;
    }

    /** [host, portOrNull] or null; handles [ipv6]:port. */
    private static String[] parseAuthority(String authority) {
        if (authority == null || authority.isEmpty()) return null;
        if (authority.startsWith("[")) {
            int close = authority.indexOf(']');
            if (close <= 1) return null;
            String host = authority.substring(1, close);
            String rest = authority.substring(close + 1);
            if (rest.isEmpty()) return new String[]{host, null};
            if (!rest.startsWith(":")) return null;
            return new String[]{host, rest.substring(1)};
        }
        int colon = authority.lastIndexOf(':');
        if (colon < 0) return new String[]{authority, null};
        if (colon == 0) return null;
        return new String[]{authority.substring(0, colon),
                authority.substring(colon + 1)};
    }

    private static boolean validHost(String host) {
        if (host.length() > 255) return false;
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c <= ' ' || c == '/' || c == '\\' || c == '@'
                    || c == '#' || c == '?') return false;
        }
        return true;
    }

    private static int parsePort(String s, int fallback) {
        try {
            int p = Integer.parseInt(s.trim());
            return p > 0 && p < 65536 ? p : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static void writeStatus(Socket client, String status) {
        try {
            OutputStream out = client.getOutputStream();
            out.write(("HTTP/1.1 " + status
                    + "\r\nContent-Length: 0\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException ignored) {}
    }

    private static void closeQuiet(Socket s) {
        if (s != null) {
            try { s.close(); } catch (IOException ignored) {}
        }
    }
}
