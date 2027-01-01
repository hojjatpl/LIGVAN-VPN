package main

import (
	"encoding/binary"
	"net/netip"
	"path/filepath"
	"sync"
	"testing"
	"time"
)

// Regression for the v1.36 flapping: serveChain closed the TUN
// device after the WireGuard device had already closed it, and
// the second Close panicked with "close of closed channel",
// killing a verified connection ~25s after connect.
func TestTunStackDoubleClose(t *testing.T) {
	dev, ts, err := createTunStack(netip.MustParseAddr("10.2.0.2"), nil, 1280)
	if err != nil {
		t.Fatal(err)
	}
	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			_ = dev.Close()
			_ = ts.Close()
		}()
	}
	wg.Wait()
	if err := ts.Close(); err != nil {
		t.Fatal(err)
	}
	// Read/Write after close must fail cleanly, never panic.
	if _, err := ts.Read(make([][]byte, 1), make([]int, 1), 0); err == nil {
		t.Fatal("Read after Close should error")
	}
	if _, err := ts.Write([][]byte{{0x45, 0, 0, 0}}, 0); err == nil {
		t.Fatal("Write after Close should error")
	}
}

func TestTunnelDNSQueryRoundTrip(t *testing.T) {
	q := buildTunnelDNSQuery(0x1234, "www.cloudflare.com", 1)
	// Forge a response: same question, one A answer via pointer.
	resp := append([]byte{}, q...)
	binary.BigEndian.PutUint16(resp[2:4], 0x8180)
	binary.BigEndian.PutUint16(resp[6:8], 1)
	resp = append(resp, 0xc0, 0x0c)              // name pointer
	resp = append(resp, 0, 1, 0, 1)              // A, IN
	resp = append(resp, 0, 0, 0, 60)             // TTL
	resp = append(resp, 0, 4, 104, 16, 132, 229) // rdata
	addrs, err := parseTunnelDNSAnswers(resp, 0x1234, 1)
	if err != nil {
		t.Fatal(err)
	}
	if len(addrs) != 1 || addrs[0] != "104.16.132.229" {
		t.Fatalf("addrs=%v", addrs)
	}
	if _, err := parseTunnelDNSAnswers(resp, 0x9999, 1); err == nil {
		t.Fatal("id mismatch should error")
	}
}

// The preset API answered 404 for this session type; a recent
// failure must be negative-cached so connect/recovery does not
// pay the fetch delay again, and built-in presets serve instead.
func TestAmneziaPresetNegativeCache(t *testing.T) {
	cache := filepath.Join(t.TempDir(), "cache.json")
	wsSaveCache(cache, wsCache{AmneziaFetchFailedAt: time.Now().Unix()})
	in := wsLoginInput{
		Session: "bogus", CacheFile: cache, AmneziaPreset: "h",
	}
	start := time.Now()
	p, err := resolveAmneziaPreset("direct", in)
	if err != nil {
		t.Fatal(err)
	}
	if time.Since(start) > 2*time.Second {
		t.Fatal("negative cache should skip the API fetch entirely")
	}
	if p.ID != "h" {
		t.Fatalf("preset=%q want h", p.ID)
	}
	// Saving other cache sections must not wipe the negative cache.
	wsSaveCache(cache, wsCache{User: "u", Pass: "p"})
	c, ok := wsLoadCacheRaw(cache)
	if !ok || c.AmneziaFetchFailedAt == 0 {
		t.Fatal("negative cache timestamp lost on merge save")
	}
}

// v1.38: cache sections merge independently — a save carrying live
// presets must not wipe the 404 negative cache, and a WG refresh
// must not wipe the last-good server (fast path).
func TestCacheMergeKeepsNegativeCacheAndLastGood(t *testing.T) {
	path := filepath.Join(t.TempDir(), "cache.json")
	wsSaveCache(path, wsCache{AmneziaFetchFailedAt: 12345})
	wsSaveCache(path, wsCache{AmneziaPresets: builtinAmneziaPresets(),
		AmneziaPresetsAt: 999})
	c, ok := wsLoadCacheRaw(path)
	if !ok || c.AmneziaFetchFailedAt != 12345 || len(c.AmneziaPresets) != 10 {
		t.Fatalf("negative cache lost: %+v", c)
	}
	wsSaveCache(path, wsCache{WG: &wsWGCache{PubKeyHash: "x", Port: 123,
		Last: &wsLastGood{Hostname: "uk-050", Country: "GB", Port: 123}}})
	wsSaveCache(path, wsCache{WG: &wsWGCache{PubKeyHash: "x"}})
	c, ok = wsLoadCacheRaw(path)
	if !ok || c.WG == nil || c.WG.Port != 123 || c.WG.Last == nil ||
		c.WG.Last.Hostname != "uk-050" {
		t.Fatalf("last-good lost on WG refresh: %+v", c.WG)
	}
	if c.AmneziaFetchFailedAt != 12345 {
		t.Fatalf("negative cache lost on WG save: %d", c.AmneziaFetchFailedAt)
	}
}

// v2.21: the stack supports exactly its local address family, and
// a failed lookup is negative-cached briefly so app retries do not
// re-race every DNS route per connect.
func TestTunStackSupportsAndDNSNegativeCache(t *testing.T) {
	_, ts, err := createTunStack(netip.MustParseAddr("10.2.0.2"),
		[]netip.Addr{netip.MustParseAddr("10.2.0.1")}, 1120)
	if err != nil {
		t.Fatal(err)
	}
	defer ts.Close()
	if !ts.supports(netip.MustParseAddr("93.184.216.34")) {
		t.Fatal("IPv4 stack must support IPv4")
	}
	if ts.supports(netip.MustParseAddr("2606:4700:4700::1111")) {
		t.Fatal("IPv4 stack must not claim IPv6 support")
	}
	ts.cacheDNSNegative("dead.example", errOtherFamilyOnly)
	start := time.Now()
	if _, err := ts.LookupHostTimeout("dead.example", 6*time.Second); err == nil {
		t.Fatal("negative entry must error")
	}
	if elapsed := time.Since(start); elapsed > time.Second {
		t.Fatalf("negative lookup took %v, want fast", elapsed)
	}
}
