package main

// AmneziaWG anti-censorship presets for the Windscribe WireGuard exit,
// following the official Windscribe Android app (GPL-2.0):
//
//   - presets are fetched live from the Windscribe API
//     (UnblockWgParams, session-authenticated; the app syncs them on
//     start and Windscribe updates them server-side without an app
//     update), cached in the private 0600 cache file, and only then
//     fall back to the built-in presets below;
//   - the built-in presets mirror AmneziaPreset.kt in the official
//     app: all ten share S1=29, S2=87, S3=S4=0 and the same magic
//     headers H1-H4 (the values the Windscribe servers expect), and
//     differ only in client-side junk (Jc/Jmin/Jmax) and special
//     junk injections I1-I5. Titles are the current A-J profile
//     names shown by the official apps;
//   - known gap: presets A-F carry a long QUIC-mimicry I1 string in
//     the official app that is not reproduced in the built-in
//     fallback; the live API fetch supplies it exactly, and without
//     it the fallback still sends the S/H obfuscation (plus junk
//     where the preset has it), just without that one mimicry
//     packet. Presets G-J are reproduced in full.
//
// AmneziaWG parameters are applied through the device section of the
// UAPI config (jc/jmin/jmax/s1/s2/h1-h4/i1-i5) of amneziawg-go, the
// WireGuard fork this core now builds on. With no preset set the
// device behaves as plain WireGuard, so Proton and plain Windscribe
// WireGuard are unchanged.

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/netip"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/device"
)

// amneziaPreset is one Windscribe AmneziaWG profile. H values are
// strings because the API may one day send AWG 2.0 ranges ("x-y");
// this core's amneziawg-go only accepts single values and rejects
// ranges honestly instead of silently misconfiguring the tunnel.
type amneziaPreset struct {
	ID        string   `json:"id"`
	Title     string   `json:"title"`
	Countries []string `json:"countries,omitempty"`
	Jc        int      `json:"Jc"`
	Jmin      int      `json:"Jmin"`
	Jmax      int      `json:"Jmax"`
	S1        int      `json:"S1"`
	S2        int      `json:"S2"`
	S3        int      `json:"S3"`
	S4        int      `json:"S4"`
	H1        string   `json:"H1"`
	H2        string   `json:"H2"`
	H3        string   `json:"H3"`
	H4        string   `json:"H4"`
	I1        string   `json:"I1,omitempty"`
	I2        string   `json:"I2,omitempty"`
	I3        string   `json:"I3,omitempty"`
	I4        string   `json:"I4,omitempty"`
	I5        string   `json:"I5,omitempty"`
}

// Shared server-side values of every built-in preset (AmneziaPreset.kt).
const (
	awgS1 = 29
	awgS2 = 87
	awgH1 = "97329410"
	awgH2 = "907372093"
	awgH3 = "1342305062"
	awgH4 = "1802786097"
)

func awgPreset(id, title string, jc, jmin, jmax int, i ...string) amneziaPreset {
	p := amneziaPreset{ID: id, Title: title, Jc: jc, Jmin: jmin, Jmax: jmax,
		S1: awgS1, S2: awgS2, H1: awgH1, H2: awgH2, H3: awgH3, H4: awgH4}
	if len(i) > 0 {
		p.I1 = i[0]
	}
	if len(i) > 1 {
		p.I2 = i[1]
	}
	if len(i) > 2 {
		p.I3 = i[2]
	}
	if len(i) > 3 {
		p.I4 = i[3]
	}
	if len(i) > 4 {
		p.I5 = i[4]
	}
	return p
}

// builtinAmneziaPresets mirrors PRESET_1..PRESET_10 of the official
// app, in order, with the current A-J profile titles.

// autoPickPresetOrder orders presets for connect-path auto-pick: a
// no-junk representative first, then Iran presets H/J. The old
// Jc-ascending order tried only A,B,E before the dead-port rule
// fired, so H/J were unreachable when DPI blocked no-junk.
func autoPickPresetOrder(valid []amneziaPreset) []amneziaPreset {
	rank := map[string]int{"a": 0, "h": 1, "j": 2, "e": 3, "b": 4, "i": 5, "f": 6, "g": 7, "c": 8, "d": 9}
	out := append([]amneziaPreset(nil), valid...)
	sort.SliceStable(out, func(i, j int) bool {
		ri, oki := rank[out[i].ID]
		rj, okj := rank[out[j].ID]
		if oki && okj {
			return ri < rj
		}
		if oki != okj {
			return oki
		}
		return out[i].Jc < out[j].Jc
	})
	return out
}

func builtinAmneziaPresets() []amneziaPreset {
	return []amneziaPreset{
		awgPreset("a", "A - No Junk Russia Primary", 0, 0, 0),
		awgPreset("b", "B - No Junk Russia Alt", 0, 0, 0),
		awgPreset("c", "C - With Junk Russia Primary", 5, 50, 1000),
		awgPreset("d", "D - With Junk Russia Alt", 5, 50, 1000),
		awgPreset("e", "E - Baseline No Junk", 0, 0, 0),
		awgPreset("f", "F - Baseline With Junk", 3, 50, 1000),
		awgPreset("g", "G - Popular Russia Website with Junk", 3, 50, 1000,
			"<b 0xd9000afa000000000001029000000000000000000000000000000000000000000000000000000000><r 8>"),
		awgPreset("h", "H - Iran 26 May 2026", 3, 50, 1000,
			"<b 0x302602010004067075626c6963a019020126020100020100300e300c06082b060102010102000500>",
			"<b 0x303402010004067075626c6963a027020127020100020100301c300c06082b060102010105000500300c06082b060102010106000500>",
			"<b 0x302802010004067075626c6963a01b0201280201000201003010300e060a2b0601020102020106010500>",
			"<b 0x306002010004067075626c6963a0530201290201000201003048301606122b06010401817d0840040201070a86deb7380500301606122b06010401817d0840040201070a86deb7360500301606122b06010401817d0840040201050a86deb9600500>",
			"<b 0x302a02010004067075626c6963a01d02012a02010002010030123010060c2b060102012b0e01010601050500>"),
		awgPreset("i", "I - UAE and Iran Legacy", 3, 50, 1000,
			"<b 0x01670057><r 16><b 0x010773746576650212><r 16><b 0x0406c0a800><r 1><b 0x0506000000><r 1><b 0x5012><r 16><b 0x4f0c0266000a017374657665>",
			"<b 0x01680075><r 16><b 0x010773746576650212><r 16><b 0x0406c0a800><r 1><b 0x0506000000><r 1><b 0x5012><r 16><b 0x1812><r 16><b 0x4f12><r 22>"),
		awgPreset("j", "J - Iran Junk Packets", 3, 50, 1000),
	}
}

// validate reports whether this core can apply the preset exactly.
// S3/S4 (AWG 2.0) and H ranges are not supported by amneziawg-go
// v1.0.4; applying a preset without them would break the handshake
// silently, so they are refused instead.
func (p amneziaPreset) validate() error {
	if p.H1 == "" && p.H2 == "" && p.H3 == "" && p.H4 == "" &&
		p.S1 == 0 && p.S2 == 0 {
		return fmt.Errorf("پروفایل ضدسانسور %s شناخته‌شده نیست", p.Title)
	}
	if p.S3 != 0 || p.S4 != 0 {
		return fmt.Errorf("پروفایل ضدسانسور %s پارامتر S3/S4 دارد که این هسته پشتیبانی نمی‌کند", p.Title)
	}
	for _, h := range []string{p.H1, p.H2, p.H3, p.H4} {
		if h == "" {
			continue
		}
		if _, err := strconv.ParseUint(h, 10, 32); err != nil {
			return fmt.Errorf("پروفایل ضدسانسور %s هدر بازه‌ای دارد که این هسته پشتیبانی نمی‌کند", p.Title)
		}
	}
	if p.Jc < 0 || p.Jmin < 0 || p.Jmax < 0 || p.S1 < 0 || p.S2 < 0 {
		return fmt.Errorf("پروفایل ضدسانسور %s پارامتر منفی دارد", p.Title)
	}
	if p.Jc > 128 || p.Jmax > 65535 || p.S1 > 65535 || p.S2 > 65535 {
		return fmt.Errorf("پروفایل ضدسانسور %s پارامتر بیش از سقف دارد", p.Title)
	}
	seenH := map[string]bool{}
	for _, h := range []string{p.H1, p.H2, p.H3, p.H4} {
		if h != "" && seenH[h] {
			return fmt.Errorf("پروفایل ضدسانسور %s هدر تکراری دارد", p.Title)
		}
		seenH[h] = true
	}
	if p.Jc > 0 && (p.Jmin <= 0 || p.Jmax < p.Jmin) {
		return fmt.Errorf("پروفایل ضدسانسور %s بازه جانک معتبر ندارد", p.Title)
	}
	for _, i := range []string{p.I1, p.I2, p.I3, p.I4, p.I5} {
		if len(i) > 4096 || strings.ContainsAny(i, "\r\n") {
			return fmt.Errorf("پروفایل ضدسانسور %s تزریق جانک نامعتبر دارد", p.Title)
		}
	}
	return nil
}

// uapiLines renders the device-section AmneziaWG keys, mirroring
// applyUnblockWgParams in the official app (zero/empty = omitted).
func (p amneziaPreset) uapiLines() string {
	var b strings.Builder
	// Exact preset definition, untouched (v1.52 revert): v1.51
	// clamped Jc/Jmin/Jmax and AmneziaWG stopped handshaking.
	// No-junk presets keep Jc=0; S1-S4/H1-H4 are server-required.
	if p.Jc != 0 {
		fmt.Fprintf(&b, "jc=%d\n", p.Jc)
	}
	if p.Jmin != 0 {
		fmt.Fprintf(&b, "jmin=%d\n", p.Jmin)
	}
	if p.Jmax != 0 {
		fmt.Fprintf(&b, "jmax=%d\n", p.Jmax)
	}
	if p.S1 != 0 {
		fmt.Fprintf(&b, "s1=%d\n", p.S1)
	}
	if p.S2 != 0 {
		fmt.Fprintf(&b, "s2=%d\n", p.S2)
	}
	for i, h := range []string{p.H1, p.H2, p.H3, p.H4} {
		if h != "" {
			fmt.Fprintf(&b, "h%d=%s\n", i+1, h)
		}
	}
	for i, v := range []string{p.I1, p.I2, p.I3, p.I4, p.I5} {
		if v != "" {
			fmt.Fprintf(&b, "i%d=%s\n", i+1, v)
		}
	}
	return b.String()
}

// selectAmneziaPreset picks by id, title, or leading letter (a-j);
// empty/unknown selects the first preset, like the official app.
func selectAmneziaPreset(presets []amneziaPreset, want string) amneziaPreset {
	want = strings.ToLower(strings.TrimSpace(want))
	if want != "" {
		for _, p := range presets {
			if strings.ToLower(p.ID) == want ||
				strings.ToLower(p.Title) == want ||
				(len(want) == 1 && strings.HasPrefix(strings.ToLower(p.Title), want+" ")) {
				return p
			}
		}
	}
	if want != "" {
		// Unknown selection: never silently item zero (P2-M05).
		// Same-letter fallback, else empty preset -> validate error.
		for _, p := range presets {
			if strings.HasPrefix(strings.ToLower(p.ID), want[:1]) {
				log.Printf("[windscribe] amnezia preset %q unknown, same-letter fallback %s", want, p.ID)
				return p
			}
		}
		log.Printf("[windscribe] amnezia preset %q unknown", want)
		return amneziaPreset{Title: want}
	}
	return presets[0]
}

// parseAmneziaPresets parses the UnblockWgParams response tolerantly:
// params may sit at data.params or params.
func parseAmneziaPresets(body []byte) ([]amneziaPreset, error) {
	var root struct {
		Params []amneziaPreset `json:"params"`
		Data   struct {
			Params []amneziaPreset `json:"params"`
		} `json:"data"`
	}
	if err := json.Unmarshal(body, &root); err != nil {
		return nil, errors.New("پاسخ پروفایل‌های ضدسانسور Windscribe خوانده نشد")
	}
	presets := root.Params
	if len(presets) == 0 {
		presets = root.Data.Params
	}
	var out []amneziaPreset
	for _, p := range presets {
		if p.Title == "" && p.ID == "" {
			continue
		}
		out = append(out, p)
	}
	if len(out) == 0 {
		return nil, errors.New("Windscribe پروفایل ضدسانسوری نداد")
	}
	return out, nil
}

// fetchAmneziaPresets asks the API for the current presets with the
// account session, the way the official app syncs them. Best effort:
// any failure leaves the caller with cache/built-in presets.
func fetchAmneziaPresets(upstream, session string) ([]amneziaPreset, error) {
	// Extension-style call first (same shape as Session /
	// ServerCredentials in wsaccount.go).
	if body, err := wsAsk(upstream, "UnblockWgParams",
		map[string]string{"session_auth_hash": session}, nil,
		6*time.Second); err == nil {
		if raw, merr := json.Marshal(body); merr == nil {
			if presets, perr := parseAmneziaPresets(raw); perr == nil {
				return presets, nil
			}
		}
	} else {
		log.Printf("[windscribe] amnezia preset fetch (extension style) failed: %v", err)
	}
	// Bearer style, like WgConfigs/init.
	headers := map[string]string{
		"Accept":        "application/json",
		"Authorization": "Bearer " + session,
		"User-Agent":    "Windscribe/" + wsWGAppVer + " (" + wsWGPlatform + ")",
	}
	var lastErr error
	for _, path := range []string{"/UnblockWgParams", "/v2/UnblockWgParams"} {
		status, body, err := wsHTTPS(upstream, wsAPIHost, "GET", path,
			headers, nil, 6*time.Second)
		if err != nil {
			lastErr = err
			continue
		}
		if status < 200 || status > 299 {
			lastErr = fmt.Errorf("UnblockWgParams پاسخ %d داد", status)
			continue
		}
		return parseAmneziaPresets(body)
	}
	return nil, lastErr
}

// resolveAmneziaPreset returns the preset to use immediately from
// cache/built-ins and refreshes the live list in the background.
// v1.37 fetched on the connect path: the API 404 for this session
// type cost ~2s of every Amnezia connect, and the negative cache
// only helped from the second connect on. Now connecting never
// waits on the preset API at all; the background refresh (skipped
// while the 24h negative cache is fresh, or when live presets are
// under a day old) updates the shared cache file for next time.
func resolveAmneziaPreset(upstream string, in wsLoginInput) (amneziaPreset, error) {
	want := in.AmneziaPreset
	c, _ := wsLoadCacheRaw(in.CacheFile)
	negFresh := c.AmneziaFetchFailedAt > 0 &&
		time.Since(time.Unix(c.AmneziaFetchFailedAt, 0)) < 24*time.Hour
	liveFresh := len(c.AmneziaPresets) > 0 && c.AmneziaPresetsAt > 0 &&
		time.Since(time.Unix(c.AmneziaPresetsAt, 0)) < 24*time.Hour
	if negFresh {
		log.Printf("[windscribe] amnezia preset fetch skipped (negative cache); using cache/built-in")
	} else if !liveFresh {
		go refreshAmneziaPresets(upstream, in)
	}
	if len(c.AmneziaPresets) > 0 {
		p := selectAmneziaPreset(c.AmneziaPresets, want)
		if verr := p.validate(); verr == nil {
			return p, nil
		} else {
			log.Printf("[windscribe] cached amnezia preset unusable (%v); using built-in", verr)
		}
	}
	p := selectAmneziaPreset(builtinAmneziaPresets(), want)
	if err := p.validate(); err != nil {
		return amneziaPreset{}, err
	}
	return p, nil
}

// refreshAmneziaPresets syncs the live preset list into the shared
// cache file (same file the scan and connect read), or stamps the
// negative cache on failure. Runs off the connect path.
var amneziaRefreshInflight sync.Map // L-13: dedupe per cache file

func refreshAmneziaPresets(upstream string, in wsLoginInput) {
	if _, busy := amneziaRefreshInflight.LoadOrStore(in.CacheFile, true); busy {
		return
	}
	defer amneziaRefreshInflight.Delete(in.CacheFile)
	presets, err := fetchAmneziaPresets(upstream, in.Session)
	if err != nil {
		log.Printf("[windscribe] amnezia preset fetch failed (%v); negative-cached 24h", err)
		wsSaveCache(in.CacheFile, wsCache{AmneziaFetchFailedAt: time.Now().Unix()})
		return
	}
	log.Printf("[windscribe] amnezia presets fetched live count=%d", len(presets))
	wsSaveCache(in.CacheFile, wsCache{
		AmneziaPresets: presets, AmneziaPresetsAt: time.Now().Unix()})
}

// ---- preset scan («تست Amnezia») ----
//
// Ten presets is too many to ask the user to trial by hand. The
// scan handshakes every preset in parallel against the healthiest
// servers of the current country, on the cached working UDP port
// first (then the official order), with a short per-preset cap,
// and reports each result as it lands so the UI can show simple
// progress. The winner is chosen by successes, then speed, with
// the Iran presets preferred on a near tie.

type amneziaScanResult struct {
	Preset   amneziaPreset
	OK       bool
	Success  int
	BestRTT  time.Duration
	Port     int
	Hostname string // server that proved the data plane
	Country  string
	// SpeedKbps is sustained throughput measured on the exact
	// winning combo (0 = failed/no steady data, -1 = unmeasured).
	SpeedKbps int64
	cfg       *wgConfig // winning combo config for speed probe
}

// pickAmneziaWinner chooses among scan results; ok=false when no
// preset handshaked at all (caller keeps the previous preset).
func pickAmneziaWinner(results []amneziaScanResult) (amneziaScanResult, bool) {
	var ok []amneziaScanResult
	for _, r := range results {
		if r.OK {
			ok = append(ok, r)
		}
	}
	if len(ok) == 0 {
		return amneziaScanResult{}, false
	}
	// Most successes first, then fastest.
	best := ok[0]
	for _, r := range ok[1:] {
		if r.Success > best.Success ||
			(r.Success == best.Success && r.BestRTT < best.BestRTT) {
			best = r
		}
	}
	// Stability first: junk packets (H/I/J) only help the handshake
	// slip past DPI; once a no-junk preset (A/B/E, Jc=0) connects
	// just as reliably, it is the steadier/faster data plane — no
	// junk bursts for the carrier to rate-limit. Among equal
	// successes prefer the fastest no-junk preset unless a junk
	// preset is more than twice as fast. Junk stays the fallback
	// for networks where no-junk never handshakes.
	if best.Preset.Jc > 0 {
		var noJunk *amneziaScanResult
		for i := range ok {
			r := &ok[i]
			if r.Preset.Jc == 0 && r.Success == best.Success &&
				r.BestRTT <= best.BestRTT*2 &&
				(noJunk == nil || r.BestRTT < noJunk.BestRTT) {
				noJunk = r
			}
		}
		if noJunk != nil {
			return *noJunk, true
		}
	}
	return best, true
}

// isAmneziaAutoPick reports whether the preset choice is automatic:
// the app tests profiles itself on the single connect tap, picks
// the best, then connects — no separate settings step.
func isAmneziaAutoPick(want string) bool {
	w := strings.ToLower(strings.TrimSpace(want))
	return w == "" || w == "auto"
}

// rankAmneziaResults orders successful scan results for connect
// attempts: the picked winner first (no-junk preference included),
// then the rest by successes and RTT as fallbacks.
func rankAmneziaResults(results []amneziaScanResult) []amneziaScanResult {
	winner, ok := pickAmneziaWinner(results)
	if !ok {
		return nil
	}
	out := []amneziaScanResult{winner}
	var rest []amneziaScanResult
	for _, r := range results {
		if r.OK && r.Preset.ID != winner.Preset.ID {
			rest = append(rest, r)
		}
	}
	speedKey := func(v int64) int64 {
		if v < 0 {
			return 1 // unmeasured: above measured-zero, below real speed
		}
		if v == 0 {
			return 0
		}
		return v + 1
	}
	sort.SliceStable(rest, func(i, j int) bool {
		if speedKey(rest[i].SpeedKbps) != speedKey(rest[j].SpeedKbps) {
			return speedKey(rest[i].SpeedKbps) > speedKey(rest[j].SpeedKbps)
		}
		if rest[i].Success != rest[j].Success {
			return rest[i].Success > rest[j].Success
		}
		return rest[i].BestRTT < rest[j].BestRTT
	})
	// A measured-fast runner-up beats a speed=0 winner.
	if len(rest) > 0 && rest[0].SpeedKbps > 0 && out[0].SpeedKbps == 0 {
		out, rest = rest[:1], append(out, rest[1:]...)
	}
	return append(out, rest...)
}

func runWSAmneziaScan(upstream string) error {
	var in wsLoginInput
	if err := readStdinJSON(&in); err != nil {
		return err
	}
	ranked, err := scanAmneziaPresets(upstream, in, 0, time.Time{})
	if err != nil {
		return err
	}
	if len(ranked) == 0 {
		emitJSON("ws-amnezia-result", map[string]any{"winner": ""})
		return nil
	}
	w := ranked[0]
	emitJSON("ws-amnezia-result", map[string]any{
		"winner": w.Preset.ID, "title": w.Preset.Title,
		"rtt_ms": w.BestRTT.Milliseconds(), "port": w.Port,
	})
	return nil
}

// scanAmneziaPresets tests every preset in parallel (real
// handshake + data + DNS proof) and returns ranked successes.
// maxPortRounds/deadline bound the auto-pick on the connect path
// (0/zero = manual scan, fuller search). Progress JSON lines are
// emitted as results land; the winner is NOT cached as last-good
// here — only a verified connect writes that.
func scanAmneziaPresets(upstream string, in wsLoginInput,
	maxPortRounds int, deadline time.Time) ([]amneziaScanResult, error) {
	if in.Session == "" {
		return nil, errors.New("نشست Windscribe نیست — اول از تنظیمات وارد شو")
	}
	privB64, pubB64, generated, err := wsWGKeypair(in.WGPrivateKey)
	if err != nil {
		return nil, err
	}
	if generated {
		emitJSON("ws-wg-key", map[string]any{
			"private_key": privB64, "public_key": pubB64})
	}
	want := strings.ToUpper(strings.TrimSpace(in.Country))
	pubHash := wsWGKeyHash(pubB64)

	// Registration + hosts from cache when possible; one fresh
	// registration otherwise (never a login retry).
	var reg wsWGRegistration
	var hosts []wsWGHost
	cachedPort := 0
	if c, ok := wsLoadCacheRaw(in.CacheFile); ok && c.WG != nil &&
		c.WG.PubKeyHash == pubHash && len(c.WG.Hosts) > 0 {
		reg, hosts, cachedPort = c.WG.Registration, c.WG.Hosts, c.WG.Port
	} else {
		premium := false
		if c, ok := wsLoadCacheRaw(in.CacheFile); ok {
			premium = c.Plan.Premium
			if c.WG != nil {
				cachedPort = c.WG.Port
			}
		}
		reg, err = wsWGRegister(upstream, in.Session, pubB64,
			wsWGDeviceID(in.DeviceID), false)
		if err != nil {
			if apiErr, ok := err.(*wsAPIError); ok && apiErr.Code != 701 {
				reg, err = wsWGRegister(upstream, in.Session, pubB64,
					wsWGDeviceID(in.DeviceID), true)
			}
			if err != nil {
				return nil, err
			}
		}
		hosts, err = wsWGServerList(upstream, premium)
		if err != nil {
			return nil, err
		}
		wsSaveCache(in.CacheFile, wsCache{WG: &wsWGCache{
			PubKeyHash: pubHash, Registration: reg, Hosts: hosts,
			Premium: premium, Port: cachedPort, SavedAt: time.Now().Unix(),
		}})
	}
	picked := wsWGCandidates(hosts, want)
	// Scan against up to 8 hosts from different countries (auto
	// candidates are nearest-first), not just the healthiest few —
	// the 1.47 log scanned only GB and crowned a slow winner.
	// Explicit country keeps 6 same-country hosts (beyond old 5).
	if want == "" || want == "AUTO" {
		seen := map[string]bool{}
		var diverse []wsWGHost
		for _, h := range picked {
			if seen[h.Country] {
				continue
			}
			seen[h.Country] = true
			diverse = append(diverse, h)
			if len(diverse) == 8 {
				break
			}
		}
		picked = diverse
	} else if len(picked) > 6 {
		picked = picked[:6]
	}
	if c, ok := wsLoadCacheRaw(in.CacheFile); ok && c.WG != nil {
		if kept, gone := wsFilterExcludedHosts(picked, c.WG.FailedHosts, time.Now()); len(kept) > 0 && len(gone) > 0 {
			log.Printf("[windscribe] amnezia scan excluding recently-failed hosts: %s", strings.Join(gone, ","))
			picked = kept
		}
	}
	if len(picked) == 0 {
		return nil, fmt.Errorf("Windscribe برای کشور %s سرور WireGuard در پلن تو ندارد", want)
	}
	// Presets: cached live list when we have it, else built-ins.
	// No API fetch here — the scan must start instantly.
	presets := builtinAmneziaPresets()
	if c, ok := wsLoadCacheRaw(in.CacheFile); ok && len(c.AmneziaPresets) > 0 {
		presets = c.AmneziaPresets
	}
	var valid []amneziaPreset
	for _, p := range presets {
		if p.validate() == nil {
			valid = append(valid, p)
		}
	}
	if len(valid) == 0 {
		valid = builtinAmneziaPresets()
	}
	log.Printf("[windscribe] amnezia scan presets=%d hosts=%d country=%s",
		len(valid), len(picked), want)

	// Port rounds: cached working port first, then official order.
	// Each preset gets a hard 3.5s budget (handshake + data + DNS)
	// and the round stops early once a clearly-good winner is in:
	// v1.37 took ~37s because every preset waited out sequential
	// DNS routes and the scan waited for all ten.
	var scanStats map[string]*wsPortStat
	if c, ok := wsLoadCacheRaw(in.CacheFile); ok && c.WG != nil {
		scanStats = c.WG.PortStats
	}
	portRounds := 0
	for _, port := range wsAmneziaScanPortOrder(cachedPort, scanStats) {
		if maxPortRounds > 0 && portRounds >= maxPortRounds {
			log.Printf("[windscribe] amnezia auto-pick port-round budget reached (%d)", maxPortRounds)
			break
		}
		if !deadline.IsZero() && time.Now().After(deadline) {
			log.Printf("[windscribe] amnezia auto-pick time budget reached")
			break
		}
		portRounds++
		// Per-port cap (v1.52): serial preset probes on a dead
		// port used to eat the whole auto-pick budget (20s on
		// 65142, never reaching 80/443). Cap each port so
		// several ports are actually tried.
		portBudget := 15 * time.Second
		if !deadline.IsZero() {
			portBudget = 6 * time.Second
		}
		portDeadline := time.Now().Add(portBudget)
		if !deadline.IsZero() && deadline.Before(portDeadline) {
			portDeadline = deadline
		}
		// SEQUENTIAL scan: every probe device shares the account
		// keypair, so parallel devices steal each other's server
		// peer endpoint (WireGuard roaming) — v1.49 launched 40
		// at once and exactly one preset "worked". No-junk
		// presets first (steadier data plane), each against the
		// nearest hosts in turn, bounded per preset and overall.
		ordered := append([]amneziaPreset(nil), valid...)
		if !deadline.IsZero() {
			ordered = autoPickPresetOrder(valid)
		} else {
			sort.SliceStable(ordered, func(i, j int) bool {
				return ordered[i].Jc < ordered[j].Jc
			})
		}
		var results []amneziaScanResult
		scanStart := time.Now()
		successes := 0
		for _, preset := range ordered {
			if time.Now().After(portDeadline) {
				log.Printf("[windscribe] amnezia scan port %d budget reached; next port", port)
				break
			}
			if !deadline.IsZero() && time.Now().After(deadline) {
				log.Printf("[windscribe] amnezia auto-pick time budget reached")
				break
			}
			if deadline.IsZero() && time.Since(scanStart) > 25*time.Second {
				break
			}
			preset := preset
			cands := wsWGBuildCandidates(upstream, picked,
				privB64, reg, port, &preset)
			r := amneziaScanResult{Preset: preset, Port: port, SpeedKbps: -1}
			for ci, c := range cands {
				if ci >= 3 {
					break // nearest three hosts prove the combo
				}
				probeTO := 2 * time.Second
				if remain := time.Until(portDeadline); remain < probeTO {
					probeTO = remain
				}
				if probeTO < 300*time.Millisecond {
					break
				}
				rtt, perr := probeConfigDataCtx(context.Background(),
					c.cfg, upstream, probeTO)
				if perr == nil {
					r.Success++
					r.BestRTT = rtt
					r.Hostname = c.name
					r.Country = c.country
					r.cfg = c.cfg
					break
				}
			}
			r.OK = r.Success > 0
			if r.OK {
				successes++
			}
			results = append(results, r)
			emitJSON("ws-amnezia-progress", map[string]any{
				"preset": r.Preset.ID, "title": r.Preset.Title,
				"ok": r.OK, "rtt_ms": r.BestRTT.Milliseconds(),
				"port": port, "done": len(results), "total": len(valid),
			})
			if !deadline.IsZero() {
				// Auto-pick on the connect path (v2.37): the
				// first preset that handshakes AND carries
				// data wins immediately — the connect itself
				// verifies traffic, so scanning/ranking the
				// rest only delays it (Alireza v2.36: 65142
				// answered, then the scan kept going until
				// he interrupted). A port where the first
				// three presets all fail is dead on this
				// network; move to the next port instead of
				// burning the whole budget on it.
				if successes > 0 {
					log.Printf("[windscribe] amnezia auto-pick early winner preset=%s port=%d", r.Preset.Title, port)
					break
				}
				if len(results) >= 3 {
					log.Printf("[windscribe] amnezia auto-pick port %d dead after %d presets; next port", port, len(results))
					break
				}
			}
			// Manual scan: no early winner, every preset in
			// this port round before throughput ranking.
		}
		if winner, ok := pickAmneziaWinner(results); ok {
			// Learn the working port, but never cache the scan
			// winner as last-good: only a connect whose traffic
			// verification passed may write last-good (v1.48
			// cached unverified/slow winners and locked onto
			// them). The next connect probes with the learned
			// port order and caches after verification.
			if c, cok := wsLoadCacheRaw(in.CacheFile); cok && c.WG != nil {
				updated := *c.WG
				updated.recordPort(port, true)
				updated.Port = port
				updated.clearHostFailed(winner.Hostname)
				wsSaveCache(in.CacheFile, wsCache{WG: &updated})
			}
			log.Printf("[windscribe] amnezia scan winner not cached as last-good until connect traffic verification")
			log.Printf("[windscribe] amnezia scan winner=%s rtt=%dms port=%d server=%s",
				winner.Preset.Title, winner.BestRTT.Milliseconds(), port, winner.Hostname)
			// v1.51: rank presets by sustained throughput on
			// the exact combo, not handshake RTT alone. Serial
			// (shared keypair), bounded, speed=0 ranks last.
			// Auto-pick skips it: one early winner, connect now.
			if deadline.IsZero() {
				results = rankScanBySpeed(upstream, results, deadline)
			}
			ranked := rankAmneziaResults(results)
			if len(ranked) > 0 {
				log.Printf("[windscribe] amnezia scan speed-ranked winner=%s server=%s port=%d speed=%d kbit/s",
					ranked[0].Preset.Title, ranked[0].Hostname, ranked[0].Port, ranked[0].SpeedKbps)
			}
			return ranked, nil
		}
		if c, cok := wsLoadCacheRaw(in.CacheFile); cok && c.WG != nil {
			updated := *c.WG
			updated.recordPort(port, false)
			wsSaveCache(in.CacheFile, wsCache{WG: &updated})
		}
		log.Printf("[windscribe] amnezia scan port %d: no preset handshaked", port)
	}
	return nil, nil
}

// probeConfigData is probeConfig plus proof the tunnel carries
// real traffic and resolves names. Handshake alone is not enough
// for AmneziaWG: on the v1.36 phone log presets handshaked and
// the app verified the exit, yet in-tunnel DNS never answered
// (plain WireGuard on the same servers was fully healthy), so a
// scan that only handshakes could crown a preset whose data
// plane is dead on this network.
func probeConfigData(cfg *wgConfig, upstream string, timeout time.Duration) (time.Duration, error) {
	return probeConfigDataCtx(context.Background(), cfg, upstream, timeout)
}

func probeConfigDataCtx(ctx context.Context, cfg *wgConfig, upstream string, timeout time.Duration) (time.Duration, error) {
	wgProbeMu.Lock()
	defer wgProbeMu.Unlock()
	tunDev, tnet, err := createTunStack(cfg.Address, cfg.DNS, cfg.mtu())
	if err != nil {
		return 0, err
	}
	bind := &socksBind{upstream: upstream}
	dev := device.NewDevice(tunDev, bind,
		device.NewLogger(device.LogLevelError, "[amnezia-scan] "))
	defer dev.Close()
	if err := dev.IpcSet(probeDeviceUAPI(cfg)); err != nil {
		return 0, err
	}
	start := time.Now()
	if err := dev.Up(); err != nil {
		return 0, err
	}
	triggerHandshake(tnet, cfg)
	deadline := start.Add(timeout)
	lastTrigger := start
	handshake := time.Duration(0)
	for time.Now().Before(deadline) {
		select {
		case <-ctx.Done():
			return 0, ctx.Err()
		default:
		}
		if info, err := dev.IpcGet(); err == nil {
			for _, line := range strings.Split(info, "\n") {
				if strings.HasPrefix(line, "last_handshake_time_sec=") &&
					line != "last_handshake_time_sec=0" {
					handshake = time.Since(start)
				}
			}
		}
		if handshake > 0 {
			break
		}
		if time.Since(lastTrigger) > 700*time.Millisecond {
			triggerHandshake(tnet, cfg)
			lastTrigger = time.Now()
		}
		time.Sleep(20 * time.Millisecond)
	}
	if handshake == 0 {
		return 0, errors.New("handshake timeout")
	}
	// Data + DNS proof in parallel, bounded by the same budget:
	// sequential proof with unbounded DNS was most of the old
	// scan's 37 seconds.
	remaining := time.Until(deadline)
	if remaining < 500*time.Millisecond {
		remaining = 500 * time.Millisecond
	}
	errs := make(chan error, 2)
	go func() { errs <- fetchTraceViaTimeout(tnet, remaining) }()
	go func() {
		_, err := tnet.LookupHostTimeout("www.cloudflare.com", remaining)
		errs <- err
	}()
	// M-31: wait (bounded) for BOTH proof goroutines before
	// returning, so none outlives the probe/device teardown.
	var proofErr error
	timer := time.NewTimer(remaining + 200*time.Millisecond)
	defer timer.Stop()
	for n := 0; n < 2; n++ {
		select {
		case err := <-errs:
			if err != nil && proofErr == nil {
				proofErr = err
			}
		case <-ctx.Done():
			proofErr = ctx.Err()
			// still drain both, bounded by timer
			for ; n < 2; n++ {
				select {
				case <-errs:
				case <-timer.C:
					return 0, proofErr
				}
			}
			return 0, proofErr
		case <-timer.C:
			return 0, errors.New("handshake ok but data/DNS proof timed out")
		}
	}
	if proofErr != nil {
		return 0, fmt.Errorf("handshake ok but proof failed: %w", proofErr)
	}
	return handshake, nil
}

// probeConfigSpeed measures real download throughput through one
// candidate tunnel (Cloudflare speed endpoint, capped bytes/time),
// so Amnezia server choice uses data-plane speed, not only the
// handshake RTT. Returns kbit/s.
func probeConfigSpeed(cfg *wgConfig, upstream string, timeout time.Duration) (int64, error) {
	wgProbeMu.Lock()
	defer wgProbeMu.Unlock()
	tunDev, tnet, err := createTunStack(cfg.Address, cfg.DNS, cfg.mtu())
	if err != nil {
		return 0, err
	}
	bind := &socksBind{upstream: upstream}
	dev := device.NewDevice(tunDev, bind,
		device.NewLogger(device.LogLevelError, "[amnezia-speed] "))
	defer dev.Close()
	if err := dev.IpcSet(probeDeviceUAPI(cfg)); err != nil {
		return 0, err
	}
	if err := dev.Up(); err != nil {
		return 0, err
	}
	// Trigger the handshake NOW with a packet into the tunnel,
	// exactly like probeConfigData. Without it the device waits
	// for the keepalive timer and every speed probe died with
	// "no handshake" inside its cap (1.47 log) even though the
	// same config handshaked in ~190ms with a trigger.
	triggerHandshake(tnet, cfg)
	deadline := time.Now().Add(timeout)
	handshaked := false
	lastTrigger := time.Now()
	for time.Now().Before(deadline) {
		if time.Since(lastTrigger) > 700*time.Millisecond {
			triggerHandshake(tnet, cfg)
			lastTrigger = time.Now()
		}
		if info, ierr := dev.IpcGet(); ierr == nil {
			for _, line := range strings.Split(info, "\n") {
				if strings.HasPrefix(line, "last_handshake_time_sec=") &&
					line != "last_handshake_time_sec=0" {
					handshaked = true
				}
			}
		}
		if handshaked {
			break
		}
		time.Sleep(25 * time.Millisecond)
	}
	if !handshaked {
		return 0, errors.New("speed probe: no handshake")
	}
	addrs, err := tnet.LookupHostTimeout("speed.cloudflare.com", time.Until(deadline))
	if err != nil || len(addrs) == 0 {
		return 0, fmt.Errorf("speed host resolve: %v", err)
	}
	var ip netip.Addr
	for _, a := range addrs {
		if parsed, perr := netip.ParseAddr(a); perr == nil && parsed.Is4() {
			ip = parsed
			break
		}
	}
	if !ip.IsValid() {
		parsed, perr := netip.ParseAddr(addrs[0])
		if perr != nil {
			return 0, fmt.Errorf("speed host resolve: %v", perr)
		}
		ip = parsed
	}
	// v2.24: split the probe budget download/upload. Ranking was
	// download-only, so upload-dead servers won and were cached.
	dlDeadline := time.Now().Add(time.Until(deadline) * 55 / 100)
	ctx, cancel := context.WithTimeout(context.Background(), time.Until(dlDeadline))
	defer cancel()
	raw, err := tnet.DialContextTCPAddrPort(ctx, netip.AddrPortFrom(ip, 443))
	if err != nil {
		return 0, err
	}
	defer raw.Close()
	tlsConn := tls.Client(raw, &tls.Config{
		ServerName: "speed.cloudflare.com", MinVersion: tls.VersionTLS12, RootCAs: mozRootPool()})
	tlsConn.SetDeadline(dlDeadline)
	if err := tlsConn.HandshakeContext(ctx); err != nil {
		return 0, err
	}
	if _, err := io.WriteString(tlsConn,
		"GET /__down?bytes=524288 HTTP/1.1\r\nHost: speed.cloudflare.com\r\nConnection: close\r\n\r\n"); err != nil {
		return 0, err
	}
	// Stability, not a burst: discard warmup, then require data
	// in both halves of the measured window. EOF/no steady data
	// is a failed candidate, never a cached winner.
	buf := make([]byte, 32<<10)
	var warm int64
	for warm < 32<<10 {
		n, rerr := tlsConn.Read(buf)
		warm += int64(n)
		if rerr != nil {
			break
		}
	}
	start := time.Now()
	var first, second int64
	mid := start.Add(time.Until(dlDeadline) / 2)
	for first+second < 600000 {
		n, rerr := tlsConn.Read(buf)
		if n > 0 {
			if time.Now().Before(mid) {
				first += int64(n)
			} else {
				second += int64(n)
			}
		}
		if rerr != nil {
			break
		}
	}
	n := first + second
	elapsedMs := time.Since(start).Milliseconds()
	if elapsedMs < 1 {
		elapsedMs = 1
	}
	if n < 65536 || (n < 262144 && (first == 0 || second == 0)) {
		return 0, fmt.Errorf("speed probe no steady data: %d bytes first=%d second=%d (%v)", n, first, second, err)
	}
	// Rank by the slower half (steady rate), not the burst average.
	halfMs := elapsedMs / 2
	if halfMs < 1 {
		halfMs = 1
	}
	var downKbps int64
	if second == 0 {
		downKbps = n * 8 / elapsedMs // full body arrived fast: proven steady
	} else {
		steady := first
		if second < steady {
			steady = second
		}
		downKbps = steady * 8 / halfMs // bits/ms == kbit/s
	}
	raw.Close()
	upKbps, upErr := probeUploadKbps(tnet, ip, deadline)
	score := balancedScoreKbps(downKbps, upKbps)
	log.Printf("[speed] probe down=%d kbit/s up=%d kbit/s score=%d (upErr=%v)", downKbps, upKbps, score, upErr)
	return score, nil
}

// balancedScoreKbps: geometric mean, so excellent download cannot
// compensate for near-zero upload. Unmeasured/failed upload is
// demoted to a quarter of download, never treated as proven.
func balancedScoreKbps(downKbps, upKbps int64) int64 {
	if downKbps <= 0 {
		return 0
	}
	if upKbps <= 0 {
		return downKbps / 4
	}
	// sqrt(down*up) with overflow-safe float math
	return int64(sqrtFloat(float64(downKbps) * float64(upKbps)))
}

func sqrtFloat(x float64) float64 {
	if x <= 0 {
		return 0
	}
	g := x / 2
	for i := 0; i < 40; i++ {
		g = (g + x/g) / 2
	}
	return g
}

// probeUploadKbps POSTs 256KiB to speed.cloudflare.com/__up through
// the candidate tunnel and measures until the server response
// completes, so bytes merely buffered locally are not counted as
// delivered upload.
func probeUploadKbps(tnet *tunStack, ip netip.Addr, deadline time.Time) (int64, error) {
	if time.Until(deadline) < 700*time.Millisecond {
		return 0, errors.New("upload probe: no time left")
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Until(deadline))
	defer cancel()
	raw, err := tnet.DialContextTCPAddrPort(ctx, netip.AddrPortFrom(ip, 443))
	if err != nil {
		return 0, err
	}
	defer raw.Close()
	tlsConn := tls.Client(raw, &tls.Config{
		ServerName: "speed.cloudflare.com", MinVersion: tls.VersionTLS12, RootCAs: mozRootPool()})
	tlsConn.SetDeadline(deadline)
	if err := tlsConn.HandshakeContext(ctx); err != nil {
		return 0, err
	}
	const bodyBytes = 262144
	if _, err := io.WriteString(tlsConn,
		"POST /__up HTTP/1.1\r\nHost: speed.cloudflare.com\r\nContent-Length: 262144\r\nConnection: close\r\n\r\n"); err != nil {
		return 0, err
	}
	chunk := make([]byte, 32<<10)
	start := time.Now()
	sent := 0
	for sent < bodyBytes {
		n, werr := tlsConn.Write(chunk)
		sent += n
		if werr != nil {
			break
		}
	}
	// Wait for the server to acknowledge completion (response/EOF);
	// only then is the upload proven delivered, not just buffered.
	buf := make([]byte, 4096)
	for {
		_, rerr := tlsConn.Read(buf)
		if rerr != nil {
			break
		}
	}
	elapsedMs := time.Since(start).Milliseconds()
	if elapsedMs < 1 {
		elapsedMs = 1
	}
	if sent < 65536 {
		return 0, fmt.Errorf("upload probe no steady data: %d bytes", sent)
	}
	return int64(sent) * 8 / elapsedMs, nil
}

// rankBySpeed reorders the top Amnezia winners by measured
// throughput; candidates with no steady data rank last, and if
// nothing measured, handshake order is kept. Probes run
// SEQUENTIALLY: parallel devices share one client keypair and
// steal each other's server peer endpoint (v1.49: all three
// speed probes died "no handshake" on hosts that had just
// handshaked in ~190ms). Logs [speed] lines for the user log.
func rankBySpeed(upstream string, winners []wsCandidate) []wsCandidate {
	return rankBySpeedLabel(upstream, winners, "amnezia")
}

func rankBySpeedLabel(upstream string, winners []wsCandidate, label string) []wsCandidate {
	if len(winners) == 0 {
		return winners
	}
	// Even a single handshake winner must prove steady data;
	// handshake alone never crowns it.
	top := winners
	if len(top) > 3 {
		top = top[:3]
	}
	kbps := make([]int64, len(top))
	for i := range top {
		k, err := probeConfigSpeed(top[i].cfg, upstream, 5*time.Second)
		if err != nil {
			log.Printf("[speed] %s server=%s country=%s port=%d rtt=%dms probe failed (no steady data): %v", label,
				top[i].name, top[i].country, top[i].port, top[i].rtt.Milliseconds(), err)
			continue
		}
		kbps[i] = k
		log.Printf("[speed] %s server=%s country=%s port=%d rtt=%dms %d kbit/s steady", label,
			top[i].name, top[i].country, top[i].port, top[i].rtt.Milliseconds(), k)
	}
	idx := make([]int, len(top))
	for i := range idx {
		idx[i] = i
	}
	sort.SliceStable(idx, func(a, b int) bool {
		if kbps[idx[a]] != kbps[idx[b]] {
			return kbps[idx[a]] > kbps[idx[b]]
		}
		return top[idx[a]].rtt < top[idx[b]].rtt
	})
	for i := range top {
		top[i].speedTested = true
		top[i].speedKbps = kbps[i]
	}
	out := make([]wsCandidate, 0, len(winners))
	for _, i := range idx {
		out = append(out, top[i])
	}
	return append(out, winners[len(top):]...)
}

// rankScanBySpeed measures sustained throughput for up to 3
// successful scan combos sequentially (shared keypair roaming
// forbids parallel devices), each capped, respecting deadline.
func rankScanBySpeed(upstream string, results []amneziaScanResult, deadline time.Time) []amneziaScanResult {
	measured := 0
	for i := range results {
		if measured >= 3 || !results[i].OK || results[i].cfg == nil {
			continue
		}
		timeout := 3500 * time.Millisecond
		if !deadline.IsZero() {
			remain := time.Until(deadline)
			if remain < 1500*time.Millisecond {
				log.Printf("[windscribe] amnezia scan speed ranking skipped: time budget")
				break
			}
			if remain < timeout {
				timeout = remain
			}
		}
		measured++
		k, err := probeConfigSpeed(results[i].cfg, upstream, timeout)
		if err != nil {
			results[i].SpeedKbps = 0
			log.Printf("[speed] amnezia preset=%s server=%s port=%d probe failed (no steady data): %v",
				results[i].Preset.Title, results[i].Hostname, results[i].Port, err)
			continue
		}
		results[i].SpeedKbps = k
		log.Printf("[speed] amnezia preset=%s server=%s port=%d %d kbit/s",
			results[i].Preset.Title, results[i].Hostname, results[i].Port, k)
	}
	return results
}
