package main

import (
	"errors"
	"io"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

// ---------- sites parsing / matching ----------

func TestParseRouteSitesValid(t *testing.T) {
	s, err := ParseRouteSites(`
# comment
; another comment
Example.COM
*.wild.example
.sub.example.
host.example # trailing comment
203.0.113.7
198.51.100.0/24
2001:db8::/32
example.com
`)
	if err != nil {
		t.Fatal(err)
	}
	if len(s.Domains) != 4 {
		t.Fatalf("domains=%v", s.Domains)
	}
	if len(s.Prefixes) != 3 {
		t.Fatalf("prefixes=%v", s.Prefixes)
	}
	for _, host := range []string{"example.com", "www.example.com", "WWW.Example.COM.",
		"a.wild.example", "x.sub.example", "host.example"} {
		if !s.MatchDomain(host) {
			t.Errorf("MatchDomain(%q)=false", host)
		}
	}
	for _, host := range []string{"notexample.com", "example.com.evil.example",
		"wild.example.evil.example", "other.example"} {
		if s.MatchDomain(host) {
			t.Errorf("MatchDomain(%q)=true", host)
		}
	}
	for _, ip := range []string{"203.0.113.7", "198.51.100.200", "2001:db8::1"} {
		if !s.MatchIP(netip.MustParseAddr(ip)) {
			t.Errorf("MatchIP(%s)=false", ip)
		}
	}
	for _, ip := range []string{"203.0.113.8", "198.51.101.1", "2001:db9::1", "8.8.8.8"} {
		if s.MatchIP(netip.MustParseAddr(ip)) {
			t.Errorf("MatchIP(%s)=true", ip)
		}
	}
}

func TestParseRouteSitesInvalid(t *testing.T) {
	for _, content := range []string{
		"https://example.com/path\n",
		"exa mple.com\n",
		"under_score.example\n",
		"10.0.0.0/33\n",
		"0.0.0.0/0\n",
		"::/0\n",
		"example.com:443\n",
		"-bad.example\n",
		"ok.example\nbad..example\n",
	} {
		if _, err := ParseRouteSites(content); err == nil {
			t.Errorf("ParseRouteSites(%q) succeeded, want error", content)
		}
	}
	_, err := ParseRouteSites("ok.example\nbad..example\n")
	if err == nil || !strings.Contains(err.Error(), "line 2") {
		t.Fatalf("error should name the line, got %v", err)
	}
}

func TestLoadRouteSitesFileMissing(t *testing.T) {
	s, err := LoadRouteSitesFile(filepath.Join(t.TempDir(), "nope.txt"))
	if err != nil || len(s.Domains)+len(s.Prefixes) != 0 {
		t.Fatalf("missing file: sites=%v err=%v", s, err)
	}
	s, err = LoadRouteSitesFile("")
	if err != nil || len(s.Domains)+len(s.Prefixes) != 0 {
		t.Fatalf("empty path: sites=%v err=%v", s, err)
	}
}

func TestIranListsEmbedded(t *testing.T) {
	iran, err := loadIranSites()
	if err != nil {
		t.Fatal(err)
	}
	if len(iran.Domains) < 50 || len(iran.Prefixes) < 1000 {
		t.Fatalf("iran lists too small: domains=%d prefixes=%d",
			len(iran.Domains), len(iran.Prefixes))
	}
	for _, host := range []string{"digikala.com", "www.digikala.com",
		"example.ir", "a.b.example.ir", "example.xn--mgba3a4f16a"} {
		if !iran.MatchDomain(host) {
			t.Errorf("iran MatchDomain(%q)=false", host)
		}
	}
	for _, host := range []string{"notdigikala.com", "example.com", "digikala.com.evil.example"} {
		if iran.MatchDomain(host) {
			t.Errorf("iran MatchDomain(%q)=true", host)
		}
	}
	// 2.144.0.0/14 is in iran-ipv4.txt.
	if !iran.MatchIP(netip.MustParseAddr("2.144.1.1")) {
		t.Error("iran MatchIP(2.144.1.1)=false")
	}
	if iran.MatchIP(netip.MustParseAddr("8.8.8.8")) {
		t.Error("iran MatchIP(8.8.8.8)=true")
	}
}

// ---------- classification ----------

func testRouter(t *testing.T, mode RouteMode, iran bool, exit string) *routeRouter {
	t.Helper()
	r, err := newRouteRouter(routeConfig{
		listen: "127.0.0.1:0", exit: exit, mode: mode, iran: iran,
	})
	if err != nil {
		t.Fatal(err)
	}
	r.resolve = func(string) ([]netip.Addr, error) {
		return nil, errors.New("no fake DNS entry")
	}
	r.dialTimeout = 3 * time.Second
	return r
}

func TestRouteClassifyAndPaths(t *testing.T) {
	user, _ := ParseRouteSites("mysite.example\n203.0.113.0/24\n")
	cases := []struct {
		host         string
		iran         bool
		resolveAddrs []netip.Addr
		listed       bool
		source       string
		bypassPath   string
		onlyPath     string
	}{
		{"mysite.example", false, nil, true, "user", "direct", "exit"},
		{"www.mysite.example", true, nil, true, "user", "direct", "exit"},
		{"digikala.com", true, nil, true, "iran", "direct", "exit"},
		{"example.ir", true, nil, true, "iran", "direct", "exit"},
		{"203.0.113.9", false, nil, true, "user", "direct", "exit"},
		{"2.144.1.1", true, nil, true, "iran", "direct", "exit"},
		{"2.144.1.1", false, nil, false, "", "exit", "direct"},
		{"192.168.1.1", true, nil, false, "lan", "direct", "direct"},
		{"10.0.0.5", false, nil, false, "lan", "direct", "direct"},
		{"127.0.0.1", false, nil, false, "lan", "direct", "direct"},
		{"198.18.0.2", true, nil, false, "fake", "exit", "exit"},
		{"100.64.1.1", false, nil, false, "fake", "exit", "exit"},
		{"10.2.0.1", false, nil, true, "tunnel", "exit", "exit"},
		{"240.0.0.1", false, nil, false, "reserved", "fail", "fail"},
		{"example.com", true, []netip.Addr{netip.MustParseAddr("93.184.216.34")},
			false, "", "exit", "direct"},
		{"unknown.example", true, []netip.Addr{netip.MustParseAddr("2.144.1.1")},
			true, "iran", "direct", "exit"},
		{"example.com", false, nil, false, "", "exit", "direct"},
	}
	for _, tc := range cases {
		for _, mode := range []RouteMode{RouteBypass, RouteOnly} {
			r := testRouter(t, mode, tc.iran, "127.0.0.1:9")
			r.userSites = user
			if tc.resolveAddrs != nil {
				addrs := tc.resolveAddrs
				r.resolve = func(string) ([]netip.Addr, error) { return addrs, nil }
			}
			d := r.classify(tc.host)
			want := tc.bypassPath
			if mode == RouteOnly {
				want = tc.onlyPath
			}
			if d.listed != tc.listed || d.source != tc.source || r.primaryPath(d) != want {
				t.Errorf("%s iran=%v mode=%s: listed=%v source=%q path=%s, want listed=%v source=%q path=%s",
					tc.host, tc.iran, mode, d.listed, d.source, r.primaryPath(d),
					tc.listed, tc.source, want)
			}
		}
	}
}

func TestRouteFallbackRules(t *testing.T) {
	bypass := testRouter(t, RouteBypass, true, "127.0.0.1:9")
	only := testRouter(t, RouteOnly, true, "127.0.0.1:9")
	cases := []struct {
		r       *routeRouter
		d       routeDecision
		primary string
		want    string
	}{
		{bypass, routeDecision{listed: true, source: "user"}, "direct", ""},
		{bypass, routeDecision{listed: true, source: "iran"}, "direct", "exit"},
		{bypass, routeDecision{}, "exit", ""},
		{only, routeDecision{listed: true, source: "user"}, "exit", ""},
		{only, routeDecision{listed: true, source: "iran"}, "exit", ""},
		{only, routeDecision{}, "direct", "exit"},
		{bypass, routeDecision{source: "lan", force: "direct"}, "direct", ""},
		{only, routeDecision{source: "fake", force: "exit"}, "exit", ""},
	}
	for i, tc := range cases {
		if got := tc.r.fallbackPath(tc.d, tc.primary); got != tc.want {
			t.Errorf("case %d: fallback=%q want %q", i, got, tc.want)
		}
	}
}

func TestRouteClassifyResolveCache(t *testing.T) {
	r := testRouter(t, RouteBypass, true, "127.0.0.1:9")
	calls := 0
	r.resolve = func(string) ([]netip.Addr, error) {
		calls++
		return []netip.Addr{netip.MustParseAddr("8.8.8.8"),
			netip.MustParseAddr("2.144.1.1")}, nil
	}
	d1 := r.classify("unknown.example")
	d2 := r.classify("unknown.example")
	if !d1.listed || d1.source != "iran" || !d2.listed {
		t.Fatalf("decisions %+v %+v", d1, d2)
	}
	if len(d1.addrs) == 0 || d1.addrs[0] != netip.MustParseAddr("2.144.1.1") {
		t.Fatalf("iran addr must come first: %v", d1.addrs)
	}
	if calls != 1 {
		t.Fatalf("resolver called %d times, want 1 (cached)", calls)
	}
	// Resolve failure: unlisted with resolveErr, also cached.
	r2 := testRouter(t, RouteBypass, true, "127.0.0.1:9")
	calls = 0
	r2.resolve = func(string) ([]netip.Addr, error) {
		calls++
		return nil, errors.New("dns down")
	}
	d := r2.classify("example.com")
	r2.classify("example.com")
	if d.listed || d.resolveErr == nil || calls != 1 {
		t.Fatalf("negative decision %+v calls=%d", d, calls)
	}
}

// ---------- TCP integration: fake exit + local direct server ----------

type directEcho struct {
	Addr string
	Port uint16
	mu   sync.Mutex
	hits int
}

func startDirectEcho(t *testing.T) *directEcho {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ln.Close() })
	d := &directEcho{Addr: ln.Addr().String(),
		Port: uint16(ln.Addr().(*net.TCPAddr).Port)}
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			d.mu.Lock()
			d.hits++
			d.mu.Unlock()
			go func(c net.Conn) {
				defer c.Close()
				buf := make([]byte, 4096)
				for {
					n, err := c.Read(buf)
					if n > 0 {
						c.Write(append([]byte("direct:"), buf[:n]...))
					}
					if err != nil {
						return
					}
				}
			}(c)
		}
	}()
	return d
}

func (d *directEcho) hitCount() int {
	d.mu.Lock()
	defer d.mu.Unlock()
	return d.hits
}

func startRouter(t *testing.T, r *routeRouter) string {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ln.Close() })
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go r.handle(c)
		}
	}()
	return ln.Addr().String()
}

// socksConnectThrough dials the router and issues one CONNECT,
// returning the conn and the REP code. The reply is read as exactly
// 10 bytes: a 9-byte reply would hang and fail the deadline.
func socksConnectThrough(t *testing.T, routerAddr, host string, port uint16) (net.Conn, byte) {
	t.Helper()
	c, err := net.DialTimeout("tcp", routerAddr, 3*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	c.SetDeadline(time.Now().Add(5 * time.Second))
	if _, err := c.Write([]byte{5, 1, 0}); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 10)
	if _, err := io.ReadFull(c, buf[:2]); err != nil || buf[0] != 5 || buf[1] != 0 {
		t.Fatalf("greeting reply %v err=%v", buf[:2], err)
	}
	req := []byte{5, 1, 0}
	if ip, err := netip.ParseAddr(host); err == nil {
		ip = ip.Unmap()
		if ip.Is4() {
			b := ip.As4()
			req = append(append(req, 1), b[:]...)
		} else {
			b := ip.As16()
			req = append(append(req, 4), b[:]...)
		}
	} else {
		req = append(req, 3, byte(len(host)))
		req = append(req, host...)
	}
	req = append(req, byte(port>>8), byte(port))
	if _, err := c.Write(req); err != nil {
		t.Fatal(err)
	}
	if _, err := io.ReadFull(c, buf); err != nil {
		t.Fatalf("reading 10-byte reply: %v", err)
	}
	if buf[0] != 5 || buf[2] != 0 || buf[3] != 1 {
		t.Fatalf("bad reply %v", buf)
	}
	return c, buf[1]
}

func roundTrip(t *testing.T, c net.Conn, msg string) string {
	t.Helper()
	if _, err := c.Write([]byte(msg)); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 4096)
	n, err := c.Read(buf)
	if err != nil {
		t.Fatal(err)
	}
	return string(buf[:n])
}

func TestRouteTCPBypassIranDomainDirect(t *testing.T) {
	exit := startFakeSocksExit(t, fakeSocksOpts{})
	direct := startDirectEcho(t)
	r := testRouter(t, RouteBypass, true, exit.Addr)
	r.resolve = func(string) ([]netip.Addr, error) {
		return []netip.Addr{netip.MustParseAddr("127.0.0.1")}, nil
	}
	addr := startRouter(t, r)
	c, code := socksConnectThrough(t, addr, "www.digikala.com", direct.Port)
	defer c.Close()
	if code != 0 {
		t.Fatalf("reply code %d", code)
	}
	if got := roundTrip(t, c, "ping"); got != "direct:ping" {
		t.Fatalf("round trip %q, want direct", got)
	}
	if len(exit.requests()) != 0 {
		t.Fatalf("exit must not be used, got %v", exit.requests())
	}
}

func TestRouteTCPBypassUnlistedViaExitPreservesDomain(t *testing.T) {
	exit := startFakeSocksExit(t, fakeSocksOpts{})
	direct := startDirectEcho(t)
	r := testRouter(t, RouteBypass, true, exit.Addr)
	r.resolve = func(string) ([]netip.Addr, error) {
		return []netip.Addr{netip.MustParseAddr("93.184.216.34")}, nil
	}
	addr := startRouter(t, r)
	c, code := socksConnectThrough(t, addr, "example.com", 443)
	defer c.Close()
	if code != 0 {
		t.Fatalf("reply code %d", code)
	}
	if got := roundTrip(t, c, "ping"); got != "ping" {
		t.Fatalf("round trip %q, want exit echo", got)
	}
	reqs := exit.requests()
	if len(reqs) != 1 || reqs[0].Atyp != 3 || reqs[0].Host != "example.com" || reqs[0].Port != 443 {
		t.Fatalf("exit requests %+v, want domain-form example.com:443", reqs)
	}
	if direct.hitCount() != 0 {
		t.Fatal("direct must not be used")
	}
}

func TestRouteTCPUserListedDirectFailNoLeak(t *testing.T) {
	exit := startFakeSocksExit(t, fakeSocksOpts{})
	r := testRouter(t, RouteBypass, false, exit.Addr)
	r.userSites, _ = ParseRouteSites("mysite.example\n")
	// resolve fails (default fake) -> user-listed must fail, not exit.
	addr := startRouter(t, r)
	c, code := socksConnectThrough(t, addr, "mysite.example", 443)
	defer c.Close()
	if code == 0 {
		t.Fatal("user-listed direct failure must fail the connection")
	}
	if len(exit.requests()) != 0 {
		t.Fatalf("user-listed traffic leaked to exit: %v", exit.requests())
	}
}

func TestRouteTCPIranListedDirectFailFallsBackToExit(t *testing.T) {
	exit := startFakeSocksExit(t, fakeSocksOpts{})
	r := testRouter(t, RouteBypass, true, exit.Addr)
	// resolve fails -> iran-listed falls back to exit.
	addr := startRouter(t, r)
	c, code := socksConnectThrough(t, addr, "digikala.com", 443)
	defer c.Close()
	if code != 0 {
		t.Fatalf("reply code %d, want fallback success", code)
	}
	if got := roundTrip(t, c, "ping"); got != "ping" {
		t.Fatalf("round trip %q", got)
	}
	reqs := exit.requests()
	if len(reqs) != 1 || reqs[0].Host != "digikala.com" {
		t.Fatalf("exit requests %+v", reqs)
	}
}

func TestRouteTCPOnlyMode(t *testing.T) {
	// Listed -> exit.
	exit := startFakeSocksExit(t, fakeSocksOpts{})
	direct := startDirectEcho(t)
	r := testRouter(t, RouteOnly, false, exit.Addr)
	r.userSites, _ = ParseRouteSites("mysite.example\n")
	r.resolve = func(string) ([]netip.Addr, error) {
		return []netip.Addr{netip.MustParseAddr("127.0.0.1")}, nil
	}
	addr := startRouter(t, r)
	c, code := socksConnectThrough(t, addr, "mysite.example", 443)
	if code != 0 || roundTrip(t, c, "ping") != "ping" {
		t.Fatalf("listed only-mode: code=%d", code)
	}
	c.Close()
	if len(exit.requests()) != 1 {
		t.Fatalf("exit requests %v", exit.requests())
	}
	// Unlisted -> direct.
	c, code = socksConnectThrough(t, addr, "example.com", direct.Port)
	defer c.Close()
	if code != 0 || roundTrip(t, c, "ping") != "direct:ping" {
		t.Fatalf("unlisted only-mode: code=%d", code)
	}
	if len(exit.requests()) != 1 {
		t.Fatalf("unlisted must not use exit: %v", exit.requests())
	}
}

func TestRouteTCPOnlyDirectFailFallsBackToExit(t *testing.T) {
	exit := startFakeSocksExit(t, fakeSocksOpts{})
	r := testRouter(t, RouteOnly, false, exit.Addr)
	// resolve fails -> direct failure -> exit fallback.
	addr := startRouter(t, r)
	c, code := socksConnectThrough(t, addr, "example.com", 443)
	defer c.Close()
	if code != 0 || roundTrip(t, c, "ping") != "ping" {
		t.Fatalf("code=%d", code)
	}
	if len(exit.requests()) != 1 || exit.requests()[0].Host != "example.com" {
		t.Fatalf("exit requests %v", exit.requests())
	}
}

func TestRouteTCPOnlyListedExitFailNoDirectLeak(t *testing.T) {
	exit := startFakeSocksExit(t, fakeSocksOpts{FailCode: 5})
	direct := startDirectEcho(t)
	r := testRouter(t, RouteOnly, false, exit.Addr)
	r.userSites, _ = ParseRouteSites("mysite.example\n")
	r.resolve = func(string) ([]netip.Addr, error) {
		return []netip.Addr{netip.MustParseAddr("127.0.0.1")}, nil
	}
	addr := startRouter(t, r)
	c, code := socksConnectThrough(t, addr, "mysite.example", direct.Port)
	defer c.Close()
	if code == 0 {
		t.Fatal("listed exit failure must fail, not go direct")
	}
	if direct.hitCount() != 0 {
		t.Fatal("listed traffic leaked direct")
	}
}

func TestRouteTCPLANAndIranIPAndIPv6(t *testing.T) {
	exit := startFakeSocksExit(t, fakeSocksOpts{})
	direct := startDirectEcho(t)
	r := testRouter(t, RouteBypass, true, exit.Addr)
	var directAddrs []netip.Addr
	r.dialDirectOverride = func(host string, port uint16, addrs []netip.Addr) (net.Conn, error) {
		directAddrs = addrs
		return net.DialTimeout("tcp", direct.Addr, 3*time.Second)
	}
	addr := startRouter(t, r)
	// LAN literal: direct even in bypass mode.
	c, code := socksConnectThrough(t, addr, "127.0.0.1", direct.Port)
	if code != 0 {
		t.Fatalf("lan code=%d", code)
	}
	// dialDirectOverride intercepts; still proves direct path chosen.
	if got := roundTrip(t, c, "ping"); got != "direct:ping" {
		t.Fatalf("lan round trip %q", got)
	}
	c.Close()
	// Iran IP literal: listed -> direct.
	c, code = socksConnectThrough(t, addr, "2.144.1.1", 443)
	if code != 0 || roundTrip(t, c, "ping") != "direct:ping" {
		t.Fatalf("iran ip code=%d", code)
	}
	c.Close()
	// IPv6 literal unlisted: exit, atyp 4 preserved.
	c, code = socksConnectThrough(t, addr, "2606:4700:4700::1111", 443)
	defer c.Close()
	if code != 0 || roundTrip(t, c, "ping") != "ping" {
		t.Fatalf("ipv6 code=%d", code)
	}
	reqs := exit.requests()
	if len(reqs) != 1 || reqs[0].Atyp != 4 || reqs[0].Host != "2606:4700:4700::1111" {
		t.Fatalf("exit requests %+v, want one IPv6", reqs)
	}
	_ = directAddrs
}

func TestRouteTCPResolvedIranDomainDirect(t *testing.T) {
	exit := startFakeSocksExit(t, fakeSocksOpts{})
	direct := startDirectEcho(t)
	r := testRouter(t, RouteBypass, true, exit.Addr)
	r.resolve = func(string) ([]netip.Addr, error) {
		return []netip.Addr{netip.MustParseAddr("8.8.8.8"),
			netip.MustParseAddr("2.144.1.1")}, nil
	}
	var gotAddrs []netip.Addr
	r.dialDirectOverride = func(host string, port uint16, addrs []netip.Addr) (net.Conn, error) {
		gotAddrs = addrs
		return net.DialTimeout("tcp", direct.Addr, 3*time.Second)
	}
	addr := startRouter(t, r)
	c, code := socksConnectThrough(t, addr, "unknown.example", 443)
	defer c.Close()
	if code != 0 || roundTrip(t, c, "ping") != "direct:ping" {
		t.Fatalf("code=%d", code)
	}
	if len(gotAddrs) == 0 || gotAddrs[0] != netip.MustParseAddr("2.144.1.1") {
		t.Fatalf("direct addrs %v, iran first", gotAddrs)
	}
	if len(exit.requests()) != 0 {
		t.Fatal("resolved-iran must not use exit")
	}
}

func TestRouteSitesFileReload(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "sites.txt")
	if err := os.WriteFile(path, []byte("first.example\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	r, err := newRouteRouter(routeConfig{
		listen: "127.0.0.1:0", exit: "127.0.0.1:9",
		mode: RouteBypass, sitesFile: path,
	})
	if err != nil {
		t.Fatal(err)
	}
	if !r.classify("first.example").listed || r.classify("second.example").listed {
		t.Fatal("initial sites wrong")
	}
	if err := os.WriteFile(path, []byte("second.example\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	future := time.Now().Add(2 * time.Second)
	os.Chtimes(path, future, future)
	r.reloadSitesIfChanged()
	if r.classify("first.example").listed || !r.classify("second.example").listed {
		t.Fatal("reloaded sites wrong")
	}
	// Broken file keeps the previous list.
	if err := os.WriteFile(path, []byte("bad..example\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	future = future.Add(2 * time.Second)
	os.Chtimes(path, future, future)
	r.reloadSitesIfChanged()
	if !r.classify("second.example").listed {
		t.Fatal("broken reload must keep previous list")
	}
}

func TestRunRouteValidation(t *testing.T) {
	if err := runRoute("127.0.0.1:0", "127.0.0.1:9", "bogus", 0, 1, ""); err == nil {
		t.Error("bad mode accepted")
	}
	if err := runRoute("127.0.0.1:0", "127.0.0.1:9", "bypass", 2, 1, ""); err == nil {
		t.Error("bad iran accepted")
	}
	if err := runRoute("127.0.0.1:0", "8.8.8.8:1080", "bypass", 0, 1, ""); err == nil {
		t.Error("non-loopback exit accepted")
	}
	if err := runRoute("127.0.0.1:0", "", "bypass", 0, 1, ""); err == nil {
		t.Error("empty exit accepted")
	}
}

// ---------- UDP ----------

type fakePacket struct {
	data []byte
	src  net.Addr
}

type fakePacketConn struct {
	in     chan fakePacket
	out    chan fakePacket
	done   chan struct{}
	once   sync.Once
	local  net.Addr
	closed chan struct{}
}

func newFakePacketConn() *fakePacketConn {
	return &fakePacketConn{
		in: make(chan fakePacket, 16), out: make(chan fakePacket, 16),
		done: make(chan struct{}), closed: make(chan struct{}),
		local: &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 40000},
	}
}

func (f *fakePacketConn) ReadFrom(b []byte) (int, net.Addr, error) {
	select {
	case p := <-f.in:
		return copy(b, p.data), p.src, nil
	case <-f.done:
		return 0, nil, net.ErrClosed
	}
}

func (f *fakePacketConn) WriteTo(b []byte, addr net.Addr) (int, error) {
	select {
	case f.out <- fakePacket{data: append([]byte(nil), b...), src: addr}:
		return len(b), nil
	case <-f.done:
		return 0, net.ErrClosed
	}
}

func (f *fakePacketConn) Close() error {
	f.once.Do(func() { close(f.done); close(f.closed) })
	return nil
}
func (f *fakePacketConn) SetReadDeadline(time.Time) error { return nil }
func (f *fakePacketConn) LocalAddr() net.Addr             { return f.local }

func recvPacket(t *testing.T, ch chan fakePacket) fakePacket {
	t.Helper()
	select {
	case p := <-ch:
		return p
	case <-time.After(3 * time.Second):
		t.Fatal("timed out waiting for packet")
		return fakePacket{}
	}
}

func TestRouteUDPRelayDecisions(t *testing.T) {
	r := testRouter(t, RouteBypass, true, "127.0.0.1:9")
	var directDsts []netip.AddrPort
	var mu sync.Mutex
	r.dialUDPOverride = func(dst netip.AddrPort) (net.Conn, error) {
		mu.Lock()
		directDsts = append(directDsts, dst)
		mu.Unlock()
		client, server := net.Pipe()
		go func() {
			defer server.Close()
			buf := make([]byte, 4096)
			for {
				n, err := server.Read(buf)
				if n > 0 {
					server.Write(append([]byte("direct:"), buf[:n]...))
				}
				if err != nil {
					return
				}
			}
		}()
		return client, nil
	}
	exitUDP := newFakePacketConn()
	relay := &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 41000}
	r.exitUDPOverride = func() (*routeExitUDP, error) {
		return &routeExitUDP{udp: exitUDP, relay: relay,
			done: make(chan struct{})}, nil
	}
	client := newFakePacketConn()
	clientAddr := &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 42000}
	done := make(chan struct{})
	go func() { r.serveUDP(client); close(done) }()
	defer func() { client.Close(); <-done }()

	send := func(dst string, payload string) {
		ap := netip.MustParseAddrPort(dst)
		client.in <- fakePacket{
			data: wrapSocksUDP(ap, []byte(payload)), src: clientAddr}
	}

	// Iran IP in bypass mode -> direct UDP, reply wrapped from dst.
	send("2.144.1.1:53", "q1")
	p := recvPacket(t, client.out)
	payload, src, err := stripSocksUDP(p.data)
	if err != nil || string(payload) != "direct:q1" || src.String() != "2.144.1.1:53" {
		t.Fatalf("iran udp reply payload=%q src=%v err=%v", payload, src, err)
	}
	// LAN -> direct.
	send("192.168.1.1:53", "q2")
	p = recvPacket(t, client.out)
	payload, src, _ = stripSocksUDP(p.data)
	if string(payload) != "direct:q2" || src.String() != "192.168.1.1:53" {
		t.Fatalf("lan udp reply payload=%q src=%v", payload, src)
	}
	// Foreign IP in bypass mode -> exit association, header preserved.
	send("8.8.8.8:53", "q3")
	p = recvPacket(t, exitUDP.out)
	if p.src.String() != relay.String() {
		t.Fatalf("exit packet sent to %v, want relay %v", p.src, relay)
	}
	payload, src, _ = stripSocksUDP(p.data)
	if string(payload) != "q3" || src.String() != "8.8.8.8:53" {
		t.Fatalf("exit packet payload=%q dst=%v", payload, src)
	}
	// Exit reply is forwarded to the client as-is.
	exitUDP.in <- fakePacket{
		data: wrapSocksUDP(netip.MustParseAddrPort("8.8.8.8:53"), []byte("a3")),
		src:  relay}
	p = recvPacket(t, client.out)
	payload, src, _ = stripSocksUDP(p.data)
	if string(payload) != "a3" || src.String() != "8.8.8.8:53" {
		t.Fatalf("exit reply payload=%q src=%v", payload, src)
	}
	// Fake-IP (mapdns) -> exit, never direct.
	send("198.18.0.2:53", "q4")
	p = recvPacket(t, exitUDP.out)
	payload, src, _ = stripSocksUDP(p.data)
	if string(payload) != "q4" || src.String() != "198.18.0.2:53" {
		t.Fatalf("fake-ip packet payload=%q dst=%v", payload, src)
	}
	mu.Lock()
	defer mu.Unlock()
	if len(directDsts) != 2 {
		t.Fatalf("direct UDP dsts %v, want iran+lan only", directDsts)
	}
}

func TestRouteExitUDPAssociateHandshake(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		c, err := ln.Accept()
		if err != nil {
			return
		}
		defer c.Close()
		buf := make([]byte, 64)
		if _, err := io.ReadFull(c, buf[:3]); err != nil { // greeting
			return
		}
		c.Write([]byte{5, 0})
		if _, err := io.ReadFull(c, buf[:10]); err != nil { // associate
			return
		}
		if buf[1] != 3 {
			return
		}
		// 10-byte reply, relay 127.0.0.1:9999
		c.Write([]byte{5, 0, 0, 1, 127, 0, 0, 1, 0x27, 0x0f})
		io.Copy(io.Discard, c)
	}()
	r := testRouter(t, RouteBypass, false, ln.Addr().String())
	e, err := r.dialExitUDPAssociate()
	if err != nil {
		t.Fatal(err)
	}
	defer e.close()
	if e.relay.String() != "127.0.0.1:9999" {
		t.Fatalf("relay %v", e.relay)
	}
	if e.udp == nil || e.ctrl == nil {
		t.Fatal("association missing udp/ctrl")
	}
}

func TestRouteUDPAssociateReply10Bytes(t *testing.T) {
	exit := startFakeSocksExit(t, fakeSocksOpts{})
	r := testRouter(t, RouteBypass, false, exit.Addr)
	addr := startRouter(t, r)
	c, err := net.DialTimeout("tcp", addr, 3*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	c.SetDeadline(time.Now().Add(3 * time.Second))
	c.Write([]byte{5, 1, 0})
	buf := make([]byte, 10)
	if _, err := io.ReadFull(c, buf[:2]); err != nil {
		t.Fatal(err)
	}
	// UDP ASSOCIATE 0.0.0.0:0, as hev sends it.
	c.Write([]byte{5, 3, 0, 1, 0, 0, 0, 0, 0, 0})
	if _, err := io.ReadFull(c, buf); err != nil {
		t.Fatalf("reading 10-byte associate reply: %v", err)
	}
	if buf[0] != 5 || buf[1] != 0 || buf[3] != 1 {
		t.Fatalf("bad associate reply %v", buf)
	}
	port := int(buf[8])<<8 | int(buf[9])
	if port == 0 {
		t.Fatalf("associate reply port zero: %v", buf)
	}
}

// ---------- IPv6 / NAT64 (v2.21) ----------

func TestNAT64Embedded(t *testing.T) {
	embedded, ok := nat64Embedded(netip.MustParseAddr("64:ff9b::5db8:d822"))
	if !ok || embedded.String() != "93.184.216.34" {
		t.Fatalf("embedded=%v ok=%v", embedded, ok)
	}
	if _, ok := nat64Embedded(netip.MustParseAddr("2606:4700:4700::1111")); ok {
		t.Fatal("public IPv6 must not decode as NAT64")
	}
	if _, ok := nat64Embedded(netip.MustParseAddr("93.184.216.34")); ok {
		t.Fatal("IPv4 must not decode as NAT64")
	}
}

// NAT64 embedding a public IPv4 reaches the exit as that IPv4
// (atyp 1); NAT64 embedding a mapdns fake IP fails fast and never
// reaches the exit.
func TestRouteTCPNAT64(t *testing.T) {
	exit := startFakeSocksExit(t, fakeSocksOpts{})
	r := testRouter(t, RouteBypass, true, exit.Addr)
	addr := startRouter(t, r)
	c, code := socksConnectThrough(t, addr, "64:ff9b::5db8:d822", 443)
	if code != 0 || roundTrip(t, c, "ping") != "ping" {
		t.Fatalf("nat64 public code=%d", code)
	}
	c.Close()
	reqs := exit.requests()
	if len(reqs) != 1 || reqs[0].Atyp != 1 || reqs[0].Host != "93.184.216.34" {
		t.Fatalf("exit requests %+v, want embedded IPv4 atyp1", reqs)
	}
	// 64:ff9b::6440:1 embeds 100.64.0.1 (mapdns fake range).
	c, code = socksConnectThrough(t, addr, "64:ff9b::6440:1", 443)
	defer c.Close()
	if code == 0 {
		t.Fatal("nat64 fake must fail fast")
	}
	if got := len(exit.requests()); got != 1 {
		t.Fatalf("nat64 fake reached exit: %d requests", got)
	}
	if d := r.classifyIP(netip.MustParseAddr("64:ff9b::6440:1")); d.force != "fail" {
		t.Fatalf("nat64 fake decision %+v", d)
	}
	// NAT64 embedding a LAN address decides as LAN (direct).
	if d := r.classifyIP(netip.MustParseAddr("64:ff9b::c0a8:101")); d.force != "direct" {
		t.Fatalf("nat64 lan decision %+v", d)
	}
}

func TestIPv6FailCacheTTLAndOrdering(t *testing.T) {
	var cache ipv6FailCache
	cache.ttl = 30 * time.Millisecond
	if cache.failed("example.com") {
		t.Fatal("empty cache must not report failure")
	}
	if !cache.mark("example.com") {
		t.Fatal("first mark should report fresh")
	}
	if cache.mark("example.com") {
		t.Fatal("second mark within TTL is not fresh")
	}
	if !cache.failed("example.com") {
		t.Fatal("marked host must report failed")
	}
	time.Sleep(50 * time.Millisecond)
	if cache.failed("example.com") {
		t.Fatal("entry must expire after TTL")
	}
	cache.mark("example.com")
	cache.clear("example.com")
	if cache.failed("example.com") {
		t.Fatal("clear must drop the entry")
	}

	// Known-bad IPv6 for a host: IPv6 dropped when IPv4 exists.
	ipv6Fails.mark("v6bad.example")
	defer ipv6Fails.clear("v6bad.example")
	addrs := []netip.Addr{
		netip.MustParseAddr("2606:4700:4700::1111"),
		netip.MustParseAddr("93.184.216.34"),
	}
	ordered := orderDialAddrs("v6bad.example", addrs)
	if len(ordered) != 1 || !ordered[0].Is4() {
		t.Fatalf("ordered=%v, want IPv4 only", ordered)
	}
	// Unknown host keeps resolver order for the race.
	if got := orderDialAddrs("other.example", addrs); len(got) != 2 {
		t.Fatalf("ordered=%v, want both", got)
	}
}

// A direct dial to a known-bad IPv6 literal fails fast from cache
// instead of paying another connect timeout.
func TestRouteDirectIPv6CachedFailFast(t *testing.T) {
	r := testRouter(t, RouteBypass, false, "127.0.0.1:9")
	ipv6Fails.mark("2606:4700:4700::1111")
	defer ipv6Fails.clear("2606:4700:4700::1111")
	start := time.Now()
	_, err := r.dialDirect("2606:4700:4700::1111", 443, routeDecision{})
	if err == nil {
		t.Fatal("cached IPv6 failure must error")
	}
	if elapsed := time.Since(start); elapsed > time.Second {
		t.Fatalf("cached failure took %v, want fast", elapsed)
	}
}

// v2.41: --lan 0 must not leak private destinations direct, and
// censorship sinkholes must never be dialled on any path.
func TestRouteLanOffAndPoisoned(t *testing.T) {
	for _, mode := range []RouteMode{RouteBypass, RouteOnly} {
		r := testRouter(t, mode, true, "127.0.0.1:9")
		r.cfg.noLAN = true
		for _, host := range []string{
			"192.168.1.1", "10.0.0.5", "172.16.0.9",
			"127.0.0.1", "169.254.1.1",
			"10.10.34.34", "10.10.34.35", "10.10.34.36",
			"64:ff9b::a0a:2223", // NAT64 embedding 10.10.34.35
		} {
			d := r.classify(host)
			if r.primaryPath(d) != "fail" {
				t.Errorf("mode=%s host=%s path=%s source=%q, want fail",
					mode, host, r.primaryPath(d), d.source)
			}
		}
		// Tunnel agent and fake-IP still go via exit.
		if d := r.classify("10.2.0.1"); r.primaryPath(d) != "exit" {
			t.Errorf("mode=%s tunnel agent path=%s, want exit", mode, r.primaryPath(d))
		}
		if d := r.classify("198.18.0.2"); r.primaryPath(d) != "exit" {
			t.Errorf("mode=%s fake path=%s, want exit", mode, r.primaryPath(d))
		}
		// User-listed private CIDR keeps its mode decision.
		user, _ := ParseRouteSites("192.168.50.0/24\n")
		r.userSites = user
		d := r.classify("192.168.50.7")
		want := "direct"
		if mode == RouteOnly {
			want = "exit"
		}
		if !d.listed || d.source != "user" || r.primaryPath(d) != want {
			t.Errorf("mode=%s user LAN decision=%+v path=%s, want listed user %s",
				mode, d, r.primaryPath(d), want)
		}
		// Even user-listing a sinkhole cannot resurrect it.
		user2, _ := ParseRouteSites("10.10.34.35\n")
		r.userSites = user2
		if d := r.classify("10.10.34.35"); r.primaryPath(d) != "fail" {
			t.Errorf("mode=%s listed sinkhole path=%s, want fail", mode, r.primaryPath(d))
		}
	}
	// lan on (default): sinkholes still fail, real LAN still direct.
	r := testRouter(t, RouteBypass, true, "127.0.0.1:9")
	if d := r.classify("10.10.34.35"); r.primaryPath(d) != "fail" || d.source != "poisoned" {
		t.Errorf("lan-on sinkhole decision=%+v, want poisoned fail", d)
	}
	if d := r.classify("192.168.1.1"); r.primaryPath(d) != "direct" {
		t.Errorf("lan-on LAN path=%s, want direct", r.primaryPath(d))
	}
}

// v2.41: exit hostname dial failing fast (in-tunnel DNS timeout)
// falls back to the already-resolved public IPs through the exit;
// a slow failure (tunnel stall) is not retried by IP.
func TestRouteExitDialFallbackToResolvedIP(t *testing.T) {
	r := testRouter(t, RouteBypass, true, "127.0.0.1:9")
	var dialed []string
	r.dialExitOverride = func(host string, port uint16) (net.Conn, error) {
		dialed = append(dialed, host)
		if host == "93.184.216.34" {
			c1, c2 := net.Pipe()
			c2.Close()
			return c1, nil
		}
		return nil, errors.New("dns timeout")
	}
	d := routeDecision{addrs: []netip.Addr{
		netip.MustParseAddr("10.10.34.35"), // poisoned: skipped
		netip.MustParseAddr("93.184.216.34"),
	}}
	conn, err := r.dialPath("exit", "example.com", 443, d)
	if err != nil || conn == nil {
		t.Fatalf("fallback dial err=%v conn=%v dialed=%v", err, conn, dialed)
	}
	conn.Close()
	if len(dialed) != 2 || dialed[0] != "example.com" || dialed[1] != "93.184.216.34" {
		t.Fatalf("dialed=%v, want [example.com 93.184.216.34]", dialed)
	}
	// IP literal: no fallback, single attempt.
	dialed = nil
	if _, err := r.dialPath("exit", "203.0.113.7", 443, d); err == nil {
		t.Fatal("IP literal dial must fail without fallback")
	}
	if len(dialed) != 1 {
		t.Fatalf("IP literal dialed=%v, want one attempt", dialed)
	}
}
