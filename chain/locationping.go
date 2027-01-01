package main

import (
	"bufio"
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/netip"
	"os"
	"os/signal"
	"sort"
	"strings"
	"sync"
	"syscall"
	"time"
)

// location-ping (v2.00, Alireza; reworked for v2.21): honest ping
// WITHOUT connecting first, Relay-style. Each server is really
// measured on the same endpoint/method the real connect uses:
//   - proton: real WireGuard handshake RTT to several servers per
//     country, through the bootstrap standalone WARP SOCKS (the
//     exact path Proton traffic takes) or direct, in parallel
//     (connect already probes 12 candidates in parallel).
//   - windscribe: real WireGuard UDP handshake direct to WG hosts
//     (mob-v2 cache), strictly SERIAL. Parallel handshakes with
//     the one registered keypair steal each other's server peer
//     endpoint (WireGuard roaming; v1.49 evidence, wgProbeMu), and
//     distinct ephemeral keys cannot help: the registration
//     (preshared key + hashed-CIDR address) is bound to the one
//     registered public key, so a server silently drops handshakes
//     from an unregistered key. Registering throwaway keys would
//     need the session, an API init per key, and could replace the
//     real registration. Instead: round-robin by host rank (every
//     country's best host first, then second hosts), so country
//     results land fast and per-server results follow.
//   - mozilla / generic targets: real TCP connect RTT direct to
//     the exit host:port (2499), resolved independently
//     (directResolve) so a fake-DNS TUN cannot lie, in parallel.
//     Every target sent is probed: send one target per server for
//     per-server results.
//   - warp: real /cdn-cgi/trace fetch through the standalone WARP
//     SOCKS upstream, a few samples in parallel, median reported.
//
// Results stream as [location-ping] JSON lines as they finish.
// Protocol (backward compatible): the legacy fields key/ms/ok/
// method/path keep their meaning; key is always the group (country)
// key, so a legacy reader that only stores key->ms ends with the
// country aggregate, which is emitted after each round of that
// country's servers. New fields distinguish the lines:
// scope="server" (one per probed server) vs scope="country"
// (aggregate: best answering server), plus provider, country,
// server, city, host, endpoint, error (short code, empty on
// success), timeout_ms, attempts, servers, servers_ok.
// A target that does not answer reports ok=false and ms=-1, never
// 0/null/a fake or out-of-range ms: sanitizePingResult enforces
// 0 <= ms <= timeout_ms for ok=true and ms=-1 otherwise.
//
// Cancellation: SIGINT/SIGTERM (Process.destroy), an overall
// deadline (deadline_ms input, default 45s), or a cancel_file
// input path that the app creates to cancel (the app's
// HelperProcess.run exposes no Process handle, so a file is the
// cancellable interface that needs no Java plumbing change).
// Cancelled/deadline servers still emit a line with
// error="cancelled"/"deadline" so the app can tell "not measured"
// apart from "measured, no answer".

type pingTarget struct {
	Key     string `json:"key"`
	Country string `json:"country,omitempty"`
	Server  string `json:"server,omitempty"`
	City    string `json:"city,omitempty"`
	Host    string `json:"host"`
	Port    int    `json:"port"`
}

type pingInput struct {
	Provider          string       `json:"provider"`
	Countries         []string     `json:"countries"`
	Targets           []pingTarget `json:"targets"`
	CacheFile         string       `json:"cache_file"`
	WGPrivateKey      string       `json:"wg_private_key"`
	TimeoutMs         int64        `json:"timeout_ms,omitempty"`
	DeadlineMs        int64        `json:"deadline_ms,omitempty"`
	MaxParallel       int          `json:"max_parallel,omitempty"`
	ServersPerCountry int          `json:"servers_per_country,omitempty"`
	Samples           int          `json:"samples,omitempty"`
	CancelFile        string       `json:"cancel_file,omitempty"`
}

type pingResult struct {
	Key       string `json:"key"`
	Ms        int64  `json:"ms"`
	OK        bool   `json:"ok"`
	Method    string `json:"method,omitempty"`
	Path      string `json:"path,omitempty"`
	Provider  string `json:"provider,omitempty"`
	Country   string `json:"country,omitempty"`
	Server    string `json:"server,omitempty"`
	City      string `json:"city,omitempty"`
	Host      string `json:"host,omitempty"`
	Endpoint  string `json:"endpoint,omitempty"`
	Scope     string `json:"scope,omitempty"` // "server" | "country"
	Error     string `json:"error,omitempty"` // short code, "" on success
	TimeoutMs int64  `json:"timeout_ms,omitempty"`
	Attempts  int    `json:"attempts,omitempty"`
	Servers   int    `json:"servers,omitempty"`    // country scope: servers probed so far
	ServersOK int    `json:"servers_ok,omitempty"` // country scope: servers that answered
}

// sanitizePingResult is the single gate every emitted line passes:
// no null/negative/huge ms can reach the app. ok=true requires
// 0 <= ms <= timeout_ms (and an absolute 60s cap when no timeout
// was recorded); anything else becomes an honest no-answer.
func sanitizePingResult(r pingResult) pingResult {
	if r.OK {
		limit := r.TimeoutMs
		if limit <= 0 || limit > 60000 {
			limit = 60000
		}
		if r.Ms < 0 || r.Ms > limit {
			r.OK = false
			if r.Error == "" {
				r.Error = "invalid-ms"
			}
		} else {
			r.Error = ""
		}
	}
	if !r.OK {
		r.Ms = -1
		if r.Error == "" {
			r.Error = "no-answer"
		}
	}
	return r
}

// msFromDuration converts a measured duration to a reportable ms,
// rejecting negative or over-timeout values (a handshake noticed
// after its deadline is a no-answer, not a huge ping).
func msFromDuration(d, timeout time.Duration) (int64, bool) {
	if d < 0 || (timeout > 0 && d > timeout) {
		return -1, false
	}
	return d.Milliseconds(), true
}

var (
	pingEmitMu sync.Mutex
	pingOut    io.Writer = os.Stdout
)

func emitPing(r pingResult) {
	r = sanitizePingResult(r)
	data, err := json.Marshal(r)
	if err != nil {
		return
	}
	pingEmitMu.Lock()
	fmt.Fprintf(pingOut, "[location-ping] %s\n", data)
	pingEmitMu.Unlock()
}

// ---- options / cancellation ----

type pingOptions struct {
	timeout           time.Duration
	deadline          time.Duration
	maxParallel       int
	serversPerCountry int // 0 = provider default (generic: all targets)
	samples           int
}

func clampInt64(v, lo, hi int64) int64 {
	if v < lo {
		return lo
	}
	if v > hi {
		return hi
	}
	return v
}

func resolvePingOptions(in pingInput) pingOptions {
	o := pingOptions{
		deadline:    45 * time.Second,
		maxParallel: 16,
		samples:     3,
	}
	switch in.Provider {
	case "proton":
		o.timeout = 4 * time.Second
		o.maxParallel = 12 // same parallelism as connect candidate probing
		o.serversPerCountry = 3
	case "windscribe":
		o.timeout = 1500 * time.Millisecond
		o.maxParallel = 1 // shared registered key: serial, see header
		o.serversPerCountry = 2
	case "warp":
		o.timeout = 4 * time.Second
	default: // mozilla / generic TCP targets
		o.timeout = 2500 * time.Millisecond
	}
	if in.TimeoutMs > 0 {
		o.timeout = time.Duration(clampInt64(in.TimeoutMs, 200, 10000)) * time.Millisecond
	}
	if in.DeadlineMs > 0 {
		o.deadline = time.Duration(clampInt64(in.DeadlineMs, 1000, 120000)) * time.Millisecond
	}
	if in.MaxParallel > 0 && in.Provider != "windscribe" {
		o.maxParallel = int(clampInt64(int64(in.MaxParallel), 1, 32))
	}
	if in.ServersPerCountry > 0 {
		o.serversPerCountry = int(clampInt64(int64(in.ServersPerCountry), 1, 5))
	}
	if in.Samples > 0 {
		o.samples = int(clampInt64(int64(in.Samples), 1, 5))
	}
	return o
}

// pingContext builds the root context: overall deadline, SIGINT/
// SIGTERM, and the optional cancel file (polled; the app deletes
// it before starting and creates it to cancel).
func pingContext(in pingInput, deadline time.Duration) (context.Context, context.CancelFunc) {
	ctx, cancel := context.WithTimeout(context.Background(), deadline)
	ctx, stopSignals := signal.NotifyContext(ctx, os.Interrupt, syscall.SIGTERM)
	done := make(chan struct{})
	if in.CancelFile != "" {
		go func() {
			t := time.NewTicker(100 * time.Millisecond)
			defer t.Stop()
			for {
				select {
				case <-done:
					return
				case <-t.C:
					if _, err := os.Stat(in.CancelFile); err == nil {
						log.Printf("[test] location-ping cancelled via cancel file")
						cancel()
						return
					}
				}
			}
		}()
	}
	return ctx, func() {
		close(done)
		stopSignals()
		cancel()
	}
}

// pingErrCode classifies a probe failure into a short stable code.
// Root-context cancellation/deadline outranks the probe's own error
// so the app can tell "not measured" from "no answer".
func pingErrCode(root context.Context, err error) string {
	if root != nil {
		if errors.Is(root.Err(), context.DeadlineExceeded) {
			return "deadline"
		}
		if root.Err() != nil {
			return "cancelled"
		}
	}
	if err == nil {
		return ""
	}
	var pe *pingProbeError
	if errors.As(err, &pe) {
		return pe.code
	}
	if errors.Is(err, context.DeadlineExceeded) {
		return "timeout"
	}
	if errors.Is(err, context.Canceled) {
		return "cancelled"
	}
	var ne net.Error
	if errors.As(err, &ne) && ne.Timeout() {
		return "timeout"
	}
	msg := err.Error()
	switch {
	case strings.Contains(msg, "connection refused"):
		return "refused"
	case strings.Contains(msg, "handshake timeout"):
		return "handshake-timeout"
	case strings.Contains(msg, "resolve"):
		return "dns"
	default:
		return "no-answer"
	}
}

type pingProbeError struct {
	code string
	err  error
}

func (e *pingProbeError) Error() string {
	if e.err != nil {
		return e.code + ": " + e.err.Error()
	}
	return e.code
}
func (e *pingProbeError) Unwrap() error { return e.err }

// ---- generic job runner (per-server + country aggregate) ----

type pingJob struct {
	group string // aggregate key (country)
	round int    // aggregate is emitted when a round of the group completes
	base  pingResult
	probe func(ctx context.Context) (ms int64, attempts int, err error)
}

// aggregatePing folds server results (so far) into the country line:
// best answering server wins; no answer stays ms=-1 with the most
// specific error available.
func aggregatePing(group string, servers []pingResult) pingResult {
	agg := pingResult{Key: group, Scope: "country", Servers: len(servers)}
	if len(servers) > 0 {
		agg.Provider = servers[0].Provider
		agg.Country = servers[0].Country
		agg.Method = servers[0].Method
		agg.Path = servers[0].Path
		agg.TimeoutMs = servers[0].TimeoutMs
	}
	best := -1
	for i, s := range servers {
		if s.OK {
			agg.ServersOK++
			if best < 0 || s.Ms < servers[best].Ms {
				best = i
			}
		}
	}
	if best >= 0 {
		w := servers[best]
		agg.Ms, agg.OK = w.Ms, true
		agg.Server, agg.City, agg.Host, agg.Endpoint = w.Server, w.City, w.Host, w.Endpoint
		return sanitizePingResult(agg)
	}
	agg.Ms, agg.OK = -1, false
	// One shared error (e.g. all cancelled) is reported as-is;
	// mixed failures are a plain no-answer.
	code := ""
	for _, s := range servers {
		if code == "" {
			code = s.Error
		} else if code != s.Error {
			code = "no-answer"
			break
		}
	}
	if code == "" {
		code = "no-server"
	}
	agg.Error = code
	return sanitizePingResult(agg)
}

// runPingJobs probes jobs with bounded parallelism, streaming a
// server line per job and a country aggregate as each round of a
// group completes. Jobs that never start (cancel/deadline) still
// emit, marked cancelled/deadline. It always returns after every
// job has emitted; probes receive a per-job timeout context.
func runPingJobs(ctx context.Context, jobs []pingJob, parallel int, timeout time.Duration) {
	if parallel < 1 {
		parallel = 1
	}
	type groupState struct {
		results []pingResult
		pending map[int]int // round -> jobs not yet finished
	}
	groups := map[string]*groupState{}
	for _, j := range jobs {
		g := groups[j.group]
		if g == nil {
			g = &groupState{pending: map[int]int{}}
			groups[j.group] = g
		}
		g.pending[j.round]++
	}
	var mu sync.Mutex
	finish := func(j pingJob, r pingResult) {
		emitPing(r)
		mu.Lock()
		g := groups[j.group]
		g.results = append(g.results, r)
		g.pending[j.round]--
		roundDone := g.pending[j.round] == 0
		var agg *pingResult
		if roundDone {
			a := aggregatePing(j.group, append([]pingResult(nil), g.results...))
			agg = &a
		}
		mu.Unlock()
		if agg != nil {
			emitPing(*agg)
		}
	}

	sem := make(chan struct{}, parallel)
	var wg sync.WaitGroup
	for _, j := range jobs {
		wg.Add(1)
		go func(j pingJob) {
			defer wg.Done()
			r := j.base
			r.Key = j.group
			r.Scope = "server"
			r.TimeoutMs = timeout.Milliseconds()
			// Bounded parallelism, but a queued job must not wait
			// past cancellation just to report itself cancelled.
			select {
			case sem <- struct{}{}:
				defer func() { <-sem }()
			case <-ctx.Done():
				r.OK, r.Ms, r.Error = false, -1, pingErrCode(ctx, ctx.Err())
				finish(j, r)
				return
			}
			if ctx.Err() != nil {
				r.OK, r.Ms, r.Error = false, -1, pingErrCode(ctx, ctx.Err())
				finish(j, r)
				return
			}
			pctx, cancel := context.WithTimeout(ctx, timeout)
			ms, attempts, err := func() (ms int64, attempts int, err error) {
				defer func() {
					if rec := recover(); rec != nil {
						ms, err = -1, &pingProbeError{code: "panic", err: fmt.Errorf("%v", rec)}
					}
				}()
				return j.probe(pctx)
			}()
			cancel()
			r.Attempts = attempts
			if err == nil && ms >= 0 && ms <= timeout.Milliseconds() {
				r.OK, r.Ms = true, ms
			} else {
				r.OK, r.Ms = false, -1
				if err == nil {
					err = &pingProbeError{code: "invalid-ms"}
				}
				r.Error = pingErrCode(ctx, err)
			}
			finish(j, r)
		}(j)
	}
	wg.Wait()
}

// emitNoServerCountry reports a requested country with no probed
// server at all (honest no-answer, never a missing key).
func emitNoServerCountry(provider, country, method, path string, timeout time.Duration) {
	emitPing(pingResult{
		Key: country, Ms: -1, OK: false, Method: method, Path: path,
		Provider: provider, Country: country, Scope: "country",
		Error: "no-server", TimeoutMs: timeout.Milliseconds(),
	})
}

func dedupeCountries(in []string) []string {
	seen := map[string]bool{}
	var out []string
	for _, cc := range in {
		cc = strings.ToUpper(strings.TrimSpace(cc))
		if cc == "" || seen[cc] {
			continue
		}
		seen[cc] = true
		out = append(out, cc)
	}
	return out
}

// ---- entry point ----

func runLocationPing(upstream, stateDir string, dev deviceContext) error {
	raw, err := io.ReadAll(os.Stdin)
	if err != nil {
		return err
	}
	var in pingInput
	if err := json.Unmarshal(raw, &in); err != nil {
		return fmt.Errorf("location-ping input: %v", err)
	}
	in.Provider = strings.ToLower(strings.TrimSpace(in.Provider))
	opts := resolvePingOptions(in)
	ctx, cancel := pingContext(in, opts.deadline)
	defer cancel()

	var runErr error
	switch {
	case in.Provider == "proton":
		runErr = protonLocationPing(ctx, upstream, stateDir, dev, in, opts)
	case in.Provider == "windscribe" && in.CacheFile != "":
		runErr = windscribeLocationPing(ctx, in, opts)
	case in.Provider == "warp":
		runErr = warpLocationPing(ctx, upstream, in, opts)
	default:
		runErr = targetsLocationPing(ctx, in, opts)
	}
	if ctx.Err() != nil {
		// Graceful cancellation: aggregates already emitted with
		// error=cancelled/deadline; exit 0 so the app keeps the
		// partial, honestly-labelled results.
		log.Printf("[test] location-ping stopped: %v", ctx.Err())
		return nil
	}
	return runErr
}

// ---- generic / Mozilla TCP targets ----

// tcpPingMs measures TCP connect RTT (kept for existing callers/tests).
func tcpPingMs(host string, port int, timeout time.Duration) (int64, bool) {
	ms, _, err := tcpPingCtx(context.Background(), host, port, timeout)
	return ms, err == nil
}

// tcpPingCtx races two connects (two IPs, or two to the same IP so
// one lost SYN does not inflate the result) and reports the first
// success; total time is bounded by timeout, DNS excluded from ms
// but bounded by ctx. Quick failures fall through to further IPs.
func tcpPingCtx(ctx context.Context, host string, port int, timeout time.Duration) (int64, int, error) {
	host = strings.TrimSpace(host)
	if host == "" || port < 1 || port > 65535 {
		return -1, 0, &pingProbeError{code: "invalid-target"}
	}
	var ips []netip.Addr
	if ip, err := netip.ParseAddr(host); err == nil {
		ips = []netip.Addr{ip.Unmap()}
	} else {
		type res struct {
			ips []netip.Addr
			err error
		}
		ch := make(chan res, 1)
		go func() {
			a, e := directResolve(host)
			ch <- res{a, e}
		}()
		select {
		case <-ctx.Done():
			return -1, 0, ctx.Err()
		case r := <-ch:
			if r.err != nil || len(r.ips) == 0 {
				return -1, 0, &pingProbeError{code: "dns", err: r.err}
			}
			ips = r.ips
		}
	}
	var v4 []netip.Addr
	for _, ip := range ips {
		if ip.Is4() {
			v4 = append(v4, ip)
		}
	}
	if len(v4) == 0 {
		return -1, 0, &pingProbeError{code: "dns", err: errors.New("no IPv4 address")}
	}
	if len(v4) > 4 {
		v4 = v4[:4]
	}

	deadline := time.Now().Add(timeout)
	attempts := 0
	var lastErr error
	for i := 0; i < len(v4); {
		// One race round: up to two endpoints (duplicate the sole
		// IP so a lost first SYN is not the reported ping).
		round := []netip.Addr{v4[i]}
		if i+1 < len(v4) {
			round = append(round, v4[i+1])
			i += 2
		} else {
			round = append(round, v4[i])
			i++
		}
		remaining := time.Until(deadline)
		if remaining <= 0 {
			break
		}
		rctx, cancel := context.WithTimeout(ctx, remaining)
		type dialRes struct {
			ms  int64
			err error
		}
		ch := make(chan dialRes, len(round))
		for _, ip := range round {
			attempts++
			go func(ip netip.Addr) {
				var d net.Dialer
				start := time.Now()
				conn, err := d.DialContext(rctx, "tcp",
					net.JoinHostPort(ip.String(), fmt.Sprint(port)))
				if err != nil {
					ch <- dialRes{-1, err}
					return
				}
				ms, ok := msFromDuration(time.Since(start), timeout)
				conn.Close()
				if !ok {
					ch <- dialRes{-1, &pingProbeError{code: "invalid-ms"}}
					return
				}
				ch <- dialRes{ms, nil}
			}(ip)
		}
		failed := 0
		for failed < len(round) {
			r := <-ch
			if r.err == nil {
				cancel()
				return r.ms, attempts, nil
			}
			lastErr = r.err
			failed++
			if ctx.Err() != nil {
				cancel()
				return -1, attempts, ctx.Err()
			}
		}
		cancel()
		// Quick failure (refused/unreachable): try the next IPs
		// while budget remains. A round that burned the whole
		// budget ends via the remaining check above.
	}
	if lastErr == nil {
		lastErr = &pingProbeError{code: "timeout"}
	}
	return -1, attempts, lastErr
}

func targetsLocationPing(ctx context.Context, in pingInput, opts pingOptions) error {
	provider := in.Provider
	if provider == "" {
		provider = "tcp"
	}
	seen := map[string]bool{}
	perCountry := map[string]int{}
	var jobs []pingJob
	for _, t := range in.Targets {
		country := strings.ToUpper(strings.TrimSpace(t.Country))
		key := strings.TrimSpace(t.Key)
		if country == "" && len(key) == 2 {
			country = strings.ToUpper(key)
		}
		group := country
		if group == "" {
			group = key
		}
		if group == "" || strings.TrimSpace(t.Host) == "" {
			continue
		}
		server := strings.TrimSpace(t.Server)
		if server == "" {
			server = t.Host
		}
		dedupe := group + "|" + server + "|" + t.Host + "|" + fmt.Sprint(t.Port)
		if seen[dedupe] {
			continue
		}
		seen[dedupe] = true
		if opts.serversPerCountry > 0 {
			if perCountry[group] >= opts.serversPerCountry {
				continue
			}
			perCountry[group]++
		}
		t := t
		jobs = append(jobs, pingJob{
			group: group,
			base: pingResult{
				Provider: provider, Country: country, Server: server,
				City: t.City, Host: t.Host,
				Endpoint: net.JoinHostPort(t.Host, fmt.Sprint(t.Port)),
				Method:   "tcp-connect", Path: "direct (DNS excluded from ms)",
			},
			probe: func(pctx context.Context) (int64, int, error) {
				return tcpPingCtx(pctx, t.Host, t.Port, opts.timeout)
			},
		})
	}
	if len(jobs) == 0 {
		return fmt.Errorf("location-ping: no targets")
	}
	runPingJobs(ctx, jobs, opts.maxParallel, opts.timeout)
	return nil
}

// ---- Proton: WG handshake via standalone WARP, parallel ----

// selectProtonPingNodes picks up to perCountry least-loaded servers
// per requested country (last-good first, endpoints deduped), in
// requested-country order. Countries with no server are returned
// separately so they still emit an honest no-answer.
func selectProtonPingNodes(servers []protonNode, countries []string, perCountry int, lastGood string) (map[string][]protonNode, []string) {
	byCountry := map[string][]protonNode{}
	for _, n := range servers {
		cc := strings.ToUpper(strings.TrimSpace(n.Country))
		if cc == "" || n.Endpoint == "" {
			continue
		}
		byCountry[cc] = append(byCountry[cc], n)
	}
	if len(countries) == 0 {
		for cc := range byCountry {
			countries = append(countries, cc)
		}
		sort.Strings(countries)
	}
	picked := map[string][]protonNode{}
	var missing []string
	for _, cc := range countries {
		pool := append([]protonNode(nil), byCountry[cc]...)
		if len(pool) == 0 {
			missing = append(missing, cc)
			continue
		}
		sort.SliceStable(pool, func(i, j int) bool { return candidateLess(pool[i], pool[j]) })
		if lastGood != "" {
			for i, n := range pool {
				if n.Name == lastGood && i > 0 {
					pool = append([]protonNode{n}, append(pool[:i:i], pool[i+1:]...)...)
					break
				}
			}
		}
		picked[cc] = dedupeEndpoints(pool, perCountry)
	}
	return picked, missing
}

func protonLocationPing(ctx context.Context, upstream, stateDir string, dev deviceContext, in pingInput, opts pingOptions) error {
	api := newProtonAPI(upstream, stateDir, dev)
	if !api.loadState() || len(api.state.Servers) == 0 {
		return fmt.Errorf("no proton guest session yet")
	}
	countries := dedupeCountries(in.Countries)
	picked, missing := selectProtonPingNodes(api.state.Servers, countries,
		opts.serversPerCountry, api.state.LastGoodName)
	for _, cc := range missing {
		emitNoServerCountry("proton", cc, "wireguard-udp-handshake", upstream, opts.timeout)
	}
	var jobs []pingJob
	// Requested order first, then any extra countries (countries
	// empty means all, already sorted by selection input order).
	ordered := countries
	if len(ordered) == 0 {
		for cc := range picked {
			ordered = append(ordered, cc)
		}
		sort.Strings(ordered)
	}
	for _, cc := range ordered {
		for _, node := range picked[cc] {
			node := node
			server := node.Name
			if server == "" {
				server = node.ID
			}
			host := node.Domain
			if h, _, err := net.SplitHostPort(node.Endpoint); err == nil && host == "" {
				host = h
			}
			jobs = append(jobs, pingJob{
				group: cc,
				base: pingResult{
					Provider: "proton", Country: cc, Server: server,
					City: node.City, Host: host, Endpoint: node.Endpoint,
					Method: "wireguard-udp-handshake", Path: upstream,
				},
				probe: func(pctx context.Context) (int64, int, error) {
					rtt, err := api.probeNodeCtx(pctx, node, upstream, opts.timeout)
					if err != nil {
						return -1, 1, err
					}
					ms, ok := msFromDuration(rtt, opts.timeout)
					if !ok {
						return -1, 1, &pingProbeError{code: "invalid-ms"}
					}
					return ms, 1, nil
				},
			})
		}
	}
	if len(jobs) == 0 && len(missing) == 0 {
		return fmt.Errorf("no proton servers to ping")
	}
	runPingJobs(ctx, jobs, opts.maxParallel, opts.timeout)
	return nil
}

// ---- Windscribe: WG handshake direct, serial rounds ----

// selectWSHosts orders one country's hosts for pinging: last-good
// first (the host connect would fast-path), then healthiest
// (health -1 = unknown sorts last, not first), recently-failed
// hosts dropped unless that would empty the country, deduped.
func selectWSHosts(hosts []wsWGHost, failed map[string]int64, last *wsLastGood, perCountry int, now time.Time) []wsWGHost {
	kept, _ := wsFilterExcludedHosts(hosts, failed, now)
	if len(kept) == 0 {
		kept = hosts
	}
	sort.SliceStable(kept, func(i, j int) bool {
		hi, hj := kept[i].Health, kept[j].Health
		if hi < 0 {
			hi = 1 << 30
		}
		if hj < 0 {
			hj = 1 << 30
		}
		if hi != hj {
			return hi < hj
		}
		return kept[i].Hostname < kept[j].Hostname
	})
	if last != nil && last.Hostname != "" {
		for i, h := range kept {
			if h.Hostname == last.Hostname && i > 0 {
				kept = append([]wsWGHost{h}, append(kept[:i:i], kept[i+1:]...)...)
				break
			}
		}
	}
	seen := map[string]bool{}
	var out []wsWGHost
	for _, h := range kept {
		id := h.Hostname
		if id == "" {
			id = h.IP3
		}
		if id == "" || seen[id] {
			continue
		}
		seen[id] = true
		out = append(out, h)
		if len(out) >= perCountry {
			break
		}
	}
	return out
}

func windscribeLocationPing(ctx context.Context, in pingInput, opts pingOptions) error {
	if in.CacheFile == "" || in.WGPrivateKey == "" {
		return fmt.Errorf("windscribe WG ping needs account cache/key; open Windscribe settings once")
	}
	c, ok := wsLoadCacheRaw(in.CacheFile)
	if !ok || c.WG == nil || len(c.WG.Hosts) == 0 {
		return fmt.Errorf("windscribe WG server cache empty; open Windscribe settings once")
	}
	privB64, pubB64, _, err := wsWGKeypair(in.WGPrivateKey)
	if err != nil {
		return err
	}
	if c.WG.PubKeyHash != "" && c.WG.PubKeyHash != wsWGKeyHash(pubB64) {
		return fmt.Errorf("windscribe WG cache key mismatch; reconnect once to refresh")
	}
	port := c.WG.Port
	if port <= 0 {
		port = 123
	}
	byCountry := map[string][]wsWGHost{}
	for _, h := range c.WG.Hosts {
		cc := strings.ToUpper(strings.TrimSpace(h.Country))
		if cc != "" {
			byCountry[cc] = append(byCountry[cc], h)
		}
	}
	countries := dedupeCountries(in.Countries)
	if len(countries) == 0 {
		for cc := range byCountry {
			countries = append(countries, cc)
		}
		sort.Strings(countries)
	}
	now := time.Now()
	picked := map[string][]wsWGHost{}
	for _, cc := range countries {
		hosts := selectWSHosts(byCountry[cc], c.WG.FailedHosts, c.WG.Last,
			opts.serversPerCountry, now)
		if len(hosts) == 0 {
			emitNoServerCountry("windscribe", cc, "wg-handshake-amnezia-server", "direct", opts.timeout)
			continue
		}
		picked[cc] = hosts
	}
	// Round-major order: every country's best host first (country
	// aggregates land after round 0), then second hosts refine
	// per-server results. Serial throughout: one registered key.
	var jobs []pingJob
	for round := 0; round < opts.serversPerCountry; round++ {
		for _, cc := range countries {
			hosts := picked[cc]
			if round >= len(hosts) {
				continue
			}
			h := hosts[round]
			cc := cc
			server := h.Hostname
			if server == "" {
				server = h.IP3
			}
			endpoint := server
			if h.IP3 != "" {
				endpoint = net.JoinHostPort(h.IP3, fmt.Sprint(port))
			}
			jobs = append(jobs, pingJob{
				group: cc,
				round: round,
				base: pingResult{
					Provider: "windscribe", Country: cc, Server: server,
					City: h.City, Host: h.Hostname, Endpoint: endpoint,
					Method: "wg-handshake-amnezia-server", Path: "direct",
				},
				probe: func(pctx context.Context) (int64, int, error) {
					cands := wsWGBuildCandidates("direct", []wsWGHost{h},
						privB64, c.WG.Registration, port, nil)
					if len(cands) != 1 {
						return -1, 1, &pingProbeError{code: "resolve"}
					}
					if pctx.Err() != nil {
						return -1, 1, pctx.Err()
					}
					rtt, perr := probeConfigCtx(pctx, cands[0].cfg, "direct", opts.timeout)
					log.Printf("[test] windscribe ping country=%s host=%s method=wg-handshake-amnezia-server path=direct rtt_ms=%d err=%v",
						cc, h.Hostname, rtt.Milliseconds(), perr)
					if perr != nil {
						return -1, 1, perr
					}
					ms, ok := msFromDuration(rtt, opts.timeout)
					if !ok {
						return -1, 1, &pingProbeError{code: "invalid-ms"}
					}
					return ms, 1, nil
				},
			})
		}
	}
	log.Printf("[test] windscribe ping method=wg-handshake-amnezia-server path=direct (IKEv2 has no ping; this measures the AmneziaWG server) port=%d countries=%d servers=%d serial=shared-registered-key (not tcp-proxy/direct-dns)",
		port, len(picked), len(jobs))
	runPingJobs(ctx, jobs, 1, opts.timeout)
	return nil
}

// ---- WARP: trace through standalone WARP SOCKS, median of samples ----

// socksConnectCtx opens a TCP connection through a SOCKS5 proxy
// with a hard deadline and cancellation (the shared socksDialer
// bounds its handshake at 20s, too loose for a ping sample).
func socksConnectCtx(ctx context.Context, upstream, target string, timeout time.Duration) (net.Conn, error) {
	var d net.Dialer
	conn, err := d.DialContext(ctx, "tcp", upstream)
	if err != nil {
		return nil, err
	}
	fail := func(err error) (net.Conn, error) {
		conn.Close()
		return nil, err
	}
	conn.SetDeadline(time.Now().Add(timeout))
	// Close on cancellation so a hung handshake/read aborts now,
	// not at the deadline.
	stop := context.AfterFunc(ctx, func() { conn.Close() })
	defer stop()
	if _, err := conn.Write([]byte{5, 1, 0}); err != nil {
		return fail(err)
	}
	buf := make([]byte, 512)
	if _, err := io.ReadFull(conn, buf[:2]); err != nil || buf[0] != 5 || buf[1] != 0 {
		return fail(&pingProbeError{code: "socks", err: errors.New("greeting failed")})
	}
	host, portStr, err := net.SplitHostPort(target)
	if err != nil {
		return fail(err)
	}
	var port int
	if _, err := fmt.Sscan(portStr, &port); err != nil || port < 1 || port > 65535 {
		return fail(&pingProbeError{code: "socks", err: errors.New("bad port")})
	}
	req := []byte{5, 1, 0}
	if ip := net.ParseIP(host); ip != nil && ip.To4() != nil {
		req = append(req, 1)
		req = append(req, ip.To4()...)
	} else {
		if len(host) == 0 || len(host) > 255 || !validDomainName(host) {
			return fail(&pingProbeError{code: "socks", err: errors.New("bad host")})
		}
		req = append(req, 3, byte(len(host)))
		req = append(req, host...)
	}
	req = binary.BigEndian.AppendUint16(req, uint16(port))
	if _, err := conn.Write(req); err != nil {
		return fail(err)
	}
	if _, err := io.ReadFull(conn, buf[:4]); err != nil || buf[0] != 5 || buf[1] != 0 {
		return fail(&pingProbeError{code: "socks", err: fmt.Errorf("connect reply %d", buf[1])})
	}
	var skip int
	switch buf[3] {
	case 1:
		skip = 4 + 2
	case 4:
		skip = 16 + 2
	case 3:
		if _, err := io.ReadFull(conn, buf[:1]); err != nil {
			return fail(err)
		}
		skip = int(buf[0]) + 2
	default:
		return fail(&pingProbeError{code: "socks", err: errors.New("bad atyp")})
	}
	if _, err := io.ReadFull(conn, buf[:skip]); err != nil {
		return fail(err)
	}
	// Deadline stays: the caller reads the trace body under it.
	return conn, nil
}

// warpTraceSample is one real trace fetch through the WARP SOCKS:
// domain CONNECT (resolution inside the tunnel, never by IP —
// 1.1.1.1 does not serve the trace), ip= required in the reply.
func warpTraceSample(ctx context.Context, upstream string, timeout time.Duration) (int64, error) {
	start := time.Now()
	conn, err := socksConnectCtx(ctx, upstream, "www.cloudflare.com:80", timeout)
	if err != nil {
		return -1, err
	}
	defer conn.Close()
	stop := context.AfterFunc(ctx, func() { conn.Close() })
	defer stop()
	if _, err := io.WriteString(conn,
		"GET /cdn-cgi/trace HTTP/1.0\r\nHost: www.cloudflare.com\r\nConnection: close\r\n\r\n"); err != nil {
		return -1, err
	}
	body, err := io.ReadAll(io.LimitReader(bufio.NewReader(conn), 64<<10))
	if err != nil {
		return -1, err
	}
	for _, line := range strings.Split(string(body), "\n") {
		if strings.HasPrefix(strings.TrimSpace(line), "ip=") &&
			strings.TrimSpace(strings.TrimPrefix(strings.TrimSpace(line), "ip=")) != "" {
			ms, ok := msFromDuration(time.Since(start), timeout)
			if !ok {
				return -1, &pingProbeError{code: "invalid-ms"}
			}
			return ms, nil
		}
	}
	return -1, &pingProbeError{code: "trace", err: errors.New("trace carried no exit ip")}
}

func warpLocationPing(ctx context.Context, upstream string, in pingInput, opts pingOptions) error {
	if upstream == "" || upstream == "direct" {
		return fmt.Errorf("warp ping needs the standalone WARP SOCKS upstream")
	}
	type sample struct {
		ms  int64
		err error
	}
	results := make([]sample, opts.samples)
	var wg sync.WaitGroup
	for i := 0; i < opts.samples; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			sctx, cancel := context.WithTimeout(ctx, opts.timeout)
			defer cancel()
			ms, err := warpTraceSample(sctx, upstream, opts.timeout)
			results[i] = sample{ms, err}
		}(i)
	}
	wg.Wait()
	var okMs []int64
	var serverLines []pingResult
	for i, s := range results {
		r := pingResult{
			Key: "WARP", Provider: "warp", Server: fmt.Sprintf("trace-%d", i+1),
			Host: "www.cloudflare.com", Endpoint: "www.cloudflare.com:80",
			Scope: "server", Method: "warp-trace", Path: upstream,
			TimeoutMs: opts.timeout.Milliseconds(), Attempts: 1,
		}
		if s.err == nil {
			r.OK, r.Ms = true, s.ms
			okMs = append(okMs, s.ms)
		} else {
			r.OK, r.Ms, r.Error = false, -1, pingErrCode(ctx, s.err)
		}
		serverLines = append(serverLines, sanitizePingResult(r))
		emitPing(r)
	}
	agg := pingResult{
		Key: "WARP", Provider: "warp", Server: "standalone-warp",
		Host: "www.cloudflare.com", Endpoint: "www.cloudflare.com:80",
		Scope: "country", Method: "warp-trace", Path: upstream,
		TimeoutMs: opts.timeout.Milliseconds(), Attempts: opts.samples,
		Servers: len(serverLines), ServersOK: len(okMs),
	}
	if len(okMs) == 0 {
		agg.OK, agg.Ms = false, -1
		agg.Error = aggregatePing("WARP", serverLines).Error
	} else {
		sort.Slice(okMs, func(i, j int) bool { return okMs[i] < okMs[j] })
		agg.OK, agg.Ms = true, okMs[len(okMs)/2] // median, as the Java tester reported
	}
	emitPing(agg)
	return nil
}
