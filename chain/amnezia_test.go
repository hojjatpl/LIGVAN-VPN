package main

import (
	"fmt"
	"net"
	"net/netip"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/device"
)

func TestBuiltinAmneziaPresets(t *testing.T) {
	presets := builtinAmneziaPresets()
	if len(presets) != 10 {
		t.Fatalf("want 10 presets, got %d", len(presets))
	}
	wantJc := []int{0, 0, 5, 5, 0, 3, 3, 3, 3, 3}
	for i, p := range presets {
		if p.Jc != wantJc[i] {
			t.Errorf("preset %s jc=%d want %d", p.Title, p.Jc, wantJc[i])
		}
		if p.S1 != 29 || p.S2 != 87 || p.S3 != 0 || p.S4 != 0 {
			t.Errorf("preset %s S=%d/%d/%d/%d", p.Title, p.S1, p.S2, p.S3, p.S4)
		}
		if p.H1 != "97329410" || p.H2 != "907372093" ||
			p.H3 != "1342305062" || p.H4 != "1802786097" {
			t.Errorf("preset %s H mismatch: %s %s %s %s",
				p.Title, p.H1, p.H2, p.H3, p.H4)
		}
		if err := p.validate(); err != nil {
			t.Errorf("preset %s invalid: %v", p.Title, err)
		}
	}
	if !strings.HasPrefix(presets[0].Title, "A - No Junk") {
		t.Errorf("first preset title %q", presets[0].Title)
	}
	// G-J carry their special junk injections in full.
	for _, i := range []int{6, 7, 8} {
		if presets[i].I1 == "" {
			t.Errorf("preset %s missing i1", presets[i].Title)
		}
	}
	if presets[7].I5 == "" || presets[8].I2 == "" {
		t.Errorf("preset H/I missing later injections")
	}
}

func TestSelectAmneziaPreset(t *testing.T) {
	presets := builtinAmneziaPresets()
	if got := selectAmneziaPreset(presets, ""); got.ID != "a" {
		t.Errorf("empty -> %s", got.ID)
	}
	if got := selectAmneziaPreset(presets, "j"); got.ID != "j" {
		t.Errorf("j -> %s", got.ID)
	}
	if got := selectAmneziaPreset(presets, "E - Baseline No Junk"); got.ID != "e" {
		t.Errorf("title -> %s", got.ID)
	}
	// Unknown selection never silently becomes item zero (P2-M05).
	if got := selectAmneziaPreset(presets, "nope"); got.ID == "a" ||
		got.validate() == nil {
		t.Errorf("unknown -> %+v, want unusable preset", got)
	}
}

func TestAmneziaUAPI(t *testing.T) {
	p := selectAmneziaPreset(builtinAmneziaPresets(), "h")
	lines := p.uapiLines()
	for _, want := range []string{
		"jc=3\n", "jmin=50\n", "jmax=1000\n", "s1=29\n", "s2=87\n",
		"h1=97329410\n", "h4=1802786097\n", "i1=<b 0x3026", "i5=<b 0x302a",
	} {
		if !strings.Contains(lines, want) {
			t.Errorf("uapi missing %q in:\n%s", want, lines)
		}
	}
	// No-junk preset omits jc/jmin/jmax like the official app.
	a := selectAmneziaPreset(builtinAmneziaPresets(), "a").uapiLines()
	if strings.Contains(a, "jc=") || !strings.Contains(a, "s1=29\n") {
		t.Errorf("preset A uapi:\n%s", a)
	}
	// wgConfig.uapi puts Amnezia keys in the device section, before
	// the peer public_key.
	cfg := &wgConfig{PrivateKeyHex: "aa", PublicKeyHex: "bb",
		Endpoint: "1.2.3.4:443", Amnezia: &p}
	u := cfg.uapi(true)
	if strings.Index(u, "jc=3") > strings.Index(u, "public_key=") {
		t.Errorf("amnezia keys after peer section:\n%s", u)
	}
	if !strings.Contains(u, "allowed_ip=::/0\n") {
		t.Errorf("missing ipv6 allowed ip:\n%s", u)
	}
	plain := (&wgConfig{PrivateKeyHex: "aa", PublicKeyHex: "bb",
		Endpoint: "1.2.3.4:443"}).uapi(false)
	if strings.Contains(plain, "jc=") || strings.Contains(plain, "::/0") {
		t.Errorf("plain uapi polluted:\n%s", plain)
	}
}

func TestParseAmneziaPresets(t *testing.T) {
	body := []byte(`{"data":{"params":[{"id":"preset_5","title":"E - Baseline No Junk",` +
		`"countries":["IR"],"Jc":0,"Jmin":0,"Jmax":0,"S1":29,"S2":87,"S3":0,"S4":0,` +
		`"H1":"97329410","H2":"907372093","H3":"1342305062","H4":"1802786097",` +
		`"I1":"<b 0x01>"}]}}`)
	presets, err := parseAmneziaPresets(body)
	if err != nil || len(presets) != 1 {
		t.Fatalf("parse: %v %+v", err, presets)
	}
	if presets[0].ID != "preset_5" || presets[0].S1 != 29 || presets[0].I1 != "<b 0x01>" {
		t.Errorf("parsed %+v", presets[0])
	}
	if _, err := parseAmneziaPresets([]byte(`{"data":{}}`)); err == nil {
		t.Error("empty params accepted")
	}
}

func TestAmneziaValidateRejectsUnsupported(t *testing.T) {
	p := builtinAmneziaPresets()[0]
	p.S3 = 10
	if p.validate() == nil {
		t.Error("s3 accepted")
	}
	p = builtinAmneziaPresets()[0]
	p.H1 = "100-200"
	if p.validate() == nil {
		t.Error("h range accepted")
	}
	p = builtinAmneziaPresets()[2]
	p.Jmin, p.Jmax = 1000, 50
	if p.validate() == nil {
		t.Error("inverted junk range accepted")
	}
}

func TestAmneziaPresetsCacheMerge(t *testing.T) {
	path := filepath.Join(t.TempDir(), "cache.json")
	wsSaveCache(path, wsCache{AmneziaPresets: builtinAmneziaPresets()})
	// A later WG-only save must not wipe the presets.
	wsSaveCache(path, wsCache{WG: &wsWGCache{PubKeyHash: "x"}})
	c, ok := wsLoadCacheRaw(path)
	if !ok || len(c.AmneziaPresets) != 10 || c.WG == nil {
		t.Fatalf("cache merge lost data: ok=%v presets=%d wg=%v",
			ok, len(c.AmneziaPresets), c.WG)
	}
}

// TestAmneziaHandshakeEndToEnd proves the preset actually handshakes:
// an AmneziaWG client (junk + I1 + S/H) against a server device with
// the same S/H, over the in-memory pipe.
func TestAmneziaHandshakeEndToEnd(t *testing.T) {
	preset := selectAmneziaPreset(builtinAmneziaPresets(), "h")
	clientPriv, clientPub := keypair(t)
	serverPriv, serverPub := keypair(t)
	clientEnd, serverEnd := memPipe(
		&net.UDPAddr{IP: net.ParseIP("1.2.3.5"), Port: 40000},
		&net.UDPAddr{IP: net.ParseIP("1.2.3.4"), Port: 443})

	sTun, _, err := createTunStack(netip.MustParseAddr("10.2.0.1"), nil, 1280)
	if err != nil {
		t.Fatal(err)
	}
	sDev := device.NewDevice(sTun, &memBind{udp: serverEnd},
		device.NewLogger(device.LogLevelError, "[awg-server] "))
	serverCfg := &wgConfig{PrivateKeyHex: serverPriv, PublicKeyHex: clientPub,
		Endpoint: "1.2.3.5:40000", Amnezia: &preset}
	if err := sDev.IpcSet(serverCfg.uapi(false)); err != nil {
		t.Fatal(err)
	}
	if err := sDev.Up(); err != nil {
		t.Fatal(err)
	}

	cTun, cNet, err := createTunStack(netip.MustParseAddr("10.2.0.2"),
		[]netip.Addr{netip.MustParseAddr("10.2.0.1")}, 1280)
	if err != nil {
		t.Fatal(err)
	}
	cDev := device.NewDevice(cTun, &memBind{udp: clientEnd},
		device.NewLogger(device.LogLevelError, "[awg-client] "))
	clientCfg := &wgConfig{PrivateKeyHex: clientPriv, PublicKeyHex: serverPub,
		Endpoint: "1.2.3.4:443", Keepalive: 25, Amnezia: &preset}
	if err := cDev.IpcSet(clientCfg.uapi(false)); err != nil {
		t.Fatal(err)
	}
	if err := cDev.Up(); err != nil {
		t.Fatal(err)
	}
	// Force handshake initiation.
	if udp, err := cNet.DialUDPAddrPort(netip.AddrPort{},
		netip.AddrPortFrom(netip.MustParseAddr("10.2.0.1"), 53)); err == nil {
		udp.Write([]byte{0})
		udp.Close()
	}
	deadline := time.Now().Add(10 * time.Second)
	for time.Now().Before(deadline) {
		if info, err := cDev.IpcGet(); err == nil &&
			strings.Contains(info, "last_handshake_time_sec=") &&
			!strings.Contains(info, "last_handshake_time_sec=0\n") {
			return
		}
		time.Sleep(25 * time.Millisecond)
	}
	t.Fatal("amneziawg handshake never completed")
}

func TestPickAmneziaWinner(t *testing.T) {
	mk := func(id string, ok bool, succ int, rttMs int) amneziaScanResult {
		jc := 0
		if id == "h" || id == "i" || id == "j" {
			jc = 3
		}
		return amneziaScanResult{
			Preset: amneziaPreset{ID: id, Jc: jc}, OK: ok, Success: succ,
			BestRTT: time.Duration(rttMs) * time.Millisecond,
		}
	}
	if _, ok := pickAmneziaWinner([]amneziaScanResult{
		mk("a", false, 0, 0), mk("h", false, 0, 0),
	}); ok {
		t.Fatal("no successes must yield no winner")
	}
	// More successes beats a faster single success.
	w, _ := pickAmneziaWinner([]amneziaScanResult{
		mk("a", true, 1, 100), mk("h", true, 3, 300),
	})
	if w.Preset.ID != "h" {
		t.Fatalf("winner=%s want h (successes)", w.Preset.ID)
	}
	// Equal successes: no-junk A preferred over junk H even when
	// H handshakes somewhat faster (steadier data plane).
	w, _ = pickAmneziaWinner([]amneziaScanResult{
		mk("a", true, 2, 300), mk("h", true, 2, 200),
	})
	if w.Preset.ID != "a" {
		t.Fatalf("winner=%s want a (no-junk preference)", w.Preset.ID)
	}
	// Junk wins when more than twice as fast.
	w, _ = pickAmneziaWinner([]amneziaScanResult{
		mk("a", true, 2, 500), mk("h", true, 2, 200),
	})
	if w.Preset.ID != "h" {
		t.Fatalf("winner=%s want h (junk much faster)", w.Preset.ID)
	}
	// Junk-only success still wins (DPI network fallback).
	w, _ = pickAmneziaWinner([]amneziaScanResult{
		mk("a", false, 0, 0), mk("h", true, 2, 200),
	})
	if w.Preset.ID != "h" {
		t.Fatalf("winner=%s want h (only junk connects)", w.Preset.ID)
	}
}

// v1.49 auto-pick: default automatic on connect, manual letter
// is an override; ranked results put the winner first with
// fallbacks behind it.
func TestAmneziaAutoPickAndRanking(t *testing.T) {
	for _, w := range []string{"", "auto", "AUTO", " auto "} {
		if !isAmneziaAutoPick(w) {
			t.Fatalf("%q should be auto-pick", w)
		}
	}
	for _, w := range []string{"a", "h", "H - Iran 26 May 2026"} {
		if isAmneziaAutoPick(w) {
			t.Fatalf("%q is a manual override, not auto-pick", w)
		}
	}
	mk := func(id string, jc, succ, rttMs int) amneziaScanResult {
		return amneziaScanResult{Preset: amneziaPreset{ID: id, Jc: jc},
			OK: succ > 0, Success: succ,
			BestRTT: time.Duration(rttMs) * time.Millisecond}
	}
	ranked := rankAmneziaResults([]amneziaScanResult{
		mk("h", 3, 1, 200), mk("a", 0, 1, 300), mk("j", 3, 0, 0),
		mk("e", 0, 1, 500),
	})
	if len(ranked) != 3 || ranked[0].Preset.ID != "a" {
		t.Fatalf("ranked = %+v, want no-junk winner a first, 3 total", ranked)
	}
	if ranked[1].Preset.ID != "h" || ranked[2].Preset.ID != "e" {
		t.Fatalf("fallback order = %+v, want h then e", ranked)
	}
	if rankAmneziaResults([]amneziaScanResult{mk("a", 0, 0, 0)}) != nil {
		t.Fatal("no successes must rank nil")
	}
}

// v1.52: preset params exact/untouched; No Junk Jc=0, no jc line.
func TestAmneziaPresetParamsUntouched(t *testing.T) {
	for _, p := range builtinAmneziaPresets() {
		u := p.uapiLines()
		if p.Jc == 0 && strings.Contains(u, "jc=") {
			t.Fatalf("no-junk %s gained jc: %s", p.ID, u)
		}
		if p.Jc != 0 && !strings.Contains(u, "jmax="+fmt.Sprint(p.Jmax)) {
			t.Fatalf("preset %s jmax altered: %s", p.ID, u)
		}
	}
}

// v1.51: measured-fast preset beats speed=0 winner.
func TestRankAmneziaBySpeed(t *testing.T) {
	got := rankAmneziaResults([]amneziaScanResult{
		{Preset: amneziaPreset{ID: "a"}, OK: true, Success: 1,
			BestRTT: 100 * time.Millisecond, SpeedKbps: 0},
		{Preset: amneziaPreset{ID: "e"}, OK: true, Success: 1,
			BestRTT: 188 * time.Millisecond, SpeedKbps: 9000},
	})
	if len(got) == 0 || got[0].Preset.ID != "e" {
		t.Fatalf("ranked = %+v, want e first", got)
	}
}

func TestAutoPickPresetOrderIranReachable(t *testing.T) {
	ordered := autoPickPresetOrder(builtinAmneziaPresets())
	want := []string{"a", "h", "j", "e", "b", "i", "f", "g", "c", "d"}
	if len(ordered) != len(want) {
		t.Fatalf("len=%d want %d", len(ordered), len(want))
	}
	for i, id := range want {
		if ordered[i].ID != id {
			t.Fatalf("ordered[%d]=%s want %s (full=%v)", i, ordered[i].ID, id, ordered)
		}
	}
}
