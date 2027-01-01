package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestTCPPingMsLocalAndDead(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			c.Close()
		}
	}()
	port := ln.Addr().(*net.TCPAddr).Port
	ms, ok := tcpPingMs("127.0.0.1", port, time.Second)
	if !ok || ms < 0 || ms > 1000 {
		t.Fatalf("local ping ms=%d ok=%v", ms, ok)
	}
	// Dead port: honest failure, no fake ms.
	ln2, _ := net.Listen("tcp", "127.0.0.1:0")
	dead := ln2.Addr().(*net.TCPAddr).Port
	ln2.Close()
	if ms, ok := tcpPingMs("127.0.0.1", dead, 300*time.Millisecond); ok || ms != -1 {
		t.Fatalf("dead port ms=%d ok=%v, want -1/false", ms, ok)
	}
	if _, _, err := tcpPingCtx(context.Background(), "127.0.0.1", 0, time.Second); err == nil {
		t.Fatal("invalid port accepted")
	}
}

// The null/huge-ms guard: every emitted line passes sanitize.
func TestSanitizePingResult(t *testing.T) {
	cases := []struct {
		in     pingResult
		wantOK bool
		wantMs int64
	}{
		{pingResult{OK: true, Ms: 120, TimeoutMs: 2500}, true, 120},
		{pingResult{OK: true, Ms: 0, TimeoutMs: 2500}, true, 0},
		{pingResult{OK: true, Ms: 2500, TimeoutMs: 2500}, true, 2500},
		{pingResult{OK: true, Ms: 2501, TimeoutMs: 2500}, false, -1},   // over timeout
		{pingResult{OK: true, Ms: -5, TimeoutMs: 2500}, false, -1},     // negative
		{pingResult{OK: true, Ms: 999999999, TimeoutMs: 0}, false, -1}, // huge, no timeout recorded
		{pingResult{OK: false, Ms: 0, TimeoutMs: 2500}, false, -1},     // old proton no-answer ms=0
		{pingResult{OK: false, Ms: 12345, TimeoutMs: 2500}, false, -1}, // failure never carries ms
		{pingResult{OK: true, Ms: 4000, TimeoutMs: 4000}, true, 4000},
	}
	for i, c := range cases {
		got := sanitizePingResult(c.in)
		if got.OK != c.wantOK || got.Ms != c.wantMs {
			t.Errorf("case %d: ok=%v ms=%d, want %v/%d", i, got.OK, got.Ms, c.wantOK, c.wantMs)
		}
		if !got.OK && got.Error == "" {
			t.Errorf("case %d: no-answer without error code", i)
		}
		if got.OK && got.Error != "" {
			t.Errorf("case %d: success with error %q", i, got.Error)
		}
	}
	if ms, ok := msFromDuration(1500*time.Millisecond, time.Second); ok || ms != -1 {
		t.Fatalf("over-timeout duration ms=%d ok=%v", ms, ok)
	}
	if ms, ok := msFromDuration(-time.Second, time.Second); ok || ms != -1 {
		t.Fatalf("negative duration ms=%d ok=%v", ms, ok)
	}
}

// Emitted JSON: legacy fields intact, ms is a number (never null),
// new per-server fields present.
func TestEmitPingJSON(t *testing.T) {
	var buf bytes.Buffer
	old := pingOut
	pingOut = &buf
	defer func() { pingOut = old }()
	emitPing(pingResult{Key: "DE", OK: false, Ms: 0, Provider: "proton",
		Country: "DE", Server: "DE-FREE#1", Scope: "server",
		Method: "wireguard-udp-handshake", Path: "127.0.0.1:1819", TimeoutMs: 4000})
	line := strings.TrimSpace(buf.String())
	if !strings.HasPrefix(line, "[location-ping] ") {
		t.Fatalf("bad prefix: %q", line)
	}
	var raw map[string]json.RawMessage
	if err := json.Unmarshal([]byte(line[len("[location-ping] "):]), &raw); err != nil {
		t.Fatal(err)
	}
	if string(raw["ms"]) != "-1" {
		t.Fatalf("ms=%s, want -1 (not null/0)", raw["ms"])
	}
	for _, k := range []string{"key", "ok", "method", "path", "provider",
		"country", "server", "scope", "error", "timeout_ms"} {
		if _, has := raw[k]; !has {
			t.Errorf("missing field %s in %s", k, line)
		}
	}
}

func capturePingLines(t *testing.T, fn func()) []pingResult {
	t.Helper()
	var buf bytes.Buffer
	old := pingOut
	pingOut = &buf
	defer func() { pingOut = old }()
	fn()
	var out []pingResult
	for _, line := range strings.Split(strings.TrimSpace(buf.String()), "\n") {
		if line == "" {
			continue
		}
		if !strings.HasPrefix(line, "[location-ping] ") {
			t.Fatalf("non-ping line: %q", line)
		}
		var r pingResult
		if err := json.Unmarshal([]byte(line[len("[location-ping] "):]), &r); err != nil {
			t.Fatalf("bad json %q: %v", line, err)
		}
		out = append(out, r)
	}
	return out
}

func fakeJob(group, server string, round int, ms int64, err error, delay time.Duration) pingJob {
	return pingJob{
		group: group, round: round,
		base: pingResult{Provider: "test", Country: group, Server: server,
			Method: "tcp-connect", Path: "direct"},
		probe: func(ctx context.Context) (int64, int, error) {
			select {
			case <-ctx.Done():
				return -1, 1, ctx.Err()
			case <-time.After(delay):
			}
			return ms, 1, err
		},
	}
}

// Per-server lines + country aggregate (best server), in parallel:
// 8 x 150ms jobs at parallelism 8 finish far under serial time,
// and the legacy key->ms reader ends with the aggregate.
func TestRunPingJobsParallelPerServerAggregate(t *testing.T) {
	var jobs []pingJob
	for i := 0; i < 4; i++ {
		jobs = append(jobs, fakeJob("DE", fmt.Sprintf("de-%d", i), 0,
			int64(100+i*50), nil, 150*time.Millisecond))
		jobs = append(jobs, fakeJob("NL", fmt.Sprintf("nl-%d", i), 0,
			-1, errors.New("handshake timeout"), 150*time.Millisecond))
	}
	start := time.Now()
	lines := capturePingLines(t, func() {
		runPingJobs(context.Background(), jobs, 8, 2*time.Second)
	})
	if elapsed := time.Since(start); elapsed > 700*time.Millisecond {
		t.Fatalf("parallel jobs took %v (serial would be 1.2s)", elapsed)
	}
	legacy := map[string]int64{}
	servers, aggregates := 0, 0
	for _, r := range lines {
		legacy[r.Key] = r.Ms // what old Java does: last write wins
		switch r.Scope {
		case "server":
			servers++
			if r.Server == "" {
				t.Errorf("server line without server: %+v", r)
			}
		case "country":
			aggregates++
		default:
			t.Errorf("line without scope: %+v", r)
		}
		if r.OK && (r.Ms < 0 || r.Ms > r.TimeoutMs) {
			t.Errorf("unsanitized ms: %+v", r)
		}
		if !r.OK && r.Ms != -1 {
			t.Errorf("no-answer ms=%d: %+v", r.Ms, r)
		}
	}
	if servers != 8 || aggregates != 2 {
		t.Fatalf("servers=%d aggregates=%d, want 8/2", servers, aggregates)
	}
	if legacy["DE"] != 100 {
		t.Fatalf("legacy DE=%d, want aggregate best 100", legacy["DE"])
	}
	if legacy["NL"] != -1 {
		t.Fatalf("legacy NL=%d, want -1", legacy["NL"])
	}
	for _, r := range lines {
		if r.Scope == "country" && r.Key == "DE" &&
			(r.Server != "de-0" || r.Servers != 4 || r.ServersOK != 4) {
			t.Errorf("DE aggregate wrong: %+v", r)
		}
		if r.Scope == "country" && r.Key == "NL" && r.Error != "handshake-timeout" {
			t.Errorf("NL aggregate error=%q", r.Error)
		}
	}
}

// Windscribe shape: serial rounds emit a country aggregate after
// round 0 (fast country result) and a refined one after round 1.
func TestRunPingJobsSerialRoundsAggregateEachRound(t *testing.T) {
	jobs := []pingJob{
		fakeJob("DE", "de-a", 0, 300, nil, 0),
		fakeJob("NL", "nl-a", 0, 200, nil, 0),
		fakeJob("DE", "de-b", 1, 120, nil, 0),
		fakeJob("NL", "nl-b", 1, -1, errors.New("handshake timeout"), 0),
	}
	lines := capturePingLines(t, func() {
		runPingJobs(context.Background(), jobs, 1, time.Second)
	})
	var deAgg []int64
	for _, r := range lines {
		if r.Scope == "country" && r.Key == "DE" {
			deAgg = append(deAgg, r.Ms)
		}
	}
	if len(deAgg) != 2 || deAgg[0] != 300 || deAgg[1] != 120 {
		t.Fatalf("DE aggregates %v, want [300 120]", deAgg)
	}
}

// Cancellation: blocked probes and queued jobs all report
// error=cancelled promptly; nothing hangs to the probe timeout.
func TestRunPingJobsCancellation(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	var jobs []pingJob
	for i := 0; i < 6; i++ {
		jobs = append(jobs, fakeJob("DE", fmt.Sprintf("de-%d", i), 0,
			50, nil, 30*time.Second))
	}
	go func() {
		time.Sleep(100 * time.Millisecond)
		cancel()
	}()
	start := time.Now()
	lines := capturePingLines(t, func() {
		runPingJobs(ctx, jobs, 2, 30*time.Second)
	})
	if elapsed := time.Since(start); elapsed > 3*time.Second {
		t.Fatalf("cancelled run took %v", elapsed)
	}
	if len(lines) != 7 { // 6 servers + 1 aggregate
		t.Fatalf("lines=%d, want 7: %+v", len(lines), lines)
	}
	for _, r := range lines {
		if r.OK || r.Ms != -1 || r.Error != "cancelled" {
			t.Errorf("cancelled line wrong: %+v", r)
		}
	}
}

func TestPingContextCancelFileAndDeadline(t *testing.T) {
	dir := t.TempDir()
	cancelFile := filepath.Join(dir, "cancel")
	ctx, stop := pingContext(pingInput{CancelFile: cancelFile}, time.Minute)
	defer stop()
	go func() {
		time.Sleep(50 * time.Millisecond)
		os.WriteFile(cancelFile, []byte("1"), 0o600)
	}()
	select {
	case <-ctx.Done():
	case <-time.After(3 * time.Second):
		t.Fatal("cancel file did not cancel")
	}
	if code := pingErrCode(ctx, ctx.Err()); code != "cancelled" {
		t.Fatalf("code=%q, want cancelled", code)
	}

	ctx2, stop2 := pingContext(pingInput{}, 50*time.Millisecond)
	defer stop2()
	<-ctx2.Done()
	if code := pingErrCode(ctx2, ctx2.Err()); code != "deadline" {
		t.Fatalf("code=%q, want deadline", code)
	}
}

func TestResolvePingOptions(t *testing.T) {
	ws := resolvePingOptions(pingInput{Provider: "windscribe", MaxParallel: 16})
	if ws.maxParallel != 1 {
		t.Fatalf("windscribe parallelism=%d, must stay serial (shared key)", ws.maxParallel)
	}
	p := resolvePingOptions(pingInput{Provider: "proton", TimeoutMs: 999999,
		MaxParallel: 999, ServersPerCountry: 99})
	if p.timeout != 10*time.Second || p.maxParallel != 32 || p.serversPerCountry != 5 {
		t.Fatalf("clamps wrong: %+v", p)
	}
	m := resolvePingOptions(pingInput{Provider: "mozilla"})
	if m.serversPerCountry != 0 {
		t.Fatalf("mozilla default must probe every target sent, got cap %d", m.serversPerCountry)
	}
}

func TestSelectProtonPingNodes(t *testing.T) {
	servers := []protonNode{
		{Name: "DE-3", Country: "DE", Load: 80, Endpoint: "1.1.1.3:51820"},
		{Name: "DE-1", Country: "DE", Load: 10, Endpoint: "1.1.1.1:51820"},
		{Name: "DE-2", Country: "DE", Load: 20, Endpoint: "1.1.1.1:51820"}, // dup endpoint
		{Name: "DE-4", Country: "DE", Load: 30, Endpoint: "1.1.1.4:51820"},
		{Name: "NL-1", Country: "NL", Load: 5, Endpoint: "2.2.2.1:51820"},
	}
	picked, missing := selectProtonPingNodes(servers, []string{"DE", "FR", "NL"}, 2, "DE-4")
	if len(missing) != 1 || missing[0] != "FR" {
		t.Fatalf("missing=%v, want [FR]", missing)
	}
	de := picked["DE"]
	if len(de) != 2 || de[0].Name != "DE-4" || de[1].Name != "DE-1" {
		t.Fatalf("DE picked %+v, want last-good DE-4 then least-loaded DE-1 (dup endpoint skipped)", de)
	}
	if len(picked["NL"]) != 1 {
		t.Fatalf("NL picked %+v", picked["NL"])
	}
}

func TestSelectWSHosts(t *testing.T) {
	hosts := []wsWGHost{
		{Hostname: "unknown-health", Country: "DE", Health: -1},
		{Hostname: "healthy", Country: "DE", Health: 10},
		{Hostname: "failed", Country: "DE", Health: 1},
		{Hostname: "last-good", Country: "DE", Health: 90},
	}
	failed := map[string]int64{"failed": time.Now().Unix()}
	got := selectWSHosts(hosts, failed, &wsLastGood{Hostname: "last-good"}, 3, time.Now())
	var names []string
	for _, h := range got {
		names = append(names, h.Hostname)
	}
	want := []string{"last-good", "healthy", "unknown-health"}
	if strings.Join(names, ",") != strings.Join(want, ",") {
		t.Fatalf("hosts %v, want %v (failed dropped, unknown health last)", names, want)
	}
	// All failed: still ping something rather than nothing.
	got = selectWSHosts(hosts[:1], map[string]int64{"unknown-health": time.Now().Unix()},
		nil, 2, time.Now())
	if len(got) != 1 {
		t.Fatalf("all-failed fallback got %+v", got)
	}
}

// WARP trace through a fake SOCKS5 upstream: median of samples,
// aggregate key WARP for the legacy reader.
func TestWarpLocationPingFakeSocks(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	var mu sync.Mutex
	connects := 0
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func(c net.Conn) {
				defer c.Close()
				c.SetDeadline(time.Now().Add(5 * time.Second))
				buf := make([]byte, 512)
				if _, err := io.ReadFull(c, buf[:3]); err != nil {
					return
				}
				c.Write([]byte{5, 0})
				if _, err := io.ReadFull(c, buf[:4]); err != nil {
					return
				}
				// domain atyp: len + host + port
				if _, err := io.ReadFull(c, buf[:1]); err != nil {
					return
				}
				if _, err := io.ReadFull(c, buf[:int(buf[0])+2]); err != nil {
					return
				}
				mu.Lock()
				connects++
				mu.Unlock()
				c.Write([]byte{5, 0, 0, 1, 127, 0, 0, 1, 0, 80})
				// Read the HTTP request, answer a trace body.
				c.Read(buf)
				io.WriteString(c, "HTTP/1.0 200 OK\r\n\r\nfl=1\nip=203.0.113.7\nloc=DE\nwarp=on\n")
			}(c)
		}
	}()
	opts := resolvePingOptions(pingInput{Provider: "warp"})
	lines := capturePingLines(t, func() {
		if err := warpLocationPing(context.Background(), ln.Addr().String(),
			pingInput{Provider: "warp"}, opts); err != nil {
			t.Error(err)
		}
	})
	if len(lines) != 4 { // 3 samples + aggregate
		t.Fatalf("lines=%d: %+v", len(lines), lines)
	}
	agg := lines[len(lines)-1]
	if agg.Key != "WARP" || agg.Scope != "country" || !agg.OK ||
		agg.Ms < 0 || agg.Ms > agg.TimeoutMs || agg.Method != "warp-trace" ||
		agg.ServersOK != 3 {
		t.Fatalf("warp aggregate wrong: %+v", agg)
	}
	mu.Lock()
	defer mu.Unlock()
	if connects != 3 {
		t.Fatalf("socks connects=%d, want 3 samples", connects)
	}
	if err := warpLocationPing(context.Background(), "direct",
		pingInput{Provider: "warp"}, opts); err == nil {
		t.Fatal("warp ping without upstream accepted")
	}
}

// Generic targets: per-server targets for one country aggregate to
// the best, dedupe drops repeats.
func TestTargetsLocationPingPerServer(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			c.Close()
		}
	}()
	port := ln.Addr().(*net.TCPAddr).Port
	ln2, _ := net.Listen("tcp", "127.0.0.1:0")
	dead := ln2.Addr().(*net.TCPAddr).Port
	ln2.Close()
	in := pingInput{Provider: "mozilla", Targets: []pingTarget{
		{Key: "DE", Country: "DE", Server: "de-live", Host: "127.0.0.1", Port: port},
		{Key: "DE", Country: "DE", Server: "de-live", Host: "127.0.0.1", Port: port}, // dup
		{Key: "DE", Country: "DE", Server: "de-dead", Host: "127.0.0.1", Port: dead},
	}}
	opts := resolvePingOptions(in)
	lines := capturePingLines(t, func() {
		if err := targetsLocationPing(context.Background(), in, opts); err != nil {
			t.Error(err)
		}
	})
	if len(lines) != 3 { // 2 servers + aggregate
		t.Fatalf("lines=%d: %+v", len(lines), lines)
	}
	agg := lines[len(lines)-1]
	if agg.Scope != "country" || !agg.OK || agg.Server != "de-live" ||
		agg.Servers != 2 || agg.ServersOK != 1 {
		t.Fatalf("aggregate wrong: %+v", agg)
	}
}
