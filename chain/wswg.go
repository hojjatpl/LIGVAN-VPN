package main

// Windscribe WireGuard UDP exit for a normal (free included) account,
// following the official Windscribe Android app flow:
//
//   - a Curve25519 keypair is generated on the device; the private key
//     never leaves it (stored encrypted by the app, passed here on
//     stdin only, never logged);
//   - the public key is registered with POST WgConfigs/init
//     (Authorization: Bearer <session hash>, form fields wg_pubkey +
//     device_id + platform + app_version), which returns a preshared
//     key, AllowedIPs and HashedCIDR ranges;
//   - the tunnel address is derived locally from the public key inside
//     the returned hashed CIDR (same derivation as the official app);
//   - servers come from the public server list (per-datacenter
//     wg_pubkey, per-node ip3), endpoint = ip3 + WireGuard UDP port
//     (443 default), DNS 10.255.255.1, keepalive 25;
//   - candidates are probed with real WireGuard handshakes (direct UDP,
//     no Aether/WARP/Proton) and the fastest serves the SOCKS5 exit.
//
// The existing extension-type session is presented as the bearer token.
// Whether Windscribe's server accepts a non-mobile session type at
// WgConfigs/init cannot be proven from client source; if it refuses,
// auto mode falls back to the TCP proxy exit (wsaccount.go) and
// wireguard-only mode reports the refusal honestly. Login itself is
// never retried automatically (lockout risk).

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net"
	"net/netip"
	"net/url"
	"sort"
	"strconv"
	"strings"
	"time"

	"golang.org/x/crypto/curve25519"
)

// wsWGPorts is the DEFAULT probe order (v1.51): rate-limited
// 123 (NTP) and 53 (DNS) are last resorts, never first — they
// handshake then crawl under carrier policing, which read as
// burst-then-stall. A port proven on THIS network may still lead
// via learned stats (logged as learned order), because some
// networks filter everything else.
var wsWGPorts = []int{443, 65142, 1194, 80, 123, 53}

// wsPortPenaltyMs scores a working port by likely data-plane
// quality, not just handshake success.
func wsPortPenaltyMs(port int) int64 {
	switch port {
	case 53:
		return 500
	case 123:
		return 400
	case 80:
		return 300
	default:
		return 0
	}
}

const (
	wsWGDNS      = "10.255.255.1"
	wsWGAppVer   = "3.93.1835"
	wsWGPlatform = "android"
)

// ---- key material ----

// wsWGKeypair returns (private, public) base64 WireGuard keys. A
// supplied private key is validated and its public half derived; an
// empty one generates a fresh clamped Curve25519 keypair.
func wsWGKeypair(supplied string) (privB64, pubB64 string, generated bool, err error) {
	var priv []byte
	if strings.TrimSpace(supplied) != "" {
		priv, err = base64.StdEncoding.DecodeString(strings.TrimSpace(supplied))
		if err != nil || len(priv) != 32 {
			return "", "", false, errors.New("کلید WireGuard ذخیره‌شده خوانده نشد")
		}
	} else {
		priv = make([]byte, 32)
		if _, err := rand.Read(priv); err != nil {
			return "", "", false, err
		}
		priv[0] &= 248
		priv[31] &= 127
		priv[31] |= 64
		generated = true
	}
	pub, err := curve25519.X25519(priv, curve25519.Basepoint)
	if err != nil {
		return "", "", false, err
	}
	return base64.StdEncoding.EncodeToString(priv),
		base64.StdEncoding.EncodeToString(pub), generated, nil
}

func runWSWGKeygen() error {
	priv, pub, _, err := wsWGKeypair("")
	if err != nil {
		return err
	}
	emitJSON("ws-wg-key", map[string]any{"private_key": priv, "public_key": pub})
	return nil
}

func wsWGKeyHash(pubB64 string) string {
	sum := sha256.Sum256([]byte(pubB64))
	return hex.EncodeToString(sum[:16])
}

func wsWGDeviceID(supplied string) string {
	if strings.TrimSpace(supplied) != "" {
		return strings.TrimSpace(supplied)
	}
	b := make([]byte, 16)
	if _, err := rand.Read(b); err != nil {
		return "ligvan-device"
	}
	b[6] = (b[6] & 0x0f) | 0x40
	b[8] = (b[8] & 0x3f) | 0x80
	return fmt.Sprintf("%x-%x-%x-%x-%x", b[0:4], b[4:6], b[6:8], b[8:10], b[10:16])
}

// ---- WgConfigs/init ----

type wsWGRegistration struct {
	PresharedKey string   `json:"preshared_key"`
	AllowedIPs   string   `json:"allowed_ips"`
	AllowedIPsV6 string   `json:"allowed_ips_v6"`
	HashedCIDR   []string `json:"hashed_cidr"`
	HashedCIDRv6 []string `json:"hashed_cidr_v6"`
}

func wsWGInitBody(pubB64, deviceID string, forceInit bool) url.Values {
	v := url.Values{}
	v.Set("wg_pubkey", pubB64)
	v.Set("device_id", deviceID)
	v.Set("platform", wsWGPlatform)
	v.Set("app_version", wsWGAppVer)
	if forceInit {
		v.Set("force_init", "1")
	}
	return v
}

// parseWSWGInit parses the init response tolerantly: config may sit at
// data.config or config, field names are the official ones.
func parseWSWGInit(body []byte) (wsWGRegistration, error) {
	var root map[string]any
	if err := json.Unmarshal(body, &root); err != nil {
		return wsWGRegistration{}, errors.New("پاسخ ثبت کلید Windscribe خوانده نشد")
	}
	if raw, has := root["errorCode"]; has {
		code := 0
		if n, ok := raw.(float64); ok {
			code = int(n)
		}
		msg, _ := root["errorMessage"].(string)
		if msg == "" {
			msg = "بدون توضیح"
		}
		return wsWGRegistration{}, &wsAPIError{Code: code,
			Msg: fmt.Sprintf("Windscribe ثبت کلید WireGuard را رد کرد (%d): %s", code, msg)}
	}
	cfg, _ := root["config"].(map[string]any)
	if cfg == nil {
		if data, ok := root["data"].(map[string]any); ok {
			cfg, _ = data["config"].(map[string]any)
		}
	}
	if cfg == nil {
		return wsWGRegistration{}, errors.New("Windscribe در پاسخ ثبت کلید، کانفیگی نداد")
	}
	strList := func(key string) []string {
		var out []string
		switch v := cfg[key].(type) {
		case []any:
			for _, e := range v {
				if s, ok := e.(string); ok && s != "" {
					out = append(out, s)
				}
			}
		case string:
			if v != "" {
				out = append(out, v)
			}
		}
		return out
	}
	reg := wsWGRegistration{
		PresharedKey: wsStr(cfg, "PresharedKey"),
		AllowedIPs:   wsStr(cfg, "AllowedIPs"),
		AllowedIPsV6: wsStr(cfg, "AllowedIPsV6"),
		HashedCIDR:   strList("HashedCIDR"),
		HashedCIDRv6: strList("HashedCIDRv6"),
	}
	if raw, err := base64.StdEncoding.DecodeString(reg.PresharedKey); err != nil || len(raw) != 32 {
		return wsWGRegistration{}, errors.New("Windscribe کلید اشتراکی WireGuard معتبر نداد")
	}
	if len(reg.HashedCIDR) == 0 {
		return wsWGRegistration{}, errors.New("Windscribe بازه آدرس WireGuard نداد")
	}
	return reg, nil
}

func wsWGRegister(upstream, session, pubB64, deviceID string, forceInit bool) (wsWGRegistration, error) {
	form := wsWGInitBody(pubB64, deviceID, forceInit)
	headers := map[string]string{
		"Accept":        "application/json",
		"Authorization": "Bearer " + session,
		"Content-Type":  "application/x-www-form-urlencoded",
		"User-Agent":    "Windscribe/" + wsWGAppVer + " (" + wsWGPlatform + ")",
	}
	status, body, err := wsHTTPS(upstream, wsAPIHost, "POST", "/WgConfigs/init",
		headers, []byte(form.Encode()), 20*time.Second)
	if err != nil {
		return wsWGRegistration{}, fmt.Errorf("ثبت کلید WireGuard به Windscribe نرسید: %w", err)
	}
	reg, perr := parseWSWGInit(body)
	if perr != nil {
		if status < 200 || status > 299 {
			return wsWGRegistration{}, fmt.Errorf("%v (HTTP %d)", perr, status)
		}
		return wsWGRegistration{}, perr
	}
	return reg, nil
}

// ---- hashed-CIDR tunnel address derivation ----

// wsWGDeriveAddress derives the tunnel IPv4 from the client public key
// inside the first usable hashed CIDR, mirroring the official app.
func wsWGDeriveAddress(pubB64 string, cidrs []string) (netip.Addr, error) {
	pub, err := base64.StdEncoding.DecodeString(pubB64)
	if err != nil || len(pub) != 32 {
		return netip.Addr{}, errors.New("کلید عمومی WireGuard معتبر نیست")
	}
	for _, c := range cidrs {
		pfx, err := netip.ParsePrefix(strings.TrimSpace(c))
		if err != nil || !pfx.Addr().Is4() {
			continue
		}
		return wsWGHashedIPv4(pub, pfx), nil
	}
	return netip.Addr{}, errors.New("بازه آدرس IPv4 برای WireGuard پیدا نشد")
}

// wsWGHashedIPv4 mirrors WireguardUtil.generateWireguardIP in the
// official app: SHA-256 of the raw public key, first 4 bytes as a
// big-endian u32, host bits taken from the hash inside the CIDR. No
// special-case avoidance (network/broadcast addresses are possible,
// exactly as upstream).
func wsWGHashedIPv4(pub []byte, pfx netip.Prefix) netip.Addr {
	digest := sha256.Sum256(pub)
	hash := binary.BigEndian.Uint32(digest[0:4])
	bits := pfx.Bits()
	var hostMask uint32
	if bits == 0 {
		hostMask = 0xFFFFFFFF
	} else {
		hostMask = (uint32(1) << (32 - bits)) - 1
	}
	base := binary.BigEndian.Uint32(pfx.Addr().AsSlice())
	ip := (base &^ hostMask) | (hash & hostMask)
	var b [4]byte
	binary.BigEndian.PutUint32(b[:], ip)
	return netip.AddrFrom4(b)
}

// ---- server list (WireGuard fields) ----

type wsWGHost struct {
	Country  string `json:"country"`
	City     string `json:"city"`
	Hostname string `json:"hostname"`
	// Ikev2IP is the node's `ip` field: the official app's IKEv2
	// gateway (udp/tcp use ip2, stealth/WG endpoint ip3). The
	// hostname alone does not resolve to this address, which is
	// why a hostname-only platform profile failed fast (v2.36).
	Ikev2IP  string `json:"ikev2_ip,omitempty"`
	IP3      string `json:"ip3"`
	WGPubKey string `json:"wg_pubkey"`
	Pro      bool   `json:"pro"`
	Health   int    `json:"health"` // lower better, -1 unknown
}

// parseWSWGServerList parses both serverlist shapes (mob-v2 and the
// firefox list): data[] -> groups[] (wg_pubkey, pro, health) ->
// hosts[]/nodes[] (hostname, ip/ip2/ip3).
func parseWSWGServerList(body []byte, premium bool) ([]wsWGHost, error) {
	var list struct {
		Data []struct {
			CountryCode string `json:"country_code"`
			PremiumOnly int    `json:"premium_only"`
			Groups      []struct {
				City     string `json:"city"`
				Nick     string `json:"nick"`
				Pro      int    `json:"pro"`
				Health   *int   `json:"health"`
				WGPubKey string `json:"wg_pubkey"`
				Hosts    []struct {
					Hostname string `json:"hostname"`
					IP       string `json:"ip"`
					IP2      string `json:"ip2"`
					IP3      string `json:"ip3"`
				} `json:"hosts"`
				Nodes []struct {
					Hostname string `json:"hostname"`
					IP       string `json:"ip"`
					IP2      string `json:"ip2"`
					IP3      string `json:"ip3"`
					Health   *int   `json:"health"`
					FD       int    `json:"fd"`
				} `json:"nodes"`
			} `json:"groups"`
		} `json:"data"`
	}
	if err := json.Unmarshal(body, &list); err != nil {
		return nil, errors.New("لیست سرور WireGuard خوانده نشد")
	}
	var out []wsWGHost
	for _, country := range list.Data {
		code := strings.ToUpper(country.CountryCode)
		if len(code) != 2 {
			continue
		}
		if !premium && country.PremiumOnly == 1 {
			continue
		}
		for _, g := range country.Groups {
			if g.WGPubKey == "" {
				continue
			}
			if raw, err := base64.StdEncoding.DecodeString(g.WGPubKey); err != nil || len(raw) != 32 {
				continue
			}
			pro := g.Pro == 1
			if !premium && pro {
				continue
			}
			city := g.City
			if city == "" {
				city = g.Nick
			}
			health := -1
			if g.Health != nil {
				health = *g.Health
			}
			add := func(hostname, ip, ip2, ip3 string, h int) {
				// totallyacdn.com hosts are TCP-proxy endpoints,
				// never WireGuard/AmneziaWG (v1.52: firefox list
				// poisoned WG cache, 0% handshakes).
				if strings.HasSuffix(strings.ToLower(hostname), ".totallyacdn.com") {
					return
				}
				endpointIP := ip3
				if endpointIP == "" {
					endpointIP = ip2
				}
				if endpointIP == "" {
					endpointIP = ip
				}
				if endpointIP == "" && hostname == "" {
					return
				}
				out = append(out, wsWGHost{Country: code, City: city,
					Hostname: hostname, Ikev2IP: ip, IP3: endpointIP,
					WGPubKey: g.WGPubKey, Pro: pro, Health: h})
			}
			for _, h := range g.Hosts {
				add(h.Hostname, h.IP, h.IP2, h.IP3, health)
			}
			for _, n := range g.Nodes {
				if n.FD != 0 {
					continue // draining node
				}
				h := health
				if n.Health != nil {
					h = *n.Health
				}
				add(n.Hostname, n.IP, n.IP2, n.IP3, h)
			}
		}
	}
	if len(out) == 0 {
		return nil, errors.New("در لیست سرور Windscribe سرور WireGuard پیدا نشد")
	}
	return out, nil
}

func wsWGServerList(upstream string, premium bool) ([]wsWGHost, error) {
	pro := 0
	if premium {
		pro = 1
	}
	// mob-v2 ONLY: the firefox list carries totallyacdn.com
	// TCP-proxy hostnames/IPs; using it as WG fallback poisoned
	// the WG cache (hosts=61) and AmneziaWG handshaked 0%.
	paths := []string{
		fmt.Sprintf("/serverlist/mob-v2/%d/0", pro),
	}
	var lastErr error
	for _, path := range paths {
		status, body, err := wsHTTPS(upstream, wsAssetsHost, "GET", path,
			map[string]string{"Accept": "application/json", "User-Agent": wsAgent},
			nil, 15*time.Second)
		if err != nil {
			lastErr = err
			continue
		}
		if status < 200 || status > 299 {
			lastErr = fmt.Errorf("لیست سرور Windscribe پاسخ %d داد", status)
			continue
		}
		hosts, perr := parseWSWGServerList(body, premium)
		if perr == nil {
			log.Printf("[windscribe] wg server list %s hosts=%d", path, len(hosts))
			return hosts, nil
		}
		lastErr = perr
	}
	return nil, lastErr
}

// wsWGCandidates picks probe candidates for a country (or auto):
// nearest countries first in auto, then health. Auto gets a wider
// pool (16, max 2 per country) so nearby exits actually race;
// explicit country gets 12 same-country candidates, beyond old 5/6.
func wsWGCandidates(hosts []wsWGHost, want string) []wsWGHost {
	auto := want == "" || want == "AUTO"
	var candidates []wsWGHost
	for _, h := range hosts {
		if auto || h.Country == want {
			candidates = append(candidates, h)
		}
	}
	sort.SliceStable(candidates, func(i, j int) bool {
		if auto && wsNearRank(candidates[i].Country) != wsNearRank(candidates[j].Country) {
			return wsNearRank(candidates[i].Country) < wsNearRank(candidates[j].Country)
		}
		hi, hj := candidates[i].Health, candidates[j].Health
		if hi < 0 {
			hi = 1 << 30
		}
		if hj < 0 {
			hj = 1 << 30
		}
		return hi < hj
	})
	limit := wsMaxProbes
	if auto {
		limit = wsAutoMaxProbes
	}
	if len(candidates) > limit {
		if auto {
			perCountry := map[string]int{}
			var picked []wsWGHost
			for _, h := range candidates {
				if perCountry[h.Country] >= 2 {
					continue
				}
				perCountry[h.Country]++
				picked = append(picked, h)
				if len(picked) == limit {
					break
				}
			}
			candidates = picked
		} else {
			candidates = candidates[:limit]
		}
	}
	return candidates
}

// ---- cache ----

type wsWGCache struct {
	PubKeyHash   string           `json:"pubkey_hash"`
	Registration wsWGRegistration `json:"registration"`
	Hosts        []wsWGHost       `json:"hosts"`
	Premium      bool             `json:"premium"`
	// Port is the UDP port that last handshaked on this network
	// (123 on Hojjat's, where 443/80/53 are filtered). Probing it
	// first saves ~14s of dead-port rounds on every connect.
	Port int `json:"port,omitempty"`
	// PortStats remembers per-port handshake outcomes on this
	// network so probe order learns: v1.40 burned 16s walking
	// 123/443/1194 (all dead here) before 65142 answered.
	PortStats map[string]*wsPortStat `json:"port_stats,omitempty"`
	Last      *wsLastGood            `json:"last_good,omitempty"`
	// FailedHosts remembers hosts whose self-check / traffic
	// verification / health check just failed (hostname -> unix
	// time). They are excluded for wsFailedHostTTL across
	// reconnects and health-recovery cycles, so a dead server is
	// never fast-path retried minutes later (v1.48: the same CA
	// host failed, was re-cached, and retried after refresh).
	FailedHosts map[string]int64 `json:"failed_hosts,omitempty"`
	// PlainWGBlockedUntil: plain WireGuard handshakes were
	// blocked on this network (36s of timeouts); auto mode skips
	// plain WG until then and goes AmneziaWG first (v1.51).
	PlainWGBlockedUntil int64 `json:"plain_wg_blocked_until,omitempty"`
	SavedAt             int64 `json:"saved_at"`
	// ClearLast / ClearFailedHosts are transient merge directives
	// for wsSaveCache: an explicit invalidation must not be
	// resurrected by merging the previous cache file.
	ClearLast        bool     `json:"-"`
	ClearFailedHosts []string `json:"-"`
}

const wsFailedHostTTL = 30 * time.Minute

func (c *wsWGCache) markHostFailed(host string, now time.Time) {
	if host == "" {
		return
	}
	if c.FailedHosts == nil {
		c.FailedHosts = map[string]int64{}
	}
	c.FailedHosts[host] = now.Unix()
	// A fresh failure supersedes any pending clear directive for
	// the same host, or the merge would delete this exclusion.
	kept := c.ClearFailedHosts[:0]
	for _, h := range c.ClearFailedHosts {
		if h != host {
			kept = append(kept, h)
		}
	}
	c.ClearFailedHosts = kept
	// Prune expired exclusions so the map cannot grow forever.
	for h, at := range c.FailedHosts {
		if now.Sub(time.Unix(at, 0)) > wsFailedHostTTL {
			delete(c.FailedHosts, h)
		}
	}
}

func (c *wsWGCache) clearHostFailed(host string) {
	if host == "" {
		return
	}
	delete(c.FailedHosts, host)
	c.ClearFailedHosts = append(c.ClearFailedHosts, host)
}

// wsHostExcluded reports whether host failed recently enough to
// stay excluded from probing / fast path.
func wsHostExcluded(failed map[string]int64, host string, now time.Time) bool {
	at, ok := failed[host]
	return ok && host != "" && now.Sub(time.Unix(at, 0)) <= wsFailedHostTTL
}

// wsFilterExcludedHosts drops recently-failed hosts, returning the
// excluded hostnames for logging.
func wsFilterExcludedHosts(hosts []wsWGHost, failed map[string]int64,
	now time.Time) (kept []wsWGHost, excluded []string) {
	for _, h := range hosts {
		if wsHostExcluded(failed, h.Hostname, now) {
			excluded = append(excluded, h.Hostname)
			continue
		}
		kept = append(kept, h)
	}
	return kept, excluded
}

// wsNearTiers groups auto candidates into distance tiers that are
// probed in rounds: near (rank<=5: TR..CH) first, then the rest of
// Europe (6..9), and far countries (US/CA/MX and beyond) only when
// nearer tiers produced no handshake at all. A far host can no
// longer win an early-grace probe round while near hosts were
// still answering. Manual country selection is a single tier.
func wsNearTiers(hosts []wsWGHost, auto bool) [][]wsWGHost {
	if !auto {
		if len(hosts) == 0 {
			return nil
		}
		return [][]wsWGHost{hosts}
	}
	var tiers [3][]wsWGHost
	for _, h := range hosts {
		switch r := wsNearRank(h.Country); {
		case r <= 5:
			tiers[0] = append(tiers[0], h)
		case r <= 9:
			tiers[1] = append(tiers[1], h)
		default:
			tiers[2] = append(tiers[2], h)
		}
	}
	var out [][]wsWGHost
	for _, t := range tiers {
		if len(t) > 0 {
			out = append(out, t)
		}
	}
	return out
}

// wsLastGood is the server+port+preset that last carried a verified
// connect (or won the Amnezia scan). A repeat connect tries it
// directly — no probe round, no re-handshake race — so the common
// case is one handshake + self-check, a few seconds total.
type wsLastGood struct {
	Hostname    string `json:"hostname"`
	Country     string `json:"country"`
	Port        int    `json:"port"`
	PresetID    string `json:"preset_id,omitempty"`
	PresetTitle string `json:"preset_title,omitempty"`
	RTTms       int64  `json:"rtt_ms,omitempty"`
	SpeedKbps   int64  `json:"speed_kbps,omitempty"`
	SavedAt     int64  `json:"saved_at"`
}

func (l *wsLastGood) matchesPreset(preset *amneziaPreset) bool {
	if l == nil {
		return false
	}
	if preset == nil {
		return l.PresetID == "" && l.PresetTitle == ""
	}
	return l.PresetID == preset.ID || l.PresetTitle == preset.Title
}

// wsPortStat is one UDP port's learned handshake record.
type wsPortStat struct {
	OK       int   `json:"ok,omitempty"`
	Fail     int   `json:"fail,omitempty"`
	LastOK   int64 `json:"last_ok,omitempty"`
	LastFail int64 `json:"last_fail,omitempty"`
}

func (c *wsWGCache) recordPort(port int, ok bool) {
	if c.PortStats == nil {
		c.PortStats = map[string]*wsPortStat{}
	}
	k := strconv.Itoa(port)
	st := c.PortStats[k]
	if st == nil {
		st = &wsPortStat{}
		c.PortStats[k] = st
	}
	if ok {
		st.OK++
		st.LastOK = time.Now().Unix()
	} else {
		st.Fail++
		st.LastFail = time.Now().Unix()
	}
}

// wsWGPortOrder puts the cached working port first, then the
// official fallback order without duplicates.
func wsWGPortOrder(cached int) []int {
	return wsWGPortOrderLearned(cached, nil)
}

// wsWGPortOrderLearned orders ports by what this network actually
// did: a port that handshaked recently leads, ports that failed
// within a day (with no success since) go last, throttled 53/80
// never jump the queue. Unknown ports keep the official order.
func wsWGPortOrderLearned(cached int, stats map[string]*wsPortStat) []int {
	now := time.Now().Unix()
	score := func(p int) int {
		sc := 0
		for i, q := range wsWGPorts {
			if q == p {
				sc = i * 10
			}
		}
		if p == cached && wsPortPenaltyMs(p) == 0 {
			sc -= 100
		}
		if st := stats[strconv.Itoa(p)]; st != nil {
			if st.LastOK > 0 && now-st.LastOK < 7*24*3600 && st.LastOK >= st.LastFail {
				sc -= 1000 // proven on this network leads (learned)
			}
			if st.LastFail > st.LastOK && now-st.LastFail < 24*3600 {
				sc += 200
			}
		}
		if wsPortPenaltyMs(p) > 0 {
			sc += 300
		}
		return sc
	}
	out := append([]int(nil), wsWGPorts...)
	sort.SliceStable(out, func(i, j int) bool { return score(out[i]) < score(out[j]) })
	return out
}

// wsWGPortOrderAmnezia orders Amnezia UDP ports adaptively from
// what this network actually did, so the same build is fast on
// both users' networks:
//   - first ever (no stats): 443, 65142, 1194, 80, then
//     rate-limited 123/53 last (v1.51);
//   - a port that handshaked recently leads (Hojjat: 65142,
//     while 443/80 repeatedly dead);
//   - a port that failed within a day with no success since is
//     demoted behind unknown ports, but stays in the order: it is
//     rechecked in the same connect if the proven port fails, and
//     the demotion expires after a day (periodic re-check, not
//     two dead rounds on every connect/scan).
func wsWGPortOrderAmnezia(cached int, stats ...map[string]*wsPortStat) []int {
	var st map[string]*wsPortStat
	if len(stats) > 0 {
		st = stats[0]
	}
	return wsWGPortOrderAmneziaAt(cached, st, time.Now())
}

func wsWGPortOrderAmneziaAt(cached int, stats map[string]*wsPortStat, now time.Time) []int {
	base := map[int]int{443: 0, 65142: 10, 1194: 20, 80: 30, 123: 400, 53: 500}
	score := func(p int) int {
		sc, ok := base[p]
		if !ok {
			sc = 150
		}
		if p == cached {
			sc -= 20
		}
		if st := stats[strconv.Itoa(p)]; st != nil {
			if st.LastOK > 0 && now.Sub(time.Unix(st.LastOK, 0)) <= 7*24*time.Hour && st.LastOK >= st.LastFail {
				sc -= 1000 // proven on this network leads (learned)
			}
			if st.LastFail > st.LastOK &&
				now.Sub(time.Unix(st.LastFail, 0)) <= 24*time.Hour {
				sc += 160
			}
		}
		return sc
	}
	out := append([]int(nil), wsWGPorts...)
	sort.SliceStable(out, func(i, j int) bool { return score(out[i]) < score(out[j]) })
	return out
}

// ---- connect ----

func keyHex(b64 string) (string, error) {
	raw, err := base64.StdEncoding.DecodeString(b64)
	if err != nil || len(raw) != 32 {
		return "", errors.New("کلید WireGuard معتبر نیست")
	}
	return hex.EncodeToString(raw), nil
}

// wsWGBuildCandidates turns hosts into probe-ready configs on one port.
// wsAmneziaScanPortOrder: scan order [65142,443,80,123,1194,53].
// v2.37: 65142 leads — it is the port that answered on both
// Hojjat's and Alireza's networks while 80/443 handshaked no
// preset at all (Alireza v2.36 log); a port proven on this
// network recently still leads over the base order, and a
// recently-failed port is demoted behind unknown ones.
func wsAmneziaScanPortOrder(cached int, stats map[string]*wsPortStat) []int {
	base := []int{65142, 443, 80, 123, 1194, 53}
	proven := 0
	now := time.Now().Unix()
	for _, p := range base {
		if st := stats[strconv.Itoa(p)]; st != nil && st.LastOK > 0 &&
			now-st.LastOK < 7*24*3600 && st.LastOK >= st.LastFail {
			if proven == 0 || st.LastOK > stats[strconv.Itoa(proven)].LastOK {
				proven = p
			}
		}
	}
	out := append([]int(nil), base...)
	if proven != 0 {
		out = []int{proven}
		for _, p := range base {
			if p != proven {
				out = append(out, p)
			}
		}
	}
	// Recently-failed (24h, no success since) ports go behind
	// the unknown ones; the proven leader never moves.
	failed := func(p int) bool {
		st := stats[strconv.Itoa(p)]
		return st != nil && st.LastFail > st.LastOK &&
			now-st.LastFail < 24*3600
	}
	sort.SliceStable(out, func(i, j int) bool {
		if out[i] == proven {
			return true
		}
		if out[j] == proven {
			return false
		}
		return !failed(out[i]) && failed(out[j])
	})
	return out
}

func wsWGBuildCandidates(upstream string, hosts []wsWGHost, privB64 string,
	reg wsWGRegistration, port int, preset *amneziaPreset) []wsCandidate {
	privHex, err := keyHex(privB64)
	if err != nil {
		return nil
	}
	pskHex, err := keyHex(reg.PresharedKey)
	if err != nil {
		return nil
	}
	pubB64 := ""
	if raw, derr := base64.StdEncoding.DecodeString(privB64); derr == nil {
		if pub, xerr := curve25519.X25519(raw, curve25519.Basepoint); xerr == nil {
			pubB64 = base64.StdEncoding.EncodeToString(pub)
		}
	}
	addr, err := wsWGDeriveAddress(pubB64, reg.HashedCIDR)
	if err != nil {
		log.Printf("[windscribe] wg address derive failed: %v", err)
		return nil
	}
	// Official in-tunnel DNS first, public resolvers through the
	// tunnel as fallback (see LookupHost).
	dns := []netip.Addr{netip.MustParseAddr(wsWGDNS),
		netip.MustParseAddr("1.1.1.1"), netip.MustParseAddr("8.8.8.8")}
	var out []wsCandidate
	for _, h := range hosts {
		serverHex, err := keyHex(h.WGPubKey)
		if err != nil {
			continue
		}
		endpoint := ""
		if ip, perr := netip.ParseAddr(h.IP3); perr == nil && ip.Is4() && wsPublicIP(ip) {
			endpoint = net.JoinHostPort(ip.String(), strconv.Itoa(port))
		} else if h.Hostname != "" {
			ep, rerr := resolveEndpoint(net.JoinHostPort(h.Hostname, strconv.Itoa(port)), upstream)
			if rerr != nil {
				log.Printf("[windscribe] wg probe %s country=%s failed: resolve %v",
					h.Hostname, h.Country, rerr)
				continue
			}
			endpoint = ep
		} else {
			continue
		}
		name := h.Hostname
		if name == "" {
			name = h.IP3
		}
		// Amnezia: slightly smaller MTU (1240) so the outer UDP
		// packet stays under tight carrier path MTUs and never
		// fragments; plain WG keeps the official 1280.
		mtu := 1280
		if preset != nil {
			mtu = 1240
		}
		out = append(out, wsCandidate{country: h.Country, name: name, cfg: &wgConfig{
			PrivateKeyHex:   privHex,
			PublicKeyHex:    serverHex,
			PresharedKeyHex: pskHex,
			Address:         addr,
			DNS:             dns,
			Endpoint:        endpoint,
			MTU:             mtu,
			// 10s, not the official 25: Iranian mobile NAT UDP
			// mappings commonly expire well under 25s, and a dead
			// mapping looks exactly like the user's flapping /
			// slow-resume Windscribe. Proton chain uses 5.
			Keepalive: 10,
			Label:     "windscribe",
			Amnezia:   preset,
		}})
	}
	return out
}

// wsWGProbeFn is injectable for tests.
var wsWGProbeFn = probeConfigCtx

// wsWGProbeRound probes candidates SEQUENTIALLY (nearest first)
// with early exit. Parallel probe devices share one client
// keypair and steal each other's server peer endpoint
// (WireGuard roaming), which made healthy hosts look dead and
// killed every parallel speed probe in v1.49. Serial probes
// with a short per-candidate cap and a round budget are both
// correct and faster than waiting out parallel timeouts.
func wsWGProbeRound(upstream string, candidates []wsCandidate, timeout time.Duration) []wsCandidate {
	perCandidate := timeout
	if perCandidate > 1500*time.Millisecond {
		perCandidate = 1200 * time.Millisecond
	}
	budget := 4 * time.Second
	start := time.Now()
	var ok []wsCandidate
	for i := range candidates {
		if len(ok) >= 5 || time.Since(start) > budget {
			break
		}
		c := candidates[i]
		rtt, err := wsWGProbeFn(context.Background(), c.cfg, upstream, perCandidate)
		if err != nil {
			log.Printf("[windscribe] wg probe %s country=%s endpoint=%s failed: %v",
				c.name, c.country, c.cfg.Endpoint, err)
			continue
		}
		log.Printf("[windscribe] wg probe %s country=%s endpoint=%s rtt=%dms",
			c.name, c.country, c.cfg.Endpoint, rtt.Milliseconds())
		c.rtt = rtt
		ok = append(ok, c)
	}
	sort.SliceStable(ok, func(i, j int) bool {
		si := ok[i].rtt.Milliseconds() + wsCountryPenaltyMs(ok[i].country)
		sj := ok[j].rtt.Milliseconds() + wsCountryPenaltyMs(ok[j].country)
		return si < sj
	})
	return ok
}

// wsWGAttemptHooks carries the cache side effects of an attempt.
// onVerified runs only after the chain self-check proved real
// traffic through the tunnel — that is the only moment a server
// may be cached as last-good. onFailed runs when a candidate's
// self-check/verification failed: the host is excluded and its
// cache invalidated, never retried in this or the next cycle.
type wsWGAttemptHooks struct {
	onVerified func(wsCandidate, int)
	onFailed   func(wsCandidate, int, error)
	excluded   map[string]int64
	// preferredHost/Port: the exact combo the auto-pick scan
	// just proved (profile+host+port). It is tried first so the
	// connect uses the evaluated combo, not a different host
	// that merely handshakes (v1.49 scan proved ch-025, connect
	// chose de-040 and failed self-check).
	preferredHost  string
	preferredPort  int
	preferredSpeed int64 // sustained kbit/s measured in scan
}

// wsLastGoodUsable reports whether the cached last-good may be
// tried at all: a just-failed (excluded) host never gets a fast
// path or fallback retry.
func wsLastGoodUsable(last *wsLastGood, excluded map[string]int64, now time.Time) bool {
	return last != nil && last.Hostname != "" &&
		!wsHostExcluded(excluded, last.Hostname, now)
}

// wsWGAttempt is one full WireGuard attempt with a given registration +
// host list. It blocks serving on success.
func wsWGAttempt(upstream, listen, want, privB64 string,
	reg wsWGRegistration, hosts []wsWGHost, cachedPort int,
	preset *amneziaPreset, last *wsLastGood,
	onWin func(wsCandidate, int)) error {
	// Legacy wrapper: onWin now means "verified", not "chosen".
	return wsWGAttemptLearned(upstream, listen, want, privB64, reg, hosts,
		cachedPort, preset, last, wsWGAttemptHooks{onVerified: onWin}, nil, nil)
}

// wsWGAttemptLearned additionally takes learned port stats and a
// recorder so every probe round teaches the next connect's order.
func wsWGAttemptLearned(upstream, listen, want, privB64 string,
	reg wsWGRegistration, hosts []wsWGHost, cachedPort int,
	preset *amneziaPreset, last *wsLastGood,
	hooks wsWGAttemptHooks,
	portStats map[string]*wsPortStat,
	onPort func(port int, ok bool)) error {
	attemptStart := time.Now()
	autoWant := want == "" || want == "AUTO"
	excluded := map[string]int64{}
	for h, at := range hooks.excluded {
		excluded[h] = at
	}
	failCandidate := func(c wsCandidate, port int, err error) {
		excluded[c.name] = time.Now().Unix()
		log.Printf("[windscribe] wg excluding host %s country=%s port=%d for %s after failure (%v)",
			c.name, c.country, port, wsFailedHostTTL, err)
		if hooks.onFailed != nil {
			hooks.onFailed(c, port, err)
		}
	}
	verifiedCb := func(c wsCandidate, port int) func() {
		return func() {
			log.Printf("[windscribe] wg candidate verified server=%s country=%s port=%d elapsed=%ds",
				c.name, c.country, port, int(time.Since(attemptStart).Seconds()))
			if hooks.onVerified != nil {
				hooks.onVerified(c, port)
			}
		}
	}
	picked := wsWGCandidates(hosts, want)
	if len(picked) == 0 {
		return fmt.Errorf("Windscribe برای کشور %s سرور WireGuard در پلن تو ندارد", want)
	}
	// Recently-failed hosts are out of this cycle entirely. In
	// auto mode, widen the pool from the full host list so near
	// alternatives replace the excluded ones instead of the pool
	// shrinking to far leftovers.
	if kept, gone := wsFilterExcludedHosts(picked, excluded, time.Now()); len(gone) > 0 {
		log.Printf("[windscribe] wg excluded recently-failed hosts: %s", strings.Join(gone, ","))
		picked = kept
		if autoWant && len(picked) < 3 {
			if allKept, _ := wsFilterExcludedHosts(hosts, excluded, time.Now()); len(allKept) > 0 {
				if widened := wsWGCandidates(allKept, want); len(widened) > len(picked) {
					picked = widened
				}
			}
		}
		if len(picked) == 0 {
			// No alternative exists (manual country, every host
			// just failed): retrying is the only option, and it
			// is logged honestly instead of failing outright.
			log.Printf("[windscribe] wg all %s candidates excluded; retrying them as last resort", want)
			picked = wsWGCandidates(hosts, want)
			excluded = map[string]int64{}
		}
	}
	protoLog := func(port int) {
		if preset != nil {
			log.Printf("[windscribe] protocol=amneziawg preset=%s port=%d", preset.Title, port)
		} else {
			log.Printf("[windscribe] protocol=wireguard-udp port=%d", port)
		}
	}
	if hooks.preferredHost != "" && hooks.preferredPort > 0 &&
		!wsHostExcluded(excluded, hooks.preferredHost, time.Now()) {
		for _, h := range hosts {
			if h.Hostname != hooks.preferredHost {
				continue
			}
			if !autoWant && h.Country != want {
				break
			}
			cands := wsWGBuildCandidates(upstream, []wsWGHost{h}, privB64, reg, hooks.preferredPort, preset)
			if len(cands) == 1 {
				cands[0].port = hooks.preferredPort
				cands[0].speedKbps = hooks.preferredSpeed
				cands[0].speedTested = hooks.preferredSpeed >= 0
				protoLog(hooks.preferredPort)
				log.Printf("[windscribe] wg connecting scan-proven combo server=%s country=%s port=%d",
					cands[0].name, cands[0].country, hooks.preferredPort)
				err := serveChainVerifyTimeout(cands[0].cfg, upstream, listen, nil,
					10*time.Second, verifiedCb(cands[0], hooks.preferredPort))
				if err == nil {
					return nil
				}
				log.Printf("[windscribe] wg scan-proven combo failed (%v); probing alternatives", err)
				failCandidate(cands[0], hooks.preferredPort, err)
			}
			break
		}
	}
	// Fast path: the last verified server, tried directly. Its
	// self-check is the proof; probing six servers first only added
	// a handshake race and a second handshake on the winner.
	// In auto mode a far-country or throttled-port last-good must not
	// short-circuit probing near servers, and a slow (>400ms RTT)
	// last-good must not lock the connect onto a bad server: both
	// become fallback only. A just-failed last-good is not tried
	// at all (excluded above).
	lastGoodSlow := last != nil && last.RTTms > 400
	// v1.51 cache-poisoning gate: a combo recorded with speed=0
	// (sustained check failed / never measured) is never reused,
	// fast-path or fallback — it handshakes and then stalls.
	lastGoodNoSpeed := last != nil && last.SpeedKbps <= 0
	if lastGoodNoSpeed {
		log.Printf("[windscribe] wg cached combo skipped due speed=0 server=%s port=%d preset=%s; fresh scan/probe instead",
			last.Hostname, last.Port, last.PresetTitle)
	}
	lastGoodQuality := wsLastGoodUsable(last, excluded, time.Now()) && !lastGoodSlow && !lastGoodNoSpeed && (!autoWant ||
		(wsNearRank(last.Country) <= 8 && wsPortPenaltyMs(last.Port) == 0))
	var deferredLast *wsLastGood
	if last != nil && !wsLastGoodUsable(last, excluded, time.Now()) {
		log.Printf("[windscribe] wg last good %s excluded after recent failure; not retrying it", last.Hostname)
	} else if last != nil && !lastGoodQuality && !lastGoodNoSpeed && (autoWant || lastGoodSlow) {
		deferredLast = last
		log.Printf("[windscribe] wg last good %s country=%s port=%d rtt=%dms kept as fallback only (slow or auto prefers near/fast)",
			last.Hostname, last.Country, last.Port, last.RTTms)
	}
	if lastGoodQuality && last.Port > 0 && last.matchesPreset(preset) &&
		(autoWant || last.Country == want) {
		for _, h := range hosts {
			if h.Hostname != last.Hostname || h.Country != last.Country {
				continue
			}
			cands := wsWGBuildCandidates(upstream, []wsWGHost{h}, privB64, reg, last.Port, preset)
			if len(cands) == 1 {
				cands[0].rtt = time.Duration(last.RTTms) * time.Millisecond
				cands[0].port = last.Port
				cands[0].speedKbps = last.SpeedKbps
				cands[0].speedTested = last.SpeedKbps > 0
				protoLog(last.Port)
				log.Printf("[windscribe] wg fast path: last good server %s country=%s endpoint=%s",
					cands[0].name, cands[0].country, cands[0].cfg.Endpoint)
				err := serveChainVerifyTimeout(cands[0].cfg, upstream, listen, nil,
					6*time.Second, verifiedCb(cands[0], last.Port))
				if err == nil {
					return nil
				}
				log.Printf("[windscribe] wg fast path failed (%v); probing", err)
				failCandidate(cands[0], last.Port, err)
				var rest []wsWGHost
				for _, ph := range picked {
					if ph.Hostname != last.Hostname {
						rest = append(rest, ph)
					}
				}
				if len(rest) > 0 {
					picked = rest
				}
			}
			break
		}
	}
	// Probe in distance tiers (auto) and adaptive port order.
	// Far countries are only probed when nearer tiers produced no
	// handshake on any port; a slow near winner probes up to two
	// more ports within its tier before serving.
	portOrder := wsWGPortOrderLearned(cachedPort, portStats)
	if preset != nil {
		portOrder = wsWGPortOrderAmnezia(cachedPort, portStats)
	}
	log.Printf("[windscribe] wg learned port order=%v (cached=%d)", portOrder, cachedPort)
	var winners []wsCandidate
	winPort := 0
	tiers := wsNearTiers(picked, autoWant)
	for ti, tier := range tiers {
		if ti > 0 {
			bestSoFar := time.Duration(0)
			for _, w := range winners {
				if bestSoFar == 0 || w.rtt < bestSoFar {
					bestSoFar = w.rtt
				}
			}
			if len(winners) > 0 && bestSoFar <= 400*time.Millisecond {
				break
			}
			// All near winners above the 400ms threshold is not a
			// reason to drop to TCP: race other countries on UDP
			// first (auto), exactly like no-handshake expansion.
			log.Printf("[windscribe] wg near tiers best=%dms (threshold 400ms); expanding UDP to farther countries (tier %d/%d hosts=%d)",
				bestSoFar.Milliseconds(), ti+1, len(tiers), len(tier))
		}
		portRounds := 0
		for pi, port := range portOrder {
			roundHosts := tier
			// Handshakes here answer in ~200ms or never; long
			// dead-port rounds were most of the slow connects.
			timeout := 2500 * time.Millisecond
			if pi > 0 {
				if len(roundHosts) > 6 {
					roundHosts = roundHosts[:6]
				}
				timeout = 2 * time.Second
				log.Printf("[windscribe] wg retrying on udp port %d", port)
			}
			candidates := wsWGBuildCandidates(upstream, roundHosts, privB64, reg, port, preset)
			if len(candidates) == 0 {
				continue
			}
			round := wsWGProbeRound(upstream, candidates, timeout)
			if onPort != nil {
				onPort(port, len(round) > 0)
			}
			if len(round) == 0 {
				continue
			}
			for i := range round {
				round[i].port = port
			}
			if winPort == 0 {
				winPort = port
			}
			winners = append(winners, round...)
			portRounds++
			bestRTT := winners[0].rtt
			for _, w := range winners {
				if w.rtt < bestRTT {
					bestRTT = w.rtt
				}
			}
			if bestRTT <= 400*time.Millisecond || portRounds >= 3 {
				break
			}
			log.Printf("[windscribe] wg best rtt=%dms on port %d is slow; probing another port",
				bestRTT.Milliseconds(), port)
		}
		// Continue to next tier when every winner is >400ms.
		bestTier := time.Duration(0)
		for _, w := range winners {
			if bestTier == 0 || w.rtt < bestTier {
				bestTier = w.rtt
			}
		}
		if len(winners) > 0 && bestTier <= 400*time.Millisecond {
			break
		}
	}
	if len(winners) > 1 {
		sort.SliceStable(winners, func(i, j int) bool {
			si := winners[i].rtt.Milliseconds() + wsCountryPenaltyMs(winners[i].country) + wsPortPenaltyMs(winners[i].port)
			sj := winners[j].rtt.Milliseconds() + wsCountryPenaltyMs(winners[j].country) + wsPortPenaltyMs(winners[j].port)
			return si < sj
		})
	}
	if len(winners) == 0 && deferredLast != nil && deferredLast.matchesPreset(preset) &&
		wsLastGoodUsable(deferredLast, excluded, time.Now()) {
		for _, h := range hosts {
			if h.Hostname != deferredLast.Hostname || h.Country != deferredLast.Country {
				continue
			}
			cands := wsWGBuildCandidates(upstream, []wsWGHost{h}, privB64, reg, deferredLast.Port, preset)
			if len(cands) == 1 {
				cands[0].rtt = time.Duration(deferredLast.RTTms) * time.Millisecond
				cands[0].port = deferredLast.Port
				protoLog(deferredLast.Port)
				log.Printf("[windscribe] wg fallback to last good server %s country=%s endpoint=%s",
					cands[0].name, cands[0].country, cands[0].cfg.Endpoint)
				err := serveChainVerifyTimeout(cands[0].cfg, upstream, listen, nil,
					6*time.Second, verifiedCb(cands[0], deferredLast.Port))
				if err == nil {
					return nil
				}
				failCandidate(cands[0], deferredLast.Port, err)
			}
			break
		}
	}
	if len(winners) == 0 {
		log.Printf("[windscribe] wg connect failed elapsed=%ds (no handshake in any tier/port)",
			int(time.Since(attemptStart).Seconds()))
		return errors.New("هیچ سرور WireGuard مستقیم جواب نداد (هندشیک UDP رد شد یا شبکه UDP را بسته)")
	}
	protoLog(winPort)
	{
		// Plain WG and AmneziaWG alike: handshake RTT alone crowns
		// servers whose data plane is slow/unstable. Rank top
		// winners by measured steady throughput; no-steady-data
		// candidates are dropped by wsConnectOrder.
		label := "windscribe-wg"
		if preset != nil {
			label = "amnezia"
		}
		winners = rankBySpeedLabel(upstream, winners, label)
	}
	var lastErr error
	attempts := 0
	for _, best := range wsConnectOrder(winners) {
		if attempts >= 3 {
			break
		}
		if wsHostExcluded(excluded, best.name, time.Now()) {
			log.Printf("[windscribe] wg skipping excluded host %s", best.name)
			continue
		}
		// Honest total budget: do not start another dead-host
		// verification deep into a connect that already burned
		// its budget; fail honestly so recovery/refresh runs.
		if elapsed := time.Since(attemptStart); attempts > 0 && elapsed > 40*time.Second {
			log.Printf("[windscribe] wg connect budget exhausted elapsed=%ds attempts=%d; not starting another candidate",
				int(elapsed.Seconds()), attempts)
			break
		}
		attempts++
		bestPort := best.port
		if bestPort == 0 {
			bestPort = winPort
		}
		log.Printf("[windscribe] wg connecting server=%s country=%s rank=%d endpoint=%s rtt=%dms speed=%d kbit/s (reason: near-tier probe winner, speed-ranked)",
			best.name, best.country, wsNearRank(best.country), best.cfg.Endpoint,
			best.rtt.Milliseconds(), best.speedKbps)
		// Bounded self-check per candidate (10s, tight attempts):
		// a dead host switches to the next candidate in seconds.
		if err := serveChainVerifyTimeout(best.cfg, upstream, listen, nil,
			10*time.Second, verifiedCb(best, bestPort)); err != nil {
			lastErr = err
			log.Printf("[windscribe] wg server %s failed (%v), trying next", best.name, err)
			failCandidate(best, bestPort, err)
			continue
		}
		return nil // unreachable: serveChain blocks on success
	}
	log.Printf("[windscribe] wg connect failed elapsed=%ds attempts=%d",
		int(time.Since(attemptStart).Seconds()), attempts)
	return fmt.Errorf("WireGuard وصل شد ولی ترافیک رد نشد: %v", lastErr)
}

// wsSpeedFailed reports a candidate whose Amnezia throughput
// probe ran and got no steady data.
func wsSpeedFailed(c wsCandidate) bool {
	return c.speedTested && c.speedKbps == 0
}

// wsConnectOrder drops speed-failed candidates while any measured
// or untested alternative exists (auto-try the next server/port).
// Only when every candidate failed its speed probe does the best
// handshake get one attempt — serveChain still proves real
// traffic before anything is claimed connected, and onWin will
// not cache it as last-good.
func wsConnectOrder(winners []wsCandidate) []wsCandidate {
	var ok, failed []wsCandidate
	for _, w := range winners {
		if wsSpeedFailed(w) {
			failed = append(failed, w)
		} else {
			ok = append(ok, w)
		}
	}
	if len(ok) > 0 {
		for _, w := range failed {
			log.Printf("[windscribe] wg skipping server %s country=%s port=%d: speed probe got no steady data, trying next", w.name, w.country, w.port)
		}
		return ok
	}
	if len(failed) > 0 {
		log.Printf("[windscribe] wg all speed probes got no steady data; trying best handshake %s without caching it", failed[0].name)
		return failed[:1]
	}
	return nil
}

func lastGoodOf(best wsCandidate, port int, preset *amneziaPreset) *wsLastGood {
	l := &wsLastGood{Hostname: best.name, Country: best.country, Port: port,
		RTTms: best.rtt.Milliseconds(), SpeedKbps: best.speedKbps,
		SavedAt: time.Now().Unix()}
	if preset != nil {
		l.PresetID, l.PresetTitle = preset.ID, preset.Title
	}
	return l
}

// wsWGCacheHooks builds the cache side effects for one connect:
// last-good is written ONLY from onVerified (real traffic proven
// by the chain self-check), and a failed candidate is excluded
// and its cache invalidated immediately and persistently.
func wsWGCacheHooks(cacheFile string, cache *wsWGCache, preset *amneziaPreset) wsWGAttemptHooks {
	return wsWGAttemptHooks{
		excluded: cache.FailedHosts,
		onVerified: func(best wsCandidate, port int) {
			cache.clearHostFailed(best.name)
			cache.recordPort(port, true)
			if !best.speedTested && best.rtt <= 700*time.Millisecond {
				// Unmeasured success (scan-preferred / verified
				// reuse): traffic is proven, speed is not. Keep
				// any existing last-good untouched instead of
				// deleting it; never create a new one unmeasured.
				cache.Port = port
				log.Printf("[windscribe] wg server %s port %d verified (speed unmeasured); existing last-good preserved", best.name, port)
			} else if best.speedKbps <= 0 {
				// v1.51: never cache speed=0 / no-steady-data
				// combos as last-good; they poison auto-pick.
				cache.Last = nil
				cache.ClearLast = true
				log.Printf("[windscribe] wg server %s port %d verified but speed=%d kbit/s; not caching last-good (speed=0 gate)", best.name, port, best.speedKbps)
			} else if best.rtt > 700*time.Millisecond {
				cache.Last = nil
				cache.ClearLast = true
				log.Printf("[windscribe] wg server %s port %d verified but rtt=%dms too slow; not caching last-good", best.name, port, best.rtt.Milliseconds())
			} else {
				cache.Port = port
				cache.Last = lastGoodOf(best, port, preset)
				cache.ClearLast = false
				log.Printf("[windscribe] wg last good server %s port %d cached after traffic verification", best.name, port)
			}
			updated := *cache
			wsSaveCache(cacheFile, wsCache{WG: &updated})
		},
		onFailed: func(best wsCandidate, port int, err error) {
			cache.markHostFailed(best.name, time.Now())
			if cache.Last != nil && cache.Last.Hostname == best.name {
				cache.Last = nil
				cache.ClearLast = true
				log.Printf("[windscribe] wg last-good cache invalidated for failed host %s", best.name)
			}
			updated := *cache
			wsSaveCache(cacheFile, wsCache{WG: &updated})
		},
	}
}

func wsHooksPref(h wsWGAttemptHooks, host string, port int, speed ...int64) wsWGAttemptHooks {
	h.preferredHost, h.preferredPort = host, port
	h.preferredSpeed = -1
	if len(speed) > 0 {
		h.preferredSpeed = speed[0]
	}
	return h
}

// wsVerifiedComboFresh reports whether the cached verified
// profile+host+port combo may be reused without a re-scan:
// verified recently, not excluded, country still matches.
func wsVerifiedComboFresh(last *wsLastGood, excluded map[string]int64,
	want string, now time.Time) bool {
	if !wsLastGoodUsable(last, excluded, now) || last.Port == 0 {
		return false
	}
	if last.SpeedKbps <= 0 {
		return false // speed=0 combo must never be reused (v1.51)
	}
	if now.Sub(time.Unix(last.SavedAt, 0)) > 6*time.Hour {
		return false
	}
	auto := want == "" || want == "AUTO"
	if auto {
		return wsNearRank(last.Country) <= 8
	}
	return last.Country == want
}

// amneziaFallbackPresets is the bounded fallback order: ranked
// scan winners (max 2), else the last picked hint, deduped.
// TCP is the caller's final fallback after these.
func amneziaFallbackPresets(ranked []amneziaScanResult,
	hint *amneziaPreset) []amneziaPreset {
	var out []amneziaPreset
	seen := map[string]bool{}
	for _, r := range ranked {
		if seen[r.Preset.ID] {
			continue
		}
		seen[r.Preset.ID] = true
		out = append(out, r.Preset)
		if len(out) == 2 {
			return out
		}
	}
	if len(out) == 0 && hint != nil {
		out = append(out, *hint)
	}
	return out
}

// runWSWGConnectInput connects plain WireGuard UDP, or AmneziaWG
// when preset is non-nil (same registration, servers and ports;
// only the handshake obfuscation differs).
func runWSWGConnectInput(upstream, listen string, in wsLoginInput, preset *amneziaPreset) error {
	return runWSWGConnectInputPref(upstream, listen, in, preset, "", 0)
}

func runWSWGConnectInputPref(upstream, listen string, in wsLoginInput, preset *amneziaPreset,
	prefHost string, prefPort int, prefSpeed ...int64) error {
	prefSpeedKbps := int64(-1)
	if len(prefSpeed) > 0 {
		prefSpeedKbps = prefSpeed[0]
	}
	privB64, pubB64, generated, err := wsWGKeypair(in.WGPrivateKey)
	if err != nil {
		return err
	}
	if generated {
		// Hand the fresh private key to the app on a tagged line; the
		// log reader stores it encrypted and never logs the line.
		emitJSON("ws-wg-key", map[string]any{
			"private_key": privB64, "public_key": pubB64})
		log.Printf("[windscribe] wg device key generated (stored encrypted by app)")
	}
	deviceID := wsWGDeviceID(in.DeviceID)
	want := strings.ToUpper(strings.TrimSpace(in.Country))
	pubHash := wsWGKeyHash(pubB64)

	// Health recovery: the previously verified host just failed
	// health checks. Exclude it and invalidate its cache before
	// anything can fast-path retry it.
	if in.ExcludeLastGood {
		if c, ok := wsLoadCacheRaw(in.CacheFile); ok && c.WG != nil && c.WG.Last != nil {
			updated := *c.WG
			updated.markHostFailed(updated.Last.Hostname, time.Now())
			log.Printf("[windscribe] wg health recovery: excluding last good %s and invalidating its cache", updated.Last.Hostname)
			updated.Last = nil
			updated.ClearLast = true
			wsSaveCache(in.CacheFile, wsCache{WG: &updated})
		}
	}

	// Cache first: registration + servers from account setup / a prior
	// connect, so connecting needs no API call at all.
	if c, ok := wsLoadCacheRaw(in.CacheFile); ok && c.WG != nil &&
		c.WG.PubKeyHash == pubHash && len(c.WG.Hosts) > 0 {
		log.Printf("[windscribe] wg stage=cache hosts=%d (no api needed)", len(c.WG.Hosts))
		cached := c.WG
		err := wsWGAttemptLearned(upstream, listen, want, privB64, cached.Registration, cached.Hosts,
			cached.Port, preset, cached.Last,
			wsHooksPref(wsWGCacheHooks(in.CacheFile, cached, preset), prefHost, prefPort, prefSpeedKbps), cached.PortStats, func(port int, ok bool) {
				cached.recordPort(port, ok)
				updated := *cached
				wsSaveCache(in.CacheFile, wsCache{WG: &updated})
			})
		if err == nil {
			return nil
		}
		log.Printf("[windscribe] wg cached attempt failed (%v); refreshing registration once", err)
	}

	// Fresh registration + server list. Premium tier from cache plan
	// when known, else ask the API (extension session can read plan).
	premium := false
	if c, ok := wsLoadCacheRaw(in.CacheFile); ok {
		premium = c.Plan.Premium
	} else if plan, perr := wsAccountPlan(upstream, in.Session); perr == nil {
		premium = plan.Premium
		if lerr := plan.limitError(); lerr != nil {
			return lerr
		}
	}
	log.Printf("[windscribe] wg stage=register premium=%v", premium)
	reg, err := wsWGRegister(upstream, in.Session, pubB64, deviceID, false)
	if err != nil {
		// Key-slot limit is the one refusal force_init exists for:
		// retry once deleting the oldest registered key.
		if apiErr, ok := err.(*wsAPIError); ok && apiErr.Code == -1 { // never force_init on unidentified errors
			log.Printf("[windscribe] wg register refused (%v); retrying with force_init", err)
			reg, err = wsWGRegister(upstream, in.Session, pubB64, deviceID, true)
		}
		if err != nil {
			return err
		}
	}
	log.Printf("[windscribe] wg stage=servers allowed=%s", reg.AllowedIPs)
	hosts, err := wsWGServerList(upstream, premium)
	if err != nil {
		return err
	}
	wgCache := &wsWGCache{
		PubKeyHash: pubHash, Registration: reg, Hosts: hosts,
		Premium: premium, SavedAt: time.Now().Unix(),
	}
	if c, ok := wsLoadCacheRaw(in.CacheFile); ok && c.WG != nil {
		wgCache.Port = c.WG.Port // keep the proven port across refreshes
		wgCache.PortStats = c.WG.PortStats
		wgCache.Last = c.WG.Last
		// Exclusions survive registration refresh: the refresh
		// must never resurrect the host that just failed.
		wgCache.FailedHosts = c.WG.FailedHosts
		if c.WG.ClearLast {
			wgCache.Last = nil
			wgCache.ClearLast = true
		}
	}
	wsSaveCache(in.CacheFile, wsCache{WG: wgCache})
	return wsWGAttemptLearned(upstream, listen, want, privB64, reg, hosts,
		wgCache.Port, preset, wgCache.Last,
		wsHooksPref(wsWGCacheHooks(in.CacheFile, wgCache, preset), prefHost, prefPort, prefSpeedKbps), wgCache.PortStats, func(port int, ok bool) {
			wgCache.recordPort(port, ok)
			wsSaveCache(in.CacheFile, wsCache{WG: wgCache})
		})
}

const wsPlainWGCooldown = 6 * time.Hour

// wsPlainWGBlockedError reports a no-handshake plain-WG failure
// (UDP handshake filtered), as opposed to traffic/auth failures.
func wsPlainWGBlockedError(err error) bool {
	if err == nil {
		return false
	}
	m := err.Error()
	return strings.Contains(m, "هندشیک UDP") || strings.Contains(m, "no handshake") ||
		strings.Contains(m, "handshake timeout")
}

func wsPlainWGCoolingDown(cacheFile string, now time.Time) bool {
	c, ok := wsLoadCacheRaw(cacheFile)
	return ok && c.WG != nil && c.WG.PlainWGBlockedUntil > now.Unix()
}

func wsMarkPlainWGBlocked(cacheFile string, now time.Time) {
	c, ok := wsLoadCacheRaw(cacheFile)
	if !ok || c.WG == nil {
		wsSaveCache(cacheFile, wsCache{WG: &wsWGCache{
			PlainWGBlockedUntil: now.Add(wsPlainWGCooldown).Unix()}})
		return
	}
	updated := *c.WG
	updated.PlainWGBlockedUntil = now.Add(wsPlainWGCooldown).Unix()
	wsSaveCache(cacheFile, wsCache{WG: &updated})
}

// runWSAmneziaConnect is the AmneziaWG path (auto-pick or manual
// preset), TCP proxy strictly as final fallback.
func runWSAmneziaConnect(upstream, listen string, in wsLoginInput) error {
	return runWSAmneziaConnectMode(upstream, listen, in, true)
}

// tcpFallback=false is used by auto mode, whose caller owns the
// single final TCP attempt after WG UDP and AmneziaWG both fail.
func runWSAmneziaConnectMode(upstream, listen string, in wsLoginInput, tcpFallback bool) error {
	if isAmneziaAutoPick(in.AmneziaPreset) {
		// Verified combo first: a profile+host+port that
		// carried verified traffic recently is reused
		// directly — no full re-scan on every connect.
		// Re-scan only when it fails or has degraded
		// (health recovery excludes it before this).
		want := strings.ToUpper(strings.TrimSpace(in.Country))
		if c, ok := wsLoadCacheRaw(in.CacheFile); ok && c.WG != nil && c.WG.Last != nil && c.WG.Last.SpeedKbps <= 0 {
			log.Printf("[windscribe] amnezia auto-pick cached combo skipped due speed=0 server=%s port=%d preset=%s; scanning fresh",
				c.WG.Last.Hostname, c.WG.Last.Port, c.WG.Last.PresetTitle)
		}
		if c, ok := wsLoadCacheRaw(in.CacheFile); ok && c.WG != nil &&
			!in.ExcludeLastGood &&
			wsVerifiedComboFresh(c.WG.Last, c.WG.FailedHosts, want, time.Now()) &&
			c.WG.Last.PresetID != "" {
			hint := in
			hint.AmneziaPreset = c.WG.Last.PresetID
			if p, err := resolveAmneziaPreset(upstream, hint); err == nil {
				log.Printf("[windscribe] amnezia auto-pick reusing verified combo preset=%s server=%s port=%d speed=%d kbit/s",
					p.Title, c.WG.Last.Hostname, c.WG.Last.Port, c.WG.Last.SpeedKbps)
				if err := runWSWGConnectInputPref(upstream, listen, in, &p,
					c.WG.Last.Hostname, c.WG.Last.Port); err == nil {
					return nil
				} else {
					log.Printf("[windscribe] verified combo failed (%v); re-scanning profiles", err)
				}
			}
		}
		log.Printf("[windscribe] amnezia auto-pick: testing anti-censorship profiles, then connecting")
		ranked, serr := scanAmneziaPresets(upstream, in, 4,
			time.Now().Add(25*time.Second))
		if serr != nil {
			log.Printf("[windscribe] amnezia auto-pick scan failed (%v); trying last profile", serr)
		}
		var hintPreset *amneziaPreset
		if len(ranked) == 0 {
			hint := in
			hint.AmneziaPreset = in.AmneziaPresetHint
			p, err := resolveAmneziaPreset(upstream, hint)
			if err != nil {
				return err
			}
			log.Printf("[windscribe] amnezia auto-pick found no winner; trying last profile %s", p.Title)
			hintPreset = &p
		} else {
			w := ranked[0]
			emitJSON("ws-amnezia-result", map[string]any{
				"winner": w.Preset.ID, "title": w.Preset.Title,
				"rtt_ms": w.BestRTT.Milliseconds(), "port": w.Port,
			})
			log.Printf("[windscribe] amnezia auto-pick selected %s server=%s port=%d; connecting",
				w.Preset.Title, w.Hostname, w.Port)
		}
		presets := amneziaFallbackPresets(ranked, hintPreset)
		var lastErr error
		for i := range presets {
			p := presets[i]
			if i > 0 {
				log.Printf("[windscribe] amnezia auto-pick trying next profile %s", p.Title)
			}
			prefHost, prefPort, prefSpeed := "", 0, int64(-1)
			if i < len(ranked) {
				prefHost, prefPort, prefSpeed = ranked[i].Hostname, ranked[i].Port, ranked[i].SpeedKbps
			}
			if err := runWSWGConnectInputPref(upstream, listen, in, &p, prefHost, prefPort, prefSpeed); err != nil {
				lastErr = err
				continue
			}
			return nil
		}
		if !tcpFallback {
			return fmt.Errorf("amneziawg auto-pick failed: %w", lastErr)
		}
		log.Printf("[windscribe] amneziawg auto-pick failed (%v); falling back to tcp proxy (last resort)", lastErr)
		return runWSProxyConnectInput(upstream, listen, in)
	}
	preset, err := resolveAmneziaPreset(upstream, in)
	if err != nil {
		return err
	}
	log.Printf("[windscribe] amnezia preset selected: %s", preset.Title)
	if err := runWSWGConnectInput(upstream, listen, in, &preset); err != nil {
		if !tcpFallback {
			return err
		}
		log.Printf("[windscribe] amneziawg failed (%v); falling back to tcp proxy (last resort)", err)
		return runWSProxyConnectInput(upstream, listen, in)
	}
	return nil
}

// runWSConnect is the unified Windscribe account exit: protocol auto
// (WireGuard UDP first, TCP proxy fallback), wireguard, amnezia
// (AmneziaWG anti-censorship, TCP proxy fallback), or tcp.
func runWSConnect(upstream, listen string) error {
	var in wsLoginInput
	if err := readStdinJSON(&in); err != nil {
		return err
	}
	if in.Session == "" {
		return errors.New("نشست Windscribe نیست — از تنظیمات وارد شو")
	}
	direct := upstream == "" || upstream == "direct"
	if direct {
		log.Printf("[windscribe] separate direct path: no aether/warp/proton")
	}
	proto := strings.ToLower(strings.TrimSpace(in.Protocol))
	log.Printf("[windscribe] setting=%s reason=%s", proto, map[bool]string{true: "auto order WireGuard UDP -> AmneziaWG handshake+data -> TCP only after documented failure", false: "explicit user setting"}[proto == "" || proto == "auto"])
	switch proto {
	case "tcp":
		return runWSProxyConnectInput(upstream, listen, in)
	case "wireguard":
		return runWSWGConnectInput(upstream, listen, in, nil)
	case "amnezia":
		return runWSAmneziaConnect(upstream, listen, in)
	default: // auto (default): WG UDP -> AmneziaWG auto-pick -> TCP last.
		// TCP is never reached merely because plain WG failed for a
		// non-handshake reason (EOF/no steady data/slow candidates):
		// AmneziaWG and its other-country UDP candidates run first.
		// Only an explicit user TCP-only choice starts at TCP.
		// No cooldown shortcut: Auto must show a real WireGuard UDP
		// attempt in this connect log before AmneziaWG/TCP.
		log.Printf("[windscribe] auto order: WireGuard UDP, then AmneziaWG auto-pick, TCP last")
		err := runWSWGConnectInput(upstream, listen, in, nil)
		if err == nil {
			return nil
		}
		if wsPlainWGBlockedError(err) {
			wsMarkPlainWGBlocked(in.CacheFile, time.Now())
			log.Printf("[windscribe] plain wireguard handshake blocked (%v); cooldown %s", err, wsPlainWGCooldown)
		}
		log.Printf("[windscribe] auto order: WireGuard UDP failed (%v); trying AmneziaWG auto-pick before TCP", err)
		if aerr := runWSAmneziaConnectMode(upstream, listen, in, false); aerr != nil {
			log.Printf("[windscribe] auto order: documented AmneziaWG failure (%v); TCP proxy last resort", aerr)
			return runWSProxyConnectInput(upstream, listen, in)
		}
		return nil
	}
}
