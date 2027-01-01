package main

// Independent name resolution for the direct paths (Windscribe alone,
// Proton direct). While our TUN is up, Android points the system
// resolver into the tunnel (mapdns / [::1]:53), and this process is
// excluded from the VPN — so net.LookupIP dies with "connection
// refused" exactly when a direct connect needs it (v1.16 log:
// lookup api.windscribe.com on [::1]:53). Direct mode therefore
// NEVER uses the system resolver: DoH to a pinned resolver IP first
// (1.1.1.1, then 8.8.8.8), then plain UDP DNS to the same IPs, then
// TCP DNS. Reserved/forged answers are rejected, never dialled.

import (
	"bufio"
	"crypto/rand"
	"crypto/tls"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"
)

type dnsCacheEntry struct {
	addrs []netip.Addr
	until time.Time
	err   string // non-empty: negative entry (short TTL)
}

// directDNSNegTTL: a name with no usable A record (AAAA-only,
// NXDOMAIN, dead resolver path) is replayed from cache briefly
// instead of re-racing DoH+UDP+TCP (seconds) on every retry. The
// direct paths are IPv4-only by design (see directResolve), so an
// AAAA-only name must fail fast and stay failed for the TTL, not
// hang each connect attempt.
const directDNSNegTTL = 5 * time.Second

var (
	dnsCacheMu sync.Mutex
	dnsCache   = map[string]dnsCacheEntry{}
	// M-37: singleflight per name.
	dnsInflight = map[string]chan struct{}{}
)

// directResolve resolves name to public IPv4 addresses without ever
// touching the system resolver. A records only, deliberately: every
// direct consumer (WG endpoint, router bypass, API dial) sources
// from the phone's IPv4 path, and returning AAAA here is what made
// dials hang on networks without working IPv6. AAAA-only names
// error (negative-cached) so callers fail over fast.
func directResolve(name string) ([]netip.Addr, error) {
	name = strings.TrimSuffix(strings.ToLower(strings.TrimSpace(name)), ".")
	if ip, err := netip.ParseAddr(name); err == nil {
		return []netip.Addr{ip.Unmap()}, nil
	}
	if !validDomainName(name) {
		return nil, fmt.Errorf("invalid hostname %q", sanitizeLogField(name, 80))
	}
	for {
		dnsCacheMu.Lock()
		if e, ok := dnsCache[name]; ok && time.Now().Before(e.until) {
			out := append([]netip.Addr(nil), e.addrs...)
			negErr := e.err
			dnsCacheMu.Unlock()
			if negErr != "" {
				return nil, errors.New(negErr)
			}
			return out, nil
		}
		if wait, ok := dnsInflight[name]; ok {
			dnsCacheMu.Unlock()
			<-wait // another goroutine is resolving; then recheck cache
			continue
		}
		done := make(chan struct{})
		dnsInflight[name] = done
		dnsCacheMu.Unlock()
		addrs, err := directResolveRace(name)
		dnsCacheMu.Lock()
		delete(dnsInflight, name)
		close(done)
		dnsCacheMu.Unlock()
		if err != nil {
			cacheDNSNegative(name, err)
			return nil, err
		}
		return append([]netip.Addr(nil), addrs...), nil
	}
}

func directResolveRace(name string) ([]netip.Addr, error) {

	// Race every method in parallel, first success wins, hard 6s
	// budget. Sequential fallback was the Windscribe v1.20 killer:
	// DoH (10s x2) + UDP (4s x2) + TCP could exceed the whole probe
	// selection cap before a single probe finished resolving, so
	// selection returned "no server answered" with probes still in
	// flight (log: 3 probe starts, no results, instant failure).
	type res struct {
		addrs []netip.Addr
		how   string
		err   error
	}
	ch := make(chan res, 5)
	// M-27: DoH gets a short head-start so a forged fast UDP
	// answer cannot beat the authenticated channel.
	go func() {
		a, e := dohResolveTimeout("direct", "1.1.1.1", name, 5*time.Second)
		ch <- res{a, "doh 1.1.1.1", e}
	}()
	go func() {
		a, e := dohResolveTimeout("direct", "8.8.8.8", name, 5*time.Second)
		ch <- res{a, "doh 8.8.8.8", e}
	}()
	go func() {
		time.Sleep(300 * time.Millisecond)
		a, e := udpDNS("1.1.1.1", name, 4*time.Second)
		ch <- res{a, "udp 1.1.1.1", e}
	}()
	go func() {
		time.Sleep(300 * time.Millisecond)
		a, e := udpDNS("8.8.8.8", name, 4*time.Second)
		ch <- res{a, "udp 8.8.8.8", e}
	}()
	go func() {
		time.Sleep(300 * time.Millisecond)
		ip, e := dnsViaSocks(name, "direct")
		if e == nil {
			if a, ok := netip.AddrFromSlice(ip); ok && wsPublicIP(a.Unmap()) {
				ch <- res{[]netip.Addr{a.Unmap()}, "tcp 1.1.1.1", nil}
				return
			}
			e = errors.New("tcp dns returned no public address")
		}
		ch <- res{nil, "tcp 1.1.1.1", e}
	}()
	deadline := time.NewTimer(6 * time.Second)
	defer deadline.Stop()
	var lastErr error
	for i := 0; i < 5; i++ {
		select {
		case r := <-ch:
			if r.err == nil && len(r.addrs) > 0 {
				log.Printf("[dns] %s -> %v (%s)", name, r.addrs, r.how)
				cacheDNS(name, r.addrs)
				return r.addrs, nil
			}
			lastErr = r.err
		case <-deadline.C:
			return nil, fmt.Errorf("resolve %s direct: timed out after 6s (last: %v)", name, lastErr)
		}
	}
	return nil, fmt.Errorf("resolve %s direct: %v", name, lastErr)
}

func cacheDNS(name string, addrs []netip.Addr) {
	dnsCacheMu.Lock()
	defer dnsCacheMu.Unlock()
	// M-37: bounded cache, expired evicted, slice copied.
	now := time.Now()
	for k, e := range dnsCache {
		if now.After(e.until) {
			delete(dnsCache, k)
		}
	}
	if len(dnsCache) >= 512 {
		for k := range dnsCache {
			delete(dnsCache, k)
			break
		}
	}
	dnsCache[name] = dnsCacheEntry{
		addrs: append([]netip.Addr(nil), addrs...),
		until: now.Add(5 * time.Minute)}
}

func cacheDNSNegative(name string, err error) {
	dnsCacheMu.Lock()
	defer dnsCacheMu.Unlock()
	now := time.Now()
	for k, e := range dnsCache {
		if now.After(e.until) {
			delete(dnsCache, k)
		}
	}
	if len(dnsCache) >= 512 {
		for k := range dnsCache {
			delete(dnsCache, k)
			break
		}
	}
	dnsCache[name] = dnsCacheEntry{
		err: err.Error(), until: now.Add(directDNSNegTTL)}
}

// dohResolve is one DNS-over-HTTPS A query to a resolver addressed by
// IP, optionally through the upstream SOCKS5. Public answers only.
func dohResolve(upstream, serverIP, name string) ([]netip.Addr, error) {
	return dohResolveTimeout(upstream, serverIP, name, 10*time.Second)
}

func dohResolveTimeout(upstream, serverIP, name string, timeout time.Duration) ([]netip.Addr, error) {
	raw, err := socksDial(upstream, net.JoinHostPort(serverIP, "443"))
	if err != nil {
		return nil, err
	}
	defer raw.Close()
	raw.SetDeadline(time.Now().Add(timeout))
	tconn := tls.Client(raw, &tls.Config{ServerName: serverIP, MinVersion: tls.VersionTLS12, RootCAs: mozRootPool()})
	if err := tconn.Handshake(); err != nil {
		return nil, fmt.Errorf("doh tls %s: %w", serverIP, err)
	}
	path := "/dns-query?name=" + url.QueryEscape(name) + "&type=A"
	req, _ := http.NewRequest("GET", "https://"+serverIP+path, nil)
	req.Header.Set("Accept", "application/dns-json")
	if err := req.Write(tconn); err != nil {
		return nil, err
	}
	resp, err := http.ReadResponse(bufio.NewReader(tconn), req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return nil, fmt.Errorf("doh http %d for %s", resp.StatusCode, name)
	}
	var out struct {
		Status int `json:"Status"`
		Answer []struct {
			Type int    `json:"type"`
			Data string `json:"data"`
		} `json:"Answer"`
	}
	if err := json.NewDecoder(io.LimitReader(resp.Body, 1<<20)).Decode(&out); err != nil {
		return nil, err
	}
	if out.Status != 0 {
		return nil, fmt.Errorf("doh status %d for %s", out.Status, name)
	}
	var addrs []netip.Addr
	seen := map[netip.Addr]bool{}
	for _, a := range out.Answer {
		if a.Type != 1 {
			continue
		}
		ip, err := netip.ParseAddr(a.Data)
		if err != nil || !wsPublicIP(ip.Unmap()) || seen[ip.Unmap()] {
			continue
		}
		seen[ip.Unmap()] = true
		addrs = append(addrs, ip.Unmap())
	}
	if len(addrs) == 0 {
		return nil, fmt.Errorf("doh returned no public address for %s", name)
	}
	return addrs, nil
}

func buildDNSQuery(host string) ([]byte, uint16) {
	// M-27: cryptographic query ID.
	var idb [2]byte
	if _, err := rand.Read(idb[:]); err != nil {
		idb[0] = byte(time.Now().UnixNano() >> 8)
		idb[1] = byte(time.Now().UnixNano())
	}
	id := binary.BigEndian.Uint16(idb[:])
	q := []byte{byte(id >> 8), byte(id), 0x01, 0x00, 0, 1, 0, 0, 0, 0, 0, 0}
	for _, label := range strings.Split(host, ".") {
		q = append(q, byte(len(label)))
		q = append(q, label...)
	}
	q = append(q, 0, 0, 1, 0, 1) // A, IN
	return q, id
}

// parseDNSAnswers returns every public A record in a DNS response.
func parseDNSAnswers(resp []byte, id uint16) ([]netip.Addr, error) {
	if len(resp) < 12 || binary.BigEndian.Uint16(resp) != id {
		return nil, errors.New("bad dns response")
	}
	// QR must be set, TC (truncated) rejected (L-17).
	if resp[2]&0x80 == 0 || resp[2]&0x02 != 0 {
		return nil, errors.New("dns not a complete response")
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
	var addrs []netip.Addr
	seen := map[netip.Addr]bool{}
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
			a := netip.AddrFrom4([4]byte(resp[off : off+4]))
			if wsPublicIP(a) && !seen[a] {
				seen[a] = true
				addrs = append(addrs, a)
			}
		}
		off += rdlen
	}
	if len(addrs) == 0 {
		return nil, errors.New("no public A record")
	}
	return addrs, nil
}

// udpDNS is one plain DNS A query over UDP to a resolver IP.
func udpDNS(serverIP, name string, timeout time.Duration) ([]netip.Addr, error) {
	conn, err := net.DialTimeout("udp", net.JoinHostPort(serverIP, "53"), timeout)
	if err != nil {
		return nil, err
	}
	defer conn.Close()
	conn.SetDeadline(time.Now().Add(timeout))
	q, id := buildDNSQuery(name)
	if _, err := conn.Write(q); err != nil {
		return nil, err
	}
	buf := make([]byte, 2048)
	// M-27: keep waiting past mismatched-ID datagrams until deadline.
	for {
		n, err := conn.Read(buf)
		if err != nil {
			return nil, err
		}
		if n >= 2 && binary.BigEndian.Uint16(buf[:n]) != id {
			continue
		}
		return parseDNSAnswers(buf[:n], id)
	}
}

// dialDirect dials host:port directly, resolving host with
// directResolve (never the system resolver) and racing addresses
// happy-eyeballs style. The old sequential walk burned up to 6s
// per stalling address; a failed IPv6 literal is negative-cached
// (ipv6Fails) so repeats fail fast for the TTL instead of paying
// the connect timeout again, and NAT64 literals dial their
// embedded IPv4.
func dialDirect(target string, timeout time.Duration) (net.Conn, error) {
	// M-26: one absolute deadline across resolve + every dial.
	deadline := time.Now().Add(timeout)
	host, portStr, err := net.SplitHostPort(target)
	if err != nil {
		return nil, err
	}
	portNum, err := strconv.Atoi(portStr)
	if err != nil || portNum <= 0 || portNum > 65535 {
		return nil, fmt.Errorf("dial %s: bad port", target)
	}
	port := uint16(portNum)
	var addrs []netip.Addr
	if ip, err := netip.ParseAddr(host); err == nil {
		ip = ip.Unmap()
		if embedded, ok := nat64Embedded(ip); ok {
			ip = embedded
		}
		if ip.Is6() && ipv6Fails.failed(ip.String()) {
			return nil, fmt.Errorf("dial %s: IPv6 path recently failed (cached, retry after %s)",
				target, ipv6FailTTL)
		}
		addrs = []netip.Addr{ip}
	} else {
		resolved, err := directResolve(host)
		if err != nil {
			return nil, err
		}
		addrs = resolved
	}
	left := time.Until(deadline)
	if left <= 0 {
		return nil, fmt.Errorf("dial %s: deadline exceeded before dial", target)
	}
	conn, err := dialHappyTCP(host, addrs, port, left)
	if err != nil {
		return nil, fmt.Errorf("dial %s: %v", target, err)
	}
	return conn, nil
}
