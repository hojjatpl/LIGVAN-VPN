package main

// Windscribe account exit (free accounts included), implemented from the
// protocol facts of Windscribe's own browser extension: the proxy
// credential is only issued to an extension-type session, so the app
// presents itself to the API the way the extension does. The user solves
// the slider captcha by hand in the app; there is no automated solver and
// a login is never retried automatically (account lockout risk).
//
// Traffic path (separate from Aether/WARP/Proton, per Hojjat): TUN ->
// hev -> SOCKS5 :1820 (this file, TCP only) -> TLS (no SNI, certificate
// verified by hand) DIRECTLY to a pinned Windscribe host:443 -> CONNECT
// with Basic proxy auth. Login/account setup may still use the isolated
// standalone WARP (own port, always closed) because the API can be
// filtered; the connect path tries the API directly first and falls
// back to the private on-device cache written during account setup, so
// no WARP process is started for a Windscribe connection at all.
// UDP does not cross an HTTPS CONNECT proxy, so this exit is TCP-only;
// it is now the fallback behind the WireGuard UDP path in wswg.go.

import (
	"bufio"
	"bytes"
	"crypto/md5"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"os"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

// Client constants carried by Windscribe's GPL browser extension; the API
// identifies clients by them. They are not user secrets.
const (
	wsAPIHost           = "api.windscribe.com"
	wsAPIBackup         = "api.totallyacdn.com" // official extension backup API domain
	wsAssetsHost        = "assets.windscribe.com"
	wsSharedKey         = "952b4412f002315aa50751032fcaab03"
	wsSignToken         = "if_you_copy_this_you_might_die_a_painful_death"
	wsOrigin            = "chrome-extension://hnmpcagpplmpfojmgmnngilcnanddlhb"
	wsAgent             = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
	wsSessionType       = 2         // extension; other types get a credential the proxy refuses (407)
	wsMobileSessionType = 4         // wsnet WSNet.h: 3=DESKTOP, 4=MOBILE (ios/android)
	wsMobilePlatform    = "android" // Android-App Windscribe.kt platformName
	wsMaxProbes         = 12        // explicit country: beyond the old 5/6 same-country cap
	wsAutoMaxProbes     = 16        // auto: nearby countries race, max 2 each
	wsProbeWorkers      = 8
)

// wsNearRank orders auto countries by rough distance from Iran
// (Alireza's 1.47 log: health alone kept crowning far GB servers
// with ~1s RTT while nearer exits never got probed). Explicit
// country choice is untouched.
func wsNearRank(cc string) int {
	switch cc {
	case "TR":
		return 0
	case "AE":
		return 1
	case "DE":
		return 2
	case "NL":
		return 3
	case "FR":
		return 4
	case "CH":
		return 5
	case "AT":
		return 6
	case "PL":
		return 7
	case "GB":
		return 8
	case "SE", "NO", "FI", "DK", "BE", "IE", "IT", "ES", "PT",
		"RO", "CZ", "BG", "HU", "SK", "HR", "SI", "GR", "LT",
		"LV", "EE", "IS", "UA":
		return 9
	case "US", "CA", "MX":
		return 10
	default:
		return 11
	}
}

// wsCountryPenaltyMs is the auto-mode score penalty for distance:
// a far exit must be dramatically faster on the probe to win.
// 60ms per rank keeps the far-country penalty near its old scale
// (US/CA ~600ms) now that ranks are finer-grained.
func wsCountryPenaltyMs(cc string) int64 {
	return int64(wsNearRank(cc)) * 60
}

type wsAPIError struct {
	Code int
	Msg  string
}

func (e *wsAPIError) Error() string { return e.Msg }

// wsDialTLS opens one TLS connection to host:443 through upstream
// ("direct" or a SOCKS5 address). On the direct path a filtered SNI is
// retried without SNI and with manual certificate verification; nothing
// has been sent at that point, so the redial is safe even for POST.
func wsDialTLS(upstream, host string, timeout time.Duration) (*tls.Conn, error) {
	return wsDialTLSDeadline(upstream, host, time.Now().Add(timeout))
}

func wsDialTLSDeadline(upstream, host string, deadline time.Time) (*tls.Conn, error) {
	raw, err := socksDial(upstream, net.JoinHostPort(host, "443"))
	if err != nil {
		return nil, err
	}
	raw.SetDeadline(deadline)
	tconn := tls.Client(raw, &tls.Config{ServerName: host, MinVersion: tls.VersionTLS12, RootCAs: mozRootPool()})
	if err := tconn.Handshake(); err != nil {
		raw.Close()
		if upstream != "" && upstream != "direct" {
			return nil, fmt.Errorf("tls %s: %w", host, err)
		}
		raw2, derr := socksDial(upstream, net.JoinHostPort(host, "443"))
		if derr != nil {
			return nil, fmt.Errorf("tls %s: %w", host, err)
		}
		raw2.SetDeadline(deadline)
		tconn = tls.Client(raw2, &tls.Config{
			ServerName:            "",
			InsecureSkipVerify:    true, // manual verification below
			VerifyPeerCertificate: wsVerifyCert(host),
			MinVersion:            tls.VersionTLS12,
		})
		if herr := tconn.Handshake(); herr != nil {
			raw2.Close()
			return nil, fmt.Errorf("tls %s: %w (no-sni: %v)", host, err, herr)
		}
		log.Printf("[windscribe] api %s reached without SNI (direct)", host)
	}
	return tconn, nil
}

// wsProbeAPI proves the data plane to the API host on one route with a
// bare TLS handshake. No credentials are sent, so probing (and falling
// back to another route when it fails) never counts as a login attempt.
var wsProbeAPI = func(upstream, host string, timeout time.Duration) error {
	tconn, err := wsDialTLS(upstream, host, timeout)
	if err != nil {
		return err
	}
	tconn.Close()
	return nil
}

func wsRouteLabel(upstream string) string {
	if upstream == "" || upstream == "direct" {
		return "direct"
	}
	return "warp"
}

// wsChooseLoginRoute picks the first route whose TLS handshake to the
// API actually completes: the preferred route (the one the captcha was
// issued on, when known), then the standalone WARP, then direct. The
// pinned Gool standalone tunnel can validate yet pass no data (v1.32
// login log: TLS i/o timeout through 127.0.0.1:1821), so login must not
// depend on it alone.
func wsChooseLoginRoute(upstream, preferred, preferredHost string) (string, string, error) {
	var routes []string
	add := func(r string) {
		if r == "" {
			r = "direct"
		}
		for _, seen := range routes {
			if seen == r {
				return
			}
		}
		routes = append(routes, r)
	}
	if preferred == "direct" {
		add("direct")
	} else if preferred == "warp" && upstream != "" && upstream != "direct" {
		add(upstream)
	}
	add(upstream)
	add("direct")
	hosts := []string{wsAPIHost, wsAPIBackup}
	if preferredHost == wsAPIBackup {
		hosts = []string{wsAPIBackup, wsAPIHost}
	}
	var errs []string
	for _, host := range hosts {
		for _, route := range routes {
			if err := wsProbeAPI(route, host, 8*time.Second); err != nil {
				log.Printf("[windscribe] login route %s via %s probe failed: %v",
					wsRouteLabel(route), host, err)
				errs = append(errs, wsRouteLabel(route)+"/"+host+": "+err.Error())
				continue
			}
			log.Printf("[windscribe] login route %s via %s probe ok",
				wsRouteLabel(route), host)
			return route, host, nil
		}
	}
	return "", "", fmt.Errorf("به سرور Windscribe نرسیدیم (%s) — VPN دیگری روی گوشی فعال است؟ خاموشش کن و دوباره بزن",
		strings.Join(errs, "؛ "))
}

// wsHTTPS performs one HTTPS request through the upstream WARP SOCKS5.
// TLS uses the real hostname as SNI here (API/assets hosts are not the
// exit); only the exit connection omits SNI.
func wsHTTPS(upstream, host, method, path string, headers map[string]string, body []byte, timeout time.Duration) (int, []byte, error) {
	deadline := time.Now().Add(timeout)
	tconn, err := wsDialTLSDeadline(upstream, host, deadline)
	if err != nil {
		return 0, nil, err
	}
	defer tconn.Close()
	tconn.SetDeadline(deadline)
	req, err := http.NewRequest(method, "https://"+host+path, bytes.NewReader(body))
	if err != nil {
		return 0, nil, err
	}
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	if body != nil {
		req.ContentLength = int64(len(body))
	}
	if err := req.Write(tconn); err != nil {
		return 0, nil, err
	}
	resp, err := http.ReadResponse(bufio.NewReader(tconn), req)
	if err != nil {
		return 0, nil, err
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(io.LimitReader(resp.Body, 8<<20))
	return resp.StatusCode, data, err
}

// wsAsk is one Windscribe API call built the way the extension builds it:
// platform/time/client_auth_hash on every request, JSON body posted as
// text/plain (announcing a form encoding arrives with no parameters).
func wsAsk(upstream, endpoint string, query map[string]string, payload any, timeout time.Duration) (map[string]any, error) {
	return wsAskHost(upstream, wsAPIHost, endpoint, query, payload, timeout)
}

func wsAskHost(upstream, host, endpoint string, query map[string]string, payload any, timeout time.Duration) (map[string]any, error) {
	return wsAskHostAs(upstream, host, endpoint, query, payload, timeout, "chrome", "")
}

// wsAskHostAs presents as a chosen official client: platform query
// item plus optional Bearer session (wsnet serverapi_utils).
func wsAskHostAs(upstream, host, endpoint string, query map[string]string, payload any, timeout time.Duration, platform, bearer string) (map[string]any, error) {
	now := strconv.FormatInt(time.Now().Unix(), 10)
	sum := md5.Sum([]byte(wsSharedKey + now))
	q := url.Values{}
	q.Set("platform", platform)
	q.Set("time", now)
	q.Set("client_auth_hash", hex.EncodeToString(sum[:]))
	for k, v := range query {
		q.Set(k, v)
	}
	headers := map[string]string{
		"Accept":     "application/json",
		"User-Agent": wsAgent,
	}
	if bearer != "" {
		headers["Authorization"] = "Bearer " + bearer
	} else {
		headers["Origin"] = wsOrigin
	}
	method := "GET"
	var body []byte
	if payload != nil {
		method = "POST"
		b, err := json.Marshal(payload)
		if err != nil {
			return nil, err
		}
		body = b
		headers["Content-Type"] = "text/plain;charset=UTF-8"
	}
	status, answer, err := wsHTTPS(upstream, host, method,
		"/"+endpoint+"?"+q.Encode(), headers, body, timeout)
	if err != nil {
		return nil, err
	}
	var out map[string]any
	if err := json.Unmarshal(answer, &out); err != nil {
		return nil, fmt.Errorf("Windscribe answered %d with non-JSON", status)
	}
	if raw, has := out["errorCode"]; has {
		code := 0
		if n, ok := raw.(float64); ok {
			code = int(n)
		} else if str, ok := raw.(string); ok {
			code, _ = strconv.Atoi(str)
		}
		msg, _ := out["errorMessage"].(string)
		switch code {
		case 702:
			msg = "نام کاربری یا پسورد Windscribe قبول نشد (نام کاربری لازم است، نه ایمیل)"
		case 707:
			msg = "Windscribe موقتاً محدودت کرده — چند دقیقه صبر کن؛ تلاش تکراری بدترش می‌کند"
		case 708:
			msg = "پازل قبول نشد — دوباره وارد شو و پازل تازه را حل کن"
		case 703:
			msg = "تلاش‌های ورود ناموفق زیاد شده — مدتی صبر کن و بعد دوباره بزن"
		case 701:
			msg = "نشست ذخیره‌شده Windscribe دیگر معتبر نیست — دوباره وارد شو"
		case 1340:
			msg = "این حساب تأیید دومرحله‌ای دارد — کد برنامه احراز هویت را وارد کن و دوباره وارد شو"
		case 1341:
			msg = "کد دومرحله‌ای قبول نشد — کد تازه را وارد کن و دوباره وارد شو"
		case 706:
			msg = "Windscribe این حساب را غیرفعال کرده است: " + msg
		}
		if msg == "" {
			msg = fmt.Sprintf("Windscribe رد کرد (%d)", code)
		} else if code != 0 {
			msg = fmt.Sprintf("%s (کد %d)", msg, code)
		}
		return nil, &wsAPIError{Code: code, Msg: msg}
	}
	return out, nil
}

func wsData(body map[string]any) map[string]any {
	if d, ok := body["data"].(map[string]any); ok {
		return d
	}
	return map[string]any{}
}

func wsStr(m map[string]any, key string) string {
	s, _ := m[key].(string)
	return s
}

func wsNum(m map[string]any, key string, fallback float64) float64 {
	switch v := m[key].(type) {
	case float64:
		return v
	case string:
		if n, err := strconv.ParseFloat(v, 64); err == nil {
			return n
		}
	}
	return fallback
}

type wsPlan struct {
	Premium bool   `json:"premium"`
	Status  int    `json:"status"` // 1 ok, 2 out of data/expired, 3 banned
	Used    int64  `json:"used"`
	Max     int64  `json:"max"`
	Reset   string `json:"reset"`
	Expires string `json:"expires"`
}

func wsPlanOf(data map[string]any) wsPlan {
	status := int(wsNum(data, "status", 1))
	if status == 0 {
		status = 1
	}
	return wsPlan{
		Premium: wsNum(data, "is_premium", 0) == 1,
		Status:  status,
		Used:    int64(wsNum(data, "traffic_used", 0)),
		Max:     int64(wsNum(data, "traffic_max", -1)),
		Reset:   wsStr(data, "last_reset"),
		Expires: wsStr(data, "premium_expiry_date"),
	}
}

func (p wsPlan) limitError() error {
	switch p.Status {
	case 3:
		return errors.New("Windscribe این حساب را غیرفعال کرده و همه سرورها ردش می‌کنند")
	case 2:
		if p.Premium {
			return errors.New("اشتراک Pro این حساب تمام شده و سرورها ردش می‌کنند")
		}
		return errors.New("حجم رایگان این ماه تمام شده و سرورها تا ریست ماهانه ردش می‌کنند")
	}
	return nil
}

// ---- login (one attempt, never retried automatically) ----

type wsLoginInput struct {
	Username  string `json:"username"`
	Password  string `json:"password"`
	Token     string `json:"token"`
	Solution  string `json:"solution"`
	TrailX    []int  `json:"trailX"`
	TrailY    []int  `json:"trailY"`
	Code2FA   string `json:"code2fa"`
	Route     string `json:"route"` // warp|direct, route the captcha came from
	Host      string `json:"host"`  // API host the captcha came from
	Session   string `json:"session"`
	Country   string `json:"country"`
	Server    string `json:"server"`
	CacheFile string `json:"cache_file"`
	ProfileID string `json:"profile_id"`
	// ws-connect (WireGuard UDP + TCP fallback):
	Protocol      string `json:"protocol"`       // auto|wireguard|amnezia|tcp
	AmneziaPreset string `json:"amnezia_preset"` // "auto" (default: test+pick on connect) or a-j/id/title manual override
	// AmneziaPresetHint is the last auto-picked letter, tried if
	// the auto-pick scan finds no winner on this connect.
	AmneziaPresetHint string `json:"amnezia_preset_hint,omitempty"`
	WGPrivateKey      string `json:"wg_private_key"`
	DeviceID          string `json:"device_id"`
	// ExcludeLastGood is set by the app on health-recovery
	// reconnects: the previously verified Windscribe host just
	// failed health checks, so it is excluded and its last-good
	// cache invalidated instead of fast-path retried.
	ExcludeLastGood bool `json:"exclude_last_good,omitempty"`
}

// Private cache of everything a connect needs (plan, proxy credential,
// server list), written during account setup / a successful direct API
// call so a Windscribe connect never needs WARP even if the API host is
// filtered on the direct path. 0600, app-private, never logged.
type wsCache struct {
	Plan           wsPlan          `json:"plan"`
	User           string          `json:"user"`
	Pass           string          `json:"pass"`
	Hosts          []wsHost        `json:"hosts"`
	WG             *wsWGCache      `json:"wg,omitempty"`
	AmneziaPresets []amneziaPreset `json:"amnezia_presets,omitempty"`
	// AmneziaFetchFailedAt is the negative cache for the preset
	// API: UnblockWgParams answered 404 on the v1.36 phone, and
	// retrying it on every connect/recovery added seconds each
	// time for the same answer.
	// IKEv2 credential pair (type=ikev2), cached 24h in this
	// same 0600 private cache as the proxy pair so a connect
	// does not bring WARP up just to fetch a profile (v2.37:
	// ~5s per attempt on Alireza's log).
	Ikev2User  string `json:"ikev2_user,omitempty"`
	Ikev2Pass  string `json:"ikev2_pass,omitempty"`
	Ikev2At    int64  `json:"ikev2_at,omitempty"`
	Ikev2CredV int    `json:"ikev2_cred_v,omitempty"` // 2 = mobile-style request; older = contaminated proxy pair

	AmneziaFetchFailedAt int64 `json:"amnezia_fetch_failed_at,omitempty"`
	AmneziaPresetsAt     int64 `json:"amnezia_presets_at,omitempty"`
	SavedAt              int64 `json:"saved_at"`
}

var wsCacheMu sync.Mutex

func wsSaveCache(path string, c wsCache) {
	if path == "" {
		return
	}
	// Merge with what is already cached: the TCP proxy credential/hosts
	// and the WireGuard registration/servers are written by different
	// paths and must not wipe each other. Every section merges
	// independently — in particular the Amnezia negative cache must
	// survive saves that carry presets, and the last-good server must
	// survive WG refreshes. The mutex + unique tmp file stop the
	// background preset refresh racing a connect-time save and
	// clobbering it (v1.37 could lose the 404 negative cache that way).
	wsCacheMu.Lock()
	defer wsCacheMu.Unlock()
	if old, ok := wsLoadCacheRaw(path); ok {
		if c.WG == nil {
			c.WG = old.WG
		} else if old.WG != nil {
			// Never wipe WG hosts/registration with a partial
			// save (v1.52: empty-WG saves forced refetch, which
			// could poison hosts with the proxy list).
			if len(c.WG.Hosts) == 0 {
				c.WG.Hosts = old.WG.Hosts
			}
			if c.WG.Registration.PresharedKey == "" {
				c.WG.Registration = old.WG.Registration
			}
			if c.WG.PubKeyHash == "" {
				c.WG.PubKeyHash = old.WG.PubKeyHash
			}
			if c.WG.Port == 0 {
				c.WG.Port = old.WG.Port
			}
			// An explicit clear wins over merge resurrection:
			// invalidating a failed last-good by setting Last=nil
			// used to be undone here, so the dead server kept
			// coming back as the fast path (v1.48 log).
			if c.WG.Last == nil && !c.WG.ClearLast {
				c.WG.Last = old.WG.Last
			}
			if c.WG.PortStats == nil {
				c.WG.PortStats = old.WG.PortStats
			} else {
				for k, v := range old.WG.PortStats {
					if _, ok := c.WG.PortStats[k]; !ok {
						c.WG.PortStats[k] = v
					}
				}
			}
			// Failed-host exclusions union across saves (newest
			// timestamp wins); explicit clears remove entries.
			if len(old.WG.FailedHosts) > 0 {
				if c.WG.FailedHosts == nil {
					c.WG.FailedHosts = map[string]int64{}
				}
				for h, at := range old.WG.FailedHosts {
					if c.WG.FailedHosts[h] < at {
						c.WG.FailedHosts[h] = at
					}
				}
			}
			for _, h := range c.WG.ClearFailedHosts {
				delete(c.WG.FailedHosts, h)
			}
			if old.WG.PlainWGBlockedUntil > c.WG.PlainWGBlockedUntil {
				c.WG.PlainWGBlockedUntil = old.WG.PlainWGBlockedUntil
			}
		}
		if len(c.AmneziaPresets) == 0 {
			c.AmneziaPresets = old.AmneziaPresets
			if c.AmneziaPresetsAt == 0 {
				c.AmneziaPresetsAt = old.AmneziaPresetsAt
			}
			if c.AmneziaFetchFailedAt == 0 {
				c.AmneziaFetchFailedAt = old.AmneziaFetchFailedAt
			}
		}
		// L-13: presets fetched after the failure clear the
		// negative-cache stamp; older preset saves keep it.
		if len(c.AmneziaPresets) > 0 && c.AmneziaFetchFailedAt == 0 &&
			old.AmneziaFetchFailedAt > c.AmneziaPresetsAt {
			c.AmneziaFetchFailedAt = old.AmneziaFetchFailedAt
		}
		if c.User == "" {
			c.Plan, c.User, c.Pass, c.Hosts = old.Plan, old.User, old.Pass, old.Hosts
		}
		if c.Ikev2User == "" {
			c.Ikev2User, c.Ikev2Pass, c.Ikev2At =
				old.Ikev2User, old.Ikev2Pass, old.Ikev2At
		}
	}
	c.SavedAt = time.Now().Unix()
	b, err := json.Marshal(c)
	if err != nil {
		log.Printf("[windscribe] cache marshal failed: %v", err)
		return
	}
	if err := writeFileAtomic0600(path, b); err != nil {
		log.Printf("[windscribe] cache save failed: %v", err)
	}
}

func wsLoadCacheRaw(path string) (wsCache, bool) {
	if path == "" {
		return wsCache{}, false
	}
	b, err := os.ReadFile(path)
	if err != nil {
		return wsCache{}, false
	}
	var c wsCache
	if json.Unmarshal(b, &c) != nil {
		return wsCache{}, false
	}
	// Purge poisoned WG hosts (totallyacdn TCP-proxy endpoints)
	// from caches written before v1.52; empty result forces a
	// clean mob-v2 refetch instead of 0% handshakes forever.
	if c.WG != nil && len(c.WG.Hosts) > 0 {
		kept := c.WG.Hosts[:0]
		for _, h := range c.WG.Hosts {
			if !strings.HasSuffix(strings.ToLower(h.Hostname), ".totallyacdn.com") {
				kept = append(kept, h)
			}
		}
		c.WG.Hosts = kept
	}
	return c, true
}

func wsLoadCache(path string) (wsCache, bool) {
	c, ok := wsLoadCacheRaw(path)
	if !ok || c.User == "" || len(c.Hosts) == 0 {
		return wsCache{}, false
	}
	return c, true
}

func readStdinJSON(v any) error {
	data, err := io.ReadAll(io.LimitReader(os.Stdin, (1<<20)+1))
	if err != nil {
		return err
	}
	if len(data) > 1<<20 {
		return errors.New("stdin json too large")
	}
	return json.Unmarshal(data, v)
}

func emitJSON(tag string, v any) {
	b, _ := json.Marshal(v)
	fmt.Printf("[%s] %s\n", tag, b)
}

// ws-login-begin: AuthToken/login -> token + captcha for the user to solve.
func runWSLoginBegin(upstream string) error {
	var in wsLoginInput
	if err := readStdinJSON(&in); err != nil {
		return err
	}
	route, host, err := wsChooseLoginRoute(upstream, in.Route, in.Host)
	if err != nil {
		return fmt.Errorf("مرحله دریافت توکن ورود: %w", err)
	}
	// Username only, like the official Android app: the password is
	// sent once, in the Session POST, so a failed begin can never
	// count toward the consecutive-failure lockout.
	body, err := wsAskHost(route, host, "AuthToken/login", nil,
		map[string]any{"username": in.Username},
		20*time.Second)
	if err != nil {
		return fmt.Errorf("مرحله دریافت توکن ورود: %w", err)
	}
	data := wsData(body)
	token := wsStr(data, "token")
	if token == "" {
		return errors.New("Windscribe توکن ورود نداد")
	}
	out := map[string]any{"token": token, "route": wsRouteLabel(route), "host": host}
	if raw, ok := data["captcha"].(map[string]any); ok && len(raw) > 0 {
		if art := wsStr(raw, "ascii_art"); art != "" {
			out["captcha"] = map[string]any{"kind": "ascii", "art": art}
		} else {
			out["captcha"] = map[string]any{
				"kind":       "slider",
				"background": wsStr(raw, "background"),
				"slider":     wsStr(raw, "slider"),
				"top":        int(wsNum(raw, "top", 0)),
			}
		}
	}
	emitJSON("ws-login", out)
	return nil
}

// wsSessionPayload builds the Session POST body the way the official
// extension does: captcha_solution is a number for the slider puzzle
// (a string for the ASCII puzzle), captcha_trail is {x, y} samples.
func wsSessionPayload(in wsLoginInput) map[string]any {
	sig := sha256.Sum256([]byte(in.Token + wsSignToken))
	payload := map[string]any{
		"username":         in.Username,
		"password":         in.Password,
		"session_type_id":  wsSessionType,
		"secure_token":     in.Token,
		"secure_token_sig": hex.EncodeToString(sig[:]),
	}
	// No puzzle asked -> no puzzle fields at all (an empty solution is a
	// validation error, not "no answer").
	if in.Solution != "" {
		if n, err := strconv.Atoi(in.Solution); err == nil {
			payload["captcha_solution"] = n
		} else {
			payload["captcha_solution"] = in.Solution
		}
		x, y := in.TrailX, in.TrailY
		if x == nil {
			x = []int{}
		}
		if y == nil {
			y = []int{}
		}
		// The API rejects the solution unless count(x) == count(y).
		if len(x) > len(y) {
			x = x[:len(y)]
		} else if len(y) > len(x) {
			y = y[:len(x)]
		}
		payload["captcha_trail"] = map[string][]int{"x": x, "y": y}
	}
	if in.Code2FA != "" {
		payload["2fa_code"] = in.Code2FA
	}
	return payload
}

// ws-login-finish: exactly one Session POST with the solved puzzle, on
// the route the captcha was issued on when that route still probes OK.
func runWSLoginFinish(upstream string) error {
	var in wsLoginInput
	if err := readStdinJSON(&in); err != nil {
		return err
	}
	route, host, err := wsChooseLoginRoute(upstream, in.Route, in.Host)
	if err != nil {
		return fmt.Errorf("مرحله ثبت ورود: %w", err)
	}
	body, err := wsAskHost(route, host, "Session", nil, wsSessionPayload(in),
		20*time.Second)
	if err != nil {
		return fmt.Errorf("مرحله ثبت ورود: %w", err)
	}
	data := wsData(body)
	hash := wsStr(data, "session_auth_hash")
	if hash == "" {
		return errors.New("Windscribe ورود را قبول کرد ولی نشست نداد")
	}
	name := wsStr(data, "username")
	if name == "" {
		name = in.Username
	}
	emitJSON("ws-session", map[string]any{
		"session": hash, "username": name, "plan": wsPlanOf(data),
	})
	return nil
}

func wsAccountPlan(upstream, session string) (wsPlan, error) {
	return wsAccountPlanHost(upstream, wsAPIHost, session)
}

func wsAccountPlanHost(upstream, host, session string) (wsPlan, error) {
	body, err := wsAskHost(upstream, host, "Session",
		map[string]string{"session_auth_hash": session}, nil, 15*time.Second)
	if err != nil {
		return wsPlan{}, err
	}
	data := wsData(body)
	if len(data) == 0 {
		return wsPlan{}, errors.New("Windscribe درباره این حساب چیزی نگفت")
	}
	return wsPlanOf(data), nil
}

// wsServerCredsQuery builds the ServerCredentials query for one
// credential class. Windscribe's open-source wsnet
// (serverapi_requestsfactory.cpp) sends type=openvpn for OpenVPN
// and type=ikev2 for IKEv2; the browser extension sends no type
// and receives the HTTPS-proxy pair. These are different
// credentials: v2.32/v2.33 fed the no-type proxy pair to IKEv2
// and every profile was rejected FAILED. Keep the classes apart:
// proxy callers pass "", IKEv2 passes "ikev2", and neither may
// silently borrow the other's pair.
func wsServerCredsQuery(session, credType string) map[string]string {
	q := map[string]string{"session_auth_hash": session}
	if credType != "" {
		q["type"] = credType
	}
	return q
}

func wsServerCredsHost(upstream, host, session, credType string) (string, string, error) {
	body, err := wsAskHost(upstream, host, "ServerCredentials",
		wsServerCredsQuery(session, credType), nil, 15*time.Second)
	if err != nil {
		return "", "", err
	}
	data := wsData(body)
	ru, rp := wsStr(data, "username"), wsStr(data, "password")
	u, err1 := base64.StdEncoding.DecodeString(ru)
	p, err2 := base64.StdEncoding.DecodeString(rp)
	if ru == "" || rp == "" || err1 != nil || err2 != nil {
		if credType == "ikev2" {
			return "", "", errors.New("Windscribe اعتبار IKEv2 نداد")
		}
		return "", "", errors.New("Windscribe اعتبار پروکسی نداد")
	}
	return string(u), string(p), nil
}

func wsProxyCreds(upstream, session string) (string, string, error) {
	return wsProxyCredsHost(upstream, wsAPIHost, session)
}

func wsProxyCredsHost(upstream, host, session string) (string, string, error) {
	return wsServerCredsHost(upstream, host, session, "")
}

// wsIkev2Creds is the in-app IKEv2 pair (type=ikev2), issued to
// free accounts too; it is not the manual config-generator pair
// (Pro/Build-a-Plan) and not the no-type proxy pair.
func wsIkev2Creds(upstream, session string) (string, string, error) {
	// v2.38: stored session is extension type 2 / platform=chrome
	// and type=ikev2 answered with the proxy pair. Present as the
	// official Android app via wsnet: platform=android,
	// app_version, Bearer session, type=ikev2. Extension session
	// untouched, proxy credential keeps working (no 407).
	body, err := wsAskHostAs(upstream, wsAPIHost, "ServerCredentials",
		map[string]string{"type": "ikev2", "app_version": "3.10.1"},
		nil, 15*time.Second, wsMobilePlatform, session)
	if err != nil {
		return "", "", err
	}
	data := wsData(body)
	ru, rp := wsStr(data, "username"), wsStr(data, "password")
	u, err1 := base64.StdEncoding.DecodeString(ru)
	pw, err2 := base64.StdEncoding.DecodeString(rp)
	if ru == "" || rp == "" || err1 != nil || err2 != nil {
		return "", "", errors.New("Windscribe اعتبار IKEv2 نداد")
	}
	return string(u), string(pw), nil
}

// ---- server list ----

type wsHost struct {
	Country  string `json:"country"`
	City     string `json:"city"`
	Hostname string `json:"hostname"`
	Load     int    `json:"load"` // health/load when published, -1 unknown
}

func wsServerList(upstream string, premium bool) ([]wsHost, error) {
	pro := 0
	if premium {
		pro = 1
	}
	// The number is the asker's tier: free and Pro lists share no hosts,
	// and a free account on the Pro list gets 407 everywhere.
	path := fmt.Sprintf("/serverlist/firefox/%d/1", pro)
	status, body, err := wsHTTPS(upstream, wsAssetsHost, "GET", path,
		map[string]string{"Accept": "application/json", "User-Agent": wsAgent},
		nil, 15*time.Second)
	if err != nil {
		return nil, err
	}
	if status < 200 || status > 299 {
		return nil, fmt.Errorf("لیست سرور Windscribe پاسخ %d داد", status)
	}
	var list struct {
		Data []struct {
			CountryCode string `json:"country_code"`
			Groups      []struct {
				City   string `json:"city"`
				Nick   string `json:"nick"`
				Pro    int    `json:"pro"`
				Health *int   `json:"health"`
				Hosts  []struct {
					Hostname string `json:"hostname"`
				} `json:"hosts"`
			} `json:"groups"`
		} `json:"data"`
	}
	if err := json.Unmarshal(body, &list); err != nil {
		return nil, errors.New("لیست سرور Windscribe خوانده نشد")
	}
	var out []wsHost
	for _, country := range list.Data {
		code := strings.ToUpper(country.CountryCode)
		if len(code) != 2 {
			continue
		}
		for _, g := range country.Groups {
			if !premium && g.Pro == 1 {
				continue
			}
			city := g.City
			if city == "" {
				city = g.Nick
			}
			load := -1
			if g.Health != nil {
				load = *g.Health
			}
			for _, h := range g.Hosts {
				if h.Hostname == "" {
					continue
				}
				out = append(out, wsHost{Country: code, City: city,
					Hostname: h.Hostname, Load: load})
			}
		}
	}
	if len(out) == 0 {
		return nil, errors.New("لیست سرور Windscribe خالی بود")
	}
	return out, nil
}

// ws-account: plan + country list for the settings UI.
func runWSAccount(upstream string) error {
	var in wsLoginInput
	if err := readStdinJSON(&in); err != nil {
		return err
	}
	route, host, err := wsChooseLoginRoute(upstream, in.Route, in.Host)
	if err != nil {
		return err
	}
	upstream = route
	plan, err := wsAccountPlanHost(upstream, host, in.Session)
	if err != nil {
		return err
	}
	hosts, err := wsServerList(upstream, plan.Premium)
	if err != nil {
		return err
	}
	// Populate the private connect cache now (account setup may ride
	// the isolated standalone WARP) so connecting later needs no WARP.
	if user, pass, cerr := wsProxyCredsHost(upstream, host, in.Session); cerr == nil {
		wsSaveCache(in.CacheFile, wsCache{Plan: plan, User: user, Pass: pass, Hosts: hosts})
		log.Printf("[windscribe] connect cache saved (%d hosts)", len(hosts))
	}
	counts := map[string]int{}
	cities := map[string]string{}
	for _, h := range hosts {
		counts[h.Country]++
		if cities[h.Country] == "" {
			cities[h.Country] = h.City
		}
	}
	type countryOut struct {
		Code  string `json:"code"`
		City  string `json:"city"`
		Hosts int    `json:"hosts"`
	}
	var countries []countryOut
	for code, n := range counts {
		countries = append(countries, countryOut{code, cities[code], n})
	}
	sort.Slice(countries, func(i, j int) bool { return countries[i].Code < countries[j].Code })
	emitJSON("ws-account", map[string]any{"plan": plan, "countries": countries})
	return nil
}

// ---- DoH pinning (through WARP, resolver addressed by IP) ----

var wsReserved = []netip.Prefix{
	netip.MustParsePrefix("0.0.0.0/8"), netip.MustParsePrefix("10.0.0.0/8"),
	netip.MustParsePrefix("127.0.0.0/8"), netip.MustParsePrefix("169.254.0.0/16"),
	netip.MustParsePrefix("172.16.0.0/12"), netip.MustParsePrefix("192.168.0.0/16"),
	netip.MustParsePrefix("224.0.0.0/4"),
}

func wsPublicIP(ip netip.Addr) bool {
	// M-28: one shared reserved list (CGNAT/198.18/docs/240/4
	// included); the 10.2.0.1 agent exception is not "public".
	return ip.Is4() && ip != netip.MustParseAddr("10.2.0.1") &&
		!reservedDestIP(ip)
}

// wsDoHPin resolves a hostname with DNS-over-HTTPS to 1.1.1.1 (certificate
// carries the IP as SAN), tunnelled through WARP, and returns public A
// records only — a forged/reserved answer is rejected, never dialled.
func wsDoHPin(upstream, name string) ([]netip.Addr, error) {
	if upstream == "" || upstream == "direct" {
		// Independent resolution (DoH/UDP/TCP DNS to pinned IPs);
		// the system resolver is dead while our TUN is up.
		return directResolve(name)
	}
	addrs, err := dohResolve(upstream, "1.1.1.1", name)
	if err == nil {
		return addrs, nil
	}
	ip, derr := dnsViaSocks(name, upstream)
	if derr != nil {
		return nil, err
	}
	a, ok := netip.AddrFromSlice(ip)
	if !ok || !wsPublicIP(a.Unmap()) {
		return nil, err
	}
	return []netip.Addr{a.Unmap()}, nil
}

// ---- exit connection: TLS to pinned IP, no SNI, manual verification ----

type wsExit struct {
	host     wsHost
	addr     netip.Addr
	upstream string
	auth     string // base64 user:password

	// Pre-warmed TLS connections to this exit. Every app connection
	// used to pay a fresh TCP+TLS handshake to the exit (~2 RTT,
	// over a second on the phone log) before CONNECT could even
	// start; Relay-class clients feel faster largely because that
	// handshake is not on the critical path. The pool keeps a few
	// handshaken connections ready and refills in the background.
	pool     chan *tls.Conn
	poolOnce sync.Once
}

const wsExitPoolSize = 6

func (e *wsExit) startPool() {
	e.poolOnce.Do(func() {
		e.pool = make(chan *tls.Conn, wsExitPoolSize)
		for i := 0; i < wsExitPoolSize; i++ {
			go e.poolRefill()
		}
	})
}

func (e *wsExit) poolRefill() {
	for {
		conn, err := e.dialExit(15 * time.Second)
		if err != nil {
			time.Sleep(3 * time.Second)
			continue
		}
		select {
		case e.pool <- conn:
		default:
			conn.Close()
			return
		}
		// One refill per consumed connection: open() spawns the
		// replacement, so this goroutine ends after filling once.
		return
	}
}

// takePooled returns a pre-handshaken TLS connection if one is
// ready, and kicks off its replacement.
func (e *wsExit) takePooled() *tls.Conn {
	if e.pool == nil {
		return nil
	}
	select {
	case conn := <-e.pool:
		go e.poolRefill()
		return conn
	default:
		return nil
	}
}

var wsRootsOnce sync.Once
var wsRoots *x509.CertPool

func wsVerifyCert(hostname string) func([][]byte, [][]*x509.Certificate) error {
	return func(rawCerts [][]byte, _ [][]*x509.Certificate) error {
		if len(rawCerts) == 0 {
			return errors.New("exit offered no certificate")
		}
		certs := make([]*x509.Certificate, len(rawCerts))
		for i, der := range rawCerts {
			c, err := x509.ParseCertificate(der)
			if err != nil {
				return fmt.Errorf("unreadable certificate: %w", err)
			}
			certs[i] = c
		}
		inter := x509.NewCertPool()
		for _, c := range certs[1:] {
			inter.AddCert(c)
		}
		wsRootsOnce.Do(func() { wsRoots = mozRootPool() })
		if _, err := certs[0].Verify(x509.VerifyOptions{
			Roots: wsRoots, Intermediates: inter, DNSName: "",
		}); err != nil {
			return fmt.Errorf("certificate chain does not verify: %w", err)
		}
		if err := certs[0].VerifyHostname(hostname); err != nil {
			return fmt.Errorf("certificate does not serve %s", hostname)
		}
		return nil
	}
}

// dialExit opens TLS to the pinned IP through WARP. No SNI is announced;
// InsecureSkipVerify only enables the manual callback, which performs the
// full chain + hostname verification the standard path would.
func (e *wsExit) dialExit(timeout time.Duration) (*tls.Conn, error) {
	raw, err := socksDial(e.upstream, net.JoinHostPort(e.addr.String(), "443"))
	if err != nil {
		return nil, err
	}
	tuneTCPConn(raw)
	raw.SetDeadline(time.Now().Add(timeout))
	cfg := &tls.Config{
		ServerName:            "",
		InsecureSkipVerify:    true, // manual verification below, see wsVerifyCert
		VerifyPeerCertificate: wsVerifyCert(e.host.Hostname),
		MinVersion:            tls.VersionTLS12,
	}
	conn := tls.Client(raw, cfg)
	if err := conn.Handshake(); err != nil {
		conn.Close()
		return nil, err
	}
	conn.SetDeadline(time.Time{})
	return conn, nil
}

var errWS407 = errors.New("407")

// connect sends HTTP CONNECT with Basic proxy auth and reads exactly the
// response head by hand (a 200 to CONNECT has no body framing; net/http
// would drain tunnel bytes waiting for EOF).
func (e *wsExit) connect(conn net.Conn, target string, timeout time.Duration) ([]byte, error) {
	conn.SetDeadline(time.Now().Add(timeout))
	req := "CONNECT " + target + " HTTP/1.1\r\n" +
		"Host: " + target + "\r\n" +
		"Proxy-Authorization: Basic " + e.auth + "\r\n\r\n"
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
		if len(head) > 32768 {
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
		return nil, errWS407
	}
	if !strings.HasPrefix(code, "2") {
		return nil, fmt.Errorf("CONNECT refused: %s", strings.TrimSpace(status))
	}
	return spare, nil
}

type wsEarlyConn struct {
	net.Conn
	early []byte
}

func (c *wsEarlyConn) CloseWrite() error {
	if cw, ok := c.Conn.(interface{ CloseWrite() error }); ok {
		return cw.CloseWrite()
	}
	return nil
}

func (c *wsEarlyConn) Read(b []byte) (int, error) {
	if len(c.early) > 0 {
		n := copy(b, c.early)
		c.early = c.early[n:]
		return n, nil
	}
	return c.Conn.Read(b)
}

// open returns a tunnelled connection to target through this exit.
func (e *wsExit) open(target string, timeout time.Duration) (net.Conn, error) {
	start := time.Now()
	var conn *tls.Conn
	if pooled := e.takePooled(); pooled != nil {
		conn = pooled
	} else {
		var err error
		conn, err = e.dialExit(timeout)
		if err != nil {
			return nil, err
		}
	}
	left := timeout - time.Since(start)
	if left < time.Second {
		left = time.Second
	}
	spare, err := e.connect(conn, target, left)
	if err != nil {
		conn.Close()
		return nil, err
	}
	if len(spare) > 0 {
		return &wsEarlyConn{Conn: conn, early: spare}, nil
	}
	return conn, nil
}

// probeExit proves the exit with a real request and reads the exit IP
// from Cloudflare's trace — a bare CONNECT 200 is not proof.
func (e *wsExit) probeExit(timeout time.Duration) (string, time.Duration, error) {
	// One overall budget: dial+CONNECT+trace share it. Before, each
	// stage got the full timeout, so one probe could sit silent for
	// ~42s and the connect looked dead (v1.18 log: DNS lines, then
	// nothing).
	start := time.Now()
	deadline := start.Add(timeout)
	remain := func() time.Duration {
		r := time.Until(deadline)
		if r < time.Second {
			r = time.Second
		}
		return r
	}
	openStart := time.Now()
	conn, err := e.open("1.1.1.1:443", remain())
	log.Printf("[windscribe] probe stage=dial_connect host=%s elapsed_ms=%d err=%v", e.host.Hostname, time.Since(openStart).Milliseconds(), err)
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
	log.Printf("[windscribe] probe stage=trace host=%s elapsed_ms=%d err=%v", e.host.Hostname, time.Since(start).Milliseconds(), err)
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

// ---- ws-proxy-connect: SOCKS5 (TCP only) over the chosen exit ----

// wsFetchAccount is plan + proxy credentials + server list from the
// API, with a log line per stage so a hang is never silent.
func wsFetchAccount(upstream, session string) (wsPlan, string, string, []wsHost, error) {
	log.Printf("[windscribe] stage=api_plan")
	plan, err := wsAccountPlan(upstream, session)
	if err != nil {
		return plan, "", "", nil, fmt.Errorf("stage=api_plan: %w", err)
	}
	if lerr := plan.limitError(); lerr != nil {
		return plan, "", "", nil, lerr
	}
	log.Printf("[windscribe] stage=api_credentials premium=%v", plan.Premium)
	user, pass, err := wsProxyCreds(upstream, session)
	if err != nil {
		return plan, "", "", nil, fmt.Errorf("stage=api_credentials: %w", err)
	}
	log.Printf("[windscribe] stage=api_servers")
	hosts, err := wsServerList(upstream, plan.Premium)
	if err != nil {
		return plan, "", "", nil, fmt.Errorf("stage=api_servers: %w", err)
	}
	log.Printf("[windscribe] stage=api_done hosts=%d", len(hosts))
	return plan, user, pass, hosts, nil
}

// wsCandidates picks probe candidates for a country (or auto).
func wsCandidates(hosts []wsHost, want string, pin ...string) []wsHost {
	var candidates []wsHost
	for _, h := range hosts {
		if want == "" || want == "AUTO" || h.Country == want {
			candidates = append(candidates, h)
		}
	}
	auto := want == "" || want == "AUTO"
	sort.SliceStable(candidates, func(i, j int) bool {
		if auto && wsNearRank(candidates[i].Country) != wsNearRank(candidates[j].Country) {
			return wsNearRank(candidates[i].Country) < wsNearRank(candidates[j].Country)
		}
		li, lj := candidates[i].Load, candidates[j].Load
		if li < 0 {
			li = 1 << 30
		}
		if lj < 0 {
			lj = 1 << 30
		}
		return li < lj
	})
	limit := wsMaxProbes
	if auto {
		limit = wsAutoMaxProbes
	}
	if len(candidates) > limit {
		if want == "" || want == "AUTO" {
			perCountry := map[string]int{}
			var picked []wsHost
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
	if len(pin) > 0 && pin[0] != "" {
		wantHost := strings.ToLower(strings.TrimSpace(pin[0]))
		found := false
		for i, h := range candidates {
			if strings.ToLower(h.Hostname) == wantHost {
				candidates = append([]wsHost{h}, append(candidates[:i], candidates[i+1:]...)...)
				found = true
				break
			}
		}
		if !found {
			for _, h := range hosts {
				if strings.ToLower(h.Hostname) == wantHost {
					candidates = append([]wsHost{h}, candidates...)
					found = true
					break
				}
			}
		}
		if found {
			log.Printf("[windscribe] pinned server %s first, same-country fallback after", wantHost)
		} else {
			log.Printf("[windscribe] pinned server %s not in list, country pool fallback", wantHost)
		}
	}
	return candidates
}

// wsProbeOneFn probes one candidate; a variable so tests can
// simulate slow successes + a hanging candidate.
var wsProbeOneFn = func(upstream string, h wsHost, auth string) wsProbeResult {
	log.Printf("[windscribe] probe %s country=%s start", h.Hostname, h.Country)
	dnsStart := time.Now()
	addrs, err := wsDoHPin(upstream, h.Hostname)
	log.Printf("[windscribe] probe stage=dns host=%s elapsed_ms=%d addrs=%d err=%v", h.Hostname, time.Since(dnsStart).Milliseconds(), len(addrs), err)
	if err != nil {
		log.Printf("[windscribe] probe %s country=%s failed: doh %v", h.Hostname, h.Country, err)
		return wsProbeResult{err: err}
	}
	var lastErr error
	for _, addr := range addrs {
		ex := &wsExit{host: h, addr: addr, upstream: upstream, auth: auth}
		ip, rtt, err := ex.probeExit(8 * time.Second)
		if err == nil {
			log.Printf("[windscribe] probe %s country=%s rtt=%dms exit=%s",
				h.Hostname, h.Country, rtt.Milliseconds(), ip)
			return wsProbeResult{exit: ex, ip: ip, rtt: rtt}
		}
		lastErr = err
		if errors.Is(err, errWS407) {
			break
		}
	}
	log.Printf("[windscribe] probe %s country=%s failed: %v", h.Hostname, h.Country, lastErr)
	return wsProbeResult{err: lastErr}
}

// wsProbeAll probes candidates in parallel and never crowns an
// early winner: every candidate finishes (or the hard cap hits)
// before ranking, so a 4/7 or 5/16 partial result cannot lock the
// connect onto a slow exit while a faster probe is still running.
// Prefer RTT <=400ms; >400ms only as last resort. Hard cap 9s.
// wsProbeBetter: healthy (<=400ms) always beats high-RTT.
func wsProbeBetter(a, b time.Duration) bool {
	ah, bh := a <= 400*time.Millisecond, b <= 400*time.Millisecond
	if ah != bh {
		return ah
	}
	return a < b
}

func wsProbeAll(upstream string, candidates []wsHost, auth string, wantAuto ...bool) ([]wsProbeResult, []*wsExit, int, bool) {
	wantAutoMode := len(wantAuto) > 0 && wantAuto[0]
	log.Printf("[windscribe] stage=probe candidates=%d", len(candidates))
	results := make([]wsProbeResult, len(candidates))
	type done struct {
		i int
		r wsProbeResult
	}
	ch := make(chan done, len(candidates))
	sem := make(chan struct{}, wsProbeWorkers)
	probeFn := wsProbeOneFn // capture: hanging goroutines never re-read the var
	for i, h := range candidates {
		go func(i int, h wsHost) {
			sem <- struct{}{}
			defer func() { <-sem }()
			// Result travels by channel: main never reads a slot
			// a hanging goroutine may still write (H-11 race).
			ch <- done{i, probeFn(upstream, h, auth)}
		}(i, h)
	}
	finished := 0
	finishedSet := make([]bool, len(candidates))
	best := -1
	capTimer := time.NewTimer(9 * time.Second)
	defer capTimer.Stop()
loop:
	for finished < len(candidates) {
		select {
		case d := <-ch:
			finished++
			finishedSet[d.i] = true
			results[d.i] = d.r
			if results[d.i].err == nil && results[d.i].exit != nil {
				if best < 0 || wsProbeBetter(results[d.i].rtt, results[best].rtt) {
					best = d.i
				}
			}
		case <-capTimer.C:
			break loop
		}
	}
	if best >= 0 {
		log.Printf("[windscribe] stage=probe_rank winner after %d/%d probes finished (no early winner)", finished, len(candidates))
	}
	var exits []*wsExit
	all407 := finished > 0 && best < 0
	for i, r := range results {
		if !finishedSet[i] {
			continue // still probing; never read its slot
		}
		if r.exit == nil {
			if r.err != nil && !errors.Is(r.err, errWS407) {
				all407 = false
			}
			continue
		}
		all407 = false
		exits = append(exits, r.exit)
		_ = i
	}
	if finished < len(candidates) {
		all407 = false
	}
	// Score by probe time plus a load penalty: the fastest probe on
	// a loaded exit is not the fastest exit for real traffic.
	score := func(ex *wsExit) time.Duration {
		load := ex.host.Load
		if load < 0 {
			load = 50
		}
		penalty := time.Duration(0)
		if wantAutoMode {
			penalty = time.Duration(wsCountryPenaltyMs(ex.host.Country)) * time.Millisecond
		}
		return exitRTT(results, ex) + time.Duration(load)*10*time.Millisecond + penalty
	}
	// Reject >400ms candidates when a healthy one exists.
	var healthy []*wsExit
	for _, ex := range exits {
		if exitRTT(results, ex) <= 400*time.Millisecond {
			healthy = append(healthy, ex)
		} else {
			log.Printf("[windscribe] probe rejecting %s rtt=%dms (>400ms threshold)",
				ex.host.Hostname, exitRTT(results, ex).Milliseconds())
		}
	}
	if len(healthy) > 0 {
		exits = healthy
	} else if len(exits) > 0 {
		log.Printf("[windscribe] probe: all %d candidates >400ms threshold; TCP is last resort only after UDP/Amnezia in auto mode, keeping lowest-RTT exit for failover", len(exits))
	}
	sort.SliceStable(exits, func(i, j int) bool {
		return score(exits[i]) < score(exits[j])
	})
	// best must name the actual first exit after filtering.
	if len(exits) > 0 {
		for i, r := range results {
			if r.exit == exits[0] {
				best = i
			}
		}
	}
	return results, exits, best, all407
}

func runWSProxyConnect(upstream, listen string) error {
	var in wsLoginInput
	if err := readStdinJSON(&in); err != nil {
		return err
	}
	return runWSProxyConnectInput(upstream, listen, in)
}

func runWSProxyConnectInput(upstream, listen string, in wsLoginInput) error {
	log.Printf("[windscribe] protocol=tcp-proxy")
	if in.Session == "" {
		return errors.New("نشست Windscribe نیست — از تنظیمات وارد شو")
	}
	direct := upstream == "" || upstream == "direct"
	if direct {
		log.Printf("[windscribe] separate direct path: no aether/warp/proton")
	}
	// Cache first: connecting must not need the API at all when the
	// account setup already saved plan/credentials/servers. The API
	// is only refreshed if there is no cache, or every cached exit
	// rejects the credential (407, rotated).
	var plan wsPlan
	var user, pass string
	var hosts []wsHost
	usedCache := false
	if c, ok := wsLoadCache(in.CacheFile); ok && len(c.Hosts) > 0 && c.User != "" {
		plan, user, pass, hosts = c.Plan, c.User, c.Pass, c.Hosts
		usedCache = true
		log.Printf("[windscribe] stage=cache hosts=%d (no api needed)", len(hosts))
		if lerr := plan.limitError(); lerr != nil {
			return lerr
		}
	} else {
		var err error
		plan, user, pass, hosts, err = wsFetchAccount(upstream, in.Session)
		if err != nil {
			return fmt.Errorf("نشست Windscribe ذخیره‌ست و لازم نیست دوباره وارد شی؛ ولی API مستقیم جواب نداد و کش سرورها هنوز ساخته نشده — یک بار بخش Windscribe در تنظیمات را باز کن تا سرورها ذخیره شوند، بعد دوباره وصل شو (%v)", err)
		}
		wsSaveCache(in.CacheFile, wsCache{Plan: plan, User: user, Pass: pass, Hosts: hosts})
	}
	want := strings.ToUpper(strings.TrimSpace(in.Country))
	candidates := wsCandidates(hosts, want, in.Server)
	if len(candidates) == 0 {
		return fmt.Errorf("Windscribe برای کشور %s سروری در پلن تو ندارد", want)
	}
	auth := base64.StdEncoding.EncodeToString([]byte(user + ":" + pass))
	results, exits, best, all407 := wsProbeAll(upstream, candidates, auth, want == "" || want == "AUTO")
	if best < 0 && all407 && usedCache {
		// Cached credential rotated: refresh once from the API and
		// probe again with the fresh credential/servers.
		log.Printf("[windscribe] stage=refresh_after_407")
		if plan2, user2, pass2, hosts2, ferr := wsFetchAccount(upstream, in.Session); ferr == nil {
			plan, user, pass, hosts = plan2, user2, pass2, hosts2
			wsSaveCache(in.CacheFile, wsCache{Plan: plan, User: user, Pass: pass, Hosts: hosts})
			candidates = wsCandidates(hosts, want, in.Server)
			auth = base64.StdEncoding.EncodeToString([]byte(user + ":" + pass))
			results, exits, best, all407 = wsProbeAll(upstream, candidates, auth, want == "" || want == "AUTO")
		} else {
			log.Printf("[windscribe] refresh after 407 failed: %v", ferr)
		}
	}
	if best < 0 {
		if all407 {
			return errors.New("همه سرورهای Windscribe اعتبار را رد کردند (407) — پلن/حجم حساب را در تنظیمات ببین یا دوباره وارد شو")
		}
		return errors.New("هیچ سرور Windscribe مستقیم جواب نداد — لاگ پروب‌ها را ببین")
	}
	br := results[best]
	log.Printf("[windscribe] fastest server %s country=%s city=%s rtt=%dms exit=%s (tcp-only)",
		br.exit.host.Hostname, br.exit.host.Country, br.exit.host.City,
		br.rtt.Milliseconds(), br.ip)

	ln, err := listenLoopback(listen)
	if err != nil {
		return err
	}
	log.Printf("[windscribe] socks5 server listening on %s", listen)
	go func() { time.Sleep(25 * time.Second); measureSpeedViaSocks("windscribe-tcp", listen) }() // user data first
	for _, ex := range exits {
		ex.startPool()
	}
	srv := &wsSocksServer{exits: exits}
	for {
		c, err := ln.Accept()
		if err != nil {
			return err
		}
		go srv.handle(c)
	}
}

type wsProbeResult struct {
	exit *wsExit
	ip   string
	rtt  time.Duration
	err  error
}

func exitRTT(results []wsProbeResult, ex *wsExit) time.Duration {
	for _, r := range results {
		if r.exit == ex {
			return r.rtt
		}
	}
	return time.Hour
}

type wsSocksServer struct {
	exits             []*wsExit
	mu                sync.Mutex
	connectTimeouts   []time.Time
	failoverSignalled time.Time
}

func (s *wsSocksServer) noteConnectFailure(err error) {
	if err == nil {
		return
	}
	msg := err.Error()
	if !(strings.Contains(msg, "timeout") || strings.Contains(msg, "deadline") || strings.Contains(msg, "i/o timeout")) {
		return
	}
	now := time.Now()
	s.mu.Lock()
	defer s.mu.Unlock()
	cut := now.Add(-60 * time.Second)
	kept := s.connectTimeouts[:0]
	for _, at := range s.connectTimeouts {
		if at.After(cut) {
			kept = append(kept, at)
		}
	}
	s.connectTimeouts = append(kept, now)
	log.Printf("[windscribe] CONNECT timeout count=%d window=60s err=%v", len(s.connectTimeouts), err)
	if len(s.connectTimeouts) >= 3 && now.Sub(s.failoverSignalled) > 60*time.Second {
		s.failoverSignalled = now
		log.Printf("[windscribe] connect-failover signal reason=repeated CONNECT timeouts count=%d", len(s.connectTimeouts))
	}
}

func (s *wsSocksServer) handle(c net.Conn) {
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
		// UDP ASSOCIATE and friends: an HTTPS CONNECT exit carries TCP
		// only. Refuse honestly instead of black-holing.
		c.Write([]byte{5, 7, 0, 1, 0, 0, 0, 0, 0, 0})
		return
	}
	// Fail fast on destinations the CONNECT exit always refuses:
	// IPv6 literals (502) and private/reserved IPv4 (403). Trying
	// every exit at 20s each just hangs apps (v1.21 log).
	if ip, err := netip.ParseAddr(strings.Trim(host, "[]")); err == nil &&
		(ip.Is6() && !ip.Is4In6() || reservedDestIP(ip)) {
		c.Write([]byte{5, 4, 0, 1, 0, 0, 0, 0, 0, 0})
		return
	}
	// L-15: raw SOCKS domain goes into the CONNECT line; reject
	// anything that is not a clean hostname/IP literal.
	if _, err := netip.ParseAddr(strings.Trim(host, "[]")); err != nil &&
		!validDomainName(host) {
		c.Write([]byte{5, 4, 0, 1, 0, 0, 0, 0, 0, 0})
		return
	}
	target := host + ":" + strconv.Itoa(int(port))
	var remote net.Conn
	var lastErr error
	// M-21: 12s overall budget shared across exits.
	budget := time.Now().Add(12 * time.Second)
	for _, ex := range s.exits {
		left := time.Until(budget)
		if left < time.Second {
			break
		}
		remote, lastErr = ex.open(target, left)
		if lastErr != nil {
			s.noteConnectFailure(lastErr)
		}
		if lastErr == nil {
			break
		}
	}
	if remote == nil {
		log.Printf("[windscribe] connect %s failed: %v", target, lastErr)
		c.Write([]byte{5, 5, 0, 1, 0, 0, 0, 0, 0, 0})
		return
	}
	defer remote.Close()
	c.Write([]byte{5, 0, 0, 1, 0, 0, 0, 0, 0, 0})
	tuneTCPConn(c)
	done := make(chan struct{}, 2)
	go func() { copyRelay(remote, c); done <- struct{}{} }()
	go func() { copyRelay(c, remote); done <- struct{}{} }()
	<-done
	<-done
}
