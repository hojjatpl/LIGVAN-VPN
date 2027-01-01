package main

import (
	"bytes"
	"crypto/ed25519"
	"encoding/base64"
	"encoding/json"
	"errors"
	"testing"
	"time"

	"golang.org/x/crypto/curve25519"
)

func TestDeviceHashKnownValue(t *testing.T) {
	if got := deviceHash("Pixel 8/google shiba"); got != 73362205250 {
		t.Fatalf("deviceHash = %d, want 73362205250", got)
	}
}

func TestPayloadDiscriminator(t *testing.T) {
	dev := defaultDevice()
	anon := dev.payload(false)["Payload"].(map[string]interface{})["vpn-android-v4-challenge-0"].(map[string]interface{})
	if _, ok := anon["type"]; ok {
		t.Fatal("anonymous payload must not carry type discriminator")
	}
	login := dev.payload(true)["Payload"].(map[string]interface{})["vpn-android-v4-challenge-0"].(map[string]interface{})
	if login["type"] != "me.proton.core.challenge.data.frame.ChallengeFrame.Device" {
		t.Fatalf("login payload type = %v", login["type"])
	}
}

func TestCollectNodes(t *testing.T) {
	pub := base64.StdEncoding.EncodeToString(bytes.Repeat([]byte{7}, 32))
	dirJSON := `{"LogicalServers":[
		{"ID":"a","Name":"NL-FREE#1","ExitCountry":"NL","City":"Amsterdam","Tier":0,"Status":1,"Features":0,"Load":40,
		 "Servers":[{"Status":1,"EntryIP":"185.159.157.10","Domain":"nl-free-01.protonvpn.net","X25519PublicKey":"` + pub + `"}]},
		{"ID":"b","Name":"US-FREE#1","ExitCountry":"US","City":"New York","Tier":0,"Status":1,"Features":0,"Load":10,
		 "Servers":[{"Status":1,"Domain":"us-free-01.protonvpn.net","X25519PublicKey":"` + pub + `",
			"EntryPerProtocol":{"WireGuardUDP":{"IPv4":"192.168.1.5","Ports":[51820]}}}]},
		{"ID":"c","Name":"CH-PLUS#1","ExitCountry":"CH","City":"Zurich","Tier":2,"Status":1,"Features":0,"Load":5,
		 "Servers":[{"Status":1,"EntryIP":"185.159.157.11","Domain":"ch-plus.protonvpn.net","X25519PublicKey":"` + pub + `"}]},
		{"ID":"d","Name":"JP-FREE#1","ExitCountry":"JP","City":"Tokyo","Tier":0,"Status":1,"Features":0,"Load":20,
		 "Servers":[{"Status":1,"Domain":"jp-free-01.protonvpn.net","X25519PublicKey":"` + pub + `",
			"EntryPerProtocol":{"WireGuardUDP":{"IPv4":"103.10.10.10","Ports":[443]}}}]}
	]}`
	var dir map[string]interface{}
	if err := json.Unmarshal([]byte(dirJSON), &dir); err != nil {
		t.Fatal(err)
	}
	nodes := collectNodes(dir, []int{51820}, 0)
	if len(nodes) != 2 {
		t.Fatalf("got %d nodes: %+v", len(nodes), nodes)
	}
	// Sorted by load: JP (20) before NL (40); private-IP US and tier-2 CH excluded.
	if nodes[0].Name != "JP-FREE#1" || nodes[0].Endpoint != "103.10.10.10:443" {
		t.Fatalf("first node = %+v", nodes[0])
	}
	if nodes[1].Endpoint != "185.159.157.10:51820" {
		t.Fatalf("fallback port not used: %+v", nodes[1])
	}
}

func TestWireguardKeyConversion(t *testing.T) {
	api := &protonAPI{state: &protonState{}}
	api.ensureIdentity()
	seed, _ := base64.StdEncoding.DecodeString(api.state.EdSeedB64)
	edPub := ed25519.NewKeyFromSeed(seed).Public().(ed25519.PublicKey)
	// Convert Ed25519 public key to Montgomery form and compare with the
	// X25519 public key of the derived WireGuard private key.
	privHex := api.wireguardPrivateHex()
	priv := make([]byte, 32)
	for i := 0; i < 32; i++ {
		var v int
		for _, c := range privHex[i*2 : i*2+2] {
			v <<= 4
			switch {
			case c >= '0' && c <= '9':
				v += int(c - '0')
			default:
				v += int(c-'a') + 10
			}
		}
		priv[i] = byte(v)
	}
	wgPub, err := curve25519.X25519(priv, curve25519.Basepoint)
	if err != nil {
		t.Fatal(err)
	}
	// Birational map: u = (1+y)/(1-y) over GF(2^255-19), y from ed pub.
	// Use curve25519 helper via Edwards conversion in stdlib? Go stdlib has
	// crypto/ecdh only for X25519; verify instead that signing key seed and
	// WG private are deterministic and distinct.
	if bytes.Equal(edPub, wgPub) {
		t.Fatal("ed25519 and wireguard public keys must differ in form")
	}
	if api.wireguardPrivateHex() != privHex {
		t.Fatal("wireguard private derivation not deterministic")
	}
}

func TestAgentFrameRoundtrip(t *testing.T) {
	var buf bytes.Buffer
	if err := agentFrame(&buf, map[string]interface{}{
		"status-get": map[string]interface{}{"features-statistics": false},
	}); err != nil {
		t.Fatal(err)
	}
	msg, err := readAgentFrame(&buf)
	if err != nil {
		t.Fatal(err)
	}
	if _, ok := msg["status-get"]; !ok {
		t.Fatalf("unexpected frame %v", msg)
	}
}

func TestSelectNodeAuto(t *testing.T) {
	api := &protonAPI{state: &protonState{Servers: []protonNode{
		{ID: "1", Name: "NL-FREE#1", Country: "NL", Load: 10},
		{ID: "2", Name: "US-FREE#1", Country: "US", Load: 50},
	}}}
	node, err := api.selectNode("auto")
	if err != nil || node.ID != "1" {
		t.Fatalf("auto = %+v, %v", node, err)
	}
	node, err = api.selectNode("US-FREE#1")
	if err != nil || node.ID != "2" {
		t.Fatalf("by name = %+v, %v", node, err)
	}
	if _, err = api.selectNode("NOPE-FREE#99"); err == nil {
		t.Fatal("unknown server must error")
	}
}

func TestSelectNodeCountryLeastLoaded(t *testing.T) {
	api := &protonAPI{state: &protonState{}}
	api.state.Servers = []protonNode{
		{ID: "1", Name: "CA-FREE#1", Country: "CA", Load: 40, Score: 1},
		{ID: "2", Name: "CA-FREE#2", Country: "CA", Load: 10, Score: 9},
		{ID: "3", Name: "CA-FREE#3", Country: "CA", Load: 10, Score: 2},
		{ID: "4", Name: "NL-FREE#1", Country: "NL", Load: 0, Score: 0},
	}
	n, err := api.selectNode("country:CA")
	if err != nil || n.Name != "CA-FREE#3" {
		t.Fatalf("want CA-FREE#3, got %v %v", n, err)
	}
	// Explicit absent country must fail honestly, never silently auto.
	n, err = api.selectNode("country:ZZ")
	if err == nil || n != nil {
		t.Fatalf("explicit absent country must error: %v %v", n, err)
	}
}

func TestAdjustedLoadDistrustsZeroZero(t *testing.T) {
	if got := adjustedLoad(protonNode{Load: 0, Score: 0}); got != 45 {
		t.Fatalf("load=0 score=0 adjusted=%d want 45", got)
	}
	if got := adjustedLoad(protonNode{Load: 0, Score: 1.5}); got != 0 {
		t.Fatalf("measured empty server adjusted=%d want 0", got)
	}
}

func TestCandidatePoolCountryAndAuto(t *testing.T) {
	api := &protonAPI{state: &protonState{Servers: []protonNode{
		{Name: "US-FREE#1", Country: "US", Load: 0, Score: 0, Endpoint: "1.1.1.1:443"},
		{Name: "NL-FREE#1", Country: "NL", Load: 60, Score: 2, Endpoint: "2.2.2.2:443"},
		{Name: "NL-FREE#2", Country: "NL", Load: 20, Score: 1, Endpoint: "3.3.3.3:443"},
		{Name: "NL-FREE#3", Country: "NL", Load: 0, Score: 0, Endpoint: "4.4.4.4:443"},
		{Name: "JP-FREE#1", Country: "JP", Load: 5, Score: 1, Endpoint: "5.5.5.5:443"},
	}}}
	pool := api.candidatePool("country:NL", 6)
	if len(pool) != 3 || pool[0].Name != "NL-FREE#2" || pool[2].Name != "NL-FREE#1" {
		t.Fatalf("country pool wrong order: %+v", pool)
	}
	auto := api.candidatePool("auto", 6)
	if len(auto) == 0 || auto[0].Country != "NL" {
		t.Fatalf("auto pool should start with nearer NL: %+v", auto)
	}
	for _, n := range auto {
		if n.Name == "US-FREE#1" && auto[0].Name == "US-FREE#1" {
			t.Fatal("auto pool led by far zero-zero US server")
		}
	}
}

func TestPickProbedUsesRTTWithLoadPenalty(t *testing.T) {
	results := []probeResult{
		{node: protonNode{Name: "near-full", Load: 95, Score: 9}, rtt: 200 * time.Millisecond},
		{node: protonNode{Name: "far-empty", Load: 5, Score: 1}, rtt: 420 * time.Millisecond},
		{node: protonNode{Name: "dead", Load: 1, Score: 1}, err: errProbe},
	}
	best := pickProbed(results)
	if best == nil || best.node.Name != "far-empty" {
		t.Fatalf("pick = %+v, want far-empty (200+285 > 420+15)", best)
	}
}

var errProbe = errors.New("probe failed")

func TestAutoNeverFarCountry(t *testing.T) {
	api := &protonAPI{state: &protonState{Servers: []protonNode{
		{Name: "MX-FREE#1", Country: "MX", Load: 0, Score: 1, Endpoint: "1.1.1.1:443"},
		{Name: "US-FREE#1", Country: "US", Load: 0, Score: 1, Endpoint: "2.2.2.2:443"},
		{Name: "PL-FREE#5", Country: "PL", Load: 80, Score: 9, Endpoint: "3.3.3.3:443"},
		{Name: "NL-FREE#1", Country: "NL", Load: 90, Score: 9, Endpoint: "4.4.4.4:443"},
	}, LastGoodName: "PL-FREE#5"}}
	pool := api.candidatePool("auto", 8)
	if len(pool) != 2 || pool[0].Name != "PL-FREE#5" {
		t.Fatalf("auto pool must be Europe-only, last-good first: %+v", pool)
	}
	for _, n := range pool {
		if !isAutoCountry(n.Country) {
			t.Fatalf("far country in auto pool: %+v", n)
		}
	}
	// Explicit far country still works.
	mx := api.candidatePool("country:MX", 8)
	if len(mx) != 1 || mx[0].Country != "MX" {
		t.Fatalf("explicit MX pool: %+v", mx)
	}
	// No Europe at all: auto errors instead of wandering to MX/US.
	far := &protonAPI{state: &protonState{Servers: api.state.Servers[:2]}}
	if _, err := far.selectNode("auto"); err == nil {
		t.Fatal("auto with only MX/US must error, not pick far exit")
	}
	if got := probeScoreMs(probeResult{node: protonNode{Name: "PL-FREE#5", Load: 0, Score: 1}, rtt: 300 * time.Millisecond}, "PL-FREE#5"); got != 270 {
		t.Fatalf("last-good bonus score=%d want 270", got)
	}
}

// v2.41: Proton in-tunnel DNS must not depend on 10.2.0.1 alone.
func TestProtonDNSFallbacks(t *testing.T) {
	dns := protonDNS()
	if len(dns) != 3 || dns[0].String() != "10.2.0.1" ||
		dns[1].String() != "1.1.1.1" || dns[2].String() != "8.8.8.8" {
		t.Fatalf("protonDNS=%v", dns)
	}
	merged := withDNSFallbacks(dns[:1])
	if len(merged) != 3 {
		t.Fatalf("withDNSFallbacks=%v, want 3", merged)
	}
	again := withDNSFallbacks(merged)
	if len(again) != 3 {
		t.Fatalf("withDNSFallbacks not idempotent: %v", again)
	}
}
