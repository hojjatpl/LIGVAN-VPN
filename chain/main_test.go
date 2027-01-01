package main

import (
	"context"
	"crypto/rand"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
	"sync"
	"testing"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/conn"
	"github.com/amnezia-vpn/amneziawg-go/device"
	"golang.org/x/crypto/curve25519"
)

func keypair(t *testing.T) (privHex, pubHex string) {
	t.Helper()
	priv := make([]byte, 32)
	rand.Read(priv)
	priv[0] &= 248
	priv[31] &= 127
	priv[31] |= 64
	pub, err := curve25519.X25519(priv, curve25519.Basepoint)
	if err != nil {
		t.Fatal(err)
	}
	return hex.EncodeToString(priv), hex.EncodeToString(pub)
}

// In-memory UDP pipe (this VM blocks real UDP sendto).
type memPkt struct {
	data []byte
	src  *net.UDPAddr
}
type memConn struct {
	in       chan memPkt
	peer     *memConn
	addr     *net.UDPAddr
	closed   chan struct{}
	once     sync.Once
	mu       sync.Mutex
	deadline time.Time
}

func memPipe(a, b *net.UDPAddr) (*memConn, *memConn) {
	x := &memConn{in: make(chan memPkt, 64), addr: a, closed: make(chan struct{})}
	y := &memConn{in: make(chan memPkt, 64), addr: b, closed: make(chan struct{})}
	x.peer, y.peer = y, x
	return x, y
}
func (m *memConn) SetReadDeadline(t time.Time) error {
	m.mu.Lock()
	m.deadline = t
	m.mu.Unlock()
	return nil
}
func (m *memConn) ReadFromUDP(buf []byte) (int, *net.UDPAddr, error) {
	m.mu.Lock()
	dl := m.deadline
	m.mu.Unlock()
	var timeout <-chan time.Time
	if !dl.IsZero() {
		timer := time.NewTimer(time.Until(dl))
		defer timer.Stop()
		timeout = timer.C
	}
	select {
	case p := <-m.in:
		return copy(buf, p.data), p.src, nil
	case <-m.closed:
		return 0, nil, net.ErrClosed
	case <-timeout:
		return 0, nil, os.ErrDeadlineExceeded
	}
}
func (m *memConn) WriteToUDP(buf []byte, dst *net.UDPAddr) (int, error) {
	select {
	case <-m.closed:
		return 0, net.ErrClosed
	default:
	}
	cp := append([]byte(nil), buf...)
	select {
	case m.peer.in <- memPkt{cp, m.addr}:
		return len(buf), nil
	case <-m.peer.closed:
		return 0, net.ErrClosed
	}
}
func (m *memConn) Close() error {
	m.once.Do(func() { close(m.closed) })
	return nil
}

// Plain in-memory Bind for the fake Proton server device.
type memBind struct{ udp *memConn }

func (b *memBind) Open(port uint16) ([]conn.ReceiveFunc, uint16, error) {
	recv := func(packets [][]byte, sizes []int, eps []conn.Endpoint) (int, error) {
		buf := make([]byte, 65535)
		n, src, err := b.udp.ReadFromUDP(buf)
		if err != nil {
			return 0, err
		}
		copy(packets[0], buf[:n])
		sizes[0] = n
		eps[0] = &socksEndpoint{dst: netip.AddrPortFrom(
			netip.MustParseAddr(src.IP.String()), uint16(src.Port))}
		return 1, nil
	}
	return []conn.ReceiveFunc{recv}, 51820, nil
}
func (b *memBind) Close() error         { return nil }
func (b *memBind) SetMark(uint32) error { return nil }
func (b *memBind) BatchSize() int       { return 1 }
func (b *memBind) ParseEndpoint(s string) (conn.Endpoint, error) {
	ap, err := netip.ParseAddrPort(s)
	return &socksEndpoint{dst: ap}, err
}
func (b *memBind) Send(bufs [][]byte, ep conn.Endpoint) error {
	for _, buf := range bufs {
		if _, err := b.udp.WriteToUDP(buf, nil); err != nil {
			return err
		}
	}
	return nil
}

func TestChainEndToEnd(t *testing.T) {
	clientPriv, clientPub := keypair(t)
	serverPriv, serverPub := keypair(t)
	serverAddr := &net.UDPAddr{IP: net.ParseIP("1.2.3.4"), Port: 51820}

	// Pipes: clientBind <-> relay <-> serverBind.
	clientEnd, relayEnd := memPipe(
		&net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 40000},
		&net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 41000})
	relayToServer, serverEnd := memPipe(
		&net.UDPAddr{IP: net.IPv4(9, 9, 9, 9), Port: 50000}, serverAddr)
	// Relay: strip SOCKS5 UDP header towards server, wrap replies back.
	go func() {
		buf := make([]byte, 65535)
		for {
			n, _, err := relayEnd.ReadFromUDP(buf)
			if err != nil {
				return
			}
			payload, _, err := stripSocksUDP(buf[:n])
			if err == nil {
				relayToServer.WriteToUDP(payload, serverAddr)
			}
		}
	}()
	go func() {
		buf := make([]byte, 65535)
		for {
			n, _, err := relayToServer.ReadFromUDP(buf)
			if err != nil {
				return
			}
			dst := netip.AddrPortFrom(netip.MustParseAddr("1.2.3.4"), 51820)
			relayEnd.WriteToUDP(wrapSocksUDP(dst, buf[:n]), nil)
		}
	}()

	// "Proton server": WG device, netstack 10.2.0.1, TCP echo :9999.
	sTun, sNet, err := createTunStack(netip.MustParseAddr("10.2.0.1"), nil, chainMTU)
	if err != nil {
		t.Fatal(err)
	}
	sDev := device.NewDevice(sTun, &memBind{udp: serverEnd},
		device.NewLogger(device.LogLevelError, "[server] "))
	if err := sDev.IpcSet(fmt.Sprintf(
		"private_key=%s\npublic_key=%s\nallowed_ip=10.2.0.2/32\n",
		serverPriv, clientPub)); err != nil {
		t.Fatal(err)
	}
	if err := sDev.Up(); err != nil {
		t.Fatal(err)
	}
	echoLn, err := sNet.ListenTCPAddrPort(netip.AddrPortFrom(netip.MustParseAddr("10.2.0.1"), 9999))
	if err != nil {
		t.Fatal(err)
	}
	go func() {
		for {
			c, err := echoLn.Accept()
			if err != nil {
				return
			}
			go io.Copy(c, c)
		}
	}()

	// Chain client through the fake SOCKS5 UDP relay.
	cTun, cNet, err := createTunStack(netip.MustParseAddr("10.2.0.2"),
		[]netip.Addr{netip.MustParseAddr("10.2.0.1")}, chainMTU)
	if err != nil {
		t.Fatal(err)
	}
	bind := &socksBind{upstream: "fake", associateOverride: func(b *socksBind) error {
		b.udp = clientEnd
		b.relay = relayEnd.addr
		return nil
	}}
	cDev := device.NewDevice(cTun, bind,
		device.NewLogger(device.LogLevelError, "[client] "))
	if err := cDev.IpcSet(fmt.Sprintf(
		"private_key=%s\npublic_key=%s\nendpoint=1.2.3.4:51820\nallowed_ip=0.0.0.0/0\npersistent_keepalive_interval=5\n",
		clientPriv, serverPub)); err != nil {
		t.Fatal(err)
	}
	if err := cDev.Up(); err != nil {
		t.Fatal(err)
	}

	srv := &socksServer{tnet: cNet}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go srv.handle(c)
		}
	}()

	deadline := time.Now().Add(15 * time.Second)
	var lastErr error
	for time.Now().Before(deadline) {
		if lastErr = echoOnce(ln.Addr().String()); lastErr == nil {
			return
		}
		time.Sleep(500 * time.Millisecond)
	}
	t.Fatalf("echo through chain failed: %v", lastErr)
}

func echoOnce(socksAddr string) error {
	c, err := net.DialTimeout("tcp", socksAddr, 5*time.Second)
	if err != nil {
		return err
	}
	defer c.Close()
	c.SetDeadline(time.Now().Add(8 * time.Second))
	c.Write([]byte{5, 1, 0})
	buf := make([]byte, 64)
	if _, err := io.ReadFull(c, buf[:2]); err != nil {
		return err
	}
	req := []byte{5, 1, 0, 1, 10, 2, 0, 1, 0, 0}
	binary.BigEndian.PutUint16(req[8:], 9999)
	c.Write(req)
	if _, err := io.ReadFull(c, buf[:10]); err != nil {
		return err
	}
	if buf[1] != 0 {
		return fmt.Errorf("socks reply %d", buf[1])
	}
	c.Write([]byte("ping-hojjat"))
	if _, err := io.ReadFull(c, buf[:11]); err != nil {
		return err
	}
	if string(buf[:11]) != "ping-hojjat" {
		return fmt.Errorf("echo mismatch %q", buf[:11])
	}
	return nil
}

// v2.08: a stalling first address must not hold the connect
// budget hostage — the raced dial returns the fast address.
func TestDialRaceTCPSkipsStallingAddress(t *testing.T) {
	addrs := []netip.Addr{netip.MustParseAddr("192.0.2.1"),
		netip.MustParseAddr("192.0.2.2")}
	start := time.Now()
	c, err := dialRaceTCP(context.Background(), addrs, 443,
		func(ctx context.Context, ap netip.AddrPort) (net.Conn, error) {
			if ap.Addr().String() == "192.0.2.1" {
				<-ctx.Done()
				return nil, ctx.Err()
			}
			a, _ := net.Pipe()
			return a, nil
		})
	if err != nil || c == nil {
		t.Fatalf("race failed: %v", err)
	}
	defer c.Close()
	if elapsed := time.Since(start); elapsed > 3*time.Second {
		t.Fatalf("race took %v, stalling address won", elapsed)
	}
}

// v2.09 regression: gonet failed dial returns typed-nil *TCPConn;
// wrapped in net.Conn it is != nil and Close() panicked, killing
// the chain process (intermittent data stop + recovery reconnect).
type typedNilConn struct{ net.Conn }

func TestDialRaceTCPTypedNilConnNoPanic(t *testing.T) {
	addrs := []netip.Addr{netip.MustParseAddr("192.0.2.1"),
		netip.MustParseAddr("192.0.2.2")}
	c, err := dialRaceTCP(context.Background(), addrs, 443,
		func(ctx context.Context, ap netip.AddrPort) (net.Conn, error) {
			if ap.Addr().String() == "192.0.2.1" {
				var typed *typedNilConn
				return typed, fmt.Errorf("dial failed")
			}
			a, _ := net.Pipe()
			return a, nil
		})
	if err != nil || c == nil {
		t.Fatalf("race failed: %v", err)
	}
	c.Close()
	// All typed-nil failures: error, no panic, nil conn.
	c, err = dialRaceTCP(context.Background(), addrs[:1], 443,
		func(ctx context.Context, ap netip.AddrPort) (net.Conn, error) {
			var typed *typedNilConn
			return typed, fmt.Errorf("dial failed")
		})
	if err == nil || c != nil {
		t.Fatalf("want nil conn + error, got %v %v", c, err)
	}
}

// v2.21: an AAAA-only name on an IPv4 exit must fail fast with the
// deterministic sentinel (and stay cached), never be dialled into
// the 12s budget. The DNS cache is seeded directly so no network
// is needed; the second call must not even consult DNS.
func TestResolveAllIPv6OnlyFailsFastCached(t *testing.T) {
	_, ts, err := createTunStack(netip.MustParseAddr("10.2.0.2"),
		[]netip.Addr{netip.MustParseAddr("10.2.0.1")}, 1120)
	if err != nil {
		t.Fatal(err)
	}
	defer ts.Close()
	s := &socksServer{tnet: ts}
	ts.dnsMu.Lock()
	ts.dnsCache = map[string]tunDNSCacheEntry{
		"v6only.example": {
			addrs: []string{"2606:4700:4700::1111"},
			until: time.Now().Add(time.Minute),
		},
		"dual.example": {
			addrs: []string{"2606:4700:4700::1111", "93.184.216.34"},
			until: time.Now().Add(time.Minute),
		},
	}
	ts.dnsMu.Unlock()
	ipv6Fails.clear("v6only:v6only.example")
	defer ipv6Fails.clear("v6only:v6only.example")

	start := time.Now()
	_, err = s.resolveAll("v6only.example")
	if !errors.Is(err, errOtherFamilyOnly) {
		t.Fatalf("err=%v, want errOtherFamilyOnly", err)
	}
	if elapsed := time.Since(start); elapsed > time.Second {
		t.Fatalf("ipv6-only resolve took %v, want fast", elapsed)
	}
	if !ipv6Fails.failed("v6only:v6only.example") {
		t.Fatal("ipv6-only host must be negative-cached")
	}
	// Cached path: even with the DNS entry gone it fails fast.
	ts.dnsMu.Lock()
	delete(ts.dnsCache, "v6only.example")
	ts.dnsMu.Unlock()
	if _, err := s.resolveAll("v6only.example"); !errors.Is(err, errOtherFamilyOnly) {
		t.Fatalf("cached err=%v", err)
	}
	// Dual-stack answers keep only the usable family.
	addrs, err := s.resolveAll("dual.example")
	if err != nil || len(addrs) != 1 || addrs[0].String() != "93.184.216.34" {
		t.Fatalf("dual addrs=%v err=%v", addrs, err)
	}
	// NAT64 literal resolves to its embedded IPv4.
	addrs, err = s.resolveAll("64:ff9b::5db8:d822")
	if err != nil || len(addrs) != 1 || addrs[0].String() != "93.184.216.34" {
		t.Fatalf("nat64 addrs=%v err=%v", addrs, err)
	}
}

// v2.41: upload pacing toward the Aether UDP relay. A burst inside
// the allowance is instant; sustained sending is spread at the
// pace rate; debt after a stall is clamped, never a sleep spiral.
func TestSocksBindPacing(t *testing.T) {
	b := &socksBind{upstream: "127.0.0.1:1819"}
	now := time.Unix(1700000000, 0)
	// First 64KB burst: no delay.
	sent := 0
	for sent < paceBurstBytes {
		if d := b.paceReserve(1150, now); d != 0 {
			t.Fatalf("burst packet at %d bytes delayed %v", sent, d)
		}
		sent += 1150
	}
	// Beyond the burst, delay grows at the pace rate.
	d := b.paceReserve(1150, now)
	if d <= 0 || d > paceMaxSleep {
		t.Fatalf("post-burst delay=%v, want 0<delay<=%v", d, paceMaxSleep)
	}
	// After time passes at the pace rate, no delay again.
	later := now.Add(time.Second)
	if d := b.paceReserve(1150, later); d != 0 {
		t.Fatalf("delay after 1s idle=%v, want 0", d)
	}
	// A huge backlog clamps: delay never exceeds paceMaxSleep.
	for i := 0; i < 10000; i++ {
		if d := b.paceReserve(65535, later); d > paceMaxSleep {
			t.Fatalf("clamped delay=%v exceeds %v", d, paceMaxSleep)
		}
	}
}
