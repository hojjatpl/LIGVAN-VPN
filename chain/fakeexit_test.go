package main

// Phase 0 step 3 (ROADMAP-FIXES.md): fake-exit harness for
// SOCKS/CONNECT, in the pattern of TestMozSocksRelayThroughFakeExit
// (mozilla_test.go, v1.85). Phases 3 and 6 build on this instead of
// re-inventing a fake exit per test.
//
// What this file is, honestly:
//   - fakeSocksExit / fakeConnectExit are reusable test doubles for
//     the *exit* side: a SOCKS5 server (domain/IPv4/IPv6 request,
//     configurable bound-address atyp, failure code, bad greeting)
//     and an HTTP CONNECT exit (configurable status, pipelined
//     spare bytes, split head writes). Both record what the client
//     actually sent and then echo, so a test can prove bytes flowed
//     end to end, not just that a handshake returned nil.
//   - The tests drive real product client code through them:
//     socksDial (windscribe.go), mozExit.connect (mozilla.go) and
//     wsExit.connect (wsaccount.go).
//   - loopbackDouble is a Go *double* of the Java LoopbackProxy
//     wire contract (app/src/ir/hojjat/aethervpn/LoopbackProxy.java:
//     HTTP CONNECT / absolute-URI HTTP in, domain SOCKS5 CONNECT
//     out, 200 / rewritten request / 502). It pins the contract
//     phases 3/6 need, but it is NOT the Java class: passing here
//     proves nothing about LoopbackProxy.java itself.
//
// Java gap (documented, not hidden): LoopbackProxy.java has no
// Android imports and compiles standalone with the bundled JDK
// (javac -encoding UTF-8), so a JVM integration test against this
// same fake-exit pattern is feasible on a dev machine. In the
// offline sandbox where Phase 0 part B was written, loopback TCP
// from the java binary is blocked by sandbox policy (the Go
// toolchain is allowed, java is not), so the Java class could not
// be executed here. The committed JVM test belongs to Phase 0
// part A; until it exists, Java-side behavior below is read from
// source, not proven by execution. Known double/Java differences:
// the double dials upstream via socksDial, which sends atyp=1 for
// an IPv4 literal where Java always sends atyp=3 (domain form);
// for domain targets the wire bytes match.

import (
	"bufio"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"
)

// ---------- fake SOCKS5 exit ----------

type fakeSocksRequest struct {
	Greeting []byte
	Cmd      byte
	Atyp     byte
	Host     string
	Port     uint16
}

type fakeSocksOpts struct {
	ReplyAtyp   byte // bound-address atyp in the success reply; 0 = 1
	FailCode    byte // nonzero: reply with this REP code, then close
	GreetMethod byte // greeting method reply; 0 = no-auth accepted
}

type fakeSocksExit struct {
	Addr string
	ln   net.Listener
	opts fakeSocksOpts

	mu   sync.Mutex
	reqs []fakeSocksRequest
	seen []byte // first bytes received after the SOCKS handshake
}

func startFakeSocksExit(t *testing.T, opts fakeSocksOpts) *fakeSocksExit {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	f := &fakeSocksExit{Addr: ln.Addr().String(), ln: ln, opts: opts}
	t.Cleanup(func() { ln.Close() })
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go f.handle(c)
		}
	}()
	return f
}

func (f *fakeSocksExit) requests() []fakeSocksRequest {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]fakeSocksRequest(nil), f.reqs...)
}

func (f *fakeSocksExit) handle(c net.Conn) {
	defer c.Close()
	c.SetDeadline(time.Now().Add(10 * time.Second))
	head := make([]byte, 2)
	if _, err := io.ReadFull(c, head); err != nil || head[0] != 5 {
		return
	}
	methods := make([]byte, int(head[1]))
	if _, err := io.ReadFull(c, methods); err != nil {
		return
	}
	greeting := append(append([]byte{}, head...), methods...)
	c.Write([]byte{5, f.opts.GreetMethod})
	if f.opts.GreetMethod != 0 {
		return
	}
	req := make([]byte, 4)
	if _, err := io.ReadFull(c, req); err != nil || req[0] != 5 {
		return
	}
	rec := fakeSocksRequest{Greeting: greeting, Cmd: req[1], Atyp: req[3]}
	switch req[3] {
	case 1:
		b := make([]byte, 6)
		if _, err := io.ReadFull(c, b); err != nil {
			return
		}
		rec.Host = netip.AddrFrom4([4]byte(b[:4])).String()
		rec.Port = uint16(b[4])<<8 | uint16(b[5])
	case 3:
		lb := make([]byte, 1)
		if _, err := io.ReadFull(c, lb); err != nil {
			return
		}
		b := make([]byte, int(lb[0])+2)
		if _, err := io.ReadFull(c, b); err != nil {
			return
		}
		rec.Host = string(b[:len(b)-2])
		rec.Port = uint16(b[len(b)-2])<<8 | uint16(b[len(b)-1])
	case 4:
		b := make([]byte, 18)
		if _, err := io.ReadFull(c, b); err != nil {
			return
		}
		rec.Host = netip.AddrFrom16([16]byte(b[:16])).String()
		rec.Port = uint16(b[16])<<8 | uint16(b[17])
	default:
		return
	}
	f.mu.Lock()
	f.reqs = append(f.reqs, rec)
	f.mu.Unlock()
	if f.opts.FailCode != 0 {
		c.Write([]byte{5, f.opts.FailCode, 0, 1, 0, 0, 0, 0, 0, 0})
		return
	}
	switch f.opts.ReplyAtyp {
	case 3:
		name := "exit.example"
		c.Write(append([]byte{5, 0, 0, 3, byte(len(name))},
			append([]byte(name), 0, 80)...))
	case 4:
		reply := []byte{5, 0, 0, 4}
		b := netip.MustParseAddr("::1").As16()
		reply = append(reply, b[:]...)
		c.Write(append(reply, 0, 80))
	default: // atyp 1, the full 10-byte reply (v1.85 lesson)
		c.Write([]byte{5, 0, 0, 1, 127, 0, 0, 1, 0, 80})
	}
	c.SetDeadline(time.Time{})
	// Echo, capturing the first bytes so tests can assert what
	// actually arrived at the exit (e.g. a rewritten HTTP request).
	buf := make([]byte, 4096)
	for {
		n, err := c.Read(buf)
		if n > 0 {
			f.mu.Lock()
			if len(f.seen) < 8192 {
				f.seen = append(f.seen, buf[:n]...)
			}
			f.mu.Unlock()
			if _, werr := c.Write(buf[:n]); werr != nil {
				return
			}
		}
		if err != nil {
			return
		}
	}
}

func (f *fakeSocksExit) seenBytes() string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return string(f.seen)
}

// ---------- fake HTTP CONNECT exit ----------

type fakeConnectOpts struct {
	Status  string // status line; "" = "HTTP/1.1 200 OK"
	Headers string // extra header lines, each ending \r\n
	Spare   string // bytes written right after the head (pipelined)
	SplitAt int    // >0: write head in two writes split at this byte
}

type fakeConnectExit struct {
	Addr string
	ln   net.Listener
	opts fakeConnectOpts

	mu   sync.Mutex
	head string
}

func startFakeConnectExit(t *testing.T, opts fakeConnectOpts) *fakeConnectExit {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	f := &fakeConnectExit{Addr: ln.Addr().String(), ln: ln, opts: opts}
	t.Cleanup(func() { ln.Close() })
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go f.handle(c)
		}
	}()
	return f
}

func (f *fakeConnectExit) requestHead() string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.head
}

func (f *fakeConnectExit) handle(c net.Conn) {
	defer c.Close()
	c.SetDeadline(time.Now().Add(10 * time.Second))
	var got []byte
	buf := make([]byte, 4096)
	for !strings.Contains(string(got), "\r\n\r\n") {
		n, err := c.Read(buf)
		if n > 0 {
			got = append(got, buf[:n]...)
		}
		if err != nil {
			return
		}
	}
	f.mu.Lock()
	f.head = string(got)
	f.mu.Unlock()
	status := f.opts.Status
	if status == "" {
		status = "HTTP/1.1 200 OK"
	}
	head := status + "\r\n" + f.opts.Headers + "\r\n"
	if f.opts.SplitAt > 0 && f.opts.SplitAt < len(head) {
		c.Write([]byte(head[:f.opts.SplitAt]))
		time.Sleep(20 * time.Millisecond)
		c.Write([]byte(head[f.opts.SplitAt:] + f.opts.Spare))
	} else {
		c.Write([]byte(head + f.opts.Spare))
	}
	c.SetDeadline(time.Time{})
	io.Copy(c, c) // echo whatever the tunnel carries next
}

// ---------- real product clients through the fake exits ----------

func echoRoundTrip(t *testing.T, c net.Conn, payload string) {
	t.Helper()
	c.SetDeadline(time.Now().Add(5 * time.Second))
	if _, err := io.WriteString(c, payload); err != nil {
		t.Fatal(err)
	}
	got := make([]byte, len(payload))
	if _, err := io.ReadFull(c, got); err != nil || string(got) != payload {
		t.Fatalf("echo = %q err=%v, want %q", got, err, payload)
	}
	c.SetDeadline(time.Time{})
}

func TestFakeExitSocksDialReplyAtypVariants(t *testing.T) {
	for _, atyp := range []byte{1, 3, 4} {
		fake := startFakeSocksExit(t, fakeSocksOpts{ReplyAtyp: atyp})
		conn, err := socksDial(fake.Addr, "example.com:443")
		if err != nil {
			t.Fatalf("reply atyp %d: %v", atyp, err)
		}
		echoRoundTrip(t, conn, "ping-through-exit\n")
		conn.Close()
		reqs := fake.requests()
		if len(reqs) != 1 || reqs[0].Cmd != 1 || reqs[0].Atyp != 3 ||
			reqs[0].Host != "example.com" || reqs[0].Port != 443 {
			t.Fatalf("reply atyp %d: recorded %+v", atyp, reqs)
		}
	}
}

func TestFakeExitSocksDialIPv4Target(t *testing.T) {
	fake := startFakeSocksExit(t, fakeSocksOpts{})
	conn, err := socksDial(fake.Addr, "104.16.124.96:80")
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	echoRoundTrip(t, conn, "GET /cdn-cgi/trace HTTP/1.0\r\n\r\n")
	reqs := fake.requests()
	if len(reqs) != 1 || reqs[0].Atyp != 1 || reqs[0].Host != "104.16.124.96" ||
		reqs[0].Port != 80 {
		t.Fatalf("recorded %+v", reqs)
	}
}

func TestFakeExitSocksDialRefusedAndBadGreeting(t *testing.T) {
	fake := startFakeSocksExit(t, fakeSocksOpts{FailCode: 5})
	if conn, err := socksDial(fake.Addr, "example.com:443"); err == nil {
		conn.Close()
		t.Fatal("REP=5 accepted")
	}
	fake2 := startFakeSocksExit(t, fakeSocksOpts{GreetMethod: 0xFF})
	if conn, err := socksDial(fake2.Addr, "example.com:443"); err == nil {
		conn.Close()
		t.Fatal("greeting method 0xFF accepted")
	}
}

func TestFakeExitConnectMozAndWS(t *testing.T) {
	mozSetPass("test-pass")
	defer mozSetPass("")
	cases := []struct {
		name    string
		connect func(net.Conn) ([]byte, error)
		wantReq string
	}{
		{"mozilla", func(c net.Conn) ([]byte, error) {
			ex := &mozExit{}
			return ex.connect(c, "example.com:443", 5*time.Second)
		}, "Proxy-Authorization: Bearer test-pass"},
		{"windscribe", func(c net.Conn) ([]byte, error) {
			ex := &wsExit{auth: "dGVzdDp0ZXN0"}
			return ex.connect(c, "example.com:443", 5*time.Second)
		}, "Proxy-Authorization: Basic dGVzdDp0ZXN0"},
	}
	for _, tc := range cases {
		// Spare bytes pipelined with the 200 head must come back
		// from connect(), not be swallowed (wsEarlyConn lesson).
		fake := startFakeConnectExit(t, fakeConnectOpts{Spare: "SPARE"})
		conn, err := net.Dial("tcp", fake.Addr)
		if err != nil {
			t.Fatal(err)
		}
		spare, err := tc.connect(conn)
		if err != nil {
			t.Fatalf("%s: %v", tc.name, err)
		}
		if string(spare) != "SPARE" {
			t.Fatalf("%s: spare = %q", tc.name, spare)
		}
		echoRoundTrip(t, conn, "tunnel-bytes")
		conn.Close()
		head := fake.requestHead()
		if !strings.HasPrefix(head, "CONNECT example.com:443 HTTP/1.1\r\n") ||
			!strings.Contains(head, tc.wantReq) {
			t.Fatalf("%s: exit saw %q", tc.name, head)
		}
	}
}

func TestFakeExitConnectSplitHeadAndRefusals(t *testing.T) {
	mozSetPass("test-pass")
	defer mozSetPass("")
	// Head arriving in two writes must still parse.
	fake := startFakeConnectExit(t, fakeConnectOpts{SplitAt: 7, Spare: "S"})
	conn, err := net.Dial("tcp", fake.Addr)
	if err != nil {
		t.Fatal(err)
	}
	ex := &mozExit{}
	spare, err := ex.connect(conn, "example.com:443", 5*time.Second)
	if err != nil || string(spare) != "S" {
		t.Fatalf("split head: spare=%q err=%v", spare, err)
	}
	conn.Close()

	// 407 maps to the sentinel errors both exits retry/renew on.
	fake407 := startFakeConnectExit(t, fakeConnectOpts{
		Status: "HTTP/1.1 407 Proxy Authentication Required"})
	for _, tc := range []struct {
		name    string
		connect func(net.Conn) ([]byte, error)
		want    error
	}{
		{"mozilla", func(c net.Conn) ([]byte, error) {
			e := &mozExit{}
			return e.connect(c, "example.com:443", 5*time.Second)
		}, errMoz407},
		{"windscribe", func(c net.Conn) ([]byte, error) {
			e := &wsExit{auth: "dGVzdDp0ZXN0"}
			return e.connect(c, "example.com:443", 5*time.Second)
		}, errWS407},
	} {
		c, err := net.Dial("tcp", fake407.Addr)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := tc.connect(c); !errors.Is(err, tc.want) {
			t.Fatalf("%s 407: err=%v want %v", tc.name, err, tc.want)
		}
		c.Close()
	}

	// Non-2xx, non-407 is a plain refusal.
	fake502 := startFakeConnectExit(t, fakeConnectOpts{
		Status: "HTTP/1.1 502 Bad Gateway"})
	c, err := net.Dial("tcp", fake502.Addr)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	if _, err := ex.connect(c, "example.com:443", 5*time.Second); err == nil ||
		!strings.Contains(err.Error(), "CONNECT refused") {
		t.Fatalf("502: err=%v", err)
	}
}

// ---------- LoopbackProxy contract double (NOT the Java class) ----------

// loopbackDouble mirrors LoopbackProxy.java's wire contract as read
// from source. See the file header for what this does and does not
// prove. Upstream dialing reuses the real socksDial.
type loopbackDouble struct {
	Addr      string
	socksAddr string
	ln        net.Listener
}

func startLoopbackDouble(t *testing.T, socksAddr string) *loopbackDouble {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	d := &loopbackDouble{Addr: ln.Addr().String(), socksAddr: socksAddr, ln: ln}
	t.Cleanup(func() { ln.Close() })
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go d.handle(c)
		}
	}()
	return d
}

// parsePortDouble mirrors Java parsePort: invalid/out-of-range
// silently falls back. Characterization only; strict authority
// parsing is Phase 3 (L-08), not Phase 0.
func parsePortDouble(s string, fallback int) int {
	p, err := strconv.Atoi(strings.TrimSpace(s))
	if err != nil || p <= 0 || p >= 65536 {
		return fallback
	}
	return p
}

func (d *loopbackDouble) handle(client net.Conn) {
	defer client.Close()
	client.SetDeadline(time.Now().Add(10 * time.Second))
	in := bufio.NewReader(client)
	var head strings.Builder
	for !strings.HasSuffix(head.String(), "\r\n\r\n") {
		line, err := in.ReadString('\n')
		head.WriteString(line)
		if err != nil || head.Len() > 65536 {
			return
		}
	}
	lines := strings.Split(head.String(), "\r\n")
	parts := strings.Split(lines[0], " ")
	if len(parts) < 2 {
		return
	}
	method := strings.ToUpper(parts[0])
	target := parts[1]
	var host string
	var port int
	var prefix string
	if method == "CONNECT" {
		colon := strings.LastIndex(target, ":")
		if colon <= 0 {
			return
		}
		host = target[:colon]
		port = parsePortDouble(target[colon+1:], 443)
	} else {
		if !strings.HasPrefix(strings.ToLower(target), "http://") {
			return
		}
		rest := target[7:]
		authority, path := rest, "/"
		if slash := strings.Index(rest, "/"); slash >= 0 {
			authority, path = rest[:slash], rest[slash:]
		}
		if colon := strings.LastIndex(authority, ":"); colon > 0 {
			host = authority[:colon]
			port = parsePortDouble(authority[colon+1:], 80)
		} else {
			host, port = authority, 80
		}
		var req strings.Builder
		fmt.Fprintf(&req, "%s %s HTTP/1.1\r\n", method, path)
		for _, l := range lines[1:] {
			low := strings.ToLower(l)
			if l == "" || strings.HasPrefix(low, "proxy-connection:") ||
				strings.HasPrefix(low, "proxy-authorization:") {
				continue
			}
			req.WriteString(l + "\r\n")
		}
		req.WriteString("\r\n")
		prefix = req.String()
	}
	if host == "" || port <= 0 {
		return
	}
	upstream, err := socksDial(d.socksAddr, net.JoinHostPort(host, strconv.Itoa(port)))
	if err != nil {
		io.WriteString(client,
			"HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n")
		return
	}
	defer upstream.Close()
	client.SetDeadline(time.Time{})
	if method == "CONNECT" {
		io.WriteString(client, "HTTP/1.1 200 Connection Established\r\n\r\n")
	} else if prefix != "" {
		io.WriteString(upstream, prefix)
	}
	done := make(chan struct{}, 2)
	go func() { io.Copy(upstream, in); done <- struct{}{} }()
	go func() { io.Copy(client, upstream); done <- struct{}{} }()
	<-done
}

func readUntil(t *testing.T, c net.Conn, want string) string {
	t.Helper()
	c.SetDeadline(time.Now().Add(5 * time.Second))
	defer c.SetDeadline(time.Time{})
	var got []byte
	buf := make([]byte, 4096)
	for !strings.Contains(string(got), want) {
		n, err := c.Read(buf)
		if n > 0 {
			got = append(got, buf[:n]...)
		}
		if err != nil {
			t.Fatalf("readUntil %q: got %q err=%v", want, got, err)
		}
	}
	return string(got)
}

func TestLoopbackProxyContractDoubleCONNECT(t *testing.T) {
	// Domain-form bound reply (atyp 3) included: Java socksConnect
	// accepts 1/3/4, and so must the contract.
	fake := startFakeSocksExit(t, fakeSocksOpts{ReplyAtyp: 3})
	d := startLoopbackDouble(t, fake.Addr)
	c, err := net.Dial("tcp", d.Addr)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	// Payload pipelined with the CONNECT head must not be eaten.
	io.WriteString(c, "CONNECT example.com:443 HTTP/1.1\r\n"+
		"Host: example.com:443\r\n\r\nPING\n")
	got := readUntil(t, c, "PING\n")
	if !strings.HasPrefix(got, "HTTP/1.1 200 Connection Established\r\n\r\n") {
		t.Fatalf("response = %q", got)
	}
	reqs := fake.requests()
	if len(reqs) != 1 || reqs[0].Atyp != 3 || reqs[0].Host != "example.com" ||
		reqs[0].Port != 443 {
		t.Fatalf("exit recorded %+v", reqs)
	}
}

func TestLoopbackProxyContractDoublePlainHTTP(t *testing.T) {
	fake := startFakeSocksExit(t, fakeSocksOpts{})
	d := startLoopbackDouble(t, fake.Addr)
	c, err := net.Dial("tcp", d.Addr)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	io.WriteString(c, "GET http://example.org:8080/path?q=1 HTTP/1.1\r\n"+
		"Host: example.org\r\nProxy-Connection: keep-alive\r\n"+
		"Proxy-Authorization: Basic c2VjcmV0\r\nX-Test: 1\r\n\r\n")
	// The fake exit echoes the rewritten request back.
	got := readUntil(t, c, "X-Test: 1")
	if !strings.HasPrefix(got, "GET /path?q=1 HTTP/1.1\r\n") {
		t.Fatalf("rewritten request = %q", got)
	}
	if strings.Contains(got, "Proxy-Authorization") ||
		strings.Contains(got, "Proxy-Connection") ||
		strings.Contains(got, "c2VjcmV0") {
		t.Fatalf("proxy headers leaked upstream: %q", got)
	}
	reqs := fake.requests()
	if len(reqs) != 1 || reqs[0].Host != "example.org" || reqs[0].Port != 8080 {
		t.Fatalf("exit recorded %+v", reqs)
	}
}

func TestLoopbackProxyContractDoubleUpstreamRefused502(t *testing.T) {
	fake := startFakeSocksExit(t, fakeSocksOpts{FailCode: 5})
	d := startLoopbackDouble(t, fake.Addr)
	c, err := net.Dial("tcp", d.Addr)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	io.WriteString(c, "CONNECT example.com:443 HTTP/1.1\r\n\r\n")
	got := readUntil(t, c, "\r\n\r\n")
	if !strings.HasPrefix(got, "HTTP/1.1 502") {
		t.Fatalf("response = %q", got)
	}
}

// Characterization of current Java parsePort fallback (read from
// source, Java not executed in this sandbox): a non-numeric CONNECT
// port silently becomes 443 instead of an error. Phase 3 L-08 owns
// strict authority parsing; if that phase changes this, this test
// is the one to update — deliberately, with a red-first run.
func TestLoopbackProxyContractDoubleBadPortFallback(t *testing.T) {
	fake := startFakeSocksExit(t, fakeSocksOpts{})
	d := startLoopbackDouble(t, fake.Addr)
	c, err := net.Dial("tcp", d.Addr)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	io.WriteString(c, "CONNECT example.com:notaport HTTP/1.1\r\n\r\nPING\n")
	readUntil(t, c, "PING\n")
	reqs := fake.requests()
	if len(reqs) != 1 || reqs[0].Port != 443 {
		t.Fatalf("exit recorded %+v, want fallback port 443", reqs)
	}
}

// Concurrent clients through double + fake exit: the -race probe
// target for the relay pattern (Phase 0 step 4).
func TestFakeExitConcurrentClients(t *testing.T) {
	fake := startFakeSocksExit(t, fakeSocksOpts{})
	d := startLoopbackDouble(t, fake.Addr)
	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			c, err := net.Dial("tcp", d.Addr)
			if err != nil {
				t.Error(err)
				return
			}
			defer c.Close()
			payload := fmt.Sprintf("client-%d\n", i)
			io.WriteString(c, "CONNECT example.com:443 HTTP/1.1\r\n\r\n"+payload)
			c.SetDeadline(time.Now().Add(5 * time.Second))
			var got []byte
			buf := make([]byte, 1024)
			for !strings.Contains(string(got), payload) {
				n, err := c.Read(buf)
				if n > 0 {
					got = append(got, buf[:n]...)
				}
				if err != nil {
					t.Errorf("client %d: got %q err=%v", i, got, err)
					return
				}
			}
		}(i)
	}
	wg.Wait()
	if n := len(fake.requests()); n != 8 {
		t.Fatalf("exit recorded %d requests, want 8", n)
	}
}
