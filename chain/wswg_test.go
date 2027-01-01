package main

import (
	"encoding/base64"
	"net/netip"
	"strings"
	"testing"
	"time"
)

func TestWSWGKeypairGeneratedAndDerived(t *testing.T) {
	priv, pub, generated, err := wsWGKeypair("")
	if err != nil || !generated {
		t.Fatalf("generate: generated=%v err=%v", generated, err)
	}
	raw, err := base64.StdEncoding.DecodeString(priv)
	if err != nil || len(raw) != 32 {
		t.Fatalf("private key shape: %v %d", err, len(raw))
	}
	if raw[0]&7 != 0 || raw[31]&128 != 0 || raw[31]&64 == 0 {
		t.Fatal("private key not clamped")
	}
	priv2, pub2, generated2, err := wsWGKeypair(priv)
	if err != nil || generated2 || priv2 != priv || pub2 != pub {
		t.Fatalf("derive mismatch: %v %v", generated2, err)
	}
	if _, _, _, err := wsWGKeypair("not-base64!!"); err == nil {
		t.Fatal("bad supplied key accepted")
	}
}

func TestParseWSWGInitEnvelopes(t *testing.T) {
	psk := testKey(9)
	for _, body := range []string{
		`{"data":{"config":{"PresharedKey":"` + psk + `","AllowedIPs":"0.0.0.0/0","AllowedIPsV6":"::/0","HashedCIDR":["100.64.0.0/10"],"HashedCIDRv6":["fd00::/8"]}}}`,
		`{"config":{"PresharedKey":"` + psk + `","AllowedIPs":"0.0.0.0/0","HashedCIDR":["100.64.0.0/10"]}}`,
	} {
		reg, err := parseWSWGInit([]byte(body))
		if err != nil {
			t.Fatalf("parse %s: %v", body, err)
		}
		if reg.PresharedKey != psk || len(reg.HashedCIDR) != 1 ||
			reg.HashedCIDR[0] != "100.64.0.0/10" {
			t.Fatalf("bad registration %+v", reg)
		}
	}
	if _, err := parseWSWGInit([]byte(
		`{"errorCode":701,"errorMessage":"bad session"}`)); err == nil ||
		!strings.Contains(err.Error(), "701") {
		t.Fatalf("error envelope not surfaced: %v", err)
	}
	if _, err := parseWSWGInit([]byte(
		`{"data":{"config":{"PresharedKey":"AA==","HashedCIDR":["100.64.0.0/10"]}}}`)); err == nil {
		t.Fatal("short preshared key accepted")
	}
}

func TestWSWGInitBodyHasNoSecretFields(t *testing.T) {
	v := wsWGInitBody(testKey(4), "device-1", false)
	if v.Get("wg_pubkey") == "" || v.Get("device_id") != "device-1" ||
		v.Get("platform") != "android" || v.Get("app_version") == "" ||
		v.Get("force_init") != "" {
		t.Fatalf("bad init body %v", v)
	}
	if wsWGInitBody(testKey(4), "device-1", true).Get("force_init") != "1" {
		t.Fatal("force_init missing")
	}
}

func TestParseWSWGServerListFreeVsPremium(t *testing.T) {
	body := []byte(`{"data":[
		{"country_code":"CA","premium_only":0,"groups":[
			{"city":"Toronto","pro":0,"health":20,"wg_pubkey":"` + testKey(5) + `",
			 "nodes":[{"hostname":"ca-tor.example","ip":"1.2.3.4","ip3":"5.6.7.8","health":10},
			          {"hostname":"ca-drain.example","ip3":"5.6.7.9","fd":1}]},
			{"city":"Pro City","pro":1,"health":5,"wg_pubkey":"` + testKey(6) + `",
			 "hosts":[{"hostname":"ca-pro.example","ip3":"9.9.9.9"}]}
		]},
		{"country_code":"NL","premium_only":0,"groups":[
			{"city":"Amsterdam","pro":0,"health":30,"wg_pubkey":"` + testKey(7) + `",
			 "hosts":[{"hostname":"nl.example","ip":"8.8.4.4"}]}
		]},
		{"country_code":"DE","premium_only":1,"groups":[
			{"city":"Frankfurt","pro":0,"wg_pubkey":"` + testKey(8) + `",
			 "hosts":[{"hostname":"de.example","ip3":"8.8.8.8"}]}
		]}
	]}`)
	free, err := parseWSWGServerList(body, false)
	if err != nil {
		t.Fatal(err)
	}
	if len(free) != 2 {
		t.Fatalf("free hosts=%d %+v", len(free), free)
	}
	if free[0].IP3 != "5.6.7.8" || free[0].Country != "CA" {
		t.Fatalf("ip3 not preferred: %+v", free[0])
	}
	premium, err := parseWSWGServerList(body, true)
	if err != nil || len(premium) != 4 {
		t.Fatalf("premium hosts=%d err=%v", len(premium), err)
	}
	ca := wsWGCandidates(free, "CA")
	if len(ca) != 1 || ca[0].Hostname != "ca-tor.example" {
		t.Fatalf("country candidates %+v", ca)
	}
}

func TestWSWGDeriveAddressInRange(t *testing.T) {
	_, pub, _, err := wsWGKeypair("")
	if err != nil {
		t.Fatal(err)
	}
	addr, err := wsWGDeriveAddress(pub, []string{"fd00::/8", "100.64.0.0/10"})
	if err != nil {
		t.Fatal(err)
	}
	if !netip.MustParsePrefix("100.64.0.0/10").Contains(addr) {
		t.Fatalf("derived %s outside hashed CIDR", addr)
	}
	// Official-app test vector (WireguardUtilTest / PHP parity).
	vec, err := wsWGDeriveAddress("YWJjZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXoxMjM0NTY=",
		[]string{"100.64.0.0/10"})
	if err != nil || vec.String() != "100.85.39.230" {
		t.Fatalf("official vector: %s err=%v", vec, err)
	}
	again, err := wsWGDeriveAddress(pub, []string{"100.64.0.0/10"})
	if err != nil || again != addr {
		t.Fatalf("derivation not deterministic: %s vs %s (%v)", addr, again, err)
	}
}

func TestWSWGCachePreservesProxyAndWG(t *testing.T) {
	path := t.TempDir() + "/ws-cache.json"
	wsSaveCache(path, wsCache{
		Plan: wsPlan{Status: 1}, User: "u", Pass: "p",
		Hosts: []wsHost{{Country: "NL", Hostname: "nl.example", Load: 1}},
	})
	wsSaveCache(path, wsCache{WG: &wsWGCache{
		PubKeyHash: "abc",
		Hosts:      []wsWGHost{{Country: "CA", IP3: "5.6.7.8", WGPubKey: testKey(5)}},
	}})
	c, ok := wsLoadCache(path)
	if !ok || c.User != "u" || c.WG == nil || c.WG.PubKeyHash != "abc" {
		t.Fatalf("merge failed %+v ok=%v", c, ok)
	}
	wsSaveCache(path, wsCache{
		Plan: wsPlan{Status: 1}, User: "u2", Pass: "p2",
		Hosts: []wsHost{{Country: "CA", Hostname: "ca.example", Load: 2}},
	})
	c, ok = wsLoadCache(path)
	if !ok || c.User != "u2" || c.WG == nil {
		t.Fatalf("wg cache wiped by proxy save %+v ok=%v", c, ok)
	}
}

func TestWSWGPortOrderCachedFirst(t *testing.T) {
	// v1.51: rate-limited 123 cached must NOT lead by default.
	got := wsWGPortOrder(123)
	if len(got) != len(wsWGPorts) || got[0] != 443 {
		t.Fatalf("default order should lead 443: %v", got)
	}
	if got[len(got)-2] != 123 || got[len(got)-1] != 53 {
		t.Fatalf("123/53 must be last resorts: %v", got)
	}
	seen := map[int]bool{}
	for _, p := range got {
		if seen[p] {
			t.Fatalf("duplicate port %v", got)
		}
		seen[p] = true
	}
	if wsWGPortOrder(0)[0] != 443 {
		t.Fatal("default order changed")
	}
}

func TestWSReservedIPv4(t *testing.T) {
	for _, ip := range []string{"198.18.0.2", "100.64.1.1", "240.0.0.1"} {
		if !wsReservedIPv4(netip.MustParseAddr(ip)) {
			t.Fatalf("%s should be reserved", ip)
		}
	}
	for _, ip := range []string{"10.2.0.1", "1.1.1.1", "149.88.98.161"} {
		if wsReservedIPv4(netip.MustParseAddr(ip)) {
			t.Fatalf("%s should not be reserved", ip)
		}
	}
}

func TestWSNearRankAndPortPenalty(t *testing.T) {
	if wsNearRank("GB") >= wsNearRank("CA") {
		t.Fatal("GB must rank nearer than CA for auto selection")
	}
	if wsCountryPenaltyMs("CA") <= wsCountryPenaltyMs("GB") {
		t.Fatal("far country must carry a larger auto penalty")
	}
	if wsPortPenaltyMs(53) <= wsPortPenaltyMs(123) || wsPortPenaltyMs(123) <= wsPortPenaltyMs(80) || wsPortPenaltyMs(443) != 0 {
		t.Fatal("rate-limited 53/123/80 must be penalised, 443 not")
	}
	// A cached throttled port must not jump ahead of fast ports.
	order := wsWGPortOrder(53)
	if order[0] == 53 {
		t.Fatalf("cached 53 jumped the queue: %v", order)
	}
	if order[len(order)-1] != 53 {
		t.Fatalf("53 should be last resort: %v", order)
	}
}

// v1.40 phone log: 123/443/1194 dead, 65142 answered after 16s.
// Learned order must lead with the proven port next time and push
// recently-dead ports behind unknown ones.
func TestWSWGPortOrderLearned(t *testing.T) {
	now := time.Now().Unix()
	stats := map[string]*wsPortStat{
		"123":   {Fail: 1, LastFail: now},
		"443":   {Fail: 1, LastFail: now},
		"1194":  {Fail: 1, LastFail: now},
		"65142": {OK: 1, LastOK: now},
	}
	got := wsWGPortOrderLearned(65142, stats)
	if got[0] != 65142 {
		t.Fatalf("proven port not first: %v", got)
	}
	pos := map[int]int{}
	for i, p := range got {
		pos[p] = i
	}
	if pos[123] < pos[65142] {
		t.Fatalf("dead port ahead of proven: %v", got)
	}
	// Dead ports still present (network may change), throttled last.
	if len(got) != len(wsWGPorts) {
		t.Fatalf("ports dropped: %v", got)
	}
	if got[len(got)-1] != 123 && got[len(got)-1] != 53 {
		t.Fatalf("rate-limited ports should stay last: %v", got)
	}
	// Even without a cached port, learned success leads.
	if wsWGPortOrderLearned(0, stats)[0] != 65142 {
		t.Fatalf("learned success should lead: %v", wsWGPortOrderLearned(0, stats))
	}
}

func TestWSWGCandidatesAutoNearestFirst(t *testing.T) {
	hosts := []wsWGHost{
		{Hostname: "gb1", Country: "GB", Health: 1},
		{Hostname: "gb2", Country: "GB", Health: 2},
		{Hostname: "tr1", Country: "TR", Health: 90},
		{Hostname: "de1", Country: "DE", Health: 50},
		{Hostname: "us1", Country: "US", Health: 1},
	}
	got := wsWGCandidates(hosts, "AUTO")
	if len(got) == 0 || got[0].Country != "TR" || got[1].Country != "DE" {
		t.Fatalf("auto order = %+v, want TR,DE first", got)
	}
	got = wsWGCandidates(hosts, "GB")
	if len(got) != 2 || got[0].Hostname != "gb1" {
		t.Fatalf("GB candidates = %+v", got)
	}
}

func TestWSWGCandidatesAutoPool16Max2PerCountry(t *testing.T) {
	var hosts []wsWGHost
	for _, cc := range []string{"TR", "AE", "DE", "NL", "FR", "CH", "AT", "PL", "GB", "SE"} {
		for i := 0; i < 3; i++ {
			hosts = append(hosts, wsWGHost{Hostname: cc + string(rune('a'+i)), Country: cc, Health: i})
		}
	}
	got := wsWGCandidates(hosts, "AUTO")
	if len(got) != 16 {
		t.Fatalf("auto pool = %d, want 16", len(got))
	}
	per := map[string]int{}
	for _, h := range got {
		per[h.Country]++
		if per[h.Country] > 2 {
			t.Fatalf("country %s has %d in pool", h.Country, per[h.Country])
		}
	}
	if got[0].Country != "TR" {
		t.Fatalf("pool starts %s, want TR", got[0].Country)
	}
}

func TestWSWGPortOrderAmnezia(t *testing.T) {
	got := wsWGPortOrderAmnezia(123)
	want := []int{443, 65142, 1194, 80, 123, 53}
	for i, p := range want {
		if got[i] != p {
			t.Fatalf("amnezia port order = %v, want %v", got, want)
		}
	}
	// Adaptive (1.49): a proven port leads even without cache —
	// on a network where 65142 handshaked and 443/80 are unknown,
	// proven-first avoids dead rounds; 443/80 follow for recheck.
	stats := map[string]*wsPortStat{"65142": {OK: 1, LastOK: time.Now().Unix()}}
	got = wsWGPortOrderAmnezia(0, stats)
	if got[0] != 65142 || got[1] != 443 {
		t.Fatalf("amnezia learned order = %v, want proven 65142 first", got)
	}
	seen := map[int]bool{}
	for _, p := range got {
		if seen[p] {
			t.Fatalf("duplicate port in %v", got)
		}
		seen[p] = true
	}
}

func TestWSConnectOrderSkipsSpeedFailed(t *testing.T) {
	winners := []wsCandidate{
		{name: "bad", speedTested: true, speedKbps: 0},
		{name: "good", speedTested: true, speedKbps: 5000},
		{name: "untested"},
	}
	got := wsConnectOrder(winners)
	if len(got) != 2 || got[0].name != "good" || got[1].name != "untested" {
		t.Fatalf("connect order = %+v, want good,untested", got)
	}
	// All failed: one best-handshake attempt, never cached (onWin gate).
	got = wsConnectOrder(winners[:1])
	if len(got) != 1 || !wsSpeedFailed(got[0]) {
		t.Fatalf("all-failed order = %+v", got)
	}
	if wsSpeedFailed(wsCandidate{}) {
		t.Fatal("untested candidate must not count as speed-failed")
	}
}

// v1.49: adaptive Amnezia port order must be fast on BOTH
// networks — 443/80 first where they work (Alireza), proven
// 65142 first where 443/80 repeatedly die (Hojjat), with demoted
// ports rechecked after a day, not every connect.
func TestWSWGPortOrderAmneziaAdaptiveBothNetworks(t *testing.T) {
	now := time.Now()
	// First ever (v1.51): 443,65142,1194,80,123,53.
	got := wsWGPortOrderAmneziaAt(0, nil, now)
	if got[0] != 443 || got[1] != 65142 || got[4] != 123 || got[5] != 53 {
		t.Fatalf("first-ever order = %v, want 443,65142,...,123,53", got)
	}
	// Hojjat: 443/80 dead recently, 65142 proven + cached.
	stats := map[string]*wsPortStat{
		"443":   {Fail: 3, LastFail: now.Unix()},
		"80":    {Fail: 3, LastFail: now.Unix()},
		"65142": {OK: 2, LastOK: now.Unix()},
	}
	got = wsWGPortOrderAmneziaAt(65142, stats, now)
	if got[0] != 65142 {
		t.Fatalf("hojjat order = %v, want 65142 first", got)
	}
	pos := map[int]int{}
	for i, p := range got {
		pos[p] = i
	}
	if pos[443] < pos[1194] || pos[80] < pos[1194] || pos[123] < pos[80] || pos[53] != len(got)-1 {
		t.Fatalf("dead 443/80 not demoted behind unknown ports: %v", got)
	}
	// Alireza: 443 proven leads.
	stats = map[string]*wsPortStat{"443": {OK: 2, LastOK: now.Unix()}}
	got = wsWGPortOrderAmneziaAt(443, stats, now)
	if got[0] != 443 {
		t.Fatalf("alireza order = %v, want 443 first", got)
	}
	// 443 dead but 80 proven: 80 leads.
	stats = map[string]*wsPortStat{
		"443": {Fail: 2, LastFail: now.Unix()},
		"80":  {OK: 1, LastOK: now.Unix()},
	}
	if got = wsWGPortOrderAmneziaAt(80, stats, now); got[0] != 80 {
		t.Fatalf("80-proven order = %v, want 80 first", got)
	}
	// Periodic re-check: demotion expires after a day.
	stats = map[string]*wsPortStat{
		"443": {Fail: 3, LastFail: now.Add(-25 * time.Hour).Unix()},
		"80":  {Fail: 3, LastFail: now.Add(-25 * time.Hour).Unix()},
	}
	got = wsWGPortOrderAmneziaAt(0, stats, now)
	if got[0] != 443 || got[1] != 65142 {
		t.Fatalf("recheck order = %v, want default priority back", got)
	}
}

// v1.49: auto probing expands near -> Europe -> far only when
// nearer tiers gave no handshake; manual country is one tier.
func TestWSNearTiersNearBeforeFar(t *testing.T) {
	hosts := []wsWGHost{
		{Hostname: "ca1", Country: "CA"}, {Hostname: "gb1", Country: "GB"},
		{Hostname: "de1", Country: "DE"}, {Hostname: "ch1", Country: "CH"},
		{Hostname: "us1", Country: "US"}, {Hostname: "tr1", Country: "TR"},
	}
	tiers := wsNearTiers(hosts, true)
	if len(tiers) != 3 {
		t.Fatalf("tiers = %v, want 3", tiers)
	}
	for _, h := range tiers[0] {
		if wsNearRank(h.Country) > 5 {
			t.Fatalf("far host %s in near tier", h.Hostname)
		}
	}
	if len(tiers[0]) != 3 || tiers[1][0].Country != "GB" ||
		len(tiers[2]) != 2 {
		t.Fatalf("tiers = %+v, want near3/GB/far2", tiers)
	}
	if got := wsNearTiers(hosts, false); len(got) != 1 || len(got[0]) != len(hosts) {
		t.Fatalf("manual tiers = %v, want single tier", got)
	}
}

// v1.49: recently-failed hosts are excluded (TTL), and a
// just-failed last-good is never usable for fast path/fallback.
func TestWSFailedHostExclusionAndLastGoodGate(t *testing.T) {
	now := time.Now()
	failed := map[string]int64{
		"ca-bad": now.Unix(),
		"de-old": now.Add(-wsFailedHostTTL - time.Minute).Unix(),
	}
	hosts := []wsWGHost{{Hostname: "ca-bad", Country: "CA"},
		{Hostname: "de-old", Country: "DE"}, {Hostname: "ch1", Country: "CH"}}
	kept, gone := wsFilterExcludedHosts(hosts, failed, now)
	if len(kept) != 2 || len(gone) != 1 || gone[0] != "ca-bad" {
		t.Fatalf("kept=%v gone=%v", kept, gone)
	}
	last := &wsLastGood{Hostname: "ca-bad", Country: "CA", Port: 65142}
	if wsLastGoodUsable(last, failed, now) {
		t.Fatal("just-failed last-good must not be usable")
	}
	last.Hostname = "ch1"
	if !wsLastGoodUsable(last, failed, now) {
		t.Fatal("healthy last-good should be usable")
	}
}

// v1.49: last-good is written only after traffic verification;
// failure excludes + invalidates persistently (cache merge must
// not resurrect it), and a later verified connect clears the
// exclusion persistently.
func TestWSWGCacheHooksCacheOnlyAfterVerify(t *testing.T) {
	path := t.TempDir() + "/ws-cache.json"
	cache := &wsWGCache{PubKeyHash: "x"}
	wsSaveCache(path, wsCache{WG: cache})
	hooks := wsWGCacheHooks(path, cache, nil)
	cand := wsCandidate{name: "de-1", country: "DE", rtt: 200 * time.Millisecond, speedTested: true, speedKbps: 8000}
	// Before verification: nothing cached.
	if c, _ := wsLoadCacheRaw(path); c.WG.Last != nil {
		t.Fatalf("last-good cached before verification: %+v", c.WG.Last)
	}
	hooks.onVerified(cand, 65142)
	c, _ := wsLoadCacheRaw(path)
	if c.WG.Last == nil || c.WG.Last.Hostname != "de-1" || c.WG.Port != 65142 {
		t.Fatalf("verified candidate not cached: %+v", c.WG)
	}
	// Failure: excluded + invalidated, and merge must not revive it.
	hooks.onFailed(cand, 65142, errTest)
	c, _ = wsLoadCacheRaw(path)
	if c.WG.Last != nil {
		t.Fatalf("failed last-good resurrected by merge: %+v", c.WG.Last)
	}
	if !wsHostExcluded(c.WG.FailedHosts, "de-1", time.Now()) {
		t.Fatalf("failed host not excluded persistently: %v", c.WG.FailedHosts)
	}
	// A later verified connect on the same host clears exclusion.
	hooks.onVerified(cand, 65142)
	c, _ = wsLoadCacheRaw(path)
	if wsHostExcluded(c.WG.FailedHosts, "de-1", time.Now()) {
		t.Fatalf("exclusion not cleared after verified connect: %v", c.WG.FailedHosts)
	}
	if c.WG.Last == nil || c.WG.Last.Hostname != "de-1" {
		t.Fatalf("last-good not re-cached after verification: %+v", c.WG.Last)
	}
	// Slow verified candidate is never cached as last-good.
	slow := wsCandidate{name: "gb-slow", country: "GB", rtt: 942 * time.Millisecond}
	hooks.onVerified(slow, 123)
	c, _ = wsLoadCacheRaw(path)
	if c.WG.Last != nil {
		t.Fatalf("slow winner cached as last-good: %+v", c.WG.Last)
	}
}

var errTest = &testError{"boom"}

type testError struct{ s string }

func (e *testError) Error() string { return e.s }

// v1.50: every probe path builds the identical device config;
// the speed probe can never diverge from the handshake probe.
func TestProbeDeviceUAPIEquivalence(t *testing.T) {
	preset := selectAmneziaPreset(builtinAmneziaPresets(), "b")
	cfg := &wgConfig{PrivateKeyHex: "aa", PublicKeyHex: "bb",
		PresharedKeyHex: "cc", Endpoint: "1.2.3.4:123",
		Keepalive: 10, Amnezia: &preset}
	if probeDeviceUAPI(cfg) != cfg.uapi(false) {
		t.Fatal("probe uapi diverges from connect uapi")
	}
	for _, want := range []string{"private_key=aa", "public_key=bb",
		"preshared_key=cc", "endpoint=1.2.3.4:123",
		"persistent_keepalive_interval=10", "s1=29"} {
		if !strings.Contains(probeDeviceUAPI(cfg), want) {
			t.Fatalf("probe uapi missing %q:\n%s", want, probeDeviceUAPI(cfg))
		}
	}
}

// v1.50: verified combo reuse window + country/exclusion gates.
func TestWSVerifiedComboFresh(t *testing.T) {
	now := time.Now()
	last := &wsLastGood{Hostname: "ch-1", Country: "CH", Port: 443,
		PresetID: "b", SpeedKbps: 8000, SavedAt: now.Add(-time.Hour).Unix()}
	noSpeed := *last
	noSpeed.SpeedKbps = 0
	if wsVerifiedComboFresh(&noSpeed, nil, "", now) {
		t.Fatal("speed=0 combo must never be reused")
	}
	if !wsVerifiedComboFresh(last, nil, "", now) {
		t.Fatal("fresh near combo should be reusable")
	}
	if wsVerifiedComboFresh(last, nil, "DE", now) {
		t.Fatal("manual country mismatch must rescan")
	}
	stale := *last
	stale.SavedAt = now.Add(-7 * time.Hour).Unix()
	if wsVerifiedComboFresh(&stale, nil, "", now) {
		t.Fatal("stale combo must rescan")
	}
	failed := map[string]int64{"ch-1": now.Unix()}
	if wsVerifiedComboFresh(last, failed, "", now) {
		t.Fatal("excluded combo must not be reused")
	}
	far := *last
	far.Country = "CA"
	if wsVerifiedComboFresh(&far, nil, "", now) {
		t.Fatal("far combo must not short-circuit auto")
	}
}

// v1.50: fallback order winner -> runner-up -> (TCP by caller);
// hint only when scan found nothing; deduped, bounded at 2.
func TestAmneziaFallbackOrder(t *testing.T) {
	mk := func(id string) amneziaScanResult {
		return amneziaScanResult{Preset: amneziaPreset{ID: id}, OK: true}
	}
	got := amneziaFallbackPresets(
		[]amneziaScanResult{mk("b"), mk("b"), mk("g"), mk("h")}, nil)
	if len(got) != 2 || got[0].ID != "b" || got[1].ID != "g" {
		t.Fatalf("fallback = %+v, want [b g]", got)
	}
	hint := amneziaPreset{ID: "h"}
	got = amneziaFallbackPresets(nil, &hint)
	if len(got) != 1 || got[0].ID != "h" {
		t.Fatalf("hint fallback = %+v, want [h]", got)
	}
	if amneziaFallbackPresets(nil, nil) != nil {
		t.Fatal("no ranked and no hint must be empty (TCP next)")
	}
}

// v1.51: speed=0 verified candidate is not cached; measured one is.
func TestWSWGCacheHooksSpeedZeroGate(t *testing.T) {
	path := t.TempDir() + "/ws-cache.json"
	cache := &wsWGCache{PubKeyHash: "x"}
	wsSaveCache(path, wsCache{WG: cache})
	hooks := wsWGCacheHooks(path, cache, nil)
	hooks.onVerified(wsCandidate{name: "nl-1", country: "NL",
		rtt: 190 * time.Millisecond, speedTested: true, speedKbps: 0}, 123)
	if c, _ := wsLoadCacheRaw(path); c.WG.Last != nil {
		t.Fatalf("speed=0 combo cached: %+v", c.WG.Last)
	}
	hooks.onVerified(wsCandidate{name: "fr-1", country: "FR",
		rtt: 188 * time.Millisecond, speedTested: true, speedKbps: 9000}, 80)
	c, _ := wsLoadCacheRaw(path)
	if c.WG.Last == nil || c.WG.Last.Hostname != "fr-1" || c.WG.Last.SpeedKbps != 9000 {
		t.Fatalf("measured combo not cached: %+v", c.WG.Last)
	}
}

// v1.51: plain-WG blocked cooldown round-trips through cache merge.
func TestWSPlainWGCooldown(t *testing.T) {
	path := t.TempDir() + "/ws-cache.json"
	now := time.Now()
	if wsPlainWGCoolingDown(path, now) {
		t.Fatal("no cache must not cool down")
	}
	wsMarkPlainWGBlocked(path, now)
	if !wsPlainWGCoolingDown(path, now.Add(time.Hour)) {
		t.Fatal("cooldown should be active")
	}
	if wsPlainWGCoolingDown(path, now.Add(wsPlainWGCooldown+time.Hour)) {
		t.Fatal("cooldown should expire")
	}
	if !wsPlainWGBlockedError(errString("هیچ سرور WireGuard مستقیم جواب نداد (هندشیک UDP رد شد)")) {
		t.Fatal("no-handshake error must count as blocked")
	}
}

type errString string

func (e errString) Error() string { return string(e) }

// v1.52: totallyacdn proxy hosts never enter WG/Amnezia list/cache.
func TestWGHostsExcludeTotallyacdn(t *testing.T) {
	body := []byte(`{"data":[{"country_code":"DE","premium_only":0,"groups":[
		{"city":"Frankfurt","pro":0,"health":10,"wg_pubkey":"` + testKey(9) + `",
		 "hosts":[{"hostname":"de-040.totallyacdn.com","ip3":"146.70.62.66"},
		          {"hostname":"de-038.whiskergalaxy.com","ip3":"166.88.126.33"}]}]}]}`)
	hosts, err := parseWSWGServerList(body, false)
	if err != nil || len(hosts) != 1 || hosts[0].Hostname != "de-038.whiskergalaxy.com" {
		t.Fatalf("hosts=%+v err=%v", hosts, err)
	}
	// Poisoned cache purge + partial save must not wipe WG hosts.
	dir := t.TempDir()
	path := dir + "/cache.json"
	wsSaveCache(path, wsCache{User: "u", WG: &wsWGCache{PubKeyHash: "h",
		Hosts: []wsWGHost{{Hostname: "nl-046.totallyacdn.com"}, {Hostname: "nl-046.whiskergalaxy.com"}}}})
	c, ok := wsLoadCacheRaw(path)
	if !ok || len(c.WG.Hosts) != 1 || c.WG.Hosts[0].Hostname != "nl-046.whiskergalaxy.com" {
		t.Fatalf("purge failed: %+v", c.WG)
	}
	wsSaveCache(path, wsCache{WG: &wsWGCache{PlainWGBlockedUntil: 9999999999}})
	c, _ = wsLoadCacheRaw(path)
	if len(c.WG.Hosts) != 1 || c.WG.PubKeyHash != "h" {
		t.Fatalf("partial save wiped WG hosts: %+v", c.WG)
	}
}

// v2.37: scan port order 65142 first (answered on both
// networks while 80/443 handshaked nothing), proven leads,
// recently-failed demoted.
func TestAmneziaScanPortOrder(t *testing.T) {
	got := wsAmneziaScanPortOrder(0, nil)
	want := []int{65142, 443, 80, 123, 1194, 53}
	for i := range want {
		if got[i] != want[i] {
			t.Fatalf("order=%v want %v", got, want)
		}
	}
	now := time.Now().Unix()
	stats := map[string]*wsPortStat{"65142": {LastOK: now}}
	if got := wsAmneziaScanPortOrder(0, stats); got[0] != 65142 || got[1] != 443 {
		t.Fatalf("proven-first order=%v", got)
	}
}

func TestCandidatePoolsBeyondFiveSameCountry(t *testing.T) {
	var wg []wsWGHost
	var tcp []wsHost
	var moz []mozServer
	for i := 0; i < 20; i++ {
		wg = append(wg, wsWGHost{Hostname: "de-wg", Country: "DE", Health: i})
		tcp = append(tcp, wsHost{Hostname: "de-tcp", Country: "DE", Load: i})
		moz = append(moz, mozServer{Country: "DE", Host: "de" + string(rune('a'+i)) + ".m1.fastly-masque.net", Port: 2499})
	}
	if got := wsWGCandidates(wg, "DE"); len(got) != 12 {
		t.Fatalf("WG same-country pool=%d want 12", len(got))
	}
	if got := wsCandidates(tcp, "DE"); len(got) != 12 {
		t.Fatalf("TCP same-country pool=%d want 12", len(got))
	}
	if got := mozCandidates(moz, "DE"); len(got) != 12 {
		t.Fatalf("Mozilla same-country pool=%d want 12", len(got))
	}
}
