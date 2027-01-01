package main

// Windscribe imported-config exit: WireGuard configs the user generated
// in their own Windscribe account (manual config generation is a paid /
// Build-A-Plan feature). The free-account WireGuard path lives in
// wswg.go; this file is the imported-config fallback. Configs are
// stored encrypted on the phone and handed to this core as files named
// CC-label.conf in a private directory. Country choice is the user's;
// inside it we probe every imported config with a real WireGuard
// handshake through WARP and connect to the fastest, exactly like the
// Proton chain.

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"log"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/device"
)

type wsCandidate struct {
	country string
	name    string
	cfg     *wgConfig
	rtt     time.Duration // probe handshake RTT, when measured
	port    int           // UDP port this candidate was probed on
	// Amnezia throughput probe outcome (rankBySpeed): tested with
	// zero kbit/s means no steady data — skip and never cache.
	speedTested bool
	speedKbps   int64
}

// loadWindscribeConfigs reads CC-*.conf files from dir. country "" or
// "auto" means every imported config is a candidate.
func loadWindscribeConfigs(dir, country string) ([]wsCandidate, error) {
	entries, err := os.ReadDir(dir)
	if err != nil {
		return nil, err
	}
	want := strings.ToUpper(strings.TrimSpace(country))
	var out []wsCandidate
	for _, e := range entries {
		name := e.Name()
		if e.IsDir() || !strings.HasSuffix(name, ".conf") {
			continue
		}
		code := ""
		if len(name) >= 3 && name[2] == '-' {
			code = strings.ToUpper(name[:2])
		}
		if want != "" && want != "AUTO" && code != want {
			continue
		}
		cfg, err := parseConfig(filepath.Join(dir, name))
		if err != nil {
			log.Printf("[windscribe] skipping %s: %v", name, err)
			continue
		}
		out = append(out, wsCandidate{country: code, name: name, cfg: cfg})
	}
	sort.Slice(out, func(i, j int) bool { return out[i].name < out[j].name })
	if len(out) == 0 {
		if want != "" && want != "AUTO" {
			return nil, fmt.Errorf("no imported Windscribe config for country %s", want)
		}
		return nil, errors.New("no imported Windscribe config yet")
	}
	return out, nil
}

// resolveEndpoint turns a hostname endpoint into IP:port, resolving the
// name through the upstream WARP SOCKS5 (DNS over TCP to 1.1.1.1) so the
// lookup itself is neither blocked nor leaked outside the tunnel.
func resolveEndpoint(endpoint, upstream string) (string, error) {
	if _, err := netip.ParseAddrPort(endpoint); err == nil {
		return endpoint, nil
	}
	host, port, err := net.SplitHostPort(endpoint)
	if err != nil {
		return "", err
	}
	var ip net.IP
	if upstream == "" || upstream == "direct" {
		// Direct path: independent resolution only. The system
		// resolver points into our own TUN and is dead for us.
		addrs, rerr := directResolve(host)
		if rerr != nil {
			return "", rerr
		}
		ip = net.IP(addrs[0].AsSlice())
	} else {
		var err error
		ip, err = dnsViaSocks(host, upstream)
		if err != nil {
			return "", fmt.Errorf("resolve %s: %v", host, err)
		}
	}
	addr, ok := netip.AddrFromSlice(ip)
	if !ok {
		return "", fmt.Errorf("bad resolved ip for %s", host)
	}
	return net.JoinHostPort(addr.Unmap().String(), port), nil
}

func dnsViaSocks(host, upstream string) (net.IP, error) {
	conn, err := socksDial(upstream, "1.1.1.1:53")
	if err != nil {
		return nil, err
	}
	defer conn.Close()
	conn.SetDeadline(time.Now().Add(8 * time.Second))
	q, id := buildDNSQuery(host)
	frame := make([]byte, 2+len(q))
	binary.BigEndian.PutUint16(frame, uint16(len(q)))
	copy(frame[2:], q)
	if _, err := conn.Write(frame); err != nil {
		return nil, err
	}
	head := make([]byte, 2)
	if _, err := readFull(conn, head); err != nil {
		return nil, err
	}
	resp := make([]byte, int(binary.BigEndian.Uint16(head)))
	if _, err := readFull(conn, resp); err != nil {
		return nil, err
	}
	return parseDNSAnswer(resp, id)
}

func readFull(c net.Conn, buf []byte) (int, error) {
	n := 0
	for n < len(buf) {
		m, err := c.Read(buf[n:])
		n += m
		if err != nil {
			return n, err
		}
	}
	return n, nil
}

func parseDNSAnswer(resp []byte, id uint16) (net.IP, error) {
	if len(resp) < 12 || binary.BigEndian.Uint16(resp) != id {
		return nil, errors.New("bad dns response")
	}
	qd := int(binary.BigEndian.Uint16(resp[4:]))
	an := int(binary.BigEndian.Uint16(resp[6:]))
	off := 12
	skipName := func() error {
		for {
			if off >= len(resp) {
				return errors.New("dns truncated")
			}
			l := int(resp[off])
			if l == 0 {
				off++
				return nil
			}
			if l&0xC0 == 0xC0 {
				off += 2
				return nil
			}
			off += 1 + l
		}
	}
	for i := 0; i < qd; i++ {
		if err := skipName(); err != nil {
			return nil, err
		}
		off += 4
	}
	for i := 0; i < an; i++ {
		if err := skipName(); err != nil {
			return nil, err
		}
		if off+10 > len(resp) {
			return nil, errors.New("dns truncated")
		}
		typ := binary.BigEndian.Uint16(resp[off:])
		rdlen := int(binary.BigEndian.Uint16(resp[off+8:]))
		off += 10
		if off+rdlen > len(resp) {
			return nil, errors.New("dns truncated")
		}
		if typ == 1 && rdlen == 4 {
			return net.IPv4(resp[off], resp[off+1], resp[off+2], resp[off+3]), nil
		}
		off += rdlen
	}
	return nil, errors.New("no A record")
}

// socksDial opens a TCP connection through a SOCKS5 proxy (no auth).
// upstream "direct" (or empty) dials the target itself: the Windscribe
// exit is a fully separate path and never rides Aether/WARP.
func socksDial(upstream, target string) (net.Conn, error) {
	if upstream == "" || upstream == "direct" {
		// Resolve independently: while the TUN is up the system
		// resolver ([::1]:53 / mapdns) is dead for this process,
		// which is excluded from the VPN (v1.16 Windscribe log).
		return dialDirect(target, 12*time.Second)
	}
	conn, err := net.DialTimeout("tcp", upstream, 10*time.Second)
	if err != nil {
		return nil, err
	}
	// Bound the SOCKS handshake itself: a stale standalone tunnel can
	// accept the TCP connection and then never answer CONNECT, which
	// used to hang login until the outer TLS deadline (30s).
	conn.SetDeadline(time.Now().Add(12 * time.Second))
	fail := func(err error) (net.Conn, error) {
		conn.Close()
		return nil, err
	}
	if _, err := conn.Write([]byte{5, 1, 0}); err != nil {
		return fail(err)
	}
	buf := make([]byte, 512)
	if _, err := readFull(conn, buf[:2]); err != nil || buf[0] != 5 || buf[1] != 0 {
		return fail(errors.New("socks greeting failed"))
	}
	host, portStr, err := net.SplitHostPort(target)
	if err != nil {
		return fail(err)
	}
	port, err := strconv.Atoi(portStr)
	if err != nil || port <= 0 || port > 65535 {
		return fail(errors.New("socks bad port"))
	}
	req := []byte{5, 1, 0}
	if ip := net.ParseIP(host); ip != nil && ip.To4() != nil {
		req = append(req, 1)
		req = append(req, ip.To4()...)
	} else {
		if len(host) == 0 || len(host) > 255 || !validDomainName(host) {
			return fail(errors.New("socks bad host"))
		}
		req = append(req, 3, byte(len(host)))
		req = append(req, host...)
	}
	req = append(req, byte(port>>8), byte(port))
	if _, err := conn.Write(req); err != nil {
		return fail(err)
	}
	if _, err := readFull(conn, buf[:4]); err != nil || buf[0] != 5 || buf[1] != 0 || buf[2] != 0 {
		return fail(fmt.Errorf("socks connect failed (%d)", buf[1]))
	}
	// Skip bound address.
	switch buf[3] {
	case 1:
		_, err = readFull(conn, buf[:6])
	case 3:
		if _, err = readFull(conn, buf[:1]); err == nil {
			_, err = readFull(conn, buf[:int(buf[0])+2])
		}
	case 4:
		_, err = readFull(conn, buf[:18])
	default:
		return fail(errors.New("socks bad atyp"))
	}
	if err != nil {
		return fail(err)
	}
	conn.SetDeadline(time.Time{})
	return conn, nil
}

// wgProbeMu serializes every throwaway WireGuard device that
// shares the account keypair. Parallel probes with the SAME
// client key steal each other's peer endpoint on the server
// (WireGuard roaming): v1.49 auto-pick launched 40 scan devices
// and 3 speed devices at once, exactly one preset handshaked,
// and every speed probe died "no handshake" while the same
// host/port/preset handshaked in 184ms alone. Probes are short;
// serial is both correct and, with early exit, faster.
var wgProbeMu sync.Mutex

// probeDeviceUAPI is the single device config every probe path
// (handshake, data proof, speed) must use, so a speed probe can
// never silently diverge from the probe that just succeeded.
func probeDeviceUAPI(cfg *wgConfig) string { return cfg.uapi(false) }

// triggerHandshake sends a packet into the tunnel so the device
// initiates the handshake now instead of waiting for keepalive.
func triggerHandshake(tnet *tunStack, cfg *wgConfig) {
	if len(cfg.DNS) == 0 {
		return
	}
	if udp, err := tnet.DialUDPAddrPort(netip.AddrPort{},
		netip.AddrPortFrom(cfg.DNS[0], 53)); err == nil {
		udp.Write([]byte{0})
		udp.Close()
	}
}

// probeConfig measures a real WireGuard handshake RTT for one imported
// config through WARP — the exact path user traffic will take.
func probeConfig(cfg *wgConfig, upstream string, timeout time.Duration) (time.Duration, error) {
	return probeConfigCtx(context.Background(), cfg, upstream, timeout)
}

// probeConfigCtx is probeConfig with cancellation: when an early
// winner ends a probe round, the losing devices are closed at once
// instead of handshaking on in the background and competing with
// the real tunnel for the same server/key.
func probeConfigCtx(ctx context.Context, cfg *wgConfig, upstream string, timeout time.Duration) (time.Duration, error) {
	wgProbeMu.Lock()
	defer wgProbeMu.Unlock()
	tunDev, tnet, err := createTunStack(cfg.Address, cfg.DNS, cfg.mtu())
	if err != nil {
		return 0, err
	}
	bind := &socksBind{upstream: upstream}
	dev := device.NewDevice(tunDev, bind, device.NewLogger(device.LogLevelError, "[windscribe-probe] "))
	defer dev.Close()
	uapi := probeDeviceUAPI(cfg)
	if err := dev.IpcSet(uapi); err != nil {
		return 0, err
	}
	start := time.Now()
	if err := dev.Up(); err != nil {
		return 0, err
	}
	triggerHandshake(tnet, cfg)
	deadline := start.Add(timeout)
	lastTrigger := start
	for time.Now().Before(deadline) {
		select {
		case <-ctx.Done():
			return 0, ctx.Err()
		default:
		}
		if time.Since(lastTrigger) > 700*time.Millisecond {
			triggerHandshake(tnet, cfg)
			lastTrigger = time.Now()
		}
		if info, err := dev.IpcGet(); err == nil {
			for _, line := range strings.Split(info, "\n") {
				if strings.HasPrefix(line, "last_handshake_time_sec=") &&
					line != "last_handshake_time_sec=0" {
					return time.Since(start), nil
				}
			}
		}
		time.Sleep(10 * time.Millisecond)
	}
	return 0, errors.New("handshake timeout")
}

func runWindscribeConnect(upstream, listen, configDir, country string) error {
	candidates, err := loadWindscribeConfigs(configDir, country)
	if err != nil {
		return err
	}
	// Resolve hostname endpoints through WARP before probing.
	for i := range candidates {
		ep, err := resolveEndpoint(candidates[i].cfg.Endpoint, upstream)
		if err != nil {
			log.Printf("[windscribe] probe %s country=%s failed: %v",
				candidates[i].name, candidates[i].country, err)
			continue
		}
		if ep != candidates[i].cfg.Endpoint {
			log.Printf("[windscribe] endpoint %s resolved via WARP to %s",
				candidates[i].cfg.Endpoint, ep)
		}
		candidates[i].cfg.Endpoint = ep
	}
	best := candidates[0]
	if len(candidates) > 1 {
		log.Printf("[windscribe] probing %d imported configs for fastest handshake", len(candidates))
		rtts := make([]time.Duration, len(candidates))
		errs := make([]error, len(candidates))
		var wg sync.WaitGroup
		for i := range candidates {
			wg.Add(1)
			go func(i int) {
				defer wg.Done()
				rtts[i], errs[i] = probeConfig(candidates[i].cfg, upstream, 6*time.Second)
			}(i)
		}
		wg.Wait()
		bestIdx := -1
		for i := range candidates {
			if errs[i] != nil {
				log.Printf("[windscribe] probe %s country=%s failed: %v",
					candidates[i].name, candidates[i].country, errs[i])
				continue
			}
			log.Printf("[windscribe] probe %s country=%s rtt=%dms",
				candidates[i].name, candidates[i].country, rtts[i].Milliseconds())
			if bestIdx < 0 || rtts[i] < rtts[bestIdx] {
				bestIdx = i
			}
		}
		if bestIdx < 0 {
			log.Printf("[windscribe] all probes failed, trying first config anyway")
		} else {
			best = candidates[bestIdx]
			log.Printf("[windscribe] fastest server %s country=%s handshake-rtt=%dms",
				best.name, best.country, rtts[bestIdx].Milliseconds())
		}
	}
	log.Printf("[windscribe] protocol=wireguard-udp")
	log.Printf("[windscribe] connecting country=%s endpoint=%s", best.country, best.cfg.Endpoint)
	best.cfg.Label = "windscribe"
	if best.cfg.MTU == 0 {
		best.cfg.MTU = 1280 // direct UDP, not nested in WARP
	}
	if best.cfg.Keepalive == 0 {
		best.cfg.Keepalive = 12 // carrier NAT drops idle UDP sooner
	}
	return serveChain(best.cfg, upstream, listen, nil)
}
