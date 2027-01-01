// Proton guest mode: one-click credentialless account, server directory,
// connection certificate and local-agent authorization, following the wire
// format documented by GeorgeXie2333/usque-app (MIT) in
// docs/PROTON_VPN_PROTOCOL.md. This is our own implementation; no usque code
// is copied. API traffic goes through the upstream WARP SOCKS5.
package main

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/sha512"
	"crypto/tls"
	"crypto/x509"
	_ "embed"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/device"
)

//go:embed vpn_ca.pem
var protonVPNCA []byte

const protonAPIBase = "https://vpn-api.proton.me"
const protonCompatVersion = "5.20.74.0"

// ---------- state ----------

type protonNode struct {
	ID        string  `json:"id"`
	Name      string  `json:"name"`
	Country   string  `json:"country"`
	City      string  `json:"city"`
	Load      int     `json:"load"`
	Score     float64 `json:"score,omitempty"`
	Domain    string  `json:"domain"`
	Endpoint  string  `json:"endpoint"` // ip:port
	PublicKey string  `json:"publicKey"`
	Label     string  `json:"label,omitempty"`
}

type protonState struct {
	UID          string       `json:"uid"`
	AccessToken  string       `json:"accessToken"`
	RefreshToken string       `json:"refreshToken"`
	UserID       string       `json:"userId"`
	MaxTier      int          `json:"maxTier"`
	Username     string       `json:"username,omitempty"` // account login only
	Account      bool         `json:"account,omitempty"`  // paid/free account, not guest
	EdSeedB64    string       `json:"edSeed"`
	CertPEM      string       `json:"certPem,omitempty"`
	CertExpiry   int64        `json:"certExpiry,omitempty"`
	CertRefresh  int64        `json:"certRefresh,omitempty"`
	Servers      []protonNode `json:"servers,omitempty"`
	ServersAt    int64        `json:"serversAt,omitempty"`
	// Last server that carried verified traffic; preferred (but still
	// probed) on the next connect so auto does not wander continents.
	LastGoodName    string `json:"lastGoodName,omitempty"`
	LastGoodCountry string `json:"lastGoodCountry,omitempty"`
	LastGoodAt      int64  `json:"lastGoodAt,omitempty"`
	// Identity used for API calls; persisted so refresh keeps it.
	AppVersion string `json:"appVersion"`
	UserAgent  string `json:"userAgent"`
	Locale     string `json:"locale"`
	DeviceJSON string `json:"deviceJson"` // device frame fields
}

type deviceContext struct {
	OSRelease string  `json:"osRelease"`
	Brand     string  `json:"brand"`
	Model     string  `json:"model"`
	Device    string  `json:"device"`
	Locale    string  `json:"locale"`
	Region    string  `json:"region"`
	Timezone  string  `json:"timezone"`
	TZOffset  int     `json:"tzOffset"` // minutes, negated total like official frame
	StorageGB float64 `json:"storageGb"`
}

func defaultDevice() deviceContext {
	return deviceContext{OSRelease: "15", Brand: "google", Model: "Pixel 8",
		Device: "shiba", Locale: "en", Region: "US", Timezone: "UTC",
		TZOffset: 0, StorageGB: 128}
}

func deviceHash(desc string) int64 {
	var weight int64 = 1
	var sum int64
	for i := 0; i < len(desc); i++ {
		sum += int64(int8(desc[i])) * weight
		weight = weight * 7 % 100000007
	}
	return sum
}

func (d deviceContext) payload(login bool) map[string]interface{} {
	frame := map[string]interface{}{
		"v":                    "2.0.7",
		"appLang":              d.Locale,
		"regionCode":           d.Region,
		"timezone":             d.Timezone,
		"timezoneOffset":       d.TZOffset,
		"deviceName":           deviceHash(d.Model + "/" + d.Brand + " " + d.Device),
		"isJailbreak":          false,
		"preferredContentSize": "1.0",
		"storageCapacity":      d.StorageGB,
		"isDarkmodeOn":         true,
		"keyboards":            []string{},
	}
	if login {
		frame["type"] = "me.proton.core.challenge.data.frame.ChallengeFrame.Device"
	}
	return map[string]interface{}{
		"Payload": map[string]interface{}{"vpn-android-v4-challenge-0": frame},
	}
}

// ---------- API client over upstream SOCKS5 ----------

type protonAPI struct {
	http     *http.Client
	state    *protonState
	stateDir string
	dev      deviceContext
}

func socksDialer(upstream string) func(ctx context.Context, network, addr string) (net.Conn, error) {
	if upstream == "" || upstream == "direct" {
		// Proton direct: no Aether/WARP at all. Resolve with the
		// independent resolver (system DNS points into our TUN);
		// the transport still verifies TLS against the hostname.
		return func(ctx context.Context, network, addr string) (net.Conn, error) {
			return dialDirect(addr, 20*time.Second)
		}
	}
	return func(ctx context.Context, network, addr string) (net.Conn, error) {
		var d net.Dialer
		c, err := d.DialContext(ctx, "tcp", upstream)
		if err != nil {
			return nil, err
		}
		c.SetDeadline(time.Now().Add(20 * time.Second))
		if _, err := c.Write([]byte{5, 1, 0}); err != nil {
			c.Close()
			return nil, err
		}
		buf := make([]byte, 512)
		if _, err := io.ReadFull(c, buf[:2]); err != nil || buf[0] != 5 || buf[1] != 0 {
			c.Close()
			return nil, errors.New("upstream socks greeting failed")
		}
		host, portStr, err := net.SplitHostPort(addr)
		if err != nil {
			c.Close()
			return nil, err
		}
		port, err := strconv.Atoi(portStr)
		if err != nil || port <= 0 || port > 65535 {
			c.Close()
			return nil, errors.New("upstream socks bad port")
		}
		req := []byte{5, 1, 0}
		if ip := net.ParseIP(host); ip != nil && ip.To4() != nil {
			req = append(req, 1)
			req = append(req, ip.To4()...)
		} else {
			if len(host) == 0 || len(host) > 255 || !validDomainName(host) {
				c.Close()
				return nil, errors.New("upstream socks bad host")
			}
			req = append(req, 3, byte(len(host)))
			req = append(req, host...)
		}
		req = binary.BigEndian.AppendUint16(req, uint16(port))
		if _, err := c.Write(req); err != nil {
			c.Close()
			return nil, err
		}
		if _, err := io.ReadFull(c, buf[:4]); err != nil || buf[0] != 5 || buf[1] != 0 || buf[2] != 0 {
			c.Close()
			return nil, fmt.Errorf("upstream socks connect reply %d", buf[1])
		}
		// Consume bound address.
		var skip int
		switch buf[3] {
		case 1:
			skip = 4 + 2
		case 4:
			skip = 16 + 2
		case 3:
			if _, err := io.ReadFull(c, buf[:1]); err != nil {
				c.Close()
				return nil, err
			}
			skip = int(buf[0]) + 2
		default:
			c.Close()
			return nil, errors.New("upstream socks bad atyp")
		}
		if _, err := io.ReadFull(c, buf[:skip]); err != nil {
			c.Close()
			return nil, err
		}
		c.SetDeadline(time.Time{})
		return c, nil
	}
}

func newProtonAPI(upstream, stateDir string, dev deviceContext) *protonAPI {
	tr := &http.Transport{
		DialContext:           socksDialer(upstream),
		TLSHandshakeTimeout:   20 * time.Second,
		ResponseHeaderTimeout: 30 * time.Second,
		DisableKeepAlives:     false,
	}
	return &protonAPI{
		http:     &http.Client{Transport: tr, Timeout: 60 * time.Second},
		stateDir: stateDir,
		dev:      dev,
	}
}

func (a *protonAPI) statePath() string { return filepath.Join(a.stateDir, "proton-state.json") }

func (a *protonAPI) loadState() bool {
	data, err := os.ReadFile(a.statePath())
	if err != nil {
		return false
	}
	var st protonState
	if json.Unmarshal(data, &st) != nil || st.UID == "" {
		return false
	}
	a.state = &st
	return true
}

func (a *protonAPI) saveState() error {
	if err := os.MkdirAll(a.stateDir, 0700); err != nil {
		return err
	}
	data, err := json.Marshal(a.state)
	if err != nil {
		return err
	}
	return writeFileAtomic0600(a.statePath(), data)
}

func (a *protonAPI) ensureIdentity() {
	if a.state == nil {
		a.state = &protonState{}
	}
	if a.state.AppVersion == "" {
		a.state.AppVersion = "android-vpn@" + protonCompatVersion + "+apk"
		a.state.UserAgent = fmt.Sprintf("ProtonVPN/%s (Android %s; %s %s)",
			protonCompatVersion, a.dev.OSRelease, a.dev.Brand, a.dev.Model)
		a.state.Locale = a.dev.Locale
		dj, _ := json.Marshal(a.dev)
		a.state.DeviceJSON = string(dj)
	}
	if a.state.EdSeedB64 == "" {
		seed := make([]byte, ed25519.SeedSize)
		if _, err := rand.Read(seed); err == nil {
			a.state.EdSeedB64 = base64.StdEncoding.EncodeToString(seed)
		}
	}
}

type apiError struct {
	Code   int
	Status int
	Stage  string
	Msg    string
}

func (e *apiError) Error() string {
	if e.Msg != "" {
		return fmt.Sprintf("proton api %s: http=%d code=%d error=%q",
			e.Stage, e.Status, e.Code, e.Msg)
	}
	return fmt.Sprintf("proton api %s: http=%d code=%d", e.Stage, e.Status, e.Code)
}

// request performs one API call, handling human verification (9001) by
// asking the app to show the official verify page, and one token refresh
// on 401 for protected calls.
func (a *protonAPI) request(method, path string, body interface{}, stage string) (map[string]interface{}, error) {
	resp, err := a.requestOnce(method, path, body, stage, "", "")
	if err != nil {
		if ae, ok := err.(*apiError); ok && (ae.Status == 401 || ae.Code == 401) && a.state != nil &&
			a.state.RefreshToken != "" && path != "/auth/v4/refresh" {
			log.Printf("[proton] stage=%s unauthorized, refreshing session", stage)
			if rerr := a.refresh(); rerr == nil {
				return a.requestOnce(method, path, body, stage, "", "")
			}
		}
		return nil, err
	}
	return resp, nil
}

func (a *protonAPI) requestOnce(method, path string, body interface{}, stage, hvToken, hvType string) (map[string]interface{}, error) {
	var bodyBytes []byte
	if body != nil {
		bodyBytes, _ = json.Marshal(body)
	}
	req, err := http.NewRequest(method, protonAPIBase+path, bytes.NewReader(bodyBytes))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Accept", "application/vnd.protonmail.v1+json")
	req.Header.Set("x-pm-appversion", a.state.AppVersion)
	req.Header.Set("User-Agent", a.state.UserAgent)
	if a.state.Locale != "" {
		req.Header.Set("x-pm-locale", a.state.Locale)
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if a.state.UID != "" {
		req.Header.Set("x-pm-uid", a.state.UID)
		req.Header.Set("Authorization", "Bearer "+a.state.AccessToken)
	}
	if hvToken != "" {
		req.Header.Set("x-pm-human-verification-token", hvToken)
		req.Header.Set("x-pm-human-verification-token-type", hvType)
	}
	httpResp, err := a.http.Do(req)
	if err != nil {
		return nil, fmt.Errorf("proton api %s transport: %w", stage, err)
	}
	defer httpResp.Body.Close()
	data, err := io.ReadAll(io.LimitReader(httpResp.Body, (32<<20)+1))
	if err != nil {
		return nil, &apiError{Status: httpResp.StatusCode, Stage: stage,
			Msg: "truncated body: " + err.Error()}
	}
	if len(data) > 32<<20 {
		return nil, &apiError{Status: httpResp.StatusCode, Stage: stage,
			Msg: "response body too large"}
	}
	var out map[string]interface{}
	if json.Unmarshal(data, &out) != nil {
		snippet := strings.Join(strings.Fields(string(data)), " ")
		if len(snippet) > 200 {
			snippet = snippet[:200]
		}
		return nil, &apiError{Status: httpResp.StatusCode, Stage: stage,
			Msg: "non-json response: " + snippet}
	}
	if httpResp.StatusCode == 429 || httpResp.StatusCode == 503 {
		ra := httpResp.Header.Get("Retry-After")
		return nil, &apiError{Code: int(num(out["Code"])),
			Status: httpResp.StatusCode, Stage: stage,
			Msg: "rate limited retry-after=" + sanitizeLogField(ra, 32)}
	}
	code := int(num(out["Code"]))
	if code == 9001 && hvToken == "" {
		token, typ, verr := a.humanVerification(out)
		if verr != nil {
			return nil, verr
		}
		return a.requestOnce(method, path, body, stage, token, typ)
	}
	if code != 1000 {
		msg, _ := out["Error"].(string)
		msg = strings.Join(strings.Fields(msg), " ")
		if len(msg) > 200 {
			msg = msg[:200]
		}
		return nil, &apiError{Code: code, Status: httpResp.StatusCode,
			Stage: stage, Msg: msg}
	}
	return out, nil
}

// humanVerification writes the official verify URL to a private file and
// waits for the app to write the result file. Tokens never hit the log.
func (a *protonAPI) humanVerification(resp map[string]interface{}) (string, string, error) {
	details, _ := resp["Details"].(map[string]interface{})
	startToken, _ := details["HumanVerificationToken"].(string)
	methodsRaw, _ := details["HumanVerificationMethods"].([]interface{})
	var methods []string
	for _, m := range methodsRaw {
		if s, ok := m.(string); ok {
			methods = append(methods, s)
		}
	}
	if startToken == "" || len(methods) == 0 {
		return "", "", errors.New("proton human verification required but no challenge given")
	}
	q := url.Values{}
	q.Set("embed", "true")
	q.Set("token", startToken)
	q.Set("methods", strings.Join(methods, ","))
	q.Set("theme", "1")
	q.Set("vpn", "true")
	verifyURL := "https://verify.proton.me/?" + q.Encode()
	os.MkdirAll(a.stateDir, 0700)
	resultPath := filepath.Join(a.stateDir, "verify-result.json")
	os.Remove(resultPath)
	if err := writeFileAtomic0600(filepath.Join(a.stateDir, "verify-url.txt"),
		[]byte(verifyURL)); err != nil {
		return "", "", err
	}
	log.Printf("[proton] verification-required")
	defer os.Remove(filepath.Join(a.stateDir, "verify-url.txt"))
	deadline := time.Now().Add(300 * time.Second)
	for time.Now().Before(deadline) {
		data, err := os.ReadFile(resultPath)
		if err == nil {
			var res struct {
				Token     string `json:"token"`
				Type      string `json:"type"`
				Cancelled bool   `json:"cancelled"`
			}
			if json.Unmarshal(data, &res) == nil {
				os.Remove(resultPath) // parse before delete (M-38)
				if res.Cancelled {
					return "", "", errors.New("human verification cancelled by user")
				}
				if res.Token != "" {
					if res.Type == "" {
						res.Type = "captcha"
					}
					log.Printf("[proton] verification-done")
					return res.Token, res.Type, nil
				}
			}
		}
		time.Sleep(500 * time.Millisecond)
	}
	return "", "", errors.New("human verification timed out")
}

func num(v interface{}) float64 {
	if f, ok := v.(float64); ok {
		return f
	}
	return 0
}

func (a *protonAPI) acceptSession(resp map[string]interface{}) error {
	if err := a.acceptSessionMemory(resp); err != nil {
		return err
	}
	return a.saveState()
}

// acceptSessionMemory keeps the session in memory only. The anonymous
// session must not reach disk before credentialless returns a UserID:
// a failed run used to leave UID/no-UserID half-state behind.
func (a *protonAPI) acceptSessionMemory(resp map[string]interface{}) error {
	uid, _ := resp["UID"].(string)
	access, _ := resp["AccessToken"].(string)
	refresh, _ := resp["RefreshToken"].(string)
	if uid == "" || access == "" || refresh == "" {
		return errors.New("proton session response missing tokens")
	}
	a.state.UID, a.state.AccessToken, a.state.RefreshToken = uid, access, refresh
	if userID, _ := resp["UserID"].(string); userID != "" {
		a.state.UserID = userID
	}
	return nil
}

func (a *protonAPI) refresh() error {
	resp, err := a.requestOnce("POST", "/auth/v4/refresh", map[string]interface{}{
		"UID": a.state.UID, "RefreshToken": a.state.RefreshToken,
		"ResponseType": "token", "GrantType": "refresh_token",
		"RedirectURI": "http://protonmail.ch",
	}, "token_refresh", "", "")
	if err != nil {
		return err
	}
	userID := a.state.UserID
	if err := a.acceptSession(resp); err != nil {
		return err
	}
	if a.state.UserID == "" {
		a.state.UserID = userID
	}
	return a.saveState()
}

// createGuest runs anonymous session + credentialless. The anonymous
// session stays in memory; state is first saved only after
// credentialless returns a UserID. On 12087 (HV token rejected, e.g.
// issued for another exit IP) it restarts once from a fresh anonymous
// session instead of retrying the same HV token.
func (a *protonAPI) createGuest() error {
	for attempt := 0; attempt < 2; attempt++ {
		log.Printf("[proton] stage=anonymous_session")
		a.state.UID, a.state.AccessToken, a.state.RefreshToken = "", "", ""
		resp, err := a.request("POST", "/auth/v4/sessions", a.dev.payload(false), "anonymous_session")
		if err == nil {
			err = a.acceptSessionMemory(resp)
		}
		if err == nil {
			log.Printf("[proton] stage=credentialless")
			resp, err = a.request("POST", "/auth/v4/credentialless", a.dev.payload(true), "credentialless")
		}
		if err == nil {
			err = a.acceptSessionMemory(resp)
		}
		if err == nil && a.state.UserID == "" {
			err = errors.New("proton guest response missing UserID")
		}
		if err == nil {
			return a.saveState()
		}
		if ae, ok := err.(*apiError); ok && ae.Code == 12087 && attempt == 0 {
			log.Printf("[proton] guest-setup hv-rejected code=12087, restarting fresh anonymous session once")
			a.state.UserID = ""
			continue
		}
		return err
	}
	return errors.New("proton guest creation failed")
}

// guestSetup creates the credentialless account if needed and refreshes the
// server directory. Safe to call when a session already exists.
func (a *protonAPI) guestSetup() error {
	a.ensureIdentity()
	if a.state.UserID == "" && !a.state.Account {
		if err := a.createGuest(); err != nil {
			// No UserID yet: clear any half-state file a previous
			// failed run left, so the next attempt starts fresh.
			os.Remove(a.statePath())
			return err
		}
		log.Printf("[proton] guest-created")
	}
	return a.finalizeSession()
}

func (a *protonAPI) refreshServers() error {
	log.Printf("[proton] stage=client_config")
	cfg, err := a.request("GET", "/vpn/v2/clientconfig", nil, "client_config")
	if err != nil {
		return err
	}
	ports := defaultWGPorts(cfg)
	if len(ports) == 0 {
		return errors.New("proton clientconfig has no WireGuard UDP ports")
	}
	log.Printf("[proton] stage=server_directory")
	dir, err := a.request("GET",
		"/vpn/v2/logicals?WithEntriesForProtocols=WireGuardUDP&WithState=true",
		nil, "server_directory")
	if err != nil {
		return err
	}
	nodes := collectNodes(dir, ports, a.state.MaxTier)
	if len(nodes) == 0 {
		return errors.New("no proton wireguard servers for this account tier in directory")
	}
	a.state.Servers = nodes
	a.state.ServersAt = time.Now().Unix()
	if err := a.saveState(); err != nil {
		return err
	}
	log.Printf("[proton] servers-ready count=%d", len(nodes))
	return nil
}

func defaultWGPorts(cfg map[string]interface{}) []int {
	dp, _ := cfg["DefaultPorts"].(map[string]interface{})
	wg, _ := dp["WireGuard"].(map[string]interface{})
	udp, _ := wg["UDP"].([]interface{})
	var ports []int
	for _, p := range udp {
		if port := int(num(p)); port > 0 && port < 65536 {
			ports = append(ports, port)
		}
	}
	return ports
}

func collectNodes(dir map[string]interface{}, fallbackPorts []int, maxTier int) []protonNode {
	logicals, _ := dir["LogicalServers"].([]interface{})
	var nodes []protonNode
	seen := map[string]bool{}
	for _, raw := range logicals {
		logical, _ := raw.(map[string]interface{})
		if logical == nil {
			continue
		}
		if int(num(logical["Tier"])) > maxTier {
			continue
		}
		if status, ok := logical["Status"]; ok && int(num(status)) != 1 {
			continue
		}
		if int(num(logical["Features"]))&33 != 0 { // Secure Core / restricted
			continue
		}
		id, _ := logical["ID"].(string)
		name, _ := logical["Name"].(string)
		country, _ := logical["ExitCountry"].(string)
		country = strings.ToUpper(country)
		if id == "" || name == "" || len(country) != 2 || seen[id] ||
			country[0] < 'A' || country[0] > 'Z' ||
			country[1] < 'A' || country[1] > 'Z' {
			continue
		}
		physicals, _ := logical["Servers"].([]interface{})
		for _, praw := range physicals {
			phys, _ := praw.(map[string]interface{})
			if phys == nil || int(num(phys["Status"])) != 1 {
				continue
			}
			ipStr, port := "", 0
			if epp, ok := phys["EntryPerProtocol"].(map[string]interface{}); ok {
				if entry, ok := epp["WireGuardUDP"].(map[string]interface{}); ok {
					ipStr, _ = entry["IPv4"].(string)
					if ports, ok := entry["Ports"].([]interface{}); ok && len(ports) > 0 {
						port = int(num(ports[0]))
					}
				}
			}
			if ipStr == "" {
				ipStr, _ = phys["EntryIP"].(string)
			}
			if port == 0 && len(fallbackPorts) > 0 {
				port = fallbackPorts[0]
			}
			ip, err := netip.ParseAddr(ipStr)
			if err != nil || !ip.Is4() || reservedDestIP(ip) || port == 0 {
				continue
			}
			pub, _ := phys["X25519PublicKey"].(string)
			rawKey, err := base64.StdEncoding.DecodeString(pub)
			if err != nil || len(rawKey) != 32 {
				continue
			}
			domain, _ := phys["Domain"].(string)
			if domain == "" || !validDomainName(domain) {
				continue
			}
			city, _ := logical["City"].(string)
			label, _ := phys["Label"].(string)
			load := int(num(logical["Load"]))
			if load > 100 {
				load = 100
			}
			score := num(logical["Score"])
			nodes = append(nodes, protonNode{
				ID: id, Name: name, Country: country, City: city, Load: load, Score: score,
				Domain: domain, Endpoint: fmt.Sprintf("%s:%d", ipStr, port),
				PublicKey: pub, Label: label,
			})
			seen[id] = true
			break
		}
	}
	sort.Slice(nodes, func(i, j int) bool { return nodeLess(nodes[i], nodes[j]) })
	return nodes
}

// nodeLess orders by load, then score (lower is better for both).
func nodeLess(x, y protonNode) bool {
	if x.Load != y.Load {
		return x.Load < y.Load
	}
	if x.Score != y.Score {
		return x.Score < y.Score
	}
	return x.Name < y.Name
}

func (a *protonAPI) selectNode(want string) (*protonNode, error) {
	if len(a.state.Servers) == 0 {
		return nil, errors.New("no proton servers cached")
	}
	// Country selection: "country:CA" (or a bare 2-letter code) picks the
	// least-loaded server inside that country automatically.
	country := ""
	if strings.HasPrefix(want, "country:") {
		country = strings.ToUpper(strings.TrimSpace(want[len("country:"):]))
	} else if len(want) == 2 && want == strings.ToUpper(want) {
		country = want
	}
	if country != "" && country != "AUTO" {
		best := -1
		for i := range a.state.Servers {
			if !strings.EqualFold(a.state.Servers[i].Country, country) {
				continue
			}
			if best < 0 || nodeLess(a.state.Servers[i], a.state.Servers[best]) {
				best = i
			}
		}
		if best >= 0 {
			log.Printf("[proton] country=%s -> least-loaded %s load=%d%% score=%.2f",
				country, a.state.Servers[best].Name,
				a.state.Servers[best].Load, a.state.Servers[best].Score)
			return &a.state.Servers[best], nil
		}
		return nil, fmt.Errorf("کشور انتخابی %s الان سرور رایگان پروتون ندارد — کشور دیگری انتخاب کن", country)
	}
	if want == "" || want == "auto" || country != "" {
		// Auto NEVER leaves near Europe (v1.30 sent Hojjat to MX when
		// no priority country was in the free list; far exits kill
		// throughput). A far country is used only when explicitly
		// picked above. Last-good wins ties inside Europe.
		best := -1
		for _, cc := range autoCountryPriority {
			for i := range a.state.Servers {
				if !strings.EqualFold(a.state.Servers[i].Country, cc) {
					continue
				}
				if a.state.Servers[i].Name == a.state.LastGoodName {
					return &a.state.Servers[i], nil
				}
				if best < 0 || candidateLess(a.state.Servers[i], a.state.Servers[best]) {
					best = i
				}
			}
			if best >= 0 {
				return &a.state.Servers[best], nil
			}
		}
		return nil, errors.New("سرور رایگان اروپایی پروتون الان در دسترس نیست — یک کشور را دستی انتخاب کن یا کمی بعد دوباره بزن")
	}
	for i := range a.state.Servers {
		if a.state.Servers[i].ID == want || a.state.Servers[i].Name == want {
			return &a.state.Servers[i], nil
		}
	}
	return nil, fmt.Errorf("proton server %q not in directory", want)
}

// ---------- speed-based server selection ----------

// adjustedLoad distrusts load=0 with score=0: in the directory that pair
// means "not measured / stale", not "empty and fast" (the user was sent
// to such servers and got a slow tunnel). Treat it as mid-load so real
// measurements win the candidate pool, and let the handshake probe be
// the final judge.
func adjustedLoad(n protonNode) int {
	if n.Load == 0 && n.Score == 0 {
		return 45
	}
	return n.Load
}

func candidateLess(x, y protonNode) bool {
	if adjustedLoad(x) != adjustedLoad(y) {
		return adjustedLoad(x) < adjustedLoad(y)
	}
	xs, ys := x.Score, y.Score
	if xs == 0 {
		xs = 1e9
	}
	if ys == 0 {
		ys = 1e9
	}
	if xs != ys {
		return xs < ys
	}
	return x.Name < y.Name
}

// autoCountryPriority orders likely exit countries by rough distance from
// Iran for the "auto" pool; nearer exits usually mean lower RTT. The
// probe still decides, this only shapes which servers get probed.
// Near-Europe only, roughly by distance from Iran. US/CA/MX/JP are
// deliberately absent: auto must never pick them (explicit country
// selection still can).
var autoCountryPriority = []string{
	"NL", "DE", "CH", "PL", "RO", "FR", "GB", "BE", "AT", "CZ",
	"BG", "HU", "SK", "HR", "SI", "SE", "NO", "DK", "FI", "IE",
	"ES", "IT", "PT", "GR", "LT", "LV", "EE", "IS", "UA",
}

func isAutoCountry(cc string) bool {
	for _, c := range autoCountryPriority {
		if strings.EqualFold(c, cc) {
			return true
		}
	}
	return false
}

// candidatePool returns up to max servers worth probing for want
// ("country:NL", "auto", or a specific server name/id).
func (a *protonAPI) candidatePool(want string, max int) []protonNode {
	country := ""
	if strings.HasPrefix(want, "country:") {
		country = strings.ToUpper(strings.TrimSpace(want[len("country:"):]))
	} else if len(want) == 2 && want == strings.ToUpper(want) {
		country = want
	}
	if country != "" && country != "AUTO" {
		var pool []protonNode
		for _, n := range a.state.Servers {
			if strings.EqualFold(n.Country, country) {
				pool = append(pool, n)
			}
		}
		if len(pool) > 0 {
			sort.Slice(pool, func(i, j int) bool { return candidateLess(pool[i], pool[j]) })
			pool = a.preferLastGood(pool)
			return dedupeEndpoints(pool, max)
		}
		log.Printf("[proton] country=%s absent from cached directory", country)
		return nil
	}
	if want != "" && want != "auto" && country == "" {
		for _, n := range a.state.Servers {
			if n.ID == want || n.Name == want {
				return []protonNode{n}
			}
		}
		return nil
	}
	// Auto: near-Europe ONLY, round-robin one per country first so
	// the probe pool spans countries (not 2x NL + 2x DE + 2x PL),
	// then second servers. Last-good (if European) leads the pool.
	byCountry := map[string][]protonNode{}
	for _, n := range a.state.Servers {
		cc := strings.ToUpper(n.Country)
		if isAutoCountry(cc) {
			byCountry[cc] = append(byCountry[cc], n)
		}
	}
	for _, list := range byCountry {
		sort.Slice(list, func(i, j int) bool { return candidateLess(list[i], list[j]) })
	}
	var pool []protonNode
	for round := 0; round < 2; round++ {
		for _, cc := range autoCountryPriority {
			if list := byCountry[cc]; round < len(list) {
				pool = append(pool, list[round])
			}
		}
	}
	pool = a.preferLastGood(pool)
	return dedupeEndpoints(pool, max)
}

// preferLastGood moves the last verified server to the front of the
// pool (it still gets probed; ranking gives it only a small bonus).
func (a *protonAPI) preferLastGood(pool []protonNode) []protonNode {
	if a.state.LastGoodName == "" ||
		(a.state.LastGoodAt > 0 &&
			time.Since(time.Unix(a.state.LastGoodAt, 0)) > 7*24*time.Hour) {
		return pool
	}
	for i, n := range pool {
		if n.Name == a.state.LastGoodName && i > 0 {
			out := []protonNode{n}
			out = append(out, pool[:i]...)
			out = append(out, pool[i+1:]...)
			return out
		}
	}
	return pool
}

func dedupeEndpoints(pool []protonNode, max int) []protonNode {
	seen := map[string]bool{}
	var out []protonNode
	for _, n := range pool {
		if seen[n.Endpoint] {
			continue
		}
		seen[n.Endpoint] = true
		out = append(out, n)
		if len(out) >= max {
			break
		}
	}
	return out
}

type probeResult struct {
	node protonNode
	rtt  time.Duration
	err  error
}

// pickProbed chooses by measured handshake RTT with a load penalty
// (3ms per load point), so a slightly farther empty server can beat a
// nearer saturated one, but distance dominates.
// probeScoreMs: handshake RTT + 3ms per load point; last-good gets a
// 30ms bonus so a proven server wins near-ties but never a slow path.
func probeScoreMs(r probeResult, lastGood string) int64 {
	score := r.rtt.Milliseconds() + int64(adjustedLoad(r.node))*3
	if lastGood != "" && r.node.Name == lastGood {
		score -= 30
	}
	return score
}

func pickProbed(results []probeResult) *probeResult {
	var best *probeResult
	bestScore := 0.0
	for i := range results {
		if results[i].err != nil {
			continue
		}
		score := float64(probeScoreMs(results[i], ""))
		if best == nil || score < bestScore {
			best, bestScore = &results[i], score
		}
	}
	return best
}

// probeNode measures a real WireGuard handshake RTT to one Proton server
// through the WARP SOCKS5, i.e. the exact path user traffic will take.
func (a *protonAPI) probeNode(node protonNode, upstream string, timeout time.Duration) (time.Duration, error) {
	return a.probeNodeCtx(context.Background(), node, upstream, timeout)
}

// probeNodeCtx is probeNode with cancellation (location-ping cancel /
// deadline): a cancelled probe closes its throwaway device at once
// instead of polling out the full timeout. Poll is 10ms so the
// reported handshake ms is not quantized by up to 25ms.
func (a *protonAPI) probeNodeCtx(ctx context.Context, node protonNode, upstream string, timeout time.Duration) (time.Duration, error) {
	if err := ctx.Err(); err != nil {
		return 0, err
	}
	pubRaw, err := base64.StdEncoding.DecodeString(node.PublicKey)
	if err != nil {
		return 0, err
	}
	tunDev, tnet, err := createTunStack(netip.MustParseAddr("10.2.0.2"),
		[]netip.Addr{netip.MustParseAddr("10.2.0.1")}, chainMTU)
	if err != nil {
		return 0, err
	}
	bind := &socksBind{upstream: upstream}
	dev := device.NewDevice(tunDev, bind, device.NewLogger(device.LogLevelError, "[proton-probe] "))
	// dev.Close() closes the TUN device and the bind (ctrl+UDP
	// association) with it; the explicit tunDev.Close() is
	// idempotent belt-and-braces so a probe stack can never leak
	// even if device teardown changes. 12 parallel probes each
	// hold one association only for the probe's life.
	defer tunDev.Close()
	defer dev.Close()
	uapi := fmt.Sprintf("private_key=%s\npublic_key=%s\nendpoint=%s\nallowed_ip=0.0.0.0/0\npersistent_keepalive_interval=5\n",
		a.wireguardPrivateHex(), hex.EncodeToString(pubRaw), node.Endpoint)
	if err := dev.IpcSet(uapi); err != nil {
		return 0, err
	}
	start := time.Now()
	if err := dev.Up(); err != nil {
		return 0, err
	}
	// A packet toward the tunnel forces handshake initiation now instead
	// of waiting for the keepalive timer.
	if udp, err := tnet.DialUDPAddrPort(netip.AddrPort{},
		netip.AddrPortFrom(netip.MustParseAddr("10.2.0.1"), 53)); err == nil {
		udp.Write([]byte{0})
		udp.Close()
	}
	deadline := start.Add(timeout)
	for time.Now().Before(deadline) {
		if err := ctx.Err(); err != nil {
			return 0, err
		}
		if info, err := dev.IpcGet(); err == nil {
			for _, line := range strings.Split(info, "\n") {
				if strings.HasPrefix(line, "last_handshake_time_sec=") &&
					line != "last_handshake_time_sec=0" {
					return time.Since(start), nil
				}
			}
		}
		select {
		case <-ctx.Done():
			return 0, ctx.Err()
		case <-time.After(10 * time.Millisecond):
		}
	}
	return 0, errors.New("handshake timeout")
}

// rankedCandidates probes the candidate pool in parallel and returns
// servers ranked by real handshake RTT (load penalty applied), best
// first. The connect loop tries them in order: if one authorizes but
// carries no traffic (v1.21 CH-FREE#3: chain-authorized, then socks
// reply=4), the next candidate is tried instead of tearing down.
// Direct mode (upstream=="direct") with every probe timed out fails
// fast: direct UDP is blocked on Hojjat's network, and falling back
// to a least-loaded server only burned minutes of verify retries.
func (a *protonAPI) rankedCandidates(want, upstream string) ([]protonNode, error) {
	pool := a.candidatePool(want, 12) // explicit: 12 same-country; auto: nearby-country race
	if len(pool) == 0 {
		node, err := a.selectNode(want)
		if err != nil {
			return nil, err
		}
		return []protonNode{*node}, nil
	}
	if len(pool) == 1 {
		return pool, nil
	}
	log.Printf("[proton] probing %d candidate servers for fastest handshake", len(pool))
	probeTimeout := 6 * time.Second
	if upstream == "direct" {
		probeTimeout = 4 * time.Second
	}
	// Early-exit probe race: waiting for all 12 probes burned the
	// full 6s timeout whenever some candidates were dead, even
	// with a fast winner in hand. Collect until 4 successes, or
	// 1.2s grace after the first success, or all done; cancel
	// the rest. Failover list keeps the collected winners.
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	resCh := make(chan probeResult, len(pool))
	for _, node := range pool {
		go func(node protonNode) {
			rtt, err := a.probeNodeCtx(ctx, node, upstream, probeTimeout)
			resCh <- probeResult{node: node, rtt: rtt, err: err}
		}(node)
	}
	var results []probeResult
	successes := 0
	var grace <-chan time.Time
	for len(results) < len(pool) {
		select {
		case r := <-resCh:
			results = append(results, r)
			if r.err == nil {
				successes++
				if successes == 1 {
					grace = time.After(1200 * time.Millisecond)
				}
				if successes >= 4 {
					goto collected
				}
			}
		case <-grace:
			goto collected
		}
	}
collected:
	cancel()
	var ok []probeResult
	for _, r := range results {
		if r.err != nil {
			log.Printf("[proton] probe %s country=%s load=%d%% failed: %v",
				r.node.Name, r.node.Country, r.node.Load, r.err)
		} else {
			log.Printf("[proton] probe %s country=%s load=%d%% rtt=%dms",
				r.node.Name, r.node.Country, r.node.Load, r.rtt.Milliseconds())
			ok = append(ok, r)
		}
	}
	if len(ok) == 0 {
		if upstream == "direct" {
			return nil, errors.New("پروتون مستقیم روی این شبکه جواب نداد (UDP مستقیم بسته است) — مسیر «بعد از WARP» را انتخاب کن")
		}
		log.Printf("[proton] all probes failed, falling back to least-loaded")
		node, err := a.selectNode(want)
		if err != nil {
			return nil, err
		}
		return []protonNode{*node}, nil
	}
	sort.Slice(ok, func(i, j int) bool {
		return probeScoreMs(ok[i], a.state.LastGoodName) <
			probeScoreMs(ok[j], a.state.LastGoodName)
	})
	ranked := make([]protonNode, 0, len(ok))
	for _, r := range ok {
		ranked = append(ranked, r.node)
	}
	log.Printf("[proton] fastest server %s country=%s city=%s load=%d%% handshake-rtt=%dms (candidates=%d)",
		ok[0].node.Name, ok[0].node.Country, ok[0].node.City, ok[0].node.Load,
		ok[0].rtt.Milliseconds(), len(ranked))
	if ok[0].rtt > 400*time.Millisecond {
		log.Printf("[proton] all %d probed candidates above 400ms threshold (best=%dms); ranked failover list kept, no fake speed claim",
			len(ok), ok[0].rtt.Milliseconds())
	}
	return ranked, nil
}

// ---------- keys & certificate ----------

func (a *protonAPI) edKey() ed25519.PrivateKey {
	if a.state == nil {
		return nil
	}
	seed, err := base64.StdEncoding.DecodeString(a.state.EdSeedB64)
	if err != nil || len(seed) != ed25519.SeedSize {
		return nil
	}
	return ed25519.NewKeyFromSeed(seed)
}

func (a *protonAPI) wireguardPrivateHex() string {
	seed, err := base64.StdEncoding.DecodeString(a.state.EdSeedB64)
	if err != nil || len(seed) != ed25519.SeedSize {
		return ""
	}
	digest := sha512.Sum512(seed)
	priv := digest[:32]
	priv[0] &= 248
	priv[31] &= 127
	priv[31] |= 64
	return hex.EncodeToString(priv)
}

func (a *protonAPI) ensureCertificate() error {
	now := time.Now().Unix()
	if a.state.CertPEM != "" && a.state.CertExpiry > now+300 &&
		(a.state.CertRefresh == 0 || a.state.CertRefresh > now) &&
		a.certMatchesSeed() {
		return nil
	}
	log.Printf("[proton] stage=certificate")
	key := a.edKey()
	if key == nil {
		return errors.New("proton identity seed invalid")
	}
	pub := key.Public().(ed25519.PublicKey)
	der, err := x509.MarshalPKIXPublicKey(pub)
	if err != nil {
		return err
	}
	spkiPEM := string(pem.EncodeToMemory(&pem.Block{Type: "PUBLIC KEY", Bytes: der}))
	resp, err := a.request("POST", "/vpn/v1/certificate", map[string]interface{}{
		"ClientPublicKey":     spkiPEM,
		"ClientPublicKeyMode": "EC",
		"DeviceName":          "HOJJAT VPN",
		"Mode":                "session",
		"Features":            []string{},
	}, "certificate")
	if err != nil {
		return err
	}
	certPEM, _ := resp["Certificate"].(string)
	expiry := int64(num(resp["ExpirationTime"]))
	refresh := int64(num(resp["RefreshTime"]))
	if certPEM == "" || expiry <= now {
		return errors.New("proton certificate response invalid")
	}
	a.state.CertPEM, a.state.CertExpiry, a.state.CertRefresh = certPEM, expiry, refresh
	return a.saveState()
}

func (a *protonAPI) certMatchesSeed() bool {
	block, _ := pem.Decode([]byte(a.state.CertPEM))
	if block == nil {
		return false
	}
	cert, err := x509.ParseCertificate(block.Bytes)
	if err != nil || time.Now().After(cert.NotAfter) {
		return false
	}
	key := a.edKey()
	if key == nil {
		return false
	}
	pub, ok := cert.PublicKey.(ed25519.PublicKey)
	return ok && pub.Equal(key.Public())
}

// ---------- local agent ----------

func agentFrame(w io.Writer, v interface{}) error {
	data, _ := json.Marshal(v)
	var head [4]byte
	binary.BigEndian.PutUint32(head[:], uint32(len(data)))
	if _, err := w.Write(head[:]); err != nil {
		return err
	}
	_, err := w.Write(data)
	return err
}

func readAgentFrame(r io.Reader) (map[string]interface{}, error) {
	var head [4]byte
	if _, err := io.ReadFull(r, head[:]); err != nil {
		return nil, err
	}
	length := binary.BigEndian.Uint32(head[:])
	if length == 0 || length > 32768 {
		return nil, errors.New("agent frame size invalid")
	}
	body := make([]byte, length)
	if _, err := io.ReadFull(r, body); err != nil {
		return nil, err
	}
	var out map[string]interface{}
	if json.Unmarshal(body, &out) != nil {
		return nil, errors.New("agent frame not json")
	}
	return out, nil
}

// runLocalAgent authorizes the tunnel with Proton's in-tunnel agent and
// keeps polling. It reports the first connected state on ready (once).
func (a *protonAPI) runLocalAgent(tnet *tunStack, node *protonNode, ready chan<- error) {
	sent := false
	report := func(err error) {
		if !sent {
			sent = true
			ready <- err
		}
	}
	deadline := time.Now().Add(25 * time.Second)
	var lastErr error
	for time.Now().Before(deadline) {
		lastErr = a.agentSession(tnet, node, report)
		if sent {
			// Was connected, then dropped: keep trying to re-authorize.
			log.Printf("[proton] agent disconnected (%v), reconnecting", lastErr)
			time.Sleep(3 * time.Second)
			deadline = time.Now().Add(50 * time.Second)
			continue
		}
		log.Printf("[proton] agent attempt failed: %v", lastErr)
		time.Sleep(2 * time.Second)
	}
	report(fmt.Errorf("proton local-agent authorization failed: %v", lastErr))
}

func (a *protonAPI) agentSession(tnet *tunStack, node *protonNode, report func(error)) error {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	raw, err := tnet.DialContextTCPAddrPort(ctx,
		netip.AddrPortFrom(netip.MustParseAddr("10.2.0.1"), 65432))
	if err != nil {
		return err
	}
	defer raw.Close()
	roots := x509.NewCertPool()
	if !roots.AppendCertsFromPEM(protonVPNCA) {
		return errors.New("proton CA pool invalid")
	}
	key := a.edKey()
	if key == nil {
		return errors.New("proton identity seed invalid")
	}
	der, err := x509.MarshalPKCS8PrivateKey(key)
	if err != nil {
		return err
	}
	cert, err := tls.X509KeyPair([]byte(a.state.CertPEM), pem.EncodeToMemory(
		&pem.Block{Type: "PRIVATE KEY", Bytes: der}))
	if err != nil {
		return err
	}
	tlsConn := tls.Client(raw, &tls.Config{
		RootCAs:      roots,
		ServerName:   node.Domain,
		Certificates: []tls.Certificate{cert},
		MinVersion:   tls.VersionTLS12,
	})
	tlsConn.SetDeadline(time.Now().Add(20 * time.Second))
	if err := tlsConn.HandshakeContext(ctx); err != nil {
		return fmt.Errorf("agent tls: %w", err)
	}
	log.Printf("[proton] agent tls ok server=%s", node.Name)
	if err := agentFrame(tlsConn, map[string]interface{}{
		"status-get": map[string]interface{}{"features-statistics": false},
	}); err != nil {
		return err
	}
	// v1.30 stability: the old loop spawned a sleeping goroutine per
	// received frame that wrote status-get 20s later, unsynchronized
	// with other writes, and a 35s read deadline. The agent only
	// answers requests (no push), so silence cycles killed the
	// session every ~35-60s (i/o timeout) and it reconnected in
	// loops. Now: one ticker goroutine polls every 10s through a
	// mutex-guarded writer, read deadline 60s, state logged only on
	// change (no agent-connected spam).
	var writeMu sync.Mutex
	write := func(v interface{}) error {
		writeMu.Lock()
		defer writeMu.Unlock()
		tlsConn.SetWriteDeadline(time.Now().Add(10 * time.Second))
		return agentFrame(tlsConn, v)
	}
	done := make(chan struct{})
	defer close(done)
	go func() {
		tick := time.NewTicker(10 * time.Second)
		defer tick.Stop()
		for {
			select {
			case <-done:
				return
			case <-tick.C:
				if err := write(map[string]interface{}{
					"status-get": map[string]interface{}{"features-statistics": false},
				}); err != nil {
					return
				}
			}
		}
	}()
	featuresSent := false
	lastState := ""
	for {
		tlsConn.SetReadDeadline(time.Now().Add(60 * time.Second))
		msg, err := readAgentFrame(tlsConn)
		if err != nil {
			return err
		}
		status, _ := msg["status"].(map[string]interface{})
		state, _ := status["state"].(string)
		if state != "" && state != lastState {
			lastState = state
			if state == "connected" {
				log.Printf("[proton] agent-connected server=%s country=%s", node.Name, node.Country)
			} else {
				log.Printf("[proton] agent state=%s", state)
			}
		}
		if state != "" && (strings.Contains(state, "error") ||
			state == "disconnected" && featuresSent) {
			return fmt.Errorf("proton agent terminal state=%s", state)
		}
		if !featuresSent {
			features := map[string]interface{}{
				"netshield-level": 0, "randomized-nat": false, "split-tcp": true,
			}
			if node.Label != "" {
				features["bouncing"] = node.Label
			}
			if err := write(map[string]interface{}{
				"features-set": features,
			}); err != nil {
				return err
			}
			featuresSent = true
			if err := write(map[string]interface{}{
				"status-get": map[string]interface{}{"features-statistics": false},
			}); err != nil {
				return err
			}
		}
		if state == "connected" && featuresSent {
			report(nil)
		}
	}
}

// ---------- guest connect ----------

// runGuestConnect serves both guest and account sessions (same
// directory/certificate/agent path); account=true refuses to fall
// back to credentialless creation when the account session is gone.
func runGuestConnect(upstream, listen, stateDir, server string, dev deviceContext, account bool) error {
	api := newProtonAPI(upstream, stateDir, dev)
	had := api.loadState()
	api.ensureIdentity()
	if account && (!had || api.state.RefreshToken == "") {
		return errors.New("proton account session missing — sign in again in VPN Accounts")
	}
	if !account && (!had || api.state.UserID == "") {
		log.Printf("[proton] stage=guest_setup")
		if err := api.guestSetup(); err != nil {
			return err
		}
	} else if time.Since(time.Unix(api.state.ServersAt, 0)) > 6*time.Hour ||
		len(api.state.Servers) == 0 {
		log.Printf("[proton] stage=refresh_directory")
		if err := api.guestSetup(); err != nil {
			if len(api.state.Servers) == 0 {
				return err
			}
			log.Printf("[proton] directory refresh failed (%v), using cached servers", err)
		}
	}
	if strings.HasPrefix(server, "country:") {
		cc := strings.ToUpper(strings.TrimSpace(server[len("country:"):]))
		found := false
		for _, n := range api.state.Servers {
			if strings.EqualFold(n.Country, cc) {
				found = true
				break
			}
		}
		if !found && cc != "AUTO" {
			log.Printf("[proton] explicit country %s absent, refreshing directory once", cc)
			_ = api.refreshServers()
		}
	}
	candidates, err := api.rankedCandidates(server, upstream)
	if err != nil {
		// Directory may be stale; refresh once and retry.
		if rerr := api.refreshServers(); rerr == nil {
			candidates, err = api.rankedCandidates(server, upstream)
		}
		if err != nil {
			return err
		}
	}
	if err := api.ensureCertificate(); err != nil {
		return err
	}
	if len(candidates) > 6 {
		candidates = candidates[:6]
	}
	var lastErr error
	for i := range candidates {
		node := &candidates[i]
		log.Printf("[proton] connecting server=%s country=%s city=%s load=%d endpoint=%s attempt=%d/%d",
			node.Name, node.Country, node.City, node.Load, node.Endpoint, i+1, len(candidates))
		pubRaw, _ := base64.StdEncoding.DecodeString(node.PublicKey)
		cfg := &wgConfig{
			PrivateKeyHex: api.wireguardPrivateHex(),
			PublicKeyHex:  hex.EncodeToString(pubRaw),
			Address:       netip.MustParseAddr("10.2.0.2"),
			DNS:           protonDNS(),
			Endpoint:      node.Endpoint,
		}
		err := serveChain(cfg, upstream, listen, func(tnet *tunStack) error {
			ready := make(chan error, 1)
			go api.runLocalAgent(tnet, node, ready)
			return <-ready
		}, func() {
			api.state.LastGoodName = node.Name
			api.state.LastGoodCountry = node.Country
			api.state.LastGoodAt = time.Now().Unix()
			if err := api.saveState(); err != nil {
				log.Printf("[proton] remember last-good failed: %v", err)
			} else {
				log.Printf("[proton] remembered last-good server=%s country=%s", node.Name, node.Country)
			}
		})
		if err == nil {
			return nil // unreachable: serveChain blocks on success
		}
		lastErr = err
		if api.state.LastGoodName == node.Name {
			// EOF/no-steady-data on the cached winner invalidates
			// it immediately; recovery must not prefer it again.
			api.state.LastGoodName = ""
			api.state.LastGoodCountry = ""
			api.state.LastGoodAt = 0
			_ = api.saveState()
			log.Printf("[proton] cached last-good %s invalidated after failure", node.Name)
		}
		log.Printf("[proton] server %s failed (%v), failover to next candidate", node.Name, err)
	}
	return fmt.Errorf("پروتون وصل نشد — همه سرورهای کاندیدا ناموفق بودند: %v", lastErr)
}

// serveChain brings up WG + SOCKS5; authorize (may be nil) runs after the
// tunnel is up and must succeed before we claim readiness in the log. The
// SOCKS5 listener starts immediately so the app's traffic check can retry.
// chainMTU is the inner (Proton) tunnel MTU. The packet then gains
// WireGuard overhead (32) + IP/UDP (28) inside the WARP tunnel, whose own
// MTU is ~1280; at the old 1240 the nested packet exceeded that and
// fragmented or black-holed, which reads as "speed drops on Proton".
// 1120 leaves headroom for both layers and sets TCP MSS to 1080.
const chainMTU = 1120

// protonDNS is the in-tunnel resolver list for the Proton chain:
// Proton's own 10.2.0.1 first, then public resolvers reached
// through the same tunnel. With only 10.2.0.1, its stalls (the
// 2026-12-29 log: repeated ~3.1s lookup timeouts while IP-literal
// dials and the agent showed the data plane itself was the
// problem) killed every hostname connect. LookupHostTimeout races
// all routes (UDP+TCP) and caches the winner, exactly like the
// Windscribe path already did. Nothing leaks direct: every query
// rides the Proton tunnel.
func protonDNS() []netip.Addr {
	return []netip.Addr{
		netip.MustParseAddr("10.2.0.1"),
		netip.MustParseAddr("1.1.1.1"),
		netip.MustParseAddr("8.8.8.8"),
	}
}

// withDNSFallbacks appends the public in-tunnel fallbacks to a
// configured resolver list, deduplicated, order kept.
func withDNSFallbacks(dns []netip.Addr) []netip.Addr {
	out := append([]netip.Addr(nil), dns...)
	for _, fb := range protonDNS()[1:] {
		found := false
		for _, d := range out {
			if d == fb {
				found = true
			}
		}
		if !found {
			out = append(out, fb)
		}
	}
	return out
}

func serveChain(cfg *wgConfig, upstream, listen string, authorize func(*tunStack) error, onVerified ...func()) error {
	return serveChainVerifyTimeout(cfg, upstream, listen, authorize, 25*time.Second, onVerified...)
}

// serveChainVerifyTimeout bounds the traffic self-check. The cached
// Windscribe fast path uses a short bound so a dead cached server
// falls through to probing in seconds, not after the full window.
func serveChainVerifyTimeout(cfg *wgConfig, upstream, listen string, authorize func(*tunStack) error, verifyTimeout time.Duration, onVerified ...func()) error {
	tunDev, tnet, err := createTunStack(cfg.Address, cfg.DNS, cfg.mtu())
	if err != nil {
		return err
	}
	bind := &socksBind{upstream: upstream}
	dev := device.NewDevice(tunDev, bind, device.NewLogger(device.LogLevelError, "["+cfg.label()+"-wg] "))
	uapi := cfg.uapi(true)
	if err := dev.IpcSet(uapi); err != nil {
		dev.Close() // M-32: no leaked device/stack on early error
		tunDev.Close()
		return err
	}
	if err := dev.Up(); err != nil {
		dev.Close()
		tunDev.Close()
		return err
	}
	ln, err := listenLoopback(listen)
	if err != nil {
		dev.Close()
		tunDev.Close()
		return err
	}
	presetTitle := "none"
	if cfg.Amnezia != nil {
		presetTitle = cfg.Amnezia.Title
	}
	log.Printf("[%s] socks5 server listening on %s tunnel_mtu=%d mss=%d preset=%s endpoint=%s keepalive=%ds",
		cfg.label(), listen, cfg.mtu(), cfg.mtu()-40, presetTitle, cfg.Endpoint, cfg.keepalive())
	srv := &socksServer{tnet: tnet, dns: cfg.DNS}
	gate := make(chan struct{})
	var gateOnce sync.Once
	openGate := func() { gateOnce.Do(func() { close(gate) }) }
	// M-32: accepted handlers tracked so teardown closes them.
	var hmu sync.Mutex
	handlers := map[net.Conn]bool{}
	closeHandlers := func() {
		hmu.Lock()
		for c := range handlers {
			c.Close()
		}
		hmu.Unlock()
	}
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			hmu.Lock()
			handlers[c] = true
			hmu.Unlock()
			go func() {
				// Data plane only after authorize+verify (P1-M10):
				// hold SOCKS handlers at the gate instead of
				// serving unauthenticated traffic.
				select {
				case <-gate:
				case <-time.After(90 * time.Second):
					c.Close()
				}
				srv.handle(c)
				hmu.Lock()
				delete(handlers, c)
				hmu.Unlock()
			}()
		}
	}()
	if authorize != nil {
		if err := authorize(tnet); err != nil {
			ln.Close()
			closeHandlers()
			dev.Close()
			tunDev.Close()
			return err
		}
	}
	// Self-verify real traffic through the tunnel before claiming
	// readiness. Agent authorization alone is not proof: v1.21
	// CH-FREE#3 authorized, then every app traffic check got socks
	// reply=4. If this server carries nothing, return an error so
	// the caller falls through to the next candidate server.
	if err := verifyChainTrafficTimeout(tnet, verifyTimeout); err != nil {
		ln.Close()
		closeHandlers()
		dev.Close()
		tunDev.Close()
		return err
	}
	openGate()
	log.Printf("[%s] chain-authorized", cfg.label())
	// Delay the speed meter: four bulk download flows starting the
	// instant the gate opens saturate the high-RTT nested tunnel
	// and starve the user's first real connections (2026-12-26
	// Proton-Canada log: speed "no steady data" while google /
	// instagram dials timed out for ~30s). User traffic first;
	// the meter still runs, just after the data plane settles.
	go func() {
		select {
		case <-time.After(25 * time.Second):
		case <-tnet.done:
			return
		}
		measureChainSpeed(tnet, cfg.label())
	}()
	for _, cb := range onVerified {
		if cb != nil {
			cb()
		}
	}
	select {}
}

// verifyChainTraffic fetches Cloudflare trace through the chain
// netstack, retrying patiently (~25s) because the nested tunnel can
// need a few seconds after authorization before data flows.
//
// A successful trace is proof the tunnel carries traffic and is
// enough to serve: in v1.36 the trace succeeded and the app
// verified the exit, but in-tunnel DNS kept failing, so this
// check burned its whole window and then tore the verified
// connection down (double-close panic included) — the user felt
// disconnect/reconnect every ~30s. DNS failure now only logs and
// retries gently in the background; it never kills a tunnel that
// demonstrably carries traffic. Only a tunnel where no trace ever
// succeeds is rejected, so candidate fallthrough still works.
func verifyChainTraffic(tnet *tunStack) error {
	return verifyChainTrafficTimeout(tnet, 25*time.Second)
}

func verifyChainTrafficTimeout(tnet *tunStack, window time.Duration) error {
	deadline := time.Now().Add(window)
	var lastErr error
	// Short windows (Windscribe candidates) cap each attempt
	// tighter so a dead host fails in seconds and the next
	// candidate starts, instead of three ~8s attempts burning
	// ~25s per dead server (v1.48 log, twice on the same host).
	attemptCap := 8 * time.Second
	if window <= 10*time.Second {
		attemptCap = 3500 * time.Millisecond
	}
	for attempt := 1; time.Now().Before(deadline); attempt++ {
		remaining := time.Until(deadline)
		if remaining > attemptCap {
			remaining = attemptCap
		}
		err := fetchTraceViaTimeout(tnet, remaining)
		if err == nil {
			log.Printf("[proton] chain traffic self-check ok attempt=%d", attempt)
			// DNS proof runs in the background: a trace success
			// already proves the data plane, and waiting on DNS
			// here added seconds to every Windscribe connect.
			go retryTunnelDNS(tnet)
			return nil
		}
		lastErr = err
		log.Printf("[proton] chain traffic self-check attempt=%d failed: %v", attempt, err)
		backoff := time.Duration(attempt) * time.Second
		if backoff > 2*time.Second {
			backoff = 2 * time.Second
		}
		if rem := time.Until(deadline); backoff > rem {
			backoff = rem
		}
		if backoff > 0 {
			time.Sleep(backoff)
		}
	}
	return fmt.Errorf("chain traffic self-check failed: %v", lastErr)
}

// retryTunnelDNS keeps probing in-tunnel DNS after a verified
// connect whose DNS lagged, so the log shows when it recovers and
// the working server/transport gets cached for real lookups.
func retryTunnelDNS(tnet *tunStack) {
	for i := 0; i < 6; i++ {
		if i > 0 {
			time.Sleep(10 * time.Second)
		}
		select {
		case <-tnet.done:
			return
		default:
		}
		if addrs, err := tnet.LookupHost("www.cloudflare.com"); err == nil {
			// addrs are the resolved A records, NOT DNS servers;
			// the server/transport that answered is logged by
			// lookupHostRace as "[dns] tunnel DNS via ...".
			log.Printf("[proton] tunnel DNS recovered (www.cloudflare.com -> %v)", addrs)
			return
		}
	}
	log.Printf("[proton] tunnel DNS still not answering; domain lookups will keep trying UDP then TCP")
}

func fetchTraceVia(tnet *tunStack) error {
	return fetchTraceViaTimeout(tnet, 8*time.Second)
}

func fetchTraceViaTimeout(tnet *tunStack, timeout time.Duration) error {
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	raw, err := tnet.DialContextTCPAddrPort(ctx,
		netip.AddrPortFrom(netip.MustParseAddr("1.1.1.1"), 443))
	if err != nil {
		return err
	}
	defer raw.Close()
	tlsConn := tls.Client(raw, &tls.Config{ServerName: "one.one.one.one", MinVersion: tls.VersionTLS12, RootCAs: mozRootPool()})
	tlsConn.SetDeadline(time.Now().Add(timeout))
	if err := tlsConn.HandshakeContext(ctx); err != nil {
		return err
	}
	if _, err := io.WriteString(tlsConn,
		"GET /cdn-cgi/trace HTTP/1.1\r\nHost: one.one.one.one\r\nConnection: close\r\n\r\n"); err != nil {
		return err
	}
	body, err := io.ReadAll(io.LimitReader(tlsConn, 8192))
	if err != nil && !strings.Contains(string(body), "ip=") {
		return err
	}
	if !strings.Contains(string(body), "ip=") {
		return fmt.Errorf("trace response without ip= (%d bytes)", len(body))
	}
	return nil
}
