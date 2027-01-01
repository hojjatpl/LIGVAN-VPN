package main

import (
	"context"
	"errors"
	"testing"
	"time"
)

// Regression for v1.20: slow successes (1.5-3s, as in Hojjat's v1.19
// log) plus one hanging candidate must still produce a winner
// quickly, never an instant "no server answered".
func TestWSProbeAllSlowSuccessWithHangingCandidate(t *testing.T) {
	orig := wsProbeOneFn
	defer func() { wsProbeOneFn = orig }()
	delays := map[string]time.Duration{
		"a": 1600 * time.Millisecond,
		"b": 2200 * time.Millisecond,
		"c": 30 * time.Second, // hanging
		"d": 3000 * time.Millisecond,
	}
	wsProbeOneFn = func(upstream string, h wsHost, auth string) wsProbeResult {
		time.Sleep(delays[h.Hostname])
		if h.Hostname == "c" {
			return wsProbeResult{err: errors.New("timeout")}
		}
		return wsProbeResult{
			exit: &wsExit{host: h},
			ip:   "203.0.113.1",
			rtt:  delays[h.Hostname],
		}
	}
	cands := []wsHost{{Hostname: "a"}, {Hostname: "b"}, {Hostname: "c"}, {Hostname: "d"}}
	start := time.Now()
	_, exits, best, all407 := wsProbeAll("direct", cands, "auth")
	elapsed := time.Since(start)
	if best < 0 || len(exits) == 0 {
		t.Fatalf("no winner: best=%d exits=%d all407=%v", best, len(exits), all407)
	}
	if elapsed > 11*time.Second {
		t.Fatalf("selection took %v, want no early winner; all non-hanging probes finish before ranking", elapsed)
	}
	if cands[best].Hostname != "a" {
		t.Fatalf("winner = %s, want fastest a", cands[best].Hostname)
	}
}

// All probes failing fast must report failure (not hang, not winner).
func TestWSProbeAllAllFail(t *testing.T) {
	orig := wsProbeOneFn
	defer func() { wsProbeOneFn = orig }()
	wsProbeOneFn = func(upstream string, h wsHost, auth string) wsProbeResult {
		return wsProbeResult{err: errors.New("refused")}
	}
	_, exits, best, _ := wsProbeAll("direct", []wsHost{{Hostname: "a"}, {Hostname: "b"}}, "auth")
	if best >= 0 || len(exits) != 0 {
		t.Fatalf("best=%d exits=%d, want failure", best, len(exits))
	}
}

// v1.50: probe round is sequential (shared keypair roaming),
// nearest first, short per-candidate cap, stops at 3 winners or
// the round budget — a hanging candidate costs only its cap.
func TestWSWGProbeRoundEarlyWinner(t *testing.T) {
	orig := wsWGProbeFn
	defer func() { wsWGProbeFn = orig }()
	wsWGProbeFn = func(ctx context.Context, cfg *wgConfig, upstream string, timeout time.Duration) (time.Duration, error) {
		switch cfg.Endpoint {
		case "fast:123":
			return 170 * time.Millisecond, nil
		case "mid:123":
			select {
			case <-time.After(900 * time.Millisecond):
				return 900 * time.Millisecond, nil
			case <-ctx.Done():
				return 0, ctx.Err()
			}
		default:
			select {
			case <-time.After(timeout):
				return 0, errors.New("handshake timeout")
			case <-ctx.Done():
				return 0, ctx.Err()
			}
		}
	}
	mk := func(name string) wsCandidate {
		return wsCandidate{name: name, country: "GB",
			cfg: &wgConfig{Endpoint: name + ":123"}}
	}
	start := time.Now()
	ok := wsWGProbeRound("direct",
		[]wsCandidate{mk("fast"), mk("mid"), mk("slow1"), mk("slow2")},
		4*time.Second)
	elapsed := time.Since(start)
	if len(ok) == 0 || ok[0].name != "fast" {
		t.Fatalf("winner = %+v, want fast first", ok)
	}
	if len(ok) != 2 {
		t.Fatalf("winners = %+v, want fast+mid only", ok)
	}
	if elapsed > 3500*time.Millisecond {
		t.Fatalf("round took %v, want bounded serial caps", elapsed)
	}
}

// v1.51: 1/6 high-RTT finisher must not win; wait for rivals,
// reject >400ms when a healthy candidate exists.
func TestWSProbeAllHighRTTFirstFinisher(t *testing.T) {
	orig := wsProbeOneFn
	defer func() { wsProbeOneFn = orig }()
	delays := map[string]time.Duration{
		"slow": 100 * time.Millisecond, // finishes first, rtt 1001ms
		"fast": 300 * time.Millisecond,
		"mid":  400 * time.Millisecond,
	}
	rtts := map[string]time.Duration{
		"slow": 1001 * time.Millisecond,
		"fast": 180 * time.Millisecond,
		"mid":  250 * time.Millisecond,
	}
	wsProbeOneFn = func(upstream string, h wsHost, auth string) wsProbeResult {
		time.Sleep(delays[h.Hostname])
		return wsProbeResult{exit: &wsExit{host: h},
			ip: "203.0.113.1", rtt: rtts[h.Hostname]}
	}
	cands := []wsHost{{Hostname: "slow"}, {Hostname: "fast"}, {Hostname: "mid"}}
	_, exits, best, _ := wsProbeAll("direct", cands, "auth")
	if best < 0 || cands[best].Hostname != "fast" {
		t.Fatalf("winner = %d, want fast", best)
	}
	for _, ex := range exits {
		if ex.host.Hostname == "slow" {
			t.Fatal("high-RTT candidate must be rejected")
		}
	}
}
