// protonchain: a WireGuard client (for a Proton VPN config) whose UDP
// transport runs through an upstream SOCKS5 proxy (the Aether/WARP core),
// exposing its own SOCKS5 server for the TUN bridge.
//
//	hev TUN bridge -> SOCKS5 :1820 (this) -> Proton WG -> UDP via
//	SOCKS5 :1819 (Aether) -> WARP -> Proton server -> Internet
package main

import (
	"bufio"
	"context"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"reflect"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/conn"
)

func main() {
	log.SetFlags(log.Ltime) // timestamps: stability events must be datable in the log
	args := os.Args[1:]
	mode := "connect"
	if len(args) > 0 && (args[0] == "guest-setup" || args[0] == "proton-login" || args[0] == "servers" || args[0] == "connect" || args[0] == "windscribe-connect" || args[0] == "ws-login-begin" || args[0] == "ws-login-finish" || args[0] == "ws-account" || args[0] == "ws-proxy-connect" || args[0] == "ws-connect" || args[0] == "ws-ikev2-profile" || args[0] == "ws-ikev2-credential-proof" || args[0] == "ws-wg-keygen" || args[0] == "ws-amnezia-scan" || args[0] == "mozilla-connect" || args[0] == "route" || args[0] == "location-ping") {
		mode = args[0]
		args = args[1:]
	}
	fs := flag.NewFlagSet(mode, flag.ExitOnError)
	configPath := fs.String("config", "", "Proton WireGuard config file (manual fallback)")
	guest := fs.Bool("guest", false, "one-click Proton guest account")
	account := fs.Bool("account", false, "signed-in Proton account session (no guest fallback)")
	server := fs.String("server", "auto", "proton server id/name or auto")
	upstream := fs.String("upstream", "127.0.0.1:1819", "upstream SOCKS5 (Aether/WARP)")
	listen := fs.String("listen", "127.0.0.1:1820", "SOCKS5 listen address")
	stateDir := fs.String("state-dir", "", "private state directory")
	deviceJSON := fs.String("device-json", "", "device context JSON from the app")
	configDir := fs.String("config-dir", "", "directory of imported Windscribe configs (CC-*.conf)")
	country := fs.String("country", "auto", "Windscribe country code or auto")
	exitAddr := fs.String("exit", "", "route: exit SOCKS5 address (loopback)")
	routeMode := fs.String("mode", "bypass", "route: bypass|only")
	routeIran := fs.Int("iran", 0, "route: 1 enables the Iran preset")
	routeLAN := fs.Int("lan", 1, "route: 1 lets LAN/private destinations go direct")
	sitesFile := fs.String("sites-file", "", "route: user sites file (domains/IP/CIDR, one per line)")
	fs.Parse(args)

	dev := defaultDevice()
	if *deviceJSON != "" {
		var parsed deviceContext
		if json.Unmarshal([]byte(*deviceJSON), &parsed) == nil && parsed.Model != "" {
			dev = parsed
		}
	}
	if *stateDir == "" {
		home, _ := os.UserHomeDir()
		*stateDir = filepath.Join(home, ".protonchain")
	}

	switch mode {
	case "guest-setup":
		api := newProtonAPI(*upstream, *stateDir, dev)
		api.loadState()
		if err := api.guestSetup(); err != nil {
			log.Fatalf("[proton] guest-setup failed: %v", err)
		}
		log.Printf("[proton] guest-ready servers=%d", len(api.state.Servers))
		return
	case "proton-login":
		// Credentials on stdin only, never argv/log.
		if err := runProtonLogin(*upstream, *stateDir, dev); err != nil {
			log.Fatalf("[proton] proton-login failed: %v", err)
		}
		return
	case "servers":
		api := newProtonAPI(*upstream, *stateDir, dev)
		if !api.loadState() || len(api.state.Servers) == 0 {
			log.Fatalf("[proton] no proton session yet")
		}
		for _, n := range api.state.Servers {
			data, _ := json.Marshal(map[string]interface{}{
				"id": n.ID, "name": n.Name, "country": n.Country,
				"city": n.City, "load": n.Load, "score": n.Score,
			})
			fmt.Printf("[proton-server] %s\n", data)
		}
		return
	}

	// Windscribe account modes read credentials/session as JSON on stdin
	// so they never appear in argv or logs.
	switch mode {
	case "ws-login-begin":
		if err := runWSLoginBegin(*upstream); err != nil {
			log.Fatalf("[windscribe] %v", err)
		}
		return
	case "ws-login-finish":
		if err := runWSLoginFinish(*upstream); err != nil {
			log.Fatalf("[windscribe] %v", err)
		}
		return
	case "ws-account":
		if err := runWSAccount(*upstream); err != nil {
			log.Fatalf("[windscribe] %v", err)
		}
		return
	case "ws-proxy-connect":
		if err := runWSProxyConnect(*upstream, *listen); err != nil {
			log.Fatalf("[windscribe] %v", err)
		}
		return
	case "ws-connect":
		if err := runWSConnect(*upstream, *listen); err != nil {
			log.Fatalf("[windscribe] %v", err)
		}
		return
	case "ws-ikev2-profile":
		if err := runWSIkev2Profile(*upstream); err != nil {
			log.Fatalf("[windscribe] %v", err)
		}
		return
	case "ws-ikev2-credential-proof":
		if err := runWSIkev2CredentialProof(*upstream); err != nil {
			log.Fatalf("[windscribe] %v", err)
		}
		return
	case "ws-amnezia-scan":
		if err := runWSAmneziaScan(*upstream); err != nil {
			log.Fatalf("[windscribe] %v", err)
		}
		return
	case "mozilla-connect":
		if err := runMozillaConnect(*listen); err != nil {
			log.Fatalf("[mozilla] %v", err)
		}
		return
	case "location-ping":
		if err := runLocationPing(*upstream, *stateDir, dev); err != nil {
			log.Fatalf("[location-ping] %v", err)
		}
		return
	case "route":
		if err := runRoute(*listen, *exitAddr, *routeMode, *routeIran, *routeLAN, *sitesFile); err != nil {
			log.Fatalf("[route] %v", err)
		}
		return
	case "ws-wg-keygen":
		if err := runWSWGKeygen(); err != nil {
			log.Fatalf("[windscribe] %v", err)
		}
		return
	}

	if mode == "windscribe-connect" {
		if *configDir == "" {
			log.Fatal("[windscribe] --config-dir required")
		}
		if err := runWindscribeConnect(*upstream, *listen, *configDir, *country); err != nil {
			log.Fatalf("[windscribe] %v", err)
		}
		return
	}

	// connect mode
	if *guest {
		if err := runGuestConnect(*upstream, *listen, *stateDir, *server, dev, *account); err != nil {
			log.Fatalf("[proton] %v", err)
		}
		return
	}
	if *configPath == "" {
		log.Fatal("[proton] --config or --guest required")
	}
	cfg, err := parseConfig(*configPath)
	if err != nil {
		log.Fatalf("[proton] config: %v", err)
	}
	log.Printf("[proton] endpoint=%s address=%s dns=%v", cfg.Endpoint, cfg.Address, cfg.DNS)
	if err := serveChain(cfg, *upstream, *listen, nil); err != nil {
		log.Fatalf("[proton] %v", err)
	}
}

// ---------- config ----------

type wgConfig struct {
	PrivateKeyHex   string
	PublicKeyHex    string
	PresharedKeyHex string
	Address         netip.Addr
	DNS             []netip.Addr
	Endpoint        string
	MTU             int            // 0 = chainMTU (nested Proton default)
	Keepalive       int            // 0 = 5
	Label           string         // log tag: "proton" (default) or "windscribe"
	Amnezia         *amneziaPreset // nil = plain WireGuard
}

// uapi renders the device+peer UAPI config. AmneziaWG keys sit in
// the device section, before the peer keys, like the official app.
func (c *wgConfig) uapi(allowedIPv6 bool) string {
	uapi := "private_key=" + c.PrivateKeyHex + "\n"
	if c.Amnezia != nil {
		uapi += c.Amnezia.uapiLines()
	}
	uapi += fmt.Sprintf("public_key=%s\nendpoint=%s\nallowed_ip=0.0.0.0/0\n",
		c.PublicKeyHex, c.Endpoint)
	if allowedIPv6 {
		uapi += "allowed_ip=::/0\n"
	}
	uapi += fmt.Sprintf("persistent_keepalive_interval=%d\n", c.keepalive())
	if c.PresharedKeyHex != "" {
		uapi += "preshared_key=" + c.PresharedKeyHex + "\n"
	}
	return uapi
}

func (c *wgConfig) mtu() int {
	if c.MTU > 0 {
		return c.MTU
	}
	return chainMTU
}

func (c *wgConfig) keepalive() int {
	if c.Keepalive > 0 {
		return c.Keepalive
	}
	return 5
}

func (c *wgConfig) label() string {
	if c.Label != "" {
		return c.Label
	}
	return "proton"
}

func parseConfig(path string) (*wgConfig, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	kv := map[string]string{}
	sc := bufio.NewScanner(f)
	sc.Buffer(make([]byte, 1024*1024), 1024*1024)
	sections := map[string]int{}
	for sc.Scan() {
		line := strings.TrimSpace(sc.Text())
		if line == "" || strings.HasPrefix(line, "#") || strings.HasPrefix(line, ";") {
			continue
		}
		if strings.HasPrefix(line, "[") {
			name := strings.ToLower(strings.TrimSpace(strings.Trim(line, "[]")))
			sections[name]++
			if sections[name] > 1 {
				return nil, fmt.Errorf("duplicate config section %q", name)
			}
			continue
		}
		k, v, ok := strings.Cut(line, "=")
		if !ok {
			return nil, fmt.Errorf("bad config line %q", sanitizeLogField(line, 80))
		}
		v = strings.TrimSpace(v)
		if i := strings.Index(v, " #"); i >= 0 {
			v = strings.TrimSpace(v[:i])
		}
		if i := strings.Index(v, " ;"); i >= 0 {
			v = strings.TrimSpace(v[:i])
		}
		key := strings.ToLower(strings.TrimSpace(k))
		if _, dup := kv[key]; dup {
			return nil, fmt.Errorf("duplicate config key %q", key)
		}
		kv[key] = v
	}
	if err := sc.Err(); err != nil {
		return nil, err
	}
	cfg := &wgConfig{}
	keyHex := func(name string) (string, error) {
		raw, err := base64.StdEncoding.DecodeString(kv[name])
		if err != nil || len(raw) != 32 {
			return "", fmt.Errorf("bad %s", name)
		}
		return hex.EncodeToString(raw), nil
	}
	if cfg.PrivateKeyHex, err = keyHex("privatekey"); err != nil {
		return nil, err
	}
	if cfg.PublicKeyHex, err = keyHex("publickey"); err != nil {
		return nil, err
	}
	if kv["presharedkey"] != "" {
		if cfg.PresharedKeyHex, err = keyHex("presharedkey"); err != nil {
			return nil, err
		}
	}
	addr := strings.Split(kv["address"], ",")[0]
	prefix, err := netip.ParsePrefix(strings.TrimSpace(addr))
	if err != nil {
		if a, err2 := netip.ParseAddr(strings.TrimSpace(addr)); err2 == nil {
			cfg.Address = a
		} else {
			return nil, fmt.Errorf("bad Address %q", addr)
		}
	} else {
		cfg.Address = prefix.Addr()
	}
	for _, d := range strings.Split(kv["dns"], ",") {
		if a, err := netip.ParseAddr(strings.TrimSpace(d)); err == nil {
			cfg.DNS = append(cfg.DNS, a)
		}
	}
	if len(cfg.DNS) == 0 {
		cfg.DNS = protonDNS()
	} else {
		// A manual Proton config lists only 10.2.0.1; when that
		// in-tunnel resolver stalls, every lookup died with it.
		// Public resolvers through the same tunnel are the
		// fallback (raced, winner cached — see tunstack).
		cfg.DNS = withDNSFallbacks(cfg.DNS)
	}
	cfg.Endpoint = kv["endpoint"]
	if cfg.Endpoint == "" {
		return nil, errors.New("missing Endpoint")
	}
	if host, portStr, err := net.SplitHostPort(cfg.Endpoint); err != nil || host == "" {
		return nil, fmt.Errorf("bad Endpoint %q", sanitizeLogField(cfg.Endpoint, 120))
	} else if port, err := strconv.Atoi(portStr); err != nil || port <= 0 || port > 65535 {
		return nil, fmt.Errorf("bad Endpoint port %q", sanitizeLogField(cfg.Endpoint, 120))
	} else if net.ParseIP(host) == nil && !validDomainName(host) {
		return nil, fmt.Errorf("bad Endpoint host %q", sanitizeLogField(host, 120))
	}
	if kv["mtu"] != "" {
		mtu, err := strconv.Atoi(kv["mtu"])
		if err != nil || mtu < 576 || mtu > 9000 {
			return nil, fmt.Errorf("bad MTU %q", kv["mtu"])
		}
		cfg.MTU = mtu
	}
	if kv["persistentkeepalive"] != "" {
		ka, err := strconv.Atoi(kv["persistentkeepalive"])
		if err != nil || ka < 0 || ka > 3600 {
			return nil, fmt.Errorf("bad PersistentKeepalive %q", kv["persistentkeepalive"])
		}
		cfg.Keepalive = ka
	}
	if kv["allowedips"] != "" {
		for _, part := range strings.Split(kv["allowedips"], ",") {
			part = strings.TrimSpace(part)
			if part == "" {
				continue
			}
			if _, err := netip.ParsePrefix(part); err != nil {
				if _, err2 := netip.ParseAddr(part); err2 != nil {
					return nil, fmt.Errorf("bad AllowedIPs %q", sanitizeLogField(part, 80))
				}
			}
		}
	}
	return cfg, nil
}

// ---------- WireGuard Bind over SOCKS5 UDP ----------

type socksEndpoint struct{ dst netip.AddrPort }

func (e *socksEndpoint) ClearSrc()           {}
func (e *socksEndpoint) SrcToString() string { return "" }
func (e *socksEndpoint) DstToString() string { return e.dst.String() }
func (e *socksEndpoint) DstToBytes() []byte  { return e.dst.Addr().AsSlice() }
func (e *socksEndpoint) DstIP() netip.Addr   { return e.dst.Addr() }
func (e *socksEndpoint) SrcIP() netip.Addr   { return netip.Addr{} }

type udpConn interface {
	ReadFromUDP([]byte) (int, *net.UDPAddr, error)
	WriteToUDP([]byte, *net.UDPAddr) (int, error)
	SetReadDeadline(time.Time) error
	Close() error
}

type socksBind struct {
	upstream string
	mu       sync.Mutex
	ctrl     net.Conn // SOCKS5 control TCP (keeps UDP association alive)
	udp      udpConn
	relay    *net.UDPAddr
	closed   bool
	gen      int // bumped on every (re)association; stale readers must not re-associate again
	// Upload pacing toward the Aether/WARP SOCKS UDP relay. The
	// core's smoltcp UDP socket buffer is 128KB at the High tier
	// (the maximum; no env override exists for it, unlike the TCP
	// buffers) and its send error is discarded internally, so a
	// microburst past ~110 WireGuard packets can be dropped
	// silently inside the core, which inner CUBIC reads as
	// congestion and collapses. A token bucket here spreads
	// bursts over a few milliseconds instead. Direct mode (real
	// UDP socket, no core relay) is never paced.
	paceMu     sync.Mutex
	paceNext   time.Time
	sentPkts   atomic.Int64
	sentBytes  atomic.Int64
	pacedPkts  atomic.Int64
	paceDelay  atomic.Int64 // nanoseconds slept in Send
	reassocCnt atomic.Int64
	// associateOverride replaces the real SOCKS5 association in tests
	// (this VM blocks UDP sendto, so tests run over in-memory pipes).
	associateOverride func(b *socksBind) error
}

func (b *socksBind) direct() bool { return b.upstream == "" || b.upstream == "direct" }

func (b *socksBind) associate() error {
	if b.direct() {
		// Separate Windscribe path: plain UDP socket, no SOCKS5 relay,
		// no Aether/WARP anywhere in the data path.
		udp, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4zero})
		if err != nil {
			return err
		}
		_ = udp.SetReadBuffer(4 << 20)
		_ = udp.SetWriteBuffer(4 << 20)
		b.ctrl, b.udp, b.relay = nil, udp, nil
		b.gen++
		log.Printf("[windscribe] direct udp socket (no warp)")
		return nil
	}
	if b.associateOverride != nil {
		if err := b.associateOverride(b); err != nil {
			return err
		}
		b.gen++
		return nil
	}
	ctrl, err := net.DialTimeout("tcp", b.upstream, 10*time.Second)
	if err != nil {
		return err
	}
	// H-10: handshake deadline so a silent upstream cannot hold
	// b.mu (Open/reassociate) forever.
	ctrl.SetDeadline(time.Now().Add(10 * time.Second))
	defer ctrl.SetDeadline(time.Time{})
	if _, err := ctrl.Write([]byte{5, 1, 0}); err != nil {
		ctrl.Close()
		return err
	}
	buf := make([]byte, 512)
	if _, err := io.ReadFull(ctrl, buf[:2]); err != nil || buf[0] != 5 || buf[1] != 0 {
		ctrl.Close()
		return errors.New("upstream socks greeting failed")
	}
	// UDP ASSOCIATE 0.0.0.0:0
	if _, err := ctrl.Write([]byte{5, 3, 0, 1, 0, 0, 0, 0, 0, 0}); err != nil {
		ctrl.Close()
		return err
	}
	relay, err := readSocksAddr(ctrl)
	if err != nil {
		ctrl.Close()
		return err
	}
	udp, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		ctrl.Close()
		return err
	}
	// Big socket buffers: at chain RTTs a small SO_RCVBUF drops bursts
	// before WireGuard can decrypt them, which TCP reads as congestion.
	_ = udp.SetReadBuffer(4 << 20)
	_ = udp.SetWriteBuffer(4 << 20)
	b.ctrl, b.udp, b.relay = ctrl, udp, relay
	b.gen++
	log.Printf("[proton] udp association via %s relay=%s", b.upstream, relay)
	return nil
}

func readSocksAddr(c net.Conn) (*net.UDPAddr, error) {
	head := make([]byte, 4)
	if _, err := io.ReadFull(c, head); err != nil {
		return nil, err
	}
	if head[0] != 5 || head[1] != 0 || head[2] != 0 {
		return nil, fmt.Errorf("socks reply %d", head[1])
	}
	var ip net.IP
	switch head[3] {
	case 1:
		b := make([]byte, 4)
		if _, err := io.ReadFull(c, b); err != nil {
			return nil, err
		}
		ip = b
	case 4:
		b := make([]byte, 16)
		if _, err := io.ReadFull(c, b); err != nil {
			return nil, err
		}
		ip = b
	case 3:
		return nil, errors.New("domain-form udp relay rejected")
	default:
		return nil, errors.New("bad atyp")
	}
	pb := make([]byte, 2)
	if _, err := io.ReadFull(c, pb); err != nil {
		return nil, err
	}
	if ip.IsUnspecified() {
		ip = net.IPv4(127, 0, 0, 1)
	}
	if !ip.IsLoopback() {
		return nil, errors.New("non-loopback udp relay rejected")
	}
	port := int(binary.BigEndian.Uint16(pb))
	if port == 0 {
		return nil, errors.New("udp relay port zero")
	}
	return &net.UDPAddr{IP: ip, Port: port}, nil
}

func (b *socksBind) Open(port uint16) ([]conn.ReceiveFunc, uint16, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.udp != nil {
		return nil, 0, conn.ErrBindAlreadyOpen
	}
	b.closed = false
	if err := b.associate(); err != nil {
		return nil, 0, err
	}
	buf := make([]byte, 65535) // reused for every packet, no per-packet alloc
	recv := func(packets [][]byte, sizes []int, eps []conn.Endpoint) (int, error) {
		for {
			b.mu.Lock()
			udp, closed, gen, relay := b.udp, b.closed, b.gen, b.relay
			b.mu.Unlock()
			if closed || udp == nil {
				return 0, net.ErrClosed
			}
			n, srcAddr, err := udp.ReadFromUDP(buf)
			if err != nil {
				b.mu.Lock()
				closed = b.closed
				stale := gen != b.gen
				b.mu.Unlock()
				if closed {
					return 0, net.ErrClosed
				}
				if stale {
					continue // someone already re-associated; use the new socket
				}
				// Association may have died; re-associate and keep receiving.
				log.Printf("[proton] udp read error %v, re-associating", err)
				if err := b.reassociate(); err != nil {
					time.Sleep(time.Second)
				}
				continue
			}
			if !b.direct() && relay != nil && srcAddr != nil &&
				(srcAddr.Port != relay.Port || !srcAddr.IP.Equal(relay.IP)) {
				continue // datagram not from expected relay
			}
			var payload []byte
			var src netip.AddrPort
			if b.direct() {
				payload = buf[:n]
				if srcAddr != nil && srcAddr.IP != nil {
					if a, ok := netip.AddrFromSlice(srcAddr.IP); ok {
						src = netip.AddrPortFrom(a.Unmap(), uint16(srcAddr.Port))
					}
				}
			} else {
				var err error
				payload, src, err = stripSocksUDP(buf[:n])
				if err != nil {
					continue
				}
			}
			copy(packets[0], payload)
			sizes[0] = len(payload)
			eps[0] = &socksEndpoint{dst: src}
			// Drain already-queued datagrams into the same batch
			// with a near-zero deadline: batching bursts without
			// adding latency to a lone packet.
			count := 1
			_ = udp.SetReadDeadline(time.Now().Add(200 * time.Microsecond))
			for count < len(packets) {
				n2, src2, err2 := udp.ReadFromUDP(buf)
				if err2 != nil {
					break
				}
				var p2 []byte
				var s2 netip.AddrPort
				if b.direct() {
					p2 = buf[:n2]
					if src2 != nil && src2.IP != nil {
						if a, ok := netip.AddrFromSlice(src2.IP); ok {
							s2 = netip.AddrPortFrom(a.Unmap(), uint16(src2.Port))
						}
					}
				} else {
					var serr error
					p2, s2, serr = stripSocksUDP(buf[:n2])
					if serr != nil {
						continue
					}
				}
				copy(packets[count], p2)
				sizes[count] = len(p2)
				eps[count] = &socksEndpoint{dst: s2}
				count++
			}
			_ = udp.SetReadDeadline(time.Time{})
			return count, nil
		}
	}
	return []conn.ReceiveFunc{recv}, 0, nil
}

func (b *socksBind) reassociate() error {
	b.reassocCnt.Add(1)
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.ctrl != nil {
		b.ctrl.Close()
	}
	if b.udp != nil {
		b.udp.Close()
	}
	b.ctrl, b.udp, b.relay = nil, nil, nil
	if b.closed {
		return net.ErrClosed
	}
	return b.associate()
}

func (b *socksBind) Close() error {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.closed = true
	if b.ctrl != nil {
		b.ctrl.Close()
	}
	if b.udp != nil {
		b.udp.Close()
	}
	b.ctrl, b.udp, b.relay = nil, nil, nil
	return nil
}

func (b *socksBind) SetMark(uint32) error { return nil }

// BatchSize 32 matches the TUN side: one wakeup decrypts a burst
// instead of a goroutine/channel round trip per packet.
func (b *socksBind) BatchSize() int { return 32 }

func (b *socksBind) ParseEndpoint(s string) (conn.Endpoint, error) {
	if ap, err := netip.ParseAddrPort(s); err == nil {
		return &socksEndpoint{dst: ap}, nil
	}
	host, portStr, err := net.SplitHostPort(s)
	if err != nil {
		return nil, err
	}
	port, err := strconv.Atoi(portStr)
	if err != nil {
		return nil, err
	}
	// Never the system resolver: it points into our own TUN while
	// the VPN is up. Direct mode resolves independently; via WARP
	// the lookup itself rides the tunnel (DNS over TCP to 1.1.1.1).
	var addr netip.Addr
	if b.direct() {
		addrs, err := directResolve(host)
		if err != nil {
			return nil, err
		}
		addr = addrs[0]
	} else {
		ip, err := dnsViaSocks(host, b.upstream)
		if err != nil {
			return nil, fmt.Errorf("resolve %s: %v", host, err)
		}
		a, ok := netip.AddrFromSlice(ip)
		if !ok {
			return nil, errors.New("bad resolved ip")
		}
		addr = a.Unmap()
	}
	log.Printf("[proton] endpoint %s resolved to %s", s, addr)
	return &socksEndpoint{dst: netip.AddrPortFrom(addr.Unmap(), uint16(port))}, nil
}

const (
	// paceRateBytesPerSec caps only the microburst shape, not
	// throughput: 6MB/s is ~48Mbps, above anything this nested
	// tunnel has carried, while still giving the core's netstack
	// poll loop (2ms backpressure tick) time to drain its 128KB
	// UDP buffer between sub-bursts.
	paceRateBytesPerSec = 6 << 20
	paceBurstBytes      = 64 << 10
	paceMaxSleep        = 25 * time.Millisecond
)

// paceReserve books n bytes in the token bucket and returns how
// long the caller should sleep before writing. Pure arithmetic on
// the supplied clock so it is unit-testable; debt is clamped so a
// stall cannot turn into a long sleep spiral afterwards.
func (b *socksBind) paceReserve(n int, now time.Time) time.Duration {
	b.paceMu.Lock()
	defer b.paceMu.Unlock()
	burst := time.Duration(paceBurstBytes) * time.Second / paceRateBytesPerSec
	if b.paceNext.Before(now) {
		b.paceNext = now
	}
	if maxDebt := now.Add(4 * burst); b.paceNext.After(maxDebt) {
		b.paceNext = maxDebt
	}
	scheduled := b.paceNext.Add(-burst)
	b.paceNext = b.paceNext.Add(
		time.Duration(n) * time.Second / paceRateBytesPerSec)
	if !scheduled.After(now) {
		return 0
	}
	delay := scheduled.Sub(now)
	if delay > paceMaxSleep {
		delay = paceMaxSleep
	}
	return delay
}

func (b *socksBind) Send(bufs [][]byte, ep conn.Endpoint) error {
	e, ok := ep.(*socksEndpoint)
	if !ok {
		return conn.ErrWrongEndpointType
	}
	for _, buf := range bufs {
		pkt := buf
		if !b.direct() {
			pkt = wrapSocksUDP(e.dst, buf)
			if delay := b.paceReserve(len(pkt), time.Now()); delay > 0 {
				b.pacedPkts.Add(1)
				b.paceDelay.Add(int64(delay))
				time.Sleep(delay)
			}
		}
		pkts := b.sentPkts.Add(1)
		b.sentBytes.Add(int64(len(pkt)))
		if pkts%20000 == 0 && b.pacedPkts.Load() > 0 {
			log.Printf("[proton] udp relay sent_pkts=%d sent_mb=%d paced_pkts=%d pace_delay_ms=%d reassoc=%d",
				pkts, b.sentBytes.Load()>>20, b.pacedPkts.Load(),
				b.paceDelay.Load()/int64(time.Millisecond),
				b.reassocCnt.Load())
		}
		for attempt := 0; attempt < 2; attempt++ {
			b.mu.Lock()
			udp, relay, closed, gen := b.udp, b.relay, b.closed, b.gen
			b.mu.Unlock()
			if closed || udp == nil {
				return net.ErrClosed
			}
			dest := relay
			if b.direct() {
				dest = &net.UDPAddr{IP: e.dst.Addr().AsSlice(), Port: int(e.dst.Port())}
			}
			if _, err := udp.WriteToUDP(pkt, dest); err != nil {
				if attempt == 0 {
					// L-11: only reassociate if nobody else did.
					b.mu.Lock()
					stale := gen != b.gen
					b.mu.Unlock()
					if !stale {
						if err := b.reassociate(); err != nil {
							return err
						}
					}
					continue
				}
				return err
			}
			break
		}
	}
	return nil
}

func wrapSocksUDP(dst netip.AddrPort, payload []byte) []byte {
	ip := dst.Addr().Unmap()
	var head []byte
	if ip.Is4() {
		head = []byte{0, 0, 0, 1}
		b := ip.As4()
		head = append(head, b[:]...)
	} else {
		head = []byte{0, 0, 0, 4}
		b := ip.As16()
		head = append(head, b[:]...)
	}
	head = binary.BigEndian.AppendUint16(head, dst.Port())
	return append(head, payload...)
}

func stripSocksUDP(pkt []byte) ([]byte, netip.AddrPort, error) {
	// L-11: RSV bytes must be zero; domain form dropped below
	// (unspecified roaming endpoint).
	if len(pkt) < 4 || pkt[0] != 0 || pkt[1] != 0 || pkt[2] != 0 {
		return nil, netip.AddrPort{}, errors.New("bad socks udp header")
	}
	off := 4
	var addr netip.Addr
	switch pkt[3] {
	case 1:
		if len(pkt) < off+4+2 {
			return nil, netip.AddrPort{}, errors.New("short")
		}
		addr = netip.AddrFrom4([4]byte(pkt[off : off+4]))
		off += 4
	case 4:
		if len(pkt) < off+16+2 {
			return nil, netip.AddrPort{}, errors.New("short")
		}
		addr = netip.AddrFrom16([16]byte(pkt[off : off+16]))
		off += 16
	case 3:
		return nil, netip.AddrPort{}, errors.New("domain-form udp endpoint dropped")
	default:
		return nil, netip.AddrPort{}, errors.New("bad atyp")
	}
	port := binary.BigEndian.Uint16(pkt[off : off+2])
	return pkt[off+2:], netip.AddrPortFrom(addr, port), nil
}

// ---------- SOCKS5 server over the WireGuard netstack ----------

type socksServer struct {
	tnet *tunStack
	dns  []netip.Addr
	// udpOversize counts client UDP payloads larger than the
	// inner tunnel MTU can carry in one packet (QUIC Initials are
	// padded to 1200 bytes; Proton inner MTU is 1120). gVisor
	// IPv4-fragments those instead of dropping, so they work at
	// the cost of an extra packet and loss amplification — this
	// counter makes that visible in the log instead of guessed.
	udpOversize atomic.Int64
}

func (s *socksServer) resolve(host string) (netip.Addr, error) {
	addrs, err := s.resolveAll(host)
	if err != nil {
		return netip.Addr{}, err
	}
	return addrs[0], nil
}

// errOtherFamilyOnly marks a name that resolved only to the
// address family this tunnel cannot source (AAAA-only on the
// current IPv4 exits). It is deterministic: retrying inside the
// SOCKS handshake cannot help, so dispatch fails fast and the app
// falls back instead of hanging on an unroutable dial.
var errOtherFamilyOnly = errors.New("name resolved only to an address family the tunnel cannot carry")

// resolveAll returns every usable-family answer (deduplicated,
// order kept). Dialling only the first answer was a cold-start
// trap: on the 2026-12-26 Proton-Canada log, google/instagram
// names resolved to several addresses but each connect burned the
// whole budget on one stalling address, failed at the router's
// 10s cut, and only worked after app-level retries ~30s later.
//
// An other-family-only name (AAAA-only on an IPv4 exit) used to be
// returned as-is and dialled: gVisor has no route for it, so each
// attempt burned the shared 12s budget and apps retried endlessly.
// Now it is negative-cached per host (ipv6Fails, TTL) and fails
// fast until the cache expires.
func (s *socksServer) resolveAll(host string) ([]netip.Addr, error) {
	if a, err := netip.ParseAddr(host); err == nil {
		a = a.Unmap()
		if embedded, ok := nat64Embedded(a); ok {
			a = embedded
		}
		return []netip.Addr{a}, nil
	}
	key := "v6only:" + strings.ToLower(strings.TrimSuffix(host, "."))
	if ipv6Fails.failed(key) {
		return nil, fmt.Errorf("lookup %s: %w (cached)", host, errOtherFamilyOnly)
	}
	addrs, err := s.tnet.LookupHost(host)
	if err != nil || len(addrs) == 0 {
		return nil, fmt.Errorf("lookup %s: %v", host, err)
	}
	var out []netip.Addr
	seen := map[netip.Addr]bool{}
	for _, a := range addrs {
		ip, err := netip.ParseAddr(a)
		if err != nil {
			continue
		}
		ip = ip.Unmap()
		if embedded, ok := nat64Embedded(ip); ok {
			ip = embedded
		}
		if s.tnet.supports(ip) && !seen[ip] {
			seen[ip] = true
			out = append(out, ip)
		}
	}
	if len(out) == 0 {
		if ipv6Fails.mark(key) {
			log.Printf("[ipv6] host=%s resolved only to %v, tunnel local=%s cannot carry it; failing fast for %s",
				sanitizeLogField(host, 120), addrs, s.tnet.local, ipv6FailTTL)
		}
		return nil, fmt.Errorf("lookup %s: %w", host, errOtherFamilyOnly)
	}
	return out, nil
}

// normalizeDialConn turns a typed-nil conn (e.g. (*gonet.TCPConn)(nil)
// from a failed dial) into a true nil interface. Without this,
// conn != nil is true and Close() panics — v2.08: that panic killed
// the chain process (exit code 2), data stopped, recovery reconnected.
func normalizeDialConn(c net.Conn, err error) (net.Conn, error) {
	if c == nil {
		return nil, err
	}
	v := reflect.ValueOf(c)
	switch v.Kind() {
	case reflect.Chan, reflect.Func, reflect.Interface,
		reflect.Map, reflect.Pointer, reflect.Slice:
		if v.IsNil() {
			if err == nil {
				err = errors.New("dial returned nil conn")
			}
			return nil, err
		}
	}
	return c, err
}

// dialRaceTCP races TCP dials to every resolved address with a
// short stagger (happy-eyeballs style): the first success wins and
// the rest are cancelled/closed. A single stalling address can no
// longer hold the whole connect budget hostage.
func dialRaceTCP(ctx context.Context, addrs []netip.Addr, port uint16,
	dial func(context.Context, netip.AddrPort) (net.Conn, error)) (net.Conn, error) {
	if len(addrs) == 0 {
		return nil, errors.New("no addresses to dial")
	}
	type result struct {
		conn net.Conn
		err  error
	}
	results := make(chan result, len(addrs))
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	for i, ip := range addrs {
		go func(i int, ip netip.Addr) {
			if i > 0 {
				select {
				case <-time.After(time.Duration(i) * dialStaggerMs * time.Millisecond):
				case <-ctx.Done():
					results <- result{nil, ctx.Err()}
					return
				}
			}
			c, err := normalizeDialConn(dial(ctx, netip.AddrPortFrom(ip, port)))
			results <- result{c, err}
		}(i, ip)
	}
	var lastErr error
	for n := 0; n < len(addrs); n++ {
		r := <-results
		if r.err == nil && r.conn != nil {
			// Close any late winners so sockets never leak.
			go func(left int) {
				for ; left > 0; left-- {
					if late := <-results; late.conn != nil {
						late.conn.Close()
					}
				}
			}(len(addrs) - n - 1)
			return r.conn, nil
		}
		if r.conn != nil {
			r.conn.Close()
		}
		if r.err != nil {
			lastErr = r.err
		}
	}
	if lastErr == nil {
		lastErr = errors.New("dial failed")
	}
	return nil, lastErr
}

func (s *socksServer) handle(c net.Conn) {
	defer c.Close()
	if err := socksHandshake(c); err != nil {
		return
	}
	cmd, host, port, err := readSocksRequest(c)
	if err != nil {
		return
	}
	s.dispatch(c, cmd, host, port)
}

func (s *socksServer) reply(c net.Conn, code byte) {
	c.Write([]byte{5, code, 0, 1, 0, 0, 0, 0, 0, 0})
}

// tuneTCPConn removes Nagle delay and raises socket buffers on a
// real TCP connection. The exit side of the Windscribe TCP path
// never got this (only the local side did), so small writes waited
// on Nagle + delayed ACK and the receive window stayed at the OS
// default on a >1s-RTT path.
func tuneTCPConn(c net.Conn) {
	if tc, ok := c.(*net.TCPConn); ok {
		_ = tc.SetNoDelay(true)
		_ = tc.SetKeepAlive(true)
		_ = tc.SetKeepAlivePeriod(15 * time.Second)
		_ = tc.SetReadBuffer(4 << 20)
		_ = tc.SetWriteBuffer(4 << 20)
	}
}

var copyBufPool = sync.Pool{New: func() interface{} {
	b := make([]byte, 512<<10)
	return &b
}}

// copyRelay copies with a large pooled buffer (io.Copy's 32KB default
// throttles high-RTT flows) and propagates half-close so the peer sees
// EOF instead of a reset when one direction finishes first.
func copyRelay(dst, src net.Conn) {
	bp := copyBufPool.Get().(*[]byte)
	io.CopyBuffer(dst, src, *bp)
	copyBufPool.Put(bp)
	if cw, ok := dst.(interface{ CloseWrite() error }); ok {
		cw.CloseWrite()
	}
}

// wsReservedIPv4 covers ranges Go's IsPrivate misses that must
// never be tunnelled: CGNAT 100.64/10, benchmarking 198.18/15
// (Android Private DNS dials the mapdns 198.18.0.2:853; forwarding
// it burned a 20s i/o timeout per exit in the v1.34 log instead of
// failing fast so Android falls back), documentation and reserved.
func wsReservedIPv4(ip netip.Addr) bool {
	if !ip.Is4() {
		return false
	}
	for _, p := range []string{"100.64.0.0/10", "198.18.0.0/15",
		"192.0.0.0/24", "192.0.2.0/24", "198.51.100.0/24",
		"203.0.113.0/24", "240.0.0.0/4", "255.255.255.255/32"} {
		if netip.MustParsePrefix(p).Contains(ip) {
			return true
		}
	}
	return false
}

func (s *socksServer) dispatch(c net.Conn, cmd byte, host string, port uint16) {
	switch cmd {
	case 1: // CONNECT
		// M-28/M-42: reserved/private destinations fail fast
		// (sole exception Proton agent 10.2.0.1). NAT64 literals
		// translate to their embedded IPv4 and dial normally —
		// that is how an app's AAAA connection succeeds on this
		// IPv4 exit. Bare other-family literals fail fast instead
		// of retrying ~37s (netstack has no route for them), and
		// are logged once per cache TTL, not per retry.
		if ip, err := netip.ParseAddr(host); err == nil {
			ip = ip.Unmap()
			if embedded, ok := nat64Embedded(ip); ok {
				ip = embedded
				host = embedded.String()
			}
			if !s.tnet.supports(ip) || reservedDestIP(ip) {
				if ip.Is6() && ipv6Fails.mark("literal:"+ip.String()) {
					log.Printf("[ipv6] literal %s cannot be carried by tunnel local=%s; failing fast (repeat failures suppressed for %s)",
						ip, s.tnet.local, ipv6FailTTL)
				}
				s.reply(c, 4)
				return
			}
		} else if !validDomainName(host) {
			s.reply(c, 4)
			return
		}
		// Cold-tunnel retries: the first seconds after connect, DNS
		// and the data plane can refuse once and then work (the
		// v1.39 Windscribe verify got socks reply=5 then 4, then
		// succeeded — 24s to data plane). One quiet retry inside
		// the SOCKS handshake turns that into a short wait instead
		// of an app-visible failure + app-level retry backoff.
		var remote net.Conn
		var err error
		dialStart := time.Now()
		// M-21: one 12s budget shared by resolve+dial retries.
		budget := dialStart.Add(12 * time.Second)
		attempts := 0
		for attempt := 0; attempt < 3; attempt++ {
			if attempt > 0 {
				time.Sleep(300 * time.Millisecond)
			}
			if time.Until(budget) <= 0 {
				break
			}
			attempts++
			var addrs []netip.Addr
			addrs, err = s.resolveAll(host)
			if err != nil {
				if errors.Is(err, errOtherFamilyOnly) {
					// Deterministic: no retry can conjure an
					// IPv4 record. Fail fast so the app's
					// happy-eyeballs fallback runs now.
					s.reply(c, 4)
					return
				}
				continue
			}
			// M-28: resolved addresses rechecked (rebinding);
			// reserved answers are dropped, never dialled.
			usable := addrs[:0]
			for _, ip := range addrs {
				if !reservedDestIP(ip) && s.tnet.supports(ip) {
					usable = append(usable, ip)
				}
			}
			if len(usable) == 0 {
				s.reply(c, 4)
				return
			}
			ctx, cancel := context.WithDeadline(context.Background(), budget)
			remote, err = dialRaceTCP(ctx, usable, port,
				func(ctx context.Context, ap netip.AddrPort) (net.Conn, error) {
					return s.tnet.DialContextTCPAddrPort(ctx, ap)
				})
			cancel()
			if err == nil {
				break
			}
		}
		if err != nil || remote == nil {
			log.Printf("[chain] dial failed host=%s:%d after %dms err=%v",
				sanitizeLogField(host, 120), port,
				time.Since(dialStart).Milliseconds(), err)
			s.reply(c, 5)
			return
		}
		defer remote.Close()
		if ms := time.Since(dialStart).Milliseconds(); ms > 2000 {
			log.Printf("[chain] dial slow host=%s:%d ms=%d attempts=%d",
				sanitizeLogField(host, 120), port, ms, attempts)
		}
		s.reply(c, 0)
		tuneTCPConn(c)
		done := make(chan struct{}, 2)
		go func() { copyRelay(remote, c); done <- struct{}{} }()
		go func() { copyRelay(c, remote); done <- struct{}{} }()
		<-done
		<-done
	case 3: // UDP ASSOCIATE
		udp, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
		if err != nil {
			s.reply(c, 1)
			return
		}
		_ = udp.SetReadBuffer(4 << 20)
		_ = udp.SetWriteBuffer(4 << 20)
		defer udp.Close()
		local := udp.LocalAddr().(*net.UDPAddr)
		c.Write([]byte{5, 0, 0, 1, 127, 0, 0, 1, byte(local.Port >> 8), byte(local.Port)})
		// M-36: control EOF really ends the association.
		go func() {
			io.Copy(io.Discard, c)
			udp.Close()
		}()
		s.udpRelay(udp)
	default:
		s.reply(c, 7)
	}
}

func (s *socksServer) udpRelay(udp *net.UDPConn) {
	type session struct {
		conn   net.Conn
		client *net.UDPAddr
	}
	var mu sync.Mutex
	sessions := map[string]*session{}
	buf := make([]byte, 65535)
	udp.SetReadDeadline(time.Now().Add(10 * time.Minute))
	for {
		n, client, err := udp.ReadFromUDP(buf)
		if err != nil {
			return
		}
		udp.SetReadDeadline(time.Now().Add(10 * time.Minute))
		payload, dst, err := stripSocksUDP(buf[:n])
		if err != nil {
			continue
		}
		key := client.String() + "->" + dst.String()
		mu.Lock()
		sess := sessions[key]
		if sess == nil && len(sessions) >= 256 {
			mu.Unlock()
			continue // M-36 session cap
		}
		if sess == nil {
			ip := dst.Addr().Unmap()
			if !ip.IsValid() || ip.IsUnspecified() {
				mu.Unlock()
				continue
			}
			// NAT64 UDP (QUIC/DNS to a synthesized AAAA) dials the
			// embedded IPv4; replies keep the client's NAT64 dst
			// form (the reader goroutine wraps with original dst).
			// Bare other-family or reserved destinations used to
			// create a session that black-holed packets for the
			// 5-minute reader deadline — the app saw a hang, not
			// a failure. Drop them at once so its IPv4 fallback
			// runs; log once per TTL.
			dialDst := dst
			if embedded, ok := nat64Embedded(ip); ok {
				ip = embedded
				dialDst = netip.AddrPortFrom(embedded, dst.Port())
			}
			if !s.tnet.supports(ip) || reservedDestIP(ip) {
				if ip.Is6() && ipv6Fails.mark("udp-literal:"+ip.String()) {
					log.Printf("[ipv6] udp dst %s cannot be carried by tunnel local=%s; dropping (repeat suppressed for %s)",
						dst, s.tnet.local, ipv6FailTTL)
				}
				mu.Unlock()
				continue
			}
			rc, err := s.tnet.DialUDPAddrPort(netip.AddrPort{}, dialDst)
			if err != nil {
				mu.Unlock()
				continue
			}
			sess = &session{conn: rc, client: client}
			sessions[key] = sess
			go func(sess *session, key string, dst netip.AddrPort) {
				defer func() {
					mu.Lock()
					if sessions[key] == sess {
						delete(sessions, key)
					}
					mu.Unlock()
					sess.conn.Close()
				}()
				rbuf := make([]byte, 65535)
				for {
					sess.conn.SetReadDeadline(time.Now().Add(5 * time.Minute))
					m, err := sess.conn.Read(rbuf)
					if err != nil {
						return
					}
					if _, err := udp.WriteToUDP(wrapSocksUDP(dst, rbuf[:m]), sess.client); err != nil {
						return // M-36 evict on write error
					}
				}
			}(sess, key, dst)
		}
		mu.Unlock()
		if maxPayload := s.tnet.mtu - 28; len(payload) > maxPayload {
			if n := s.udpOversize.Add(1); n == 1 || n%1000 == 0 {
				log.Printf("[chain] udp oversize payload=%d max=%d mtu=%d count=%d (fragmented in tunnel)",
					len(payload), maxPayload, s.tnet.mtu, n)
			}
		}
		if _, err := sess.conn.Write(payload); err != nil {
			mu.Lock()
			if sessions[key] == sess {
				delete(sessions, key)
			}
			mu.Unlock()
			sess.conn.Close()
		}
	}
}
