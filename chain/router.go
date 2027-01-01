package main

// Routing SOCKS5 router ("route" subcommand): sits between the hev TUN
// bridge and one exit SOCKS5 (Aether/WARP, Proton, Windscribe, Mozilla
// — whichever the app picked), and decides per connection whether it
// goes direct (this process is excluded from the VPN, so a plain dial
// leaves via the real network) or through the exit.
//
//	hev TUN bridge -> SOCKS5 :1822 (this) -> direct
//	                                      -> exit SOCKS5 :PORT
//
// hev's mapdns fake-IP gives us the domain in the SOCKS CONNECT, so
// domain rules work even though the app only ever saw a fake address.
//
// Modes:
//   - bypass: listed destinations go direct, everything else via exit.
//     (Iran preset + user sites bypass the VPN.)
//   - only:   listed destinations go via exit, everything else direct.
//     (Only the listed sites use the VPN.)
//
// "Listed" means any of:
//   - domain suffix match against the Iran domain list (incl. the .ir
//     and .xn--mgba3a4f16a TLDs) when --iran 1, or the user sites file;
//   - destination IP inside an Iran CIDR (--iran 1) or a user IP/CIDR;
//   - (--iran 1, domain not suffix-listed) the domain direct-resolves
//     (directResolve: DoH/UDP/TCP DNS to pinned IPs, never the system
//     resolver) to at least one Iran CIDR address. The decision and
//     the resolved addresses are cached (bounded, TTL) so repeat
//     connections neither re-resolve nor re-decide. Trade-off, inherent
//     to the feature: the domain name is disclosed to the direct
//     resolver (DoH to 1.1.1.1/8.8.8.8 first, plain UDP DNS in the same
//     race) before we know whether it is Iranian.
//
// Fail-safe rules (no silent leak in either direction):
//   - bypass, user-listed, direct resolve/dial fails: connection
//     FAILS. The user explicitly said "not through the VPN" for this
//     site (banks, local services); falling back to the exit would
//     break that intent invisibly.
//   - bypass, Iran-listed, direct fails: fall back to the exit. The
//     Iran preset is a convenience (speed / local access), not a
//     privacy boundary, and a site that is unreachable direct is
//     better reached via the exit than not at all. Logged as fallback.
//   - only, unlisted, direct fails: fall back to the exit (the exit
//     is the safe side; the alternative is a dead connection).
//   - only, listed, exit fails: connection FAILS, never direct —
//     listed means "this must use the VPN".
//   - bypass, unlisted, exit fails: connection FAILS, never direct —
//     unlisted means "this must use the VPN" in bypass mode.
//   - LAN/private/loopback/link-local destinations go direct (both
//     modes) only while the app's "reach local network" setting is
//     on (--lan 1, the default). With --lan 0 the TUN captures the
//     private ranges, and the router must not quietly hand them
//     back to the real network: unlisted private destinations fail
//     locally in both modes (bypass would only die at the exit's
//     reserved guard; only-mode would leak direct), loopback and
//     link-local always fail, and only a user-listed private CIDR
//     keeps its mode decision. reservedDestIP is deliberately NOT
//     applied to the direct path, or LAN/IR-direct would be
//     impossible. The one tunnel-internal exception is the Proton
//     local agent 10.2.0.1, which only exists inside the exit
//     tunnel, so it always goes via the exit. Censorship sinkholes
//     10.10.34.34-36 are never dialled on any path: a poisoned DNS
//     answer that reached us as an IP literal must fail here, not
//     connect direct to the censor's sinkhole (2026-12-29 log:
//     lan=0 yet 10.10.34.35 dialled direct, source=lan).
//   - Fake-IP ranges (100.64.0.0/10, 198.18.0.0/15 — mapdns) always go
//     via the exit: only the tunnel side can make sense of them, and
//     dialling them direct would leak/break. Other reserved ranges
//     (documentation, multicast, 0/8, 240/4, ...) fail fast unless the
//     user/Iran list explicitly covers them.
//
// UDP ASSOCIATE is relayed with the same decision by destination IP
// (listed/private-LAN direct, fake-IP via exit, else mode decision).
// Exit-bound UDP uses one UDP association to the exit SOCKS5 per
// client association, created lazily on the first exit-bound packet.
//
// Iran lists: lists/iran-domains.txt and lists/iran-ipv4.txt are
// copied from the Relay project (MIT License, Copyright (c) 2026
// Relay contributors; full text in lists/LICENSE-relay.txt) and
// embedded in the binary.

import (
	"context"
	_ "embed"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/netip"
	"os"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

//go:embed lists/iran-domains.txt
var iranDomainsList string

//go:embed lists/iran-ipv4.txt
var iranIPv4List string

// RouteMode is the router mode: RouteBypass or RouteOnly.
type RouteMode string

const (
	RouteBypass RouteMode = "bypass" // listed direct, rest via exit
	RouteOnly   RouteMode = "only"   // listed via exit, rest direct
)

// RouteSites is a parsed sites list: domain suffixes plus IP/CIDR
// prefixes. Build it with ParseRouteSites / LoadRouteSitesFile.
type RouteSites struct {
	Domains  []string       // normalized, sorted, deduped
	Prefixes []netip.Prefix // masked, sorted, deduped

	domainSet map[string]bool
	v4Ranges  [][2]uint32 // merged IPv4 ranges for binary search
}

const (
	routeMaxSitesBytes   = 1 << 20
	routeMaxSitesEntries = 10000
)

// ParseRouteSites parses a sites list: one entry per line — a domain
// (suffix match: "digikala.com" covers "www.digikala.com", "*.x.com"
// and ".x.com" are accepted spellings), an IP literal, or a CIDR.
// Blank lines and #- or ;-comments are ignored; a trailing " #..."
// comment is allowed. Anything else is an error naming the line, so
// the UI can validate user input with exactly the parser the router
// runs. A /0 prefix is rejected: it would list the whole internet,
// which is a typo, not an intent.
func ParseRouteSites(content string) (*RouteSites, error) {
	if len(content) > routeMaxSitesBytes {
		return nil, fmt.Errorf("sites list too large (%d bytes)", len(content))
	}
	s := &RouteSites{domainSet: map[string]bool{}}
	seenPrefix := map[netip.Prefix]bool{}
	entries := 0
	for i, raw := range strings.Split(content, "\n") {
		line := strings.TrimSpace(raw)
		if line == "" || strings.HasPrefix(line, "#") || strings.HasPrefix(line, ";") {
			continue
		}
		if j := strings.Index(line, " #"); j >= 0 {
			line = strings.TrimSpace(line[:j])
		}
		if strings.ContainsAny(line, " \t") {
			return nil, fmt.Errorf("sites line %d: invalid entry %q", i+1, sanitizeLogField(line, 80))
		}
		entries++
		if entries > routeMaxSitesEntries {
			return nil, fmt.Errorf("sites list has more than %d entries", routeMaxSitesEntries)
		}
		if strings.Contains(line, "/") {
			p, err := netip.ParsePrefix(line)
			if err != nil {
				return nil, fmt.Errorf("sites line %d: invalid CIDR %q", i+1, sanitizeLogField(line, 80))
			}
			if p.Bits() == 0 {
				return nil, fmt.Errorf("sites line %d: /0 prefix %q lists everything; refusing", i+1, sanitizeLogField(line, 80))
			}
			p = netip.PrefixFrom(p.Addr().Unmap(), p.Bits()).Masked()
			if !seenPrefix[p] {
				seenPrefix[p] = true
				s.Prefixes = append(s.Prefixes, p)
			}
			continue
		}
		if ip, err := netip.ParseAddr(line); err == nil {
			ip = ip.Unmap()
			bits := 32
			if ip.Is6() {
				bits = 128
			}
			p := netip.PrefixFrom(ip, bits)
			if !seenPrefix[p] {
				seenPrefix[p] = true
				s.Prefixes = append(s.Prefixes, p)
			}
			continue
		}
		domain, ok := normalizeRouteDomain(line)
		if !ok {
			return nil, fmt.Errorf("sites line %d: invalid domain %q", i+1, sanitizeLogField(line, 80))
		}
		if !s.domainSet[domain] {
			s.domainSet[domain] = true
			s.Domains = append(s.Domains, domain)
		}
	}
	sort.Strings(s.Domains)
	sort.Slice(s.Prefixes, func(i, j int) bool {
		if c := s.Prefixes[i].Addr().Compare(s.Prefixes[j].Addr()); c != 0 {
			return c < 0
		}
		return s.Prefixes[i].Bits() < s.Prefixes[j].Bits()
	})
	s.buildV4Ranges()
	return s, nil
}

// LoadRouteSitesFile reads and parses a sites file. A missing file
// (or empty path) is an empty list, not an error: the app may start
// the router before the user has saved any sites.
func LoadRouteSitesFile(path string) (*RouteSites, error) {
	if path == "" {
		return ParseRouteSites("")
	}
	data, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		return ParseRouteSites("")
	}
	if err != nil {
		return nil, err
	}
	return ParseRouteSites(string(data))
}

func normalizeRouteDomain(s string) (string, bool) {
	s = strings.ToLower(strings.TrimSpace(s))
	s = strings.TrimSuffix(s, ".")
	s = strings.TrimPrefix(s, "*.")
	s = strings.TrimPrefix(s, ".")
	if !validDomainName(s) {
		return "", false
	}
	return s, true
}

func (s *RouteSites) buildV4Ranges() {
	var ranges [][2]uint32
	for _, p := range s.Prefixes {
		if !p.Addr().Is4() {
			continue
		}
		lo := binary.BigEndian.Uint32(p.Addr().AsSlice())
		hi := lo
		if p.Bits() < 32 {
			hi = lo | (uint32(1)<<(32-p.Bits()) - 1)
		}
		ranges = append(ranges, [2]uint32{lo, hi})
	}
	if len(ranges) == 0 {
		return
	}
	sort.Slice(ranges, func(i, j int) bool { return ranges[i][0] < ranges[j][0] })
	merged := ranges[:1]
	for _, r := range ranges[1:] {
		last := &merged[len(merged)-1]
		if r[0] <= last[1] || (last[1] < ^uint32(0) && r[0] == last[1]+1) {
			if r[1] > last[1] {
				last[1] = r[1]
			}
		} else {
			merged = append(merged, r)
		}
	}
	s.v4Ranges = merged
}

// MatchDomain reports whether host equals a listed domain or is a
// subdomain of one. "ir" in the Iran list therefore matches every
// .ir host, and "digikala.com" matches "www.digikala.com" but not
// "notdigikala.com" or "digikala.com.evil.example".
func (s *RouteSites) MatchDomain(host string) bool {
	if s == nil {
		return false
	}
	host, ok := normalizeRouteDomain(host)
	if !ok {
		return false
	}
	if s.domainSet != nil {
		for h := host; ; {
			if s.domainSet[h] {
				return true
			}
			i := strings.IndexByte(h, '.')
			if i < 0 {
				return false
			}
			h = h[i+1:]
		}
	}
	for _, d := range s.Domains {
		if host == d || strings.HasSuffix(host, "."+d) {
			return true
		}
	}
	return false
}

// MatchIP reports whether ip is inside any listed IP/CIDR.
func (s *RouteSites) MatchIP(ip netip.Addr) bool {
	if s == nil || !ip.IsValid() {
		return false
	}
	ip = ip.Unmap()
	if ip.Is4() && s.v4Ranges != nil {
		v := binary.BigEndian.Uint32(ip.AsSlice())
		i := sort.Search(len(s.v4Ranges), func(i int) bool { return s.v4Ranges[i][1] >= v })
		return i < len(s.v4Ranges) && s.v4Ranges[i][0] <= v
	}
	for _, p := range s.Prefixes {
		if p.Contains(ip) {
			return true
		}
	}
	return false
}

var (
	iranSitesOnce  sync.Once
	iranSitesCache *RouteSites
	iranSitesErr   error
)

func loadIranSites() (*RouteSites, error) {
	iranSitesOnce.Do(func() {
		iranSitesCache, iranSitesErr = ParseRouteSites(iranDomainsList + "\n" + iranIPv4List)
	})
	return iranSitesCache, iranSitesErr
}

// ---------- router ----------

type routeConfig struct {
	listen    string
	exit      string
	mode      RouteMode
	iran      bool
	sitesFile string
	// noLAN mirrors the app's "reach local network" OFF setting.
	// Zero value keeps the historical LAN-direct behaviour, so an
	// invocation without --lan (and existing tests) is unchanged;
	// the app always passes --lan explicitly.
	noLAN bool
}

type routeDecision struct {
	listed     bool
	source     string // "user", "iran", "lan", "fake", "tunnel", "reserved", "invalid", ""
	force      string // "direct", "exit", "fail", or "" (decide by mode+listed)
	addrs      []netip.Addr
	resolveErr error
}

type routeCacheEntry struct {
	decision routeDecision
	until    time.Time
}

const (
	routeCacheMax        = 512
	routeCacheTTL        = 5 * time.Minute
	routeCacheNegTTL     = 30 * time.Second
	routeDefaultResolveT = 4 * time.Second
	// Must exceed the exit SOCKS dial budget (12s in chain
	// dispatch): at 10s the router killed cold dials that were
	// about to succeed and apps paid a retry backoff on top.
	routeDefaultDialT = 15 * time.Second
)

var (
	routeFakePrefixes = []netip.Prefix{
		netip.MustParsePrefix("100.64.0.0/10"),
		netip.MustParsePrefix("198.18.0.0/15"),
	}
	routeTunnelAgentIP = netip.MustParseAddr("10.2.0.1")
	// routePoisonedSinkholes are the well-known Iranian DNS
	// censorship sinkhole addresses. They live in 10.0.0.0/8, so
	// the LAN rule used to dial them direct; they are never a
	// legitimate destination on any path.
	routePoisonedSinkholes = []netip.Addr{
		netip.MustParseAddr("10.10.34.34"),
		netip.MustParseAddr("10.10.34.35"),
		netip.MustParseAddr("10.10.34.36"),
	}
)

func isPoisonedSinkhole(ip netip.Addr) bool {
	ip = ip.Unmap()
	if embedded, ok := nat64Embedded(ip); ok {
		ip = embedded
	}
	for _, s := range routePoisonedSinkholes {
		if ip == s {
			return true
		}
	}
	return false
}

func isFakeIP(ip netip.Addr) bool {
	ip = ip.Unmap()
	for _, p := range routeFakePrefixes {
		if p.Contains(ip) {
			return true
		}
	}
	return false
}

// ---------- IPv6 / NAT64 handling ----------
//
// The Android TUN captures ::/0 (so IPv6 can never leak around the
// VPN) and hev mapdns synthesizes AAAA answers inside the NAT64
// well-known prefix 64:ff9b::/96. The chain exit stack, however, is
// IPv4-only for every current provider (the WireGuard address is a
// single IPv4; there is no IPv6 address/route inside the tunnel to
// source packets from). Proper behaviour is therefore translation
// plus fast fallback, never a hang:
//
//   - NAT64 destination embedding a real IPv4: dial that IPv4 (the
//     app's AAAA connection succeeds over IPv4, happy-eyeballs
//     style, instead of failing).
//   - NAT64 embedding a mapdns fake/reserved IPv4: only hev knows
//     the domain behind it; if it reached us untranslated nobody
//     downstream can recover it, so fail fast and let the app fall
//     back to its A/fake-IPv4 connection immediately.
//   - Bare public IPv6: the router still forwards it to the exit
//     (the WARP-only exit may carry IPv6); the chain exit fails it
//     fast. Direct IPv6 dials race IPv4 (dialRaceTCP) and a failed
//     IPv6 path is negative-cached per host/address with a TTL so
//     repeat connections skip straight to IPv4 instead of paying
//     the IPv6 timeout every time. The cache is per-process, and a
//     process restart accompanies every reconnect/network change,
//     so a stale entry cannot outlive the network it was learned on
//     by more than the TTL.

var nat64Prefix = netip.MustParsePrefix("64:ff9b::/96")

// nat64Embedded returns the IPv4 embedded in a 64:ff9b::/96 address.
func nat64Embedded(ip netip.Addr) (netip.Addr, bool) {
	ip = ip.Unmap()
	if !ip.Is6() || !nat64Prefix.Contains(ip) {
		return netip.Addr{}, false
	}
	b := ip.As16()
	return netip.AddrFrom4([4]byte(b[12:16])), true
}

const (
	ipv6FailTTL   = 2 * time.Minute
	ipv6FailMax   = 512
	dialStaggerMs = 250
)

// ipv6FailCache remembers hosts/addresses whose IPv6 path failed
// (or which proved IPv6-only on an IPv4 stack) so the next connect
// falls back to IPv4 immediately. Zero value is ready to use.
type ipv6FailCache struct {
	mu    sync.Mutex
	until map[string]time.Time
	ttl   time.Duration // 0 = ipv6FailTTL (tests shorten it)
}

func (c *ipv6FailCache) failed(key string) bool {
	if key == "" {
		return false
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	until, ok := c.until[key]
	if !ok {
		return false
	}
	if time.Now().After(until) {
		delete(c.until, key)
		return false
	}
	return true
}

// mark records a failure; it reports whether this is a fresh entry
// (callers log once per TTL window instead of per connection).
func (c *ipv6FailCache) mark(key string) bool {
	if key == "" {
		return false
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.until == nil {
		c.until = map[string]time.Time{}
	}
	now := time.Now()
	_, existed := c.until[key]
	for k, u := range c.until {
		if now.After(u) {
			delete(c.until, k)
		}
	}
	if len(c.until) >= ipv6FailMax {
		for k := range c.until {
			delete(c.until, k)
			break
		}
	}
	ttl := c.ttl
	if ttl <= 0 {
		ttl = ipv6FailTTL
	}
	c.until[key] = now.Add(ttl)
	return !existed
}

func (c *ipv6FailCache) clear(key string) {
	c.mu.Lock()
	defer c.mu.Unlock()
	delete(c.until, key)
}

// ipv6Fails is shared by the router, the chain SOCKS server and the
// direct dialer within one process (each runs as its own process).
var ipv6Fails ipv6FailCache

// orderDialAddrs prepares addresses for a happy-eyeballs race: when
// IPv6 is known-bad for host, IPv6 addresses are dropped entirely
// if any IPv4 exists (fast fallback), or kept last if IPv6 is all
// there is (the caller may still fail fast on the cache). Otherwise
// the resolver's order is kept and dialRaceTCP staggers attempts.
func orderDialAddrs(host string, addrs []netip.Addr) []netip.Addr {
	if !ipv6Fails.failed(strings.ToLower(host)) {
		return addrs
	}
	var v4, v6 []netip.Addr
	for _, a := range addrs {
		if a.Unmap().Is6() {
			v6 = append(v6, a)
		} else {
			v4 = append(v4, a)
		}
	}
	if len(v4) > 0 {
		return v4
	}
	return append(v4, v6...)
}

// dialHappyTCP races addrs (happy eyeballs, dialRaceTCP) with an
// overall deadline, learning IPv6 failures into ipv6Fails. A loser
// cancelled because IPv4 won is not a failure and is not cached.
func dialHappyTCP(host string, addrs []netip.Addr, port uint16,
	timeout time.Duration) (net.Conn, error) {
	addrs = orderDialAddrs(host, addrs)
	if len(addrs) == 0 {
		return nil, fmt.Errorf("dial %s: no addresses", sanitizeLogField(host, 120))
	}
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	return dialRaceTCP(ctx, addrs, port,
		func(dctx context.Context, ap netip.AddrPort) (net.Conn, error) {
			network := "tcp4"
			if ap.Addr().Is6() {
				network = "tcp6"
			}
			var d net.Dialer
			conn, err := d.DialContext(dctx, network, ap.String())
			if err != nil {
				if ap.Addr().Is6() && ctx.Err() == nil &&
					!errors.Is(err, context.Canceled) {
					if ipv6Fails.mark(strings.ToLower(host)) {
						log.Printf("[ipv6] direct IPv6 failed host=%s addr=%s err=%v; preferring IPv4 for %s",
							sanitizeLogField(host, 120), ap.Addr(), err, ipv6FailTTL)
					}
					ipv6Fails.mark(ap.Addr().String())
				}
				return nil, err
			}
			if ap.Addr().Is6() {
				ipv6Fails.clear(strings.ToLower(host))
				ipv6Fails.clear(ap.Addr().String())
			}
			tuneTCPConn(conn)
			return conn, nil
		})
}

type routeRouter struct {
	cfg       routeConfig
	iranSites *RouteSites

	mu         sync.RWMutex
	userSites  *RouteSites
	sitesMod   time.Time
	sitesSize  int64
	sitesKnown bool

	cacheMu sync.Mutex
	cache   map[string]routeCacheEntry

	resolve        func(string) ([]netip.Addr, error)
	resolveTimeout time.Duration
	dialTimeout    time.Duration

	// Test hooks; nil in production.
	dialExitOverride   func(host string, port uint16) (net.Conn, error)
	dialDirectOverride func(host string, port uint16, addrs []netip.Addr) (net.Conn, error)
	dialUDPOverride    func(dst netip.AddrPort) (net.Conn, error)
	exitUDPOverride    func() (*routeExitUDP, error)
}

func newRouteRouter(cfg routeConfig) (*routeRouter, error) {
	if cfg.mode != RouteBypass && cfg.mode != RouteOnly {
		return nil, fmt.Errorf("bad --mode %q (want bypass|only)", cfg.mode)
	}
	if err := validateRouteExit(cfg.exit); err != nil {
		return nil, err
	}
	iran, err := loadIranSites()
	if err != nil {
		return nil, fmt.Errorf("embedded iran lists: %v", err)
	}
	user, err := LoadRouteSitesFile(cfg.sitesFile)
	if err != nil {
		return nil, fmt.Errorf("sites file: %v", err)
	}
	r := &routeRouter{
		cfg: cfg, iranSites: iran, userSites: user,
		cache:          map[string]routeCacheEntry{},
		resolve:        directResolve,
		resolveTimeout: routeDefaultResolveT,
		dialTimeout:    routeDefaultDialT,
	}
	if cfg.sitesFile != "" {
		if st, err := os.Stat(cfg.sitesFile); err == nil {
			r.sitesMod, r.sitesSize, r.sitesKnown = st.ModTime(), st.Size(), true
		}
	}
	return r, nil
}

func validateRouteExit(exit string) error {
	host, portStr, err := net.SplitHostPort(exit)
	if err != nil {
		return fmt.Errorf("bad --exit %q: %v", exit, err)
	}
	port, err := strconv.Atoi(portStr)
	if err != nil || port <= 0 || port > 65535 {
		return fmt.Errorf("bad --exit port %q", exit)
	}
	if host == "localhost" {
		return nil
	}
	ip, err := netip.ParseAddr(host)
	if err != nil || !ip.IsLoopback() {
		return fmt.Errorf("--exit %q is not loopback", exit)
	}
	return nil
}

// runRoute is the "route" subcommand entry point.
func runRoute(listen, exit, mode string, iran, lan int, sitesFile string) error {
	if iran != 0 && iran != 1 {
		return fmt.Errorf("bad --iran %d (want 0|1)", iran)
	}
	if lan != 0 && lan != 1 {
		return fmt.Errorf("bad --lan %d (want 0|1)", lan)
	}
	r, err := newRouteRouter(routeConfig{
		listen: listen, exit: exit, mode: RouteMode(mode),
		iran: iran == 1, sitesFile: sitesFile, noLAN: lan == 0,
	})
	if err != nil {
		return err
	}
	ln, err := listenLoopback(listen)
	if err != nil {
		return err
	}
	user := r.getUserSites()
	log.Printf("[route] socks5 server listening on %s exit=%s mode=%s iran=%d lan=%d sites_domains=%d sites_prefixes=%d iran_domains=%d iran_prefixes=%d",
		listen, exit, mode, iran, lan, len(user.Domains), len(user.Prefixes),
		len(r.iranSites.Domains), len(r.iranSites.Prefixes))
	acceptBackoff := 10 * time.Millisecond
	for {
		c, err := ln.Accept()
		if err != nil {
			log.Printf("[route] accept error %v; backing off %v", err, acceptBackoff)
			time.Sleep(acceptBackoff)
			if acceptBackoff < time.Second {
				acceptBackoff *= 2
			}
			continue
		}
		acceptBackoff = 10 * time.Millisecond
		go r.handle(c)
	}
}

func (r *routeRouter) getUserSites() *RouteSites {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return r.userSites
}

// reloadSitesIfChanged picks up sites-file edits without a router
// restart (the app rewrites the file when the user edits sites). A
// parse error keeps the previous list and is logged once per file
// version; a deleted file clears the list.
func (r *routeRouter) reloadSitesIfChanged() {
	if r.cfg.sitesFile == "" {
		return
	}
	st, err := os.Stat(r.cfg.sitesFile)
	if errors.Is(err, os.ErrNotExist) {
		r.mu.Lock()
		if r.sitesKnown || len(r.userSites.Domains)+len(r.userSites.Prefixes) > 0 {
			r.userSites, _ = ParseRouteSites("")
			r.sitesKnown = false
			log.Printf("[route] sites file removed; user sites cleared")
		}
		r.mu.Unlock()
		return
	}
	if err != nil {
		return
	}
	r.mu.RLock()
	known, mod, size := r.sitesKnown, r.sitesMod, r.sitesSize
	r.mu.RUnlock()
	if known && mod.Equal(st.ModTime()) && size == st.Size() {
		return
	}
	user, err := LoadRouteSitesFile(r.cfg.sitesFile)
	r.mu.Lock()
	r.sitesMod, r.sitesSize, r.sitesKnown = st.ModTime(), st.Size(), true
	if err != nil {
		r.mu.Unlock()
		log.Printf("[route] sites file reload failed, keeping previous list: %v", err)
		return
	}
	r.userSites = user
	r.mu.Unlock()
	log.Printf("[route] sites reloaded domains=%d prefixes=%d", len(user.Domains), len(user.Prefixes))
}

// classify decides whether host (domain or IP literal) is listed.
func (r *routeRouter) classify(host string) routeDecision {
	if ip, err := netip.ParseAddr(host); err == nil {
		return r.classifyIP(ip.Unmap())
	}
	domain, ok := normalizeRouteDomain(host)
	if !ok {
		return routeDecision{source: "invalid", force: "fail"}
	}
	user := r.getUserSites()
	if user.MatchDomain(domain) {
		return routeDecision{listed: true, source: "user"}
	}
	if !r.cfg.iran {
		return routeDecision{}
	}
	if r.iranSites.MatchDomain(domain) {
		return routeDecision{listed: true, source: "iran"}
	}
	// Unlisted name + Iran preset: direct-resolve and check whether
	// it actually lives in Iran under an unlisted name.
	if d, ok := r.cacheGet(domain); ok {
		return d
	}
	addrs, err := r.resolveWithTimeout(domain)
	if err != nil {
		d := routeDecision{resolveErr: err}
		r.cachePut(domain, d, routeCacheNegTTL)
		return d
	}
	var iranAddrs, otherAddrs []netip.Addr
	for _, a := range addrs {
		if r.iranSites.MatchIP(a) {
			iranAddrs = append(iranAddrs, a)
		} else {
			otherAddrs = append(otherAddrs, a)
		}
	}
	var d routeDecision
	if len(iranAddrs) > 0 {
		// Iran addresses first: direct dial should land in Iran,
		// not on a foreign CDN address for the same name.
		d = routeDecision{listed: true, source: "iran",
			addrs: append(iranAddrs, otherAddrs...)}
	} else {
		d = routeDecision{addrs: otherAddrs}
	}
	r.cachePut(domain, d, routeCacheTTL)
	return d
}

func (r *routeRouter) classifyIP(ip netip.Addr) routeDecision {
	// NAT64: decide by the embedded IPv4. A fake/reserved embedded
	// address is unrecoverable here (only hev knows its domain) and
	// must fail fast, never be forwarded to die slowly downstream.
	if embedded, ok := nat64Embedded(ip); ok {
		for _, p := range routeFakePrefixes {
			if p.Contains(embedded) {
				return routeDecision{source: "nat64-fake", force: "fail"}
			}
		}
		if reservedDestIP(embedded) && embedded != routeTunnelAgentIP &&
			!embedded.IsPrivate() && !embedded.IsLoopback() &&
			!embedded.IsLinkLocalUnicast() {
			return routeDecision{source: "nat64-reserved", force: "fail"}
		}
		return r.classifyIP(embedded)
	}
	if ip == routeTunnelAgentIP {
		return routeDecision{listed: true, source: "tunnel", force: "exit"}
	}
	if isPoisonedSinkhole(ip) {
		return routeDecision{source: "poisoned", force: "fail"}
	}
	if isFakeIP(ip) {
		return routeDecision{source: "fake", force: "exit"}
	}
	if ip.IsLoopback() || ip.IsPrivate() || ip.IsLinkLocalUnicast() ||
		ip.IsLinkLocalMulticast() {
		if !r.cfg.noLAN {
			return routeDecision{source: "lan", force: "direct"}
		}
		// --lan 0: the TUN captured these ranges because the user
		// turned local-network reach off. Never hand them back to
		// the real network. A user-listed private CIDR is explicit
		// intent and keeps its mode decision; loopback/link-local
		// are never a legitimate app destination through the VPN.
		if ip.IsPrivate() && r.getUserSites().MatchIP(ip) {
			return routeDecision{listed: true, source: "user"}
		}
		return routeDecision{source: "lan-off", force: "fail"}
	}
	if r.getUserSites().MatchIP(ip) {
		return routeDecision{listed: true, source: "user"}
	}
	if r.cfg.iran && r.iranSites.MatchIP(ip) {
		return routeDecision{listed: true, source: "iran"}
	}
	if reservedDestIP(ip) || ip.IsUnspecified() || ip.IsMulticast() {
		return routeDecision{source: "reserved", force: "fail"}
	}
	return routeDecision{}
}

// primaryPath maps a decision to "direct", "exit" or "fail".
func (r *routeRouter) primaryPath(d routeDecision) string {
	if d.force != "" {
		return d.force
	}
	if r.cfg.mode == RouteBypass {
		if d.listed {
			return "direct"
		}
		return "exit"
	}
	if d.listed {
		return "exit"
	}
	return "direct"
}

// fallbackPath returns the path to try after the primary path failed,
// or "" to fail the connection. See the fail-safe rules at the top.
func (r *routeRouter) fallbackPath(d routeDecision, primary string) string {
	if d.force != "" {
		return "" // lan/fake/tunnel/reserved never cross over
	}
	if primary == "direct" {
		// bypass+listed: only Iran-listed may fall back to exit;
		// user-listed must fail. only+unlisted: exit is safe.
		if r.cfg.mode == RouteOnly || d.source == "iran" {
			return "exit"
		}
		return ""
	}
	// primary == exit: bypass+unlisted and only+listed both mean
	// "must use the VPN"; never leak direct.
	return ""
}

func (r *routeRouter) cacheGet(domain string) (routeDecision, bool) {
	r.cacheMu.Lock()
	defer r.cacheMu.Unlock()
	e, ok := r.cache[domain]
	if !ok || time.Now().After(e.until) {
		if ok {
			delete(r.cache, domain)
		}
		return routeDecision{}, false
	}
	return e.decision, true
}

func (r *routeRouter) cachePut(domain string, d routeDecision, ttl time.Duration) {
	r.cacheMu.Lock()
	defer r.cacheMu.Unlock()
	now := time.Now()
	for k, e := range r.cache {
		if now.After(e.until) {
			delete(r.cache, k)
		}
	}
	if len(r.cache) >= routeCacheMax {
		for k := range r.cache {
			delete(r.cache, k)
			break
		}
	}
	r.cache[domain] = routeCacheEntry{decision: d, until: now.Add(ttl)}
}

func (r *routeRouter) resolveWithTimeout(domain string) ([]netip.Addr, error) {
	type res struct {
		addrs []netip.Addr
		err   error
	}
	ch := make(chan res, 1)
	go func() {
		a, e := r.resolve(domain)
		ch <- res{a, e}
	}()
	timeout := r.resolveTimeout
	if timeout <= 0 {
		timeout = routeDefaultResolveT
	}
	select {
	case out := <-ch:
		if out.err == nil && len(out.addrs) == 0 {
			return nil, fmt.Errorf("resolve %s: no addresses", domain)
		}
		return out.addrs, out.err
	case <-time.After(timeout):
		// directResolve keeps running (bounded, singleflight) and
		// fills its own cache; the next connection reuses it.
		return nil, fmt.Errorf("resolve %s: timed out after %s", domain, timeout)
	}
}

// ---------- TCP ----------

func (r *routeRouter) handle(c net.Conn) {
	defer c.Close()
	if err := socksHandshake(c); err != nil {
		return
	}
	cmd, host, port, err := readRouteRequest(c)
	if err != nil {
		return
	}
	r.reloadSitesIfChanged()
	switch cmd {
	case 1:
		r.handleConnect(c, host, port)
	case 3:
		r.handleUDPAssociate(c)
	default:
		routeReply(c, 7, nil)
	}
}

// readRouteRequest is readSocksRequest plus one difference: UDP
// ASSOCIATE may carry 0.0.0.0:0 (the client does not know its UDP
// address yet — hev sends exactly that), which the shared reader
// rejects as port zero. CONNECT still requires a real port.
func readRouteRequest(c net.Conn) (byte, string, uint16, error) {
	c.SetReadDeadline(time.Now().Add(10 * time.Second))
	defer c.SetReadDeadline(time.Time{})
	head := make([]byte, 4)
	if _, err := io.ReadFull(c, head); err != nil {
		return 0, "", 0, err
	}
	if head[0] != 5 || head[2] != 0 {
		return 0, "", 0, errors.New("bad socks request header")
	}
	cmd, atyp := head[1], head[3]
	var host string
	switch atyp {
	case 1:
		b := make([]byte, 4)
		if _, err := io.ReadFull(c, b); err != nil {
			return 0, "", 0, err
		}
		host = netip.AddrFrom4([4]byte(b)).String()
	case 4:
		b := make([]byte, 16)
		if _, err := io.ReadFull(c, b); err != nil {
			return 0, "", 0, err
		}
		host = netip.AddrFrom16([16]byte(b)).String()
	case 3:
		lb := make([]byte, 1)
		if _, err := io.ReadFull(c, lb); err != nil {
			return 0, "", 0, err
		}
		if lb[0] == 0 {
			return 0, "", 0, errors.New("empty socks hostname")
		}
		b := make([]byte, int(lb[0]))
		if _, err := io.ReadFull(c, b); err != nil {
			return 0, "", 0, err
		}
		host = string(b)
	default:
		return 0, "", 0, errors.New("bad socks atyp")
	}
	pb := make([]byte, 2)
	if _, err := io.ReadFull(c, pb); err != nil {
		return 0, "", 0, err
	}
	port := uint16(pb[0])<<8 | uint16(pb[1])
	if port == 0 && cmd != 3 {
		return 0, "", 0, errors.New("socks port zero")
	}
	return cmd, host, port, nil
}

// routeReply writes a SOCKS5 reply. Always exactly 10 bytes for the
// IPv4 form (VER REP RSV ATYP BND.ADDR(4) BND.PORT(2)); the 9-byte
// reply was the v1.85 hang.
func routeReply(c net.Conn, code byte, bound net.Addr) {
	ip := net.IPv4(127, 0, 0, 1)
	port := 0
	if ta, ok := bound.(*net.TCPAddr); ok && ta.IP != nil && ta.IP.To4() != nil {
		ip, port = ta.IP.To4(), ta.Port
	}
	if ua, ok := bound.(*net.UDPAddr); ok && ua.IP != nil && ua.IP.To4() != nil {
		ip, port = ua.IP.To4(), ua.Port
	}
	c.Write([]byte{5, code, 0, 1, ip[0], ip[1], ip[2], ip[3],
		byte(port >> 8), byte(port)})
}

func (r *routeRouter) logDecision(host string, port uint16, d routeDecision, path string, fallback bool) {
	log.Printf("[route] decision host=%s:%d mode=%s path=%s listed=%v source=%s fallback=%v",
		sanitizeLogField(host, 120), port, r.cfg.mode, path, d.listed, d.source, fallback)
}

func (r *routeRouter) handleConnect(c net.Conn, host string, port uint16) {
	// NAT64 destination: translate to the embedded IPv4 up front so
	// both paths dial a real IPv4 (exit atyp 1 / direct tcp4)
	// instead of forwarding an IPv6 literal the chain exit can
	// only refuse. Fake/reserved embeddings keep the original host
	// so classifyIP fails them fast with a clear source.
	if ip, err := netip.ParseAddr(host); err == nil {
		if embedded, ok := nat64Embedded(ip); ok &&
			r.classifyIP(ip).force != "fail" {
			host = embedded.String()
		}
	}
	// Android Private DNS dials the mapdns fake address on 853
	// (198.18.0.2:853). Only hev knows the domain behind a fake
	// IP, and no exit can carry it: forwarding it burned a long
	// timeout per attempt (2026-12-29 log) instead of failing
	// fast so Android falls back to plain DNS. Reject locally.
	if ip, err := netip.ParseAddr(host); err == nil &&
		port == 853 && isFakeIP(ip) {
		d := routeDecision{source: "fake-dot", force: "fail"}
		r.logDecision(host, port, d, "fail", false)
		routeReply(c, 4, nil)
		return
	}
	d := r.classify(host)
	path := r.primaryPath(d)
	r.logDecision(host, port, d, path, false)
	if path == "fail" {
		routeReply(c, 4, nil)
		return
	}
	remote, err := r.dialPath(path, host, port, d)
	if err != nil {
		fb := r.fallbackPath(d, path)
		if fb == "" {
			log.Printf("[route] connect failed host=%s:%d mode=%s path=%s source=%s err=%v",
				sanitizeLogField(host, 120), port, r.cfg.mode, path, d.source, err)
			routeReply(c, 5, nil)
			return
		}
		log.Printf("[route] primary failed host=%s:%d mode=%s path=%s source=%s err=%v; falling back",
			sanitizeLogField(host, 120), port, r.cfg.mode, path, d.source, err)
		r.logDecision(host, port, d, fb, true)
		remote, err = r.dialPath(fb, host, port, d)
		if err != nil {
			log.Printf("[route] fallback failed host=%s:%d mode=%s path=%s source=%s err=%v",
				sanitizeLogField(host, 120), port, r.cfg.mode, fb, d.source, err)
			routeReply(c, 5, nil)
			return
		}
	}
	defer remote.Close()
	routeReply(c, 0, remote.LocalAddr())
	tuneTCPConn(c)
	tuneTCPConn(remote)
	done := make(chan struct{}, 2)
	go func() { copyRelay(remote, c); done <- struct{}{} }()
	go func() { copyRelay(c, remote); done <- struct{}{} }()
	<-done
	<-done
}

func (r *routeRouter) dialPath(path, host string, port uint16, d routeDecision) (net.Conn, error) {
	if path == "exit" {
		return r.dialExitWithFallback(host, port, d)
	}
	if r.dialDirectOverride != nil {
		return r.dialDirectOverride(host, port, d.addrs)
	}
	return r.dialDirect(host, port, d)
}

// dialExitWithFallback dials the hostname through the exit first
// (the exit resolves it, so CDN answers match the exit country and
// SNI/Host stay the client's). Only when that fails FAST — the
// signature of the exit's in-tunnel DNS timing out while the data
// plane itself works (2026-12-29 log: router resolved via 1.1.1.1,
// then the exit re-resolved via 10.2.0.1 and timed out ~3.1s, over
// and over) — and classification already holds direct-resolved
// public addresses for the name, retry through the exit by IP.
// A slow failure means the tunnel itself is stalling; piling IP
// attempts on top would only extend the hang, so it is not retried.
// Poisoned/reserved addresses are never dialled.
func (r *routeRouter) dialExitWithFallback(host string, port uint16, d routeDecision) (net.Conn, error) {
	dial := r.dialExit
	if r.dialExitOverride != nil {
		dial = r.dialExitOverride
	}
	start := time.Now()
	conn, err := dial(host, port)
	if err == nil {
		return conn, nil
	}
	if len(d.addrs) == 0 || time.Since(start) > 6*time.Second {
		return nil, err
	}
	if _, perr := netip.ParseAddr(host); perr == nil {
		return nil, err // already an IP literal; nothing to fall back to
	}
	tried := 0
	for _, a := range d.addrs {
		a = a.Unmap()
		if !a.Is4() || reservedDestIP(a) || isPoisonedSinkhole(a) {
			continue
		}
		if tried >= 3 {
			break
		}
		tried++
		log.Printf("[route] exit hostname dial failed host=%s:%d after %dms err=%v; retrying via exit by resolved IP %s",
			sanitizeLogField(host, 120), port,
			time.Since(start).Milliseconds(), err, a)
		if conn, ferr := dial(a.String(), port); ferr == nil {
			return conn, nil
		} else {
			err = ferr
		}
	}
	return nil, err
}

// dialDirect dials host:port on the real network. Domains resolve via
// r.resolve (directResolve in production: never the system resolver,
// which points into our own TUN). No reservedDestIP block: LAN and
// Iran-direct destinations are the point of this path. A domain that
// only resolves to a LAN address still fails, because directResolve
// returns public addresses only; LAN by IP literal works.
func (r *routeRouter) dialDirect(host string, port uint16, d routeDecision) (net.Conn, error) {
	timeout := r.dialTimeout
	if timeout <= 0 {
		timeout = routeDefaultDialT
	}
	var addrs []netip.Addr
	if ip, err := netip.ParseAddr(host); err == nil {
		addrs = []netip.Addr{ip.Unmap()}
	} else if len(d.addrs) > 0 {
		addrs = d.addrs
	} else if d.resolveErr != nil {
		// Classification already tried to resolve (Iran check) and
		// failed; do not burn another resolve budget — this counts
		// as the direct failure the fallback rules act on.
		return nil, d.resolveErr
	} else {
		domain, ok := normalizeRouteDomain(host)
		if !ok {
			return nil, fmt.Errorf("invalid hostname %q", sanitizeLogField(host, 80))
		}
		resolved, err := r.resolveWithTimeout(domain)
		if err != nil {
			return nil, err
		}
		addrs = resolved
	}
	// Happy-eyeballs race instead of the old sequential walk (up to
	// 6s burned per stalling address before the next was tried):
	// attempts stagger by dialStaggerMs, first success wins, and a
	// failed IPv6 attempt is negative-cached so repeat connects go
	// straight to IPv4. An IPv6 literal already known-bad with no
	// IPv4 alternative fails fast instead of re-paying the timeout.
	var usable []netip.Addr
	for _, a := range addrs {
		a = a.Unmap()
		if embedded, ok := nat64Embedded(a); ok {
			a = embedded
		}
		if a.IsUnspecified() || a.IsMulticast() {
			continue
		}
		usable = append(usable, a)
	}
	if len(usable) == 1 && usable[0].Is6() &&
		ipv6Fails.failed(usable[0].String()) {
		return nil, fmt.Errorf("dial direct %s:%d: IPv6 path recently failed (cached, retry after %s)",
			sanitizeLogField(host, 120), port, ipv6FailTTL)
	}
	conn, err := dialHappyTCP(host, usable, port, timeout)
	if err != nil {
		return nil, fmt.Errorf("dial direct %s:%d: %v",
			sanitizeLogField(host, 120), port, err)
	}
	return conn, nil
}

// dialExit opens host:port through the exit SOCKS5, preserving the
// host form: domains stay domains (the exit resolves them), IPv4 and
// IPv6 literals keep their atyp. (socksDial cannot do IPv6 literals
// and is not reused for that reason.)
func (r *routeRouter) dialExit(host string, port uint16) (net.Conn, error) {
	timeout := r.dialTimeout
	if timeout <= 0 {
		timeout = routeDefaultDialT
	}
	conn, err := net.DialTimeout("tcp", r.cfg.exit, timeout)
	if err != nil {
		return nil, err
	}
	conn.SetDeadline(time.Now().Add(timeout))
	fail := func(err error) (net.Conn, error) {
		conn.Close()
		return nil, err
	}
	if _, err := conn.Write([]byte{5, 1, 0}); err != nil {
		return fail(err)
	}
	buf := make([]byte, 512)
	if _, err := readFull(conn, buf[:2]); err != nil || buf[0] != 5 || buf[1] != 0 {
		return fail(errors.New("exit socks greeting failed"))
	}
	req := []byte{5, 1, 0}
	if ip, err := netip.ParseAddr(host); err == nil {
		ip = ip.Unmap()
		if ip.Is4() {
			b := ip.As4()
			req = append(req, 1)
			req = append(req, b[:]...)
		} else {
			b := ip.As16()
			req = append(req, 4)
			req = append(req, b[:]...)
		}
	} else {
		if len(host) == 0 || len(host) > 255 || !validDomainName(host) {
			return fail(fmt.Errorf("exit socks bad host %q", sanitizeLogField(host, 80)))
		}
		req = append(req, 3, byte(len(host)))
		req = append(req, host...)
	}
	req = binary.BigEndian.AppendUint16(req, port)
	if _, err := conn.Write(req); err != nil {
		return fail(err)
	}
	if _, err := readFull(conn, buf[:4]); err != nil || buf[0] != 5 || buf[2] != 0 {
		return fail(fmt.Errorf("exit socks connect failed (%d)", buf[1]))
	}
	if buf[1] != 0 {
		return fail(fmt.Errorf("exit socks connect refused (%d)", buf[1]))
	}
	// Skip bound address (any atyp).
	switch buf[3] {
	case 1:
		_, err = readFull(conn, buf[:6])
	case 3:
		if _, err = readFull(conn, buf[:1]); err == nil {
			_, err = readFull(conn, buf[:int(buf[0])+2])
		}
	case 4:
		_, err = readFull(conn, buf[:18])
	default:
		return fail(errors.New("exit socks bad atyp"))
	}
	if err != nil {
		return fail(err)
	}
	conn.SetDeadline(time.Time{})
	tuneTCPConn(conn)
	return conn, nil
}

// ---------- UDP ----------

// routePacketConn is the slice of *net.UDPConn the UDP relay needs;
// tests substitute an in-memory packet conn (this VM blocks UDP
// sendto even on loopback, so real-socket UDP tests cannot run here).
type routePacketConn interface {
	ReadFrom([]byte) (int, net.Addr, error)
	WriteTo([]byte, net.Addr) (int, error)
	Close() error
	SetReadDeadline(time.Time) error
	LocalAddr() net.Addr
}

type routeExitUDP struct {
	ctrl  net.Conn
	udp   routePacketConn
	relay net.Addr
	done  chan struct{}
	once  sync.Once
}

func (e *routeExitUDP) close() {
	e.once.Do(func() {
		close(e.done)
		if e.ctrl != nil {
			e.ctrl.Close()
		}
		if e.udp != nil {
			e.udp.Close()
		}
	})
}

// dialExitUDPAssociate opens a UDP association on the exit SOCKS5:
// control TCP (kept open for the association's life) plus a local UDP
// socket talking to the exit's relay address. readSocksAddr enforces
// a loopback relay, matching the loopback-only exit.
func (r *routeRouter) dialExitUDPAssociate() (*routeExitUDP, error) {
	if r.exitUDPOverride != nil {
		return r.exitUDPOverride()
	}
	timeout := r.dialTimeout
	if timeout <= 0 {
		timeout = routeDefaultDialT
	}
	ctrl, err := net.DialTimeout("tcp", r.cfg.exit, timeout)
	if err != nil {
		return nil, err
	}
	ctrl.SetDeadline(time.Now().Add(timeout))
	fail := func(err error) (*routeExitUDP, error) {
		ctrl.Close()
		return nil, err
	}
	if _, err := ctrl.Write([]byte{5, 1, 0}); err != nil {
		return fail(err)
	}
	buf := make([]byte, 2)
	if _, err := readFull(ctrl, buf); err != nil || buf[0] != 5 || buf[1] != 0 {
		return fail(errors.New("exit socks greeting failed"))
	}
	// UDP ASSOCIATE 0.0.0.0:0
	if _, err := ctrl.Write([]byte{5, 3, 0, 1, 0, 0, 0, 0, 0, 0}); err != nil {
		return fail(err)
	}
	relay, err := readSocksAddr(ctrl)
	if err != nil {
		return fail(err)
	}
	udp, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		return fail(err)
	}
	_ = udp.SetReadBuffer(4 << 20)
	_ = udp.SetWriteBuffer(4 << 20)
	ctrl.SetDeadline(time.Time{})
	e := &routeExitUDP{ctrl: ctrl, udp: udp, relay: relay, done: make(chan struct{})}
	// Control EOF ends the association (RFC 1928); closing the UDP
	// socket wakes the reply reader, which clears it for re-associate.
	go func() {
		io.Copy(io.Discard, ctrl)
		e.close()
	}()
	return e, nil
}

func (r *routeRouter) handleUDPAssociate(c net.Conn) {
	udp, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		routeReply(c, 1, nil)
		return
	}
	_ = udp.SetReadBuffer(4 << 20)
	_ = udp.SetWriteBuffer(4 << 20)
	routeReply(c, 0, udp.LocalAddr())
	// Control EOF really ends the association.
	go func() {
		io.Copy(io.Discard, c)
		udp.Close()
	}()
	r.serveUDP(udp)
}

type routeUDPDirect struct {
	conn  net.Conn
	dst   netip.AddrPort // dialled address (NAT64 already decoded)
	reply netip.AddrPort // address the client expects replies from
}

type routeUDPAssoc struct {
	r      *routeRouter
	udp    routePacketConn
	client net.Addr // pinned on first packet

	lastReload time.Time

	mu         sync.Mutex
	sessions   map[string]*routeUDPDirect
	exit       *routeExitUDP
	exitFailed time.Time
	logged     map[string]bool
}

const routeUDPMaxSessions = 256

func (r *routeRouter) serveUDP(udp routePacketConn) {
	a := &routeUDPAssoc{
		r: r, udp: udp,
		sessions: map[string]*routeUDPDirect{},
		logged:   map[string]bool{},
	}
	defer a.closeAll()
	buf := make([]byte, 65535)
	for {
		udp.SetReadDeadline(time.Now().Add(10 * time.Minute))
		n, src, err := udp.ReadFrom(buf)
		if err != nil {
			return
		}
		a.handlePacket(buf[:n], src)
	}
}

func (a *routeUDPAssoc) closeAll() {
	a.mu.Lock()
	defer a.mu.Unlock()
	for k, s := range a.sessions {
		s.conn.Close()
		delete(a.sessions, k)
	}
	if a.exit != nil {
		a.exit.close()
		a.exit = nil
	}
}

// handlePacket routes one SOCKS UDP datagram from the client.
// Domain-form destinations are dropped (stripSocksUDP): hev hands us
// IP destinations for UDP, and the decision rules are IP-based.
func (a *routeUDPAssoc) handlePacket(pkt []byte, src net.Addr) {
	if a.client == nil {
		// Only a loopback client may pin the association.
		if ua, ok := src.(*net.UDPAddr); ok && ua.IP != nil && !ua.IP.IsLoopback() {
			return
		}
		a.client = src
	} else if src.String() != a.client.String() {
		return // not the pinned client; ignore injection attempts
	}
	payload, dst, err := stripSocksUDP(pkt)
	if err != nil {
		return
	}
	if time.Since(a.lastReload) > 5*time.Second {
		a.lastReload = time.Now()
		a.r.reloadSitesIfChanged()
	}
	// Fake-IP DoT over UDP: same local drop as TCP (see
	// handleConnect); forwarding it only burns an exit timeout.
	if dst.Port() == 853 && isFakeIP(dst.Addr()) {
		a.mu.Lock()
		key := "fake-dot:" + dst.String()
		if !a.logged[key] && len(a.logged) < routeUDPMaxSessions {
			a.logged[key] = true
			a.mu.Unlock()
			a.r.logDecision(dst.Addr().String(), dst.Port(),
				routeDecision{source: "fake-dot", force: "fail"}, "fail", false)
		} else {
			a.mu.Unlock()
		}
		return
	}
	d := a.r.classifyIP(dst.Addr().Unmap())
	path := a.r.primaryPath(d)
	if path == "fail" {
		return
	}
	a.mu.Lock()
	if !a.logged[dst.String()] && len(a.logged) < routeUDPMaxSessions {
		a.logged[dst.String()] = true
		a.mu.Unlock()
		a.r.logDecision(dst.Addr().String(), dst.Port(), d, path, false)
		a.mu.Lock()
	}
	a.mu.Unlock()
	if path == "direct" {
		// NAT64: dial the embedded IPv4, answer as the NAT64
		// address the client sent to.
		dialDst := dst
		if embedded, ok := nat64Embedded(dst.Addr()); ok {
			dialDst = netip.AddrPortFrom(embedded, dst.Port())
		}
		a.sendDirect(payload, dialDst, dst)
	} else {
		// Exit keeps the original header: the chain exit decodes
		// NAT64 itself and replies in the client's address form;
		// a WARP exit may carry the IPv6 form natively.
		a.sendExit(pkt)
	}
}

func (a *routeUDPAssoc) sendDirect(payload []byte, dst, reply netip.AddrPort) {
	// Known-bad direct IPv6 (no route on this network): drop fast
	// for the cache TTL instead of re-dialling per datagram; the
	// app's IPv4 path is unaffected.
	if dst.Addr().Is6() && ipv6Fails.failed(dst.Addr().String()) {
		return
	}
	key := dst.String()
	a.mu.Lock()
	sess := a.sessions[key]
	if sess == nil {
		if len(a.sessions) >= routeUDPMaxSessions {
			a.mu.Unlock()
			return
		}
		var conn net.Conn
		var err error
		if a.r.dialUDPOverride != nil {
			conn, err = a.r.dialUDPOverride(dst)
		} else {
			network := "udp4"
			if dst.Addr().Is6() {
				network = "udp6"
			}
			conn, err = net.DialUDP(network, nil,
				&net.UDPAddr{IP: dst.Addr().AsSlice(), Port: int(dst.Port())})
		}
		if err != nil {
			if dst.Addr().Is6() && ipv6Fails.mark(dst.Addr().String()) {
				log.Printf("[ipv6] direct UDP IPv6 failed dst=%s err=%v; dropping for %s",
					dst, err, ipv6FailTTL)
			}
			a.mu.Unlock()
			return
		}
		sess = &routeUDPDirect{conn: conn, dst: dst, reply: reply}
		a.sessions[key] = sess
		go a.directReader(sess)
	}
	a.mu.Unlock()
	if _, err := sess.conn.Write(payload); err != nil {
		a.mu.Lock()
		if a.sessions[key] == sess {
			delete(a.sessions, key)
		}
		a.mu.Unlock()
		sess.conn.Close()
	}
}

func (a *routeUDPAssoc) directReader(sess *routeUDPDirect) {
	defer func() {
		a.mu.Lock()
		if a.sessions[sess.dst.String()] == sess {
			delete(a.sessions, sess.dst.String())
		}
		a.mu.Unlock()
		sess.conn.Close()
	}()
	buf := make([]byte, 65535)
	for {
		sess.conn.SetReadDeadline(time.Now().Add(5 * time.Minute))
		n, err := sess.conn.Read(buf)
		if err != nil {
			return
		}
		reply := sess.reply
		if !reply.IsValid() {
			reply = sess.dst
		}
		if _, err := a.udp.WriteTo(wrapSocksUDP(reply, buf[:n]), a.client); err != nil {
			return
		}
	}
}

// sendExit forwards the original datagram (header preserved) to the
// exit relay, creating the exit association lazily. A failed
// association is retried at most once a second; packets in between
// are dropped (UDP semantics) rather than leaked direct.
func (a *routeUDPAssoc) sendExit(pkt []byte) {
	a.mu.Lock()
	exit := a.exit
	if exit != nil {
		select {
		case <-exit.done:
			a.exit = nil
			exit = nil
		default:
		}
	}
	if exit == nil {
		if time.Since(a.exitFailed) < time.Second {
			a.mu.Unlock()
			return
		}
		var err error
		exit, err = a.r.dialExitUDPAssociate()
		if err != nil {
			a.exitFailed = time.Now()
			a.mu.Unlock()
			log.Printf("[route] exit udp associate failed: %v", err)
			return
		}
		a.exit = exit
		go a.exitReader(exit)
	}
	a.mu.Unlock()
	if _, err := exit.udp.WriteTo(pkt, exit.relay); err != nil {
		exit.close()
		a.mu.Lock()
		if a.exit == exit {
			a.exit = nil
			a.exitFailed = time.Now()
		}
		a.mu.Unlock()
	}
}

func (a *routeUDPAssoc) exitReader(exit *routeExitUDP) {
	defer func() {
		exit.close()
		a.mu.Lock()
		if a.exit == exit {
			a.exit = nil
		}
		a.mu.Unlock()
	}()
	buf := make([]byte, 65535)
	for {
		n, src, err := exit.udp.ReadFrom(buf)
		if err != nil {
			return
		}
		if exit.relay != nil && src.String() != exit.relay.String() {
			continue // datagram not from the exit relay
		}
		if _, err := a.udp.WriteTo(buf[:n], a.client); err != nil {
			return
		}
	}
}
