package main

// Mozilla (Firefox VPN) exit: a fully separate DIRECT path, exactly
// like Windscribe alone — never through Aether/WARP, never chained.
// Researched from 120hdd/ovpn-pin (Relay, MIT) and measured against
// Mozilla's published server list: each exit is an HTTPS CONNECT
// proxy behind Fastly (*.m1.fastly-masque.net:2499) taking a
// short-lived signed pass as Proxy-Authorization: Bearer. The pass
// (~10 min) is renewed here from the access token via Mozilla's
// guardian; account sign-in / OAuth refresh happen in the app with
// the platform HTTPS client (Fastly answers Go's TLS client on
// api.accounts.firefox.com with an empty 406).

import (
	"bufio"
	"bytes"
	"crypto/tls"
	"crypto/x509"
	_ "embed"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// Sectigo E46 root Mozilla's Fastly proxies chain to; absent from
// older phones' stores. Public root, trusted for these exits only.
// (Same root Relay embeds; ovpn-pin is MIT licensed.)
//
//go:embed fastlyroot.pem
var mozFastlyRootPEM []byte

// Full Mozilla root bundle, embedded because Go's SystemCertPool
// is empty/unusable on some Android devices: on a Galaxy M62
// (Android 13) every Fastly exit probe failed with "x509:
// certificate signed by unknown authority" even though the same
// network worked on another phone (2026-12-30 log). Verification
// stays strict — this only supplies the roots Android failed to.
//
//go:embed mozroots.pem
var mozRootBundlePEM []byte

var (
	mozRootsOnce sync.Once
	mozRoots     *x509.CertPool
)

func mozRootPool() *x509.CertPool {
	mozRootsOnce.Do(func() {
		pool := x509.NewCertPool()
		bundleOK := pool.AppendCertsFromPEM(mozRootBundlePEM)
		fastlyOK := pool.AppendCertsFromPEM(mozFastlyRootPEM)
		sysOK := false
		if sys, err := x509.SystemCertPool(); err == nil && sys != nil {
			// Union with whatever the device offers; on the
			// failing phone this is empty, elsewhere it can
			// only add roots the platform already trusts.
			pool = sys.Clone()
			pool.AppendCertsFromPEM(mozRootBundlePEM)
			pool.AppendCertsFromPEM(mozFastlyRootPEM)
			sysOK = true
		}
		log.Printf("[mozilla] tls root pool: embedded-bundle=%v fastly-root=%v system=%v (strict verify)",
			bundleOK, fastlyOK, sysOK)
		mozRoots = pool
	})
	return mozRoots
}

type mozServer struct {
	Country string `json:"country"`
	Name    string `json:"name"`
	City    string `json:"city"`
	Host    string `json:"host"`
	Port    int    `json:"port"`
}

type mozInput struct {
	Pass        string      `json:"pass"`
	AccessToken string      `json:"access_token"`
	Country     string      `json:"country"`
	Server      string      `json:"server"`
	Servers     []mozServer `json:"servers"`
}

// mozPass is the current bearer pass; renewed in the background so a
// tunnel already up keeps working past the pass's ~10 minutes.
var mozPass atomic.Pointer[string]

func mozSetPass(p string) {
	if p == "" {
		mozPass.Store(nil)
		return
	}
	mozPass.Store(&p)
}

func mozCurrentPass() string {
	if p := mozPass.Load(); p != nil {
		return *p
	}
	return ""
}

// mozPassExpiry reads exp/nbf from the pass JWT claims, correcting
// for a skewed phone clock the way Firefox does.
func mozPassExpiry(token string, received time.Time) int64 {
	parts := strings.Split(token, ".")
	if len(parts) < 2 {
		return 0
	}
	raw, err := base64.RawURLEncoding.DecodeString(strings.TrimRight(parts[1], "="))
	if err != nil {
		return 0
	}
	var claims map[string]any
	if json.Unmarshal(raw, &claims) != nil {
		return 0
	}
	exp, _ := claims["exp"].(float64)
	start, _ := claims["nbf"].(float64)
	if start == 0 {
		start, _ = claims["iat"].(float64)
	}
	if exp == 0 || exp <= start {
		return 0
	}
	now := float64(received.Unix())
	if d := start - now; d > 60 || d < -60 {
		return int64(now + (exp - start))
	}
	return int64(exp)
}

// mozHTTPSDirect is one HTTPS request on the bare line: independent
// resolution (system resolver is dead while our TUN is up), TLS
// with SNI + full verification against system roots.
func mozHTTPSDirect(method, host, path string, headers map[string]string, timeout time.Duration) (int, []byte, error) {
	addrs, err := directResolve(host)
	if err != nil || len(addrs) == 0 {
		return 0, nil, fmt.Errorf("resolve %s: %v", host, err)
	}
	deadline := time.Now().Add(timeout)
	var lastErr error
	for _, addr := range addrs {
		raw, derr := net.DialTimeout("tcp", net.JoinHostPort(addr.String(), "443"),
			time.Until(deadline))
		if derr != nil {
			lastErr = derr
			continue
		}
		tuneTCPConn(raw)
		conn := tls.Client(raw, &tls.Config{
			ServerName: host, MinVersion: tls.VersionTLS12,
			RootCAs: mozRootPool(),
		})
		conn.SetDeadline(deadline)
		if herr := conn.Handshake(); herr != nil {
			conn.Close()
			lastErr = herr
			continue
		}
		req, _ := http.NewRequest(method, "https://"+host+path, nil)
		for k, v := range headers {
			req.Header.Set(k, v)
		}
		if werr := req.Write(conn); werr != nil {
			conn.Close()
			lastErr = werr
			continue
		}
		resp, rerr := http.ReadResponse(bufio.NewReader(conn), req)
		if rerr != nil {
			conn.Close()
			lastErr = rerr
			continue
		}
		body, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
		resp.Body.Close()
		conn.Close()
		return resp.StatusCode, body, nil
	}
	return 0, nil, lastErr
}

// mozFetchPass buys a fresh pass from Mozilla's guardian. A 403
// switches the account on once, then asks again (Relay-measured).
func mozFetchPass(access string) (string, int64, error) {
	ask := func(method, path string) (int, []byte, error) {
		return mozHTTPSDirect(method, "vpn.mozilla.org", path, map[string]string{
			"Authorization": "Bearer " + access,
			"Content-Type":  "application/json",
			"Cache-Control": "max-age=0",
			"User-Agent":    "ligvan-android",
			"Accept":        "application/json",
		}, 20*time.Second)
	}
	status, raw, err := ask("GET", "/api/v1/fpn/token")
	if err != nil {
		return "", 0, err
	}
	if status == 403 {
		_, _, _ = ask("POST", "/api/v1/fpn/activate")
		status, raw, err = ask("GET", "/api/v1/fpn/token")
		if err != nil {
			return "", 0, err
		}
	}
	if status == 429 {
		return "", 0, errors.New("موزیلا موقتاً محدودیت نرخ گذاشته (429) — کمی بعد دوباره بزن")
	}
	if status != 200 {
		return "", 0, fmt.Errorf("سرویس VPN موزیلا پاسخ %d داد — دوباره وارد شو", status)
	}
	var got struct {
		Token string `json:"token"`
	}
	_ = json.Unmarshal(raw, &got)
	if got.Token == "" {
		return "", 0, errors.New("موزیلا گذرنامه‌ای نفرستاد")
	}
	return got.Token, mozPassExpiry(got.Token, time.Now()), nil
}

// mozRenewLoop keeps the pass fresh: renew 150s before expiry.
func mozRenewLoop(access string, exp int64) {
	fails := 0
	for {
		wait := time.Until(time.Unix(exp, 0)) - 150*time.Second
		if wait < 60*time.Second {
			wait = 60 * time.Second // floor: unparseable expiry must not loop requests
		}
		if wait > 8*time.Minute {
			wait = 8 * time.Minute
		}
		time.Sleep(wait)
		pass, newExp, err := mozFetchPass(access)
		if err != nil {
			fails++
			log.Printf("[mozilla] pass renewal failed (%d/8): %v", fails, err)
			if fails >= 8 {
				log.Printf("[mozilla] pass renewal stopped; re-login may be needed")
				return
			}
			backoff := time.Duration(30<<min(fails, 4)) * time.Second
			if backoff > 8*time.Minute {
				backoff = 8 * time.Minute
			}
			time.Sleep(backoff)
			continue
		}
		fails = 0
		mozSetPass(pass)
		exp = newExp
		log.Printf("[mozilla] pass renewed")
	}
}

type mozExit struct {
	srv  mozServer
	addr netip.Addr
	// Small pre-warmed TLS pool, enabled only on the ranked best
	// exit after listen (see startMozPool). v1.83 pooled 6 conns
	// x up to 10 exits (~60 dials at listen, no retry) and pooled
	// conns EOF'd; this is 4 conns, one exit, idle-capped, with
	// fresh-dial retry when a pooled conn fails CONNECT.
	pool     chan mozPooledConn
	refill   chan struct{}
	poolOnce sync.Once
	// v2.32: per-exit CONNECT failure streak + cooldown. An exit
	// that starts answering 502 for real targets (Alireza's v2.31
	// log: ping-best Italy, real CONNECT 502 Gateway Error) is
	// demoted behind healthy exits for a minute instead of being
	// retried first on every connection.
	failStreak    atomic.Int32
	cooldownUntil atomic.Int64 // unix nano
}

// noteConnectResult records one real CONNECT outcome on this exit.
// Three failures in a row cool the exit down for 60s (handler
// ordering puts it last while any healthy exit exists); one
// success clears the streak and the cooldown at once.
func (e *mozExit) noteConnectResult(ok bool) {
	if ok {
		e.failStreak.Store(0)
		e.cooldownUntil.Store(0)
		return
	}
	if e.failStreak.Add(1) >= 3 {
		e.cooldownUntil.Store(time.Now().Add(60 * time.Second).UnixNano())
		log.Printf("[mozilla] exit %s cooled down 60s after repeated CONNECT failures", e.srv.Host)
	}
}

func (e *mozExit) cooledDown(now time.Time) bool {
	until := e.cooldownUntil.Load()
	return until > 0 && now.UnixNano() < until
}

// mozOrderedExits returns exits healthiest-first: cooled-down
// exits last, then by failure streak, stable within a tier so the
// probe ranking still decides among equals.
func mozOrderedExits(exits []*mozExit, now time.Time) []*mozExit {
	out := append([]*mozExit(nil), exits...)
	sort.SliceStable(out, func(i, j int) bool {
		ci, cj := out[i].cooledDown(now), out[j].cooledDown(now)
		if ci != cj {
			return cj
		}
		return out[i].failStreak.Load() < out[j].failStreak.Load()
	})
	return out
}

type mozPooledConn struct {
	conn  *tls.Conn
	since time.Time
}

// Shared TLS session cache: resumed handshakes save a round trip
// on every fresh exit dial (probe rtt ~650ms on Alireza's line,
// so per-connection dial+TLS+CONNECT was the browsing latency).
var mozSessionCache = tls.NewLRUClientSessionCache(64)

func (e *mozExit) dialExit(timeout time.Duration) (*tls.Conn, error) {
	port := e.srv.Port
	if port == 0 {
		port = 2499
	}
	raw, err := net.DialTimeout("tcp",
		net.JoinHostPort(e.addr.String(), strconv.Itoa(port)), timeout)
	if err != nil {
		return nil, err
	}
	tuneTCPConn(raw)
	raw.SetDeadline(time.Now().Add(timeout))
	// Fastly picks its certificate by SNI and speaks h2 unless told
	// otherwise: announce the real name, ask for HTTP/1.1, verify
	// the chain (system roots + Sectigo E46) and hostname fully.
	conn := tls.Client(raw, &tls.Config{
		ServerName: e.srv.Host, NextProtos: []string{"http/1.1"},
		MinVersion: tls.VersionTLS12, RootCAs: mozRootPool(),
		ClientSessionCache: mozSessionCache,
	})
	if err := conn.Handshake(); err != nil {
		conn.Close()
		return nil, err
	}
	conn.SetDeadline(time.Time{})
	return conn, nil
}

var errMoz407 = errors.New("407")

// mozConnectError is a non-2xx CONNECT answer from the exit, kept
// typed so failover can tell a transient gateway failure (502/503/
// 504: try the next exit / retry the wave) from Fastly's policy
// refusal (502 Destination IP Prohibited: every exit will refuse
// this destination the same way, so do not burn the whole list).
type mozConnectError struct {
	code   string
	status string
}

func (e *mozConnectError) Error() string {
	return "CONNECT refused: " + e.status
}

func mozConnectErrCode(err error) string {
	var ce *mozConnectError
	if errors.As(err, &ce) {
		return ce.code
	}
	return ""
}

func isMozGatewayError(err error) bool {
	switch mozConnectErrCode(err) {
	case "502", "503", "504":
		return !isMozProhibited(err)
	}
	return false
}

func isMozProhibited(err error) bool {
	var ce *mozConnectError
	return errors.As(err, &ce) &&
		strings.Contains(strings.ToLower(ce.status), "prohibited")
}

// connect sends HTTP CONNECT with the bearer pass and reads exactly
// the response head (a 200 to CONNECT has no body framing).
func (e *mozExit) connect(conn net.Conn, target string, timeout time.Duration) ([]byte, error) {
	conn.SetDeadline(time.Now().Add(timeout))
	req := "CONNECT " + target + " HTTP/1.1\r\n" +
		"Host: " + target + "\r\n" +
		"Proxy-Authorization: Bearer " + mozCurrentPass() + "\r\n\r\n"
	if _, err := conn.Write([]byte(req)); err != nil {
		return nil, err
	}
	var head []byte
	buf := make([]byte, 4096)
	for !bytes.Contains(head, []byte("\r\n\r\n")) {
		n, err := conn.Read(buf)
		head = append(head, buf[:n]...)
		if err != nil {
			return nil, fmt.Errorf("exit closed on CONNECT: %w", err)
		}
		if len(head) > 16384 {
			return nil, errors.New("exit answered CONNECT with nothing usable")
		}
	}
	conn.SetDeadline(time.Time{})
	end := bytes.Index(head, []byte("\r\n\r\n"))
	spare := append([]byte(nil), head[end+4:]...)
	status := string(bytes.SplitN(head[:end], []byte("\r\n"), 2)[0])
	code := ""
	if parts := strings.SplitN(status, " ", 3); len(parts) > 1 {
		code = parts[1]
	}
	if code == "407" {
		return nil, errMoz407
	}
	if !strings.HasPrefix(code, "2") {
		return nil, &mozConnectError{code: code, status: strings.TrimSpace(status)}
	}
	if code != "200" {
		log.Printf("[mozilla] CONNECT non-200 success code=%s", code)
	}
	return spare, nil
}

// startMozPool pre-warms 4 TLS conns on the best exit in the
// background (staggered, refill concurrency capped at 2) so app
// connections skip TCP+TLS setup (~2 RTT each). A pooled conn
// that fails CONNECT is discarded and retried fresh in open(),
// so a stale pooled conn can never black-hole a connection the
// way v1.83's unretried pool did.
func (e *mozExit) startMozPool() {
	e.poolOnce.Do(func() {
		e.pool = make(chan mozPooledConn, 4)
		e.refill = make(chan struct{}, 2)
		for i := 0; i < 4; i++ {
			go func(i int) {
				time.Sleep(time.Duration(i) * 300 * time.Millisecond)
				e.refillPool()
			}(i)
		}
	})
}

func (e *mozExit) refillPool() {
	if e.pool == nil {
		return
	}
	select {
	case e.refill <- struct{}{}:
	default:
		return // refill already busy; no dial storm
	}
	defer func() { <-e.refill }()
	conn, err := e.dialExit(8 * time.Second)
	if err != nil {
		return
	}
	select {
	case e.pool <- mozPooledConn{conn: conn, since: time.Now()}:
	default:
		conn.Close()
	}
}

func (e *mozExit) takePooled() *tls.Conn {
	if e.pool == nil {
		return nil
	}
	for {
		select {
		case pc := <-e.pool:
			go e.refillPool()
			if time.Since(pc.since) > 30*time.Second {
				pc.conn.Close()
				continue
			}
			return pc.conn
		default:
			return nil
		}
	}
}

func (e *mozExit) open(target string, timeout time.Duration) (net.Conn, error) {
	start := time.Now()
	left := func() time.Duration {
		r := timeout - time.Since(start)
		if r < time.Second {
			r = time.Second
		}
		return r
	}
	if pooled := e.takePooled(); pooled != nil {
		spare, err := e.connect(pooled, target, left())
		if err == nil {
			if len(spare) > 0 {
				return &wsEarlyConn{Conn: pooled, early: spare}, nil
			}
			return pooled, nil
		}
		pooled.Close()
		if errors.Is(err, errMoz407) {
			return nil, err // pass rejected; fresh dial won't help
		}
		// Stale pooled conn (v1.83 EOF): fall through to fresh.
	}
	conn, err := e.dialExit(left())
	if err != nil {
		return nil, err
	}
	spare, err := e.connect(conn, target, left())
	if err != nil {
		conn.Close()
		return nil, err
	}
	if len(spare) > 0 {
		return &wsEarlyConn{Conn: conn, early: spare}, nil
	}
	return conn, nil
}

// probe proves the exit with a real request; CONNECT 200 alone is
// not proof (same rule as Windscribe TCP).
func (e *mozExit) probe(timeout time.Duration) (string, time.Duration, error) {
	start := time.Now()
	deadline := start.Add(timeout)
	remain := func() time.Duration {
		r := time.Until(deadline)
		if r < time.Second {
			r = time.Second
		}
		return r
	}
	conn, err := e.open("1.1.1.1:443", remain())
	if err != nil {
		return "", 0, err
	}
	defer conn.Close()
	conn.SetDeadline(deadline)
	tconn := tls.Client(conn, &tls.Config{ServerName: "one.one.one.one", MinVersion: tls.VersionTLS12, RootCAs: mozRootPool()})
	if err := tconn.Handshake(); err != nil {
		return "", 0, err
	}
	req, _ := http.NewRequest("GET", "https://one.one.one.one/cdn-cgi/trace", nil)
	if err := req.Write(tconn); err != nil {
		return "", 0, err
	}
	resp, err := http.ReadResponse(bufio.NewReader(tconn), req)
	if err != nil {
		return "", 0, err
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 64<<10))
	for _, line := range strings.Split(string(body), "\n") {
		if strings.HasPrefix(line, "ip=") {
			ip := strings.TrimSpace(strings.TrimPrefix(line, "ip="))
			if ip != "" {
				return ip, time.Since(start), nil
			}
		}
	}
	return "", 0, errors.New("trace carried no exit ip")
}

// Near-first country order for auto (same lesson as Windscribe).
var mozNearOrder = []string{"DE", "NL", "GB", "FR", "CH", "AT", "BE", "SE",
	"NO", "DK", "FI", "IE", "ES", "PT", "IT", "BG", "US", "CA"}

func mozCandidates(servers []mozServer, country string, pin ...string) []mozServer {
	want := strings.ToUpper(strings.TrimSpace(country))
	var out []mozServer
	seen := map[string]bool{}
	for _, s := range servers {
		s.Country = strings.ToUpper(s.Country)
		s.Host = strings.ToLower(s.Host)
		if len(s.Country) != 2 || s.Country[0] < 'A' || s.Country[0] > 'Z' ||
			s.Country[1] < 'A' || s.Country[1] > 'Z' ||
			!validDomainName(s.Host) ||
			!strings.HasSuffix(s.Host, ".fastly-masque.net") ||
			(s.Port != 0 && s.Port != 2499) {
			continue
		}
		if seen[s.Host] {
			log.Printf("[mozilla] duplicate server %s dropped", s.Host)
			continue
		}
		if want != "" && want != "AUTO" && s.Country != want {
			continue
		}
		seen[s.Host] = true
		out = append(out, s)
	}
	if want == "" || want == "AUTO" {
		rank := func(cc string) int {
			for i, c := range mozNearOrder {
				if c == cc {
					return i
				}
			}
			return len(mozNearOrder) + 1
		}
		sort.SliceStable(out, func(i, j int) bool {
			return rank(out[i].Country) < rank(out[j].Country)
		})
		perCountry := map[string]int{}
		var capped []mozServer
		for _, srv := range out {
			if perCountry[srv.Country] >= 2 {
				continue
			}
			perCountry[srv.Country]++
			capped = append(capped, srv)
			if len(capped) >= 16 {
				break
			}
		}
		out = capped
	} else if len(out) > 12 {
		out = out[:12] // explicit country: 12 same-country candidates
	}
	if len(pin) > 0 && pin[0] != "" {
		want := strings.ToLower(strings.TrimSpace(pin[0]))
		for i, srv := range out {
			if srv.Host == want {
				out = append([]mozServer{srv}, append(out[:i], out[i+1:]...)...)
				log.Printf("[mozilla] pinned server %s first, same-country fallback after", want)
				break
			}
		}
	}
	return out
}

type mozProbeResult struct {
	exit *mozExit
	ip   string
	rtt  time.Duration
	err  error
}

func mozAnyProbeOK(results []mozProbeResult) bool {
	for _, r := range results {
		if r.err == nil && r.exit != nil {
			return true
		}
	}
	return false
}

func mozAll407(results []mozProbeResult) bool {
	if len(results) == 0 {
		return false
	}
	for _, r := range results {
		if !errors.Is(r.err, errMoz407) {
			return false
		}
	}
	return true
}

// mozProbeOneFn is the real per-candidate probe; a var so tests
// can drive mozProbeWave's early-exit without a network.
var mozProbeOneFn = func(s mozServer) mozProbeResult {
	addrs, err := directResolve(s.Host)
	if err != nil || len(addrs) == 0 {
		return mozProbeResult{err: fmt.Errorf("resolve: %v", err)}
	}
	ex := &mozExit{srv: s, addr: addrs[0]}
	ip, rtt, err := ex.probe(8 * time.Second)
	return mozProbeResult{exit: ex, ip: ip, rtt: rtt, err: err}
}

// mozProbeWave probes candidates in parallel with a real CONNECT
// + trace each, returning on first success plus a 1.5s grace for
// a faster neighbour (collecting up to 5 proven exits as
// fallbacks), all-done, or a 7s cap — never waiting out every
// hanging candidate. A pinned server's result is awaited up to
// 3s past first success so an explicit choice is not dropped
// for a merely quicker neighbour; same-country fallback after
// it stays. Late goroutines write into the buffered channel and
// are discarded; their exits are never used.
func mozProbeWave(cands []mozServer, pin string) []mozProbeResult {
	type tagged struct {
		i int
		r mozProbeResult
	}
	ch := make(chan tagged, len(cands))
	probeOne := mozProbeOneFn // captured: late goroutines never re-read the hook
	for i, s := range cands {
		go func(i int, s mozServer) {
			r := probeOne(s)
			if r.err != nil {
				log.Printf("[mozilla] probe %s country=%s failed: %v", s.Host, s.Country, r.err)
			} else {
				log.Printf("[mozilla] probe %s country=%s rtt=%dms exit=%s",
					s.Host, s.Country, r.rtt.Milliseconds(), r.ip)
			}
			ch <- tagged{i, r}
		}(i, s)
	}
	pinIdx := -1
	if pin != "" {
		for i, s := range cands {
			if strings.EqualFold(s.Host, strings.TrimSpace(pin)) {
				pinIdx = i
				break
			}
		}
	}
	results := make([]mozProbeResult, 0, len(cands))
	seen := make([]bool, len(cands))
	successes := 0
	var grace <-chan time.Time
	var pinWait <-chan time.Time
	capTimer := time.NewTimer(7 * time.Second)
	defer capTimer.Stop()
	for len(results) < len(cands) {
		select {
		case t := <-ch:
			seen[t.i] = true
			results = append(results, t.r)
			if t.r.err == nil {
				successes++
				if grace == nil {
					grace = time.After(1500 * time.Millisecond)
					if pinIdx >= 0 && !seen[pinIdx] {
						pinWait = time.After(3 * time.Second)
					}
				}
				if successes >= 5 && (pinIdx < 0 || seen[pinIdx]) {
					return results
				}
			}
		case <-grace:
			if pinIdx < 0 || seen[pinIdx] {
				return results
			}
			grace = nil // pin still out; pinWait bounds it
		case <-pinWait:
			return results
		case <-capTimer.C:
			if successes > 0 {
				return results
			}
			// No success yet: keep waiting for the rest of the
			// wave (bounded by the 8s probe timeout) so a slow
			// but alive server is not declared dead early.
			capTimer.Reset(4 * time.Second)
		}
	}
	return results
}

func runMozillaConnect(listen string) error {
	var in mozInput
	if err := readStdinJSON(&in); err != nil {
		return err
	}
	log.Printf("[mozilla] protocol=https-connect (separate direct path: no aether/warp/proton/windscribe)")
	if in.Pass == "" || in.AccessToken == "" {
		return errors.New("به موزیلا وارد نشده‌ای — از تنظیمات وارد شو")
	}
	if len(in.Servers) == 0 {
		return errors.New("لیست سرورهای موزیلا خالی است — یک بار بخش موزیلا در تنظیمات را باز کن")
	}
	mozSetPass(in.Pass)
	exp := mozPassExpiry(in.Pass, time.Now())
	if exp == 0 || time.Until(time.Unix(exp, 0)) < 60*time.Second {
		pass, newExp, err := mozFetchPass(in.AccessToken)
		if err != nil {
			return err
		}
		mozSetPass(pass)
		exp = newExp
	}
	go mozRenewLoop(in.AccessToken, exp)

	cands := mozCandidates(in.Servers, in.Country, in.Server)
	if len(cands) == 0 {
		return fmt.Errorf("موزیلا برای کشور %s سروری ندارد", strings.ToUpper(in.Country))
	}
	// Probe = real CONNECT + trace through each candidate, in
	// parallel (never the ping-only TCP number from the location
	// sheet). v2.32: first success + short grace instead of
	// waiting for every candidate — one hanging server used to
	// hold the whole connect for its full 12s probe timeout
	// (Alireza v2.31: ~9.8s connect, ~8.9s verify). If the whole
	// wave fails on gateway errors (502/503/504 — transient, his
	// second attempt on the same Italy server connected), retry
	// once inside the same connect attempt instead of dying.
	results := mozProbeWave(cands, in.Server)
	if !mozAnyProbeOK(results) && !mozAll407(results) {
		log.Printf("[mozilla] all %d probes failed (gateway/transient); retrying wave once in the same attempt", len(cands))
		time.Sleep(time.Second)
		retry := cands
		if len(retry) > 6 {
			retry = retry[:6]
		}
		results = mozProbeWave(retry, in.Server)
	}
	// v2.32 (Alireza review): an explicit country whose servers
	// all fail (his log: single Italy candidate, CONNECT 502,
	// chain died) falls through to nearby countries inside the
	// SAME attempt instead of dying. The verified exit country
	// is what the UI shows, so the widening is never hidden;
	// 407 (quota/pass) never widens — another country cannot
	// fix an exhausted account.
	if !mozAnyProbeOK(results) && !mozAll407(results) {
		chosen := strings.ToUpper(strings.TrimSpace(in.Country))
		if chosen != "" && chosen != "AUTO" {
			var widened []mozServer
			for _, srv := range mozCandidates(in.Servers, "") {
				if srv.Country != chosen {
					widened = append(widened, srv)
				}
			}
			if len(widened) > 0 {
				log.Printf("[mozilla] chosen country %s unreachable; falling through to %d nearby-country candidates in the same attempt", chosen, len(widened))
				results = mozProbeWave(widened, "")
			}
		}
	}
	var exits []*mozExit
	best := -1
	all407 := len(results) > 0
	for i, r := range results {
		if r.err != nil {
			if !errors.Is(r.err, errMoz407) {
				all407 = false
			}
			continue
		}
		all407 = false
		exits = append(exits, r.exit)
		if best < 0 || r.rtt < results[best].rtt {
			best = i
		}
	}
	if best < 0 {
		if all407 {
			return errors.New("همه سرورهای موزیلا گذرنامه را رد کردند (407) — حجم حساب را ببین یا دوباره وارد شو")
		}
		return errors.New("هیچ سرور موزیلا مستقیم جواب نداد — لاگ پروب‌ها را ببین")
	}
	// Fastest first; the rest stay as per-connection fallbacks.
	// An explicitly pinned server that proved itself stays first
	// (same-country fallback after it), per the pin contract.
	sort.SliceStable(exits, func(i, j int) bool {
		pi := in.Server != "" && strings.EqualFold(exits[i].srv.Host, strings.TrimSpace(in.Server))
		pj := in.Server != "" && strings.EqualFold(exits[j].srv.Host, strings.TrimSpace(in.Server))
		if pi != pj {
			return pi
		}
		ri, rj := time.Hour, time.Hour
		for _, r := range results {
			if r.exit == exits[i] {
				ri = r.rtt
			}
			if r.exit == exits[j] {
				rj = r.rtt
			}
		}
		return ri < rj
	})
	br := results[best]
	log.Printf("[mozilla] fastest server %s country=%s city=%s rtt=%dms exit=%s (tcp-only)",
		br.exit.srv.Host, br.exit.srv.Country, br.exit.srv.City,
		br.rtt.Milliseconds(), br.ip)

	// Warm the resolve cache for the app's verify/speed hosts and
	// prove the exact handler path (IP-literal CONNECT :80 + HTTP)
	// before listening, reordering exits so a working one is first.
	// v1.83 verify timed out at 7s while resolve alone burned
	// 8+8+6s sequentially inside the SOCKS handler.
	exits = mozWarmAndRank(exits)
	ln, err := listenLoopback(listen)
	if err != nil {
		return err
	}
	log.Printf("[mozilla] socks5 server listening on %s", listen)
	exits[0].startMozPool()
	// Speed flows compete with verify for the same exits; measure
	// only after verify has had its window.
	go func() {
		time.Sleep(25 * time.Second)
		measureSpeedViaSocks("mozilla", listen)
	}()
	srv := &mozSocksServer{exits: exits, listen: listen}
	acceptBackoff := 10 * time.Millisecond
	for {
		c, err := ln.Accept()
		if err != nil {
			log.Printf("[mozilla] accept error %v; backing off %v", err, acceptBackoff)
			time.Sleep(acceptBackoff)
			if acceptBackoff < time.Second {
				acceptBackoff *= 2
			}
			continue
		}
		acceptBackoff = 10 * time.Millisecond
		go srv.handle(c)
	}
}

// mozAggLog aggregates repeated identical failure lines: first
// occurrence logs at once, repeats are counted and summarized
// every 20 repeats or 30s, whichever first. v2.31's log drowned
// in one 502 line per app retry on non-web ports.
type mozAggLog struct {
	mu    sync.Mutex
	seen  map[string]*mozAggEntry
	nowFn func() time.Time
}

type mozAggEntry struct {
	count   int
	lastLog time.Time
}

var mozLogAgg = &mozAggLog{seen: map[string]*mozAggEntry{}, nowFn: time.Now}

// logf logs msg under key, or counts it if the same key was
// logged recently. Returns true when a line was actually printed.
func (a *mozAggLog) logf(key, format string, args ...any) bool {
	a.mu.Lock()
	e := a.seen[key]
	if e == nil {
		e = &mozAggEntry{}
		a.seen[key] = e
	}
	e.count++
	now := a.nowFn()
	print := e.count == 1 || e.count%20 == 0 ||
		now.Sub(e.lastLog) >= 30*time.Second
	repeats := e.count
	if print {
		e.lastLog = now
	}
	a.mu.Unlock()
	if !print {
		return false
	}
	msg := fmt.Sprintf(format, args...)
	if repeats > 1 {
		msg += fmt.Sprintf(" (x%d so far, repeats aggregated)", repeats)
	}
	log.Print(msg)
	return true
}

// mozProhibitedCache remembers destinations Fastly policy-refused
// (502 Destination IP Prohibited, e.g. ports 53/22/5222/5228 in
// Alireza's v2.31 log) so app retries fail fast and honestly
// instead of re-dialing every exit for the same refusal.
type mozProhibitedCache struct {
	mu    sync.Mutex
	until map[string]time.Time
}

func (c *mozProhibitedCache) mark(target string, now time.Time) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.until == nil {
		c.until = map[string]time.Time{}
	}
	for k, u := range c.until {
		if now.After(u) {
			delete(c.until, k)
		}
	}
	c.until[target] = now.Add(5 * time.Minute)
}

func (c *mozProhibitedCache) has(target string, now time.Time) bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	u, ok := c.until[target]
	return ok && now.Before(u)
}

type mozSocksServer struct {
	exits  []*mozExit
	listen string
	// openTarget overrides exit dialing in tests (fake CONNECT exit).
	openTarget func(target string) (net.Conn, error)
	prohibited mozProhibitedCache
}

// mozSocksReply writes a SOCKS5 reply: VER REP RSV ATYP(IPv4)
// BND.ADDR(4) BND.PORT(2) = 10 bytes. v1.84 wrote 9 (one zero
// short) in every reply: the client (Java verify, hev) read the
// 4-byte head then waited for 6 more bytes that never came, so it
// never sent its HTTP request while the handler waited to relay —
// CONNECT logged ok, self-check (no SOCKS client) passed, and
// verify read-timed-out every attempt. The shared socksServer and
// wsSocksServer replies are 10 bytes; this handler was the odd one.
func mozSocksReply(c net.Conn, code byte) {
	c.Write([]byte{5, code, 0, 1, 0, 0, 0, 0, 0, 0})
}

// mozDoHViaExit is one DoH A query through the exit itself:
// CONNECT 1.1.1.1:443 (IP literal, the probe-proven form) on a
// fresh dial, TLS with the resolver IP as ServerName (IP SAN, no
// SNI sent). Direct exit call, not via our own SOCKS listener —
// v1.83 recursed through the handler, where pooled conns and the
// all-exits retry loop turned it into EOF after the full budget.
func mozDoHViaExit(ex *mozExit, resolver, name string, timeout time.Duration) ([]netip.Addr, error) {
	raw, err := ex.open(net.JoinHostPort(resolver, "443"), timeout)
	if err != nil {
		return nil, err
	}
	defer raw.Close()
	raw.SetDeadline(time.Now().Add(timeout))
	tconn := tls.Client(raw, &tls.Config{ServerName: resolver, MinVersion: tls.VersionTLS12, RootCAs: mozRootPool()})
	if err := tconn.Handshake(); err != nil {
		return nil, fmt.Errorf("doh tls %s: %w", resolver, err)
	}
	path := "/dns-query?name=" + url.QueryEscape(name) + "&type=A"
	req, _ := http.NewRequest("GET", "https://"+resolver+path, nil)
	req.Header.Set("Accept", "application/dns-json")
	if err := req.Write(tconn); err != nil {
		return nil, err
	}
	resp, err := http.ReadResponse(bufio.NewReader(tconn), req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	var out struct {
		Status int `json:"Status"`
		Answer []struct {
			Type int    `json:"type"`
			Data string `json:"data"`
		} `json:"Answer"`
	}
	if err := json.NewDecoder(io.LimitReader(resp.Body, 1<<20)).Decode(&out); err != nil {
		return nil, err
	}
	if out.Status != 0 {
		return nil, fmt.Errorf("doh status %d for %s", out.Status, name)
	}
	var addrs []netip.Addr
	seen := map[netip.Addr]bool{}
	for _, a := range out.Answer {
		if a.Type != 1 {
			continue
		}
		ip, err := netip.ParseAddr(a.Data)
		if err != nil || !wsPublicIP(ip.Unmap()) || seen[ip.Unmap()] {
			continue
		}
		seen[ip.Unmap()] = true
		addrs = append(addrs, ip.Unmap())
	}
	if len(addrs) == 0 {
		return nil, fmt.Errorf("doh returned no public address for %s", name)
	}
	return addrs, nil
}

type mozResolveCall struct {
	done  chan struct{}
	addrs []netip.Addr
	err   error
}

var (
	mozResolveMu       sync.Mutex
	mozResolveInFlight = map[string]*mozResolveCall{}
)

// mozResolve turns a hostname into public IPv4 addresses for the
// CONNECT authority. The Fastly exit does NOT resolve names itself
// (v1.82: IP-literal CONNECT worked, hostname CONNECT timed out),
// so resolve client-side like Relay/Firefox. Bounded and raced:
// DoH through the best exit gets a 1.5s head start (names stay off
// the direct line when it works), then independent direct
// resolution races it; first success wins, 6s hard budget.
// v1.83 ran 8s+8s DoH-via-exit then 6s direct SEQUENTIALLY inside
// the handler — resolve logs landed ~22s after listen, long past
// the app's 7s verify timeout, so every verify died waiting.
// Concurrent resolves of one name share a single flight (the 4
// speed flows + verify used to stampede the exits).
func mozResolve(name string, exits []*mozExit) ([]netip.Addr, error) {
	name = strings.TrimSuffix(strings.ToLower(strings.TrimSpace(name)), ".")
	dnsCacheMu.Lock()
	if e, ok := dnsCache[name]; ok && time.Now().Before(e.until) {
		dnsCacheMu.Unlock()
		return e.addrs, nil
	}
	dnsCacheMu.Unlock()

	mozResolveMu.Lock()
	if call, ok := mozResolveInFlight[name]; ok {
		mozResolveMu.Unlock()
		<-call.done
		return call.addrs, call.err
	}
	call := &mozResolveCall{done: make(chan struct{})}
	mozResolveInFlight[name] = call
	mozResolveMu.Unlock()

	call.addrs, call.err = mozResolveRaced(name, exits)
	mozResolveMu.Lock()
	delete(mozResolveInFlight, name)
	mozResolveMu.Unlock()
	close(call.done)
	return call.addrs, call.err
}

func mozResolveRaced(name string, exits []*mozExit) ([]netip.Addr, error) {
	// v2.32: DoH through the exit gets a real head start. The old
	// 1.5s delay let direct resolution win whenever the exit RTT
	// was slow (Alireza v2.31: 2237ms), leaking the name to the
	// direct resolver and risking filtered/inconsistent answers.
	// Now two DoH resolvers race through the exits in parallel,
	// and direct fallback starts only when both DoH paths failed
	// or after 3.5s — and says so in the log when it happens.
	type res struct {
		addrs []netip.Addr
		how   string
		err   error
	}
	ch := make(chan res, 3)
	dohDone := make(chan struct{})
	var dohOnce sync.Once
	var dohFails atomic.Int32
	const dohPaths = 2
	dohFailed := func() {
		if dohFails.Add(1) >= dohPaths {
			dohOnce.Do(func() { close(dohDone) })
		}
	}
	if len(exits) > 0 {
		go func() {
			a, e := mozDoHViaExit(exits[0], "1.1.1.1", name, 5*time.Second)
			if e != nil {
				dohFailed()
			}
			ch <- res{a, "doh via exit", e}
		}()
		second := exits[0]
		if len(exits) > 1 {
			second = exits[1]
		}
		go func() {
			a, e := mozDoHViaExit(second, "8.8.8.8", name, 5*time.Second)
			if e != nil {
				dohFailed()
			}
			ch <- res{a, "doh via exit (8.8.8.8)", e}
		}()
	} else {
		close(dohDone)
	}
	go func() {
		select {
		case <-dohDone:
		case <-time.After(3500 * time.Millisecond):
		}
		a, e := directResolve(name)
		ch <- res{a, "direct fallback (name visible to direct resolver; DoH via exit failed or slow)", e}
	}()
	deadline := time.NewTimer(7 * time.Second)
	defer deadline.Stop()
	var lastErr error
	for i := 0; i < 3; i++ {
		select {
		case r := <-ch:
			if r.err == nil && len(r.addrs) > 0 {
				log.Printf("[mozilla] resolve %s -> %v (%s)", name, r.addrs, r.how)
				cacheDNS(name, r.addrs)
				return r.addrs, nil
			}
			lastErr = r.err
		case <-deadline.C:
			return nil, fmt.Errorf("resolve %s: timed out after 7s (last: %v)", name, lastErr)
		}
	}
	return nil, fmt.Errorf("resolve %s: %v", name, lastErr)
}

// mozWarmAndRank resolves the app's verify/speed hosts into cache
// and proves IP-literal CONNECT :80 + real HTTP through each of
// the fastest exits, putting a proven one first. Bounded (~15s
// worst case, typically one RTT); failure only logs — the app's
// own verify remains the gate for "connected".
func mozWarmAndRank(exits []*mozExit) []*mozExit {
	hosts := []string{"www.cloudflare.com", "api.ipify.org", "speed.cloudflare.com"}
	var wg sync.WaitGroup
	for _, h := range hosts {
		wg.Add(1)
		go func(h string) {
			defer wg.Done()
			_, _ = mozResolve(h, exits)
		}(h)
	}
	wg.Wait()
	addrs, err := mozResolve("www.cloudflare.com", exits)
	if err != nil || len(addrs) == 0 {
		log.Printf("[mozilla] warm resolve failed: %v", err)
		return exits
	}
	target := net.JoinHostPort(addrs[0].String(), "80")
	// v2.32: self-check the fastest 3 exits IN PARALLEL (was
	// sequential up to 5 x 6s — a dead first exit burned the
	// whole verify window before a working one was tried).
	// Fastest proven exit goes first; the rest keep probe order.
	n := len(exits)
	if n > 3 {
		n = 3
	}
	type check struct {
		ex  *mozExit
		dur time.Duration
		err error
	}
	ch := make(chan check, n)
	for _, ex := range exits[:n] {
		go func(ex *mozExit) {
			start := time.Now()
			conn, err := ex.open(target, 5*time.Second)
			if err == nil {
				conn.SetDeadline(time.Now().Add(5 * time.Second))
				_, err = io.WriteString(conn, "GET /cdn-cgi/trace HTTP/1.0\r\nHost: www.cloudflare.com\r\nConnection: close\r\n\r\n")
				var body []byte
				if err == nil {
					body, err = io.ReadAll(io.LimitReader(conn, 64<<10))
				}
				conn.Close()
				if err == nil && !bytes.Contains(body, []byte("ip=")) {
					err = errors.New("trace carried no ip")
				}
			}
			ch <- check{ex, time.Since(start), err}
		}(ex)
	}
	var proven *mozExit
	var provenDur time.Duration
	for i := 0; i < n; i++ {
		c := <-ch
		if c.err != nil {
			log.Printf("[mozilla] self-check %s via %s failed: %v", target, c.ex.srv.Host, c.err)
			c.ex.noteConnectResult(false)
			continue
		}
		log.Printf("[mozilla] self-check %s via %s ok %dms", target, c.ex.srv.Host, c.dur.Milliseconds())
		c.ex.noteConnectResult(true)
		if proven == nil || c.dur < provenDur {
			proven, provenDur = c.ex, c.dur
		}
	}
	if proven == nil || proven == exits[0] {
		return exits
	}
	reordered := []*mozExit{proven}
	for _, other := range exits {
		if other != proven {
			reordered = append(reordered, other)
		}
	}
	return reordered
}

// mozConnectTargets expands a SOCKS destination into CONNECT
// authorities: IP literals pass through; hostnames become one
// IP:port per resolved address (capped), never the name itself.
func mozConnectTargets(host string, port uint16, resolve func(string) ([]netip.Addr, error)) ([]string, error) {
	if ip, err := netip.ParseAddr(strings.Trim(host, "[]")); err == nil {
		return []string{net.JoinHostPort(ip.String(), strconv.Itoa(int(port)))}, nil
	}
	addrs, err := resolve(host)
	if err != nil {
		return nil, err
	}
	if len(addrs) > 3 {
		addrs = addrs[:3]
	}
	targets := make([]string, 0, len(addrs))
	for _, a := range addrs {
		targets = append(targets, net.JoinHostPort(a.String(), strconv.Itoa(int(port))))
	}
	if len(targets) == 0 {
		return nil, fmt.Errorf("resolve %s: no addresses", host)
	}
	return targets, nil
}

func (s *mozSocksServer) handle(c net.Conn) {
	defer c.Close()
	if err := socksHandshake(c); err != nil {
		return
	}
	cmd, host, port, err := readSocksRequest(c)
	if err != nil {
		return
	}
	if ip, err := netip.ParseAddr(host); err == nil && ip.Is6() {
		host = "[" + host + "]"
	}
	if cmd != 1 {
		// HTTPS CONNECT carries TCP only; refuse honestly.
		mozSocksReply(c, 7)
		return
	}
	if ip, err := netip.ParseAddr(strings.Trim(host, "[]")); err == nil {
		if ip.Is6() && !ip.Is4In6() || reservedDestIP(ip) {
			mozSocksReply(c, 4)
			return
		}
	} else if !validDomainName(host) {
		mozSocksReply(c, 4)
		return
	}
	// CONNECT authority must be an IP literal (see mozResolve):
	// resolve hostnames client-side, through the exit itself.
	targets, rerr := mozConnectTargets(host, port, func(name string) ([]netip.Addr, error) {
		return mozResolve(name, s.exits)
	})
	if rerr != nil {
		log.Printf("[mozilla] connect %s:%d failed: %v", host, port, rerr)
		mozSocksReply(c, 4)
		return
	}
	// Bounded: healthiest 5 exits, 12s total. v1.83 tried every
	// exit at 8s each per target — a dead first exit burned the
	// whole client budget before a working one was reached.
	// v2.32: exits are health-ordered (an exit answering 502 for
	// real targets is demoted/cooled down, next exit tried in
	// the same connection), Fastly policy refusals
	// (Destination IP Prohibited — non-web ports) are cached so
	// retries fail fast without re-dialing every exit, and
	// repeated failure lines are aggregated, not spammed.
	var remote net.Conn
	var lastErr error
	openStart := time.Now()
	openDeadline := openStart.Add(12 * time.Second)
	ordered := mozOrderedExits(s.exits, openStart)
targets:
	for _, target := range targets {
		if s.prohibited.has(target, time.Now()) {
			mozLogAgg.logf("prohibited:"+target,
				"[mozilla] connect %s:%d refused fast: %s is policy-prohibited by the exit (cached, web ports only)",
				host, port, target)
			lastErr = &mozConnectError{code: "502", status: "502 Destination IP Prohibited (cached)"}
			continue
		}
		if s.openTarget != nil {
			remote, lastErr = s.openTarget(target)
			if remote != nil {
				break
			}
			continue
		}
		for i, ex := range ordered {
			if i >= 5 || time.Until(openDeadline) < time.Second {
				break
			}
			remote, lastErr = ex.open(target, min(4*time.Second, time.Until(openDeadline)))
			if lastErr == nil {
				ex.noteConnectResult(true)
				log.Printf("[mozilla] connect %s:%d via %s ok %dms",
					host, port, ex.srv.Host, time.Since(openStart).Milliseconds())
				break targets
			}
			if !errors.Is(lastErr, errMoz407) && !isMozProhibited(lastErr) {
				ex.noteConnectResult(false)
			}
			if isMozProhibited(lastErr) {
				// Policy refusal: every exit refuses this
				// destination the same way. Cache it and stop
				// burning exits; the app gets an honest fast
				// refusal instead of 5 dials + a log storm.
				s.prohibited.mark(target, time.Now())
				mozLogAgg.logf("prohibited:"+target,
					"[mozilla] connect %s:%d via %s policy-prohibited (%v); cached 5m, not trying other exits",
					host, port, ex.srv.Host, lastErr)
				continue targets
			}
			mozLogAgg.logf(fmt.Sprintf("connect-fail:%s:%d:%s", host, port, mozConnectErrCode(lastErr)),
				"[mozilla] connect %s:%d via %s failed: %v (trying next exit)",
				host, port, ex.srv.Host, lastErr)
		}
	}
	if remote == nil {
		mozLogAgg.logf(fmt.Sprintf("connect-dead:%s:%d", host, port),
			"[mozilla] connect %s:%d (%v) failed: %v", host, port, targets, lastErr)
		mozSocksReply(c, 5)
		return
	}
	defer remote.Close()
	mozSocksReply(c, 0)
	// v2.24: was 10m absolute — long uploads/downloads died mid-flow.
	idle := time.Now().Add(2 * time.Hour)
	c.SetDeadline(idle)
	remote.SetDeadline(idle)
	tuneTCPConn(c)
	done := make(chan struct{}, 2)
	go func() { copyRelay(remote, c); done <- struct{}{} }()
	go func() { copyRelay(c, remote); done <- struct{}{} }()
	<-done
	<-done
}
