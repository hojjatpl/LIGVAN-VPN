package main

// Our own minimal gVisor netstack TUN, replacing wireguard-go's
// tun/netstack for one reason: that package hard-codes gVisor's default
// 1MB TCP send/receive buffers and exposes no way to raise them. On this
// chain the RTT through WARP+Proton is often 500-1000ms, so a 1MB window
// caps a single flow at roughly 8-16 Mbps no matter how fast the line is
// (throughput <= window / RTT). Here the buffers default to 4MB (gVisor's
// max) with receive-buffer moderation, CUBIC congestion control and a
// deeper packet queue, which lifts that ceiling about fourfold.

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"log"
	"math/rand"
	"net"
	"net/netip"
	"os"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/tun"

	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv6"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/icmp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
)

const (
	tcpBufferDefault = 512 << 10 // v1.52: 4MB default caused burst-then-stall
	// v2.24: gVisor autotunes only the RECEIVE buffer (moderation);
	// the send buffer stays at its Default forever, so a shared
	// 512K default capped every upload flow at 512K/RTT while
	// download grew to 2M — a built-in 4:1 upload penalty on
	// Proton/Windscribe/Amnezia. Send default = max (2M); receive
	// keeps the v1.52 512K default + moderation.
	tcpSendBufferDefault = 2 << 20
	tcpBufferMax         = 2 << 20
	tcpBufferMin         = 64 << 10
	packetQueueLen       = 8192
)

type tunDNSCacheEntry struct {
	addrs []string
	until time.Time
	err   string // non-empty: negative entry (short TTL)
}

// tunDNSNegTTL bounds how long a failed lookup is replayed without
// re-racing every DNS route. App retry storms against a dead name
// otherwise pay the full race (seconds) per SOCKS connect; 3s is
// short enough that a recovering tunnel DNS is picked up almost
// immediately by the next verify/health attempt.
const tunDNSNegTTL = 3 * time.Second

type tunStack struct {
	ep       *channel.Endpoint
	stack    *stack.Stack
	events   chan tun.Event
	notify   *channel.NotificationHandle
	incoming chan *buffer.View
	done     chan struct{}
	closeOne sync.Once
	mtu      int
	dns      []netip.Addr
	local    netip.Addr // tunnel address; its family is all we can source

	dnsMu       sync.Mutex
	dnsServer   netip.Addr // last server that answered
	dnsTCP      bool       // ...and whether it answered over TCP
	dnsCache    map[string]tunDNSCacheEntry
	dnsInflight map[string]chan struct{} // M-37 singleflight
}

func createTunStack(localAddr netip.Addr, dnsServers []netip.Addr, mtu int) (tun.Device, *tunStack, error) {
	opts := stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol, ipv6.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol, icmp.NewProtocol6, icmp.NewProtocol4},
		HandleLocal:        true,
	}
	ts := &tunStack{
		ep:       channel.New(packetQueueLen, uint32(mtu), ""),
		stack:    stack.New(opts),
		events:   make(chan tun.Event, 10),
		incoming: make(chan *buffer.View, 4096),
		done:     make(chan struct{}),
		mtu:      mtu,
		dns:      dnsServers,
		local:    localAddr.Unmap(),
	}
	// Throughput tuning for a high-RTT nested tunnel (see file comment).
	sack := tcpip.TCPSACKEnabled(true)
	if err := ts.stack.SetTransportProtocolOption(tcp.ProtocolNumber, &sack); err != nil {
		ts.stack.Close()
		ts.ep.Close()
		return nil, nil, fmt.Errorf("enable TCP SACK: %v", err)
	}
	sendBuf := tcpip.TCPSendBufferSizeRangeOption{
		Min: tcpBufferMin, Default: tcpSendBufferDefault, Max: tcpBufferMax}
	if err := ts.stack.SetTransportProtocolOption(tcp.ProtocolNumber, &sendBuf); err != nil {
		ts.stack.Close()
		ts.ep.Close()
		return nil, nil, fmt.Errorf("set TCP send buffer: %v", err)
	}
	recvBuf := tcpip.TCPReceiveBufferSizeRangeOption{
		Min: tcpBufferMin, Default: tcpBufferDefault, Max: tcpBufferMax}
	if err := ts.stack.SetTransportProtocolOption(tcp.ProtocolNumber, &recvBuf); err != nil {
		ts.stack.Close()
		ts.ep.Close()
		return nil, nil, fmt.Errorf("set TCP receive buffer: %v", err)
	}
	moderate := tcpip.TCPModerateReceiveBufferOption(true)
	_ = ts.stack.SetTransportProtocolOption(tcp.ProtocolNumber, &moderate)
	// This gVisor build offers cubic/reno only (no BBR); cubic is the
	// right choice for a high-BDP nested tunnel. Verify it stuck.
	cc := tcpip.CongestionControlOption("cubic")
	if err := ts.stack.SetTransportProtocolOption(tcp.ProtocolNumber, &cc); err != nil {
		ts.stack.Close()
		ts.ep.Close()
		return nil, nil, fmt.Errorf("set TCP congestion control: %v", err)
	}

	ts.notify = ts.ep.AddNotify(ts)
	if err := ts.stack.CreateNIC(1, ts.ep); err != nil {
		ts.stack.Close()
		ts.ep.Close()
		return nil, nil, fmt.Errorf("CreateNIC: %v", err)
	}
	var protoNumber tcpip.NetworkProtocolNumber
	if localAddr.Is4() {
		protoNumber = ipv4.ProtocolNumber
	} else {
		protoNumber = ipv6.ProtocolNumber
	}
	protoAddr := tcpip.ProtocolAddress{
		Protocol:          protoNumber,
		AddressWithPrefix: tcpip.AddrFromSlice(localAddr.AsSlice()).WithPrefix(),
	}
	if err := ts.stack.AddProtocolAddress(1, protoAddr, stack.AddressProperties{}); err != nil {
		ts.Close()
		return nil, nil, fmt.Errorf("AddProtocolAddress(%v): %v", localAddr, err)
	}
	if localAddr.Is4() {
		ts.stack.AddRoute(tcpip.Route{Destination: header.IPv4EmptySubnet, NIC: 1})
	} else {
		ts.stack.AddRoute(tcpip.Route{Destination: header.IPv6EmptySubnet, NIC: 1})
	}
	log.Printf("[netstack] mtu=%d mss=%d sack=on cc=cubic tcp_send_default=%d tcp_recv_default=%d max=%d moderate_recv=on local=%s ipv6_in_tunnel=%v",
		mtu, mtu-40, tcpSendBufferDefault, tcpBufferDefault, tcpBufferMax,
		localAddr, localAddr.Unmap().Is6())
	ts.events <- tun.EventUp
	return ts, ts, nil
}

// supports reports whether this stack can source packets to ip:
// it has exactly one local address, so only that family has a
// route. Dialling the other family can only hang until timeout —
// callers must fail fast / fall back instead (see socksServer).
func (ts *tunStack) supports(ip netip.Addr) bool {
	if !ts.local.IsValid() {
		return ip.Unmap().Is4()
	}
	return ts.local.Is6() == ip.Unmap().Is6()
}

func (ts *tunStack) Name() (string, error) { return "go", nil }
func (ts *tunStack) File() *os.File        { return nil }
func (ts *tunStack) Events() <-chan tun.Event {
	return ts.events
}
func (ts *tunStack) MTU() (int, error) { return ts.mtu, nil }

// BatchSize 32: the WireGuard device encrypts a whole batch per
// wakeup instead of one packet per channel hop + goroutine round
// trip, which was pure per-packet overhead on the data plane.
func (ts *tunStack) BatchSize() int { return 32 }

func (ts *tunStack) Read(buf [][]byte, sizes []int, offset int) (int, error) {
	var view *buffer.View
	select {
	case view = <-ts.incoming:
	case <-ts.done:
		return 0, os.ErrClosed
	}
	count := 0
	for {
		n, err := view.Read(buf[count][offset:])
		// Release every view: the old single-packet Read never
		// did, leaking a chunk reference per outbound packet.
		view.Release()
		if err != nil {
			if count == 0 {
				return 0, err
			}
			break
		}
		sizes[count] = n
		count++
		if count >= len(buf) {
			break
		}
		// Drain whatever is already queued without blocking:
		// batching must never add latency to a lone packet.
		select {
		case view = <-ts.incoming:
		default:
			return count, nil
		}
	}
	return count, nil
}

func (ts *tunStack) Write(buf [][]byte, offset int) (int, error) {
	select {
	case <-ts.done:
		return 0, os.ErrClosed
	default:
	}
	for _, b := range buf {
		packet := b[offset:]
		if len(packet) == 0 {
			continue
		}
		pkb := stack.NewPacketBuffer(stack.PacketBufferOptions{
			Payload: buffer.MakeWithData(packet)})
		switch packet[0] >> 4 {
		case 4:
			ts.ep.InjectInbound(header.IPv4ProtocolNumber, pkb)
		case 6:
			ts.ep.InjectInbound(header.IPv6ProtocolNumber, pkb)
		default:
			pkb.DecRef()
			return 0, syscall.EAFNOSUPPORT
		}
	}
	return len(buf), nil
}

// WriteNotify is called by the channel endpoint when packets are queued
// for the TUN device (i.e. heading into the WireGuard tunnel).
func (ts *tunStack) WriteNotify() {
	for {
		pkt := ts.ep.Read()
		if pkt == nil {
			return
		}
		view := pkt.ToView()
		pkt.DecRef()
		// Never send on a channel Close may have closed: incoming
		// is never closed, and done unblocks us at teardown.
		select {
		case ts.incoming <- view:
		case <-ts.done:
			view.Release()
			return
		}
	}
}

// Close is idempotent. The WireGuard device closes its TUN device
// itself, and serveChain's error paths close it again; in v1.36
// that second Close panicked ("close of closed channel") ~25s
// after a verified AmneziaWG connect, killing the chain core and
// reading to the user as disconnect/reconnect flapping.
func (ts *tunStack) Close() error {
	ts.closeOne.Do(func() {
		close(ts.done)
		ts.stack.RemoveNIC(1)
		ts.stack.Close()
		ts.ep.RemoveNotify(ts.notify)
		ts.ep.Close()
		close(ts.events)
	})
	return nil
}

func fullAddr(endpoint netip.AddrPort) (tcpip.FullAddress, tcpip.NetworkProtocolNumber) {
	var pn tcpip.NetworkProtocolNumber
	if endpoint.Addr().Is4() {
		pn = ipv4.ProtocolNumber
	} else {
		pn = ipv6.ProtocolNumber
	}
	return tcpip.FullAddress{
		NIC:  1,
		Addr: tcpip.AddrFromSlice(endpoint.Addr().AsSlice()),
		Port: endpoint.Port(),
	}, pn
}

// Returns net.Conn with a true nil on error: gonet returns a typed
// nil *TCPConn, which wrapped in an interface is != nil and panics
// on Close (v2.08 dial-race crash killed the whole chain process).
func (ts *tunStack) DialContextTCPAddrPort(ctx context.Context, addr netip.AddrPort) (net.Conn, error) {
	fa, pn := fullAddr(addr)
	conn, err := gonet.DialContextTCP(ctx, ts.stack, fa, pn)
	if err != nil || conn == nil {
		if err == nil {
			err = errors.New("dial returned nil conn")
		}
		return nil, err
	}
	return conn, nil
}

func (ts *tunStack) ListenTCPAddrPort(addr netip.AddrPort) (*gonet.TCPListener, error) {
	fa, pn := fullAddr(addr)
	return gonet.ListenTCP(ts.stack, fa, pn)
}

func (ts *tunStack) DialUDPAddrPort(laddr, raddr netip.AddrPort) (*gonet.UDPConn, error) {
	var lfa, rfa *tcpip.FullAddress
	var pn tcpip.NetworkProtocolNumber
	if laddr.IsValid() || laddr.Port() > 0 {
		addr, p := fullAddr(laddr)
		lfa, pn = &addr, p
	}
	if raddr.IsValid() || raddr.Port() > 0 {
		addr, p := fullAddr(raddr)
		rfa, pn = &addr, p
	}
	return gonet.DialUDP(ts.stack, lfa, rfa, pn)
}

// LookupHost resolves through the tunnel, so names never leak to
// the system resolver (which points into our own TUN anyway; the
// "[::1]:53" in the v1.36 log was Go naming that system server
// while our Dial silently substituted the tunnel server).
//
// Transport matters: on the v1.36 phone log TCP through the tunnel
// flowed (trace verified, exit IP confirmed) but every UDP DNS
// query timed out unanswered — 10.255.255.1, 1.1.1.1 and 8.8.8.8
// alike. So this speaks DNS itself: UDP to each configured server
// first, then DNS-over-TCP to each (same tunnel, the transport
// proven to flow), and remembers whichever answered so later
// lookups go straight there.
func (ts *tunStack) LookupHost(host string) ([]string, error) {
	return ts.LookupHostTimeout(host, 6*time.Second)
}

// LookupHostTimeout races every DNS route in parallel and returns the
// first answer. Sequential routes were a hidden speed killer: on a
// network where UDP DNS is dead, each of the three UDP servers burned
// its full 3s timeout before TCP was even tried — ~9s inside every
// Amnezia scan probe and the first domain lookup of a connect.
// Answers are cached for a minute so repeat lookups (health trace,
// app reconnects to the same host) cost nothing.
func (ts *tunStack) LookupHostTimeout(host string, total time.Duration) ([]string, error) {
	if a, err := netip.ParseAddr(host); err == nil {
		return []string{a.String()}, nil
	}
	if len(ts.dns) == 0 {
		return nil, errors.New("no tunnel DNS configured")
	}
	key := strings.ToLower(strings.TrimSuffix(host, "."))
	for {
		ts.dnsMu.Lock()
		if e, ok := ts.dnsCache[key]; ok && time.Now().Before(e.until) {
			addrs := append([]string(nil), e.addrs...)
			negErr := e.err
			ts.dnsMu.Unlock()
			if negErr != "" {
				return nil, errors.New(negErr)
			}
			return addrs, nil
		}
		if ts.dnsInflight == nil {
			ts.dnsInflight = map[string]chan struct{}{}
		}
		if wait, ok := ts.dnsInflight[key]; ok {
			ts.dnsMu.Unlock()
			<-wait
			continue
		}
		done := make(chan struct{})
		ts.dnsInflight[key] = done
		ts.dnsMu.Unlock()
		addrs, err := ts.lookupHostRace(host, key, total)
		ts.dnsMu.Lock()
		delete(ts.dnsInflight, key)
		close(done)
		ts.dnsMu.Unlock()
		return addrs, err
	}
}

func (ts *tunStack) lookupHostRace(host, key string, total time.Duration) ([]string, error) {
	type route struct {
		server netip.Addr
		tcp    bool
	}
	var routes []route
	ts.dnsMu.Lock()
	if ts.dnsServer.IsValid() {
		routes = append(routes, route{ts.dnsServer, ts.dnsTCP})
	}
	ts.dnsMu.Unlock()
	for _, tcp := range []bool{false, true} {
		for _, server := range ts.dns {
			r := route{server, tcp}
			dup := false
			for _, seen := range routes {
				if seen == r {
					dup = true
				}
			}
			if !dup {
				routes = append(routes, r)
			}
		}
	}
	type result struct {
		r     route
		addrs []string
		err   error
	}
	results := make(chan result, len(routes))
	perQuery := total
	if perQuery > 2500*time.Millisecond {
		perQuery = 2500 * time.Millisecond
	}
	// Staggered hedges: winner route at t0, other UDP at +300ms,
	// TCP only at +1200ms if still unanswered. Racing all 6 routes
	// per new name put 3 TCP connections through the nested tunnel
	// competing with user traffic; losers now never start once a
	// route answers.
	done := make(chan struct{})
	defer close(done)
	for i, r := range routes {
		delay := time.Duration(0)
		switch {
		case r.tcp:
			delay = 1200 * time.Millisecond
		case i > 0:
			delay = 300 * time.Millisecond
		}
		go func(r route, delay time.Duration) {
			if delay > 0 {
				select {
				case <-done:
					results <- result{r, nil, errors.New("hedge not needed")}
					return
				case <-time.After(delay):
				}
			}
			addrs, err := ts.dnsQuery(r.server, r.tcp, host, perQuery)
			results <- result{r, addrs, err}
		}(r, delay)
	}
	deadline := time.NewTimer(total)
	defer deadline.Stop()
	var lastErr error
	for n := 0; n < len(routes); n++ {
		select {
		case res := <-results:
			if res.err == nil && len(res.addrs) > 0 {
				ts.dnsMu.Lock()
				if ts.dnsServer != res.r.server || ts.dnsTCP != res.r.tcp {
					// Which resolver actually answers is the
					// difference between "10.2.0.1 is dead" and
					// "the tunnel is dead" in a phone log.
					log.Printf("[dns] tunnel DNS via %s/%s",
						res.r.server,
						map[bool]string{true: "tcp", false: "udp"}[res.r.tcp])
				}
				ts.dnsServer, ts.dnsTCP = res.r.server, res.r.tcp
				if ts.dnsCache == nil {
					ts.dnsCache = map[string]tunDNSCacheEntry{}
				}
				for k, e := range ts.dnsCache {
					if time.Now().After(e.until) {
						delete(ts.dnsCache, k)
					}
				}
				if len(ts.dnsCache) >= 512 {
					for k := range ts.dnsCache {
						delete(ts.dnsCache, k)
						break
					}
				}
				ts.dnsCache[key] = tunDNSCacheEntry{
					addrs: append([]string(nil), res.addrs...),
					until: time.Now().Add(time.Minute),
				}
				ts.dnsMu.Unlock()
				return res.addrs, nil
			}
			if res.err != nil {
				lastErr = fmt.Errorf("dns %s/%s: %w", res.r.server,
					map[bool]string{true: "tcp", false: "udp"}[res.r.tcp], res.err)
			}
		case <-deadline.C:
			if lastErr == nil {
				lastErr = errors.New("tunnel DNS timed out")
			}
			ts.cacheDNSNegative(key, lastErr)
			return nil, lastErr
		}
	}
	if lastErr == nil {
		lastErr = errors.New("tunnel DNS returned no addresses")
	}
	ts.cacheDNSNegative(key, lastErr)
	return nil, lastErr
}

func (ts *tunStack) cacheDNSNegative(key string, err error) {
	ts.dnsMu.Lock()
	defer ts.dnsMu.Unlock()
	if ts.dnsCache == nil {
		ts.dnsCache = map[string]tunDNSCacheEntry{}
	}
	now := time.Now()
	for k, e := range ts.dnsCache {
		if now.After(e.until) {
			delete(ts.dnsCache, k)
		}
	}
	if len(ts.dnsCache) >= 512 {
		for k := range ts.dnsCache {
			delete(ts.dnsCache, k)
			break
		}
	}
	ts.dnsCache[key] = tunDNSCacheEntry{
		err: err.Error(), until: now.Add(tunDNSNegTTL)}
}

// dnsQuery asks one server for the address family this stack can
// actually source (A on an IPv4 tunnel, AAAA on an IPv6 tunnel),
// inside the tunnel. The old A-then-AAAA walk had two hang modes:
// an A timeout was followed by a full AAAA timeout on a stack that
// could never dial the answer, and an AAAA-only answer was handed
// to the dialer to burn the whole connect budget on an unroutable
// family. Now: a primary-family error returns at once; only a
// clean empty primary answer (NODATA, normally fast) triggers one
// other-family probe so the caller can classify the name as
// other-family-only, negative-cache it, and fail fast.
func (ts *tunStack) dnsQuery(server netip.Addr, tcp bool, host string, timeout time.Duration) ([]string, error) {
	primary, other := uint16(1), uint16(28) // A, AAAA
	if ts.local.Is6() {
		primary, other = other, primary
	}
	addrs, err := ts.dnsQueryType(server, tcp, host, primary, timeout)
	if err != nil {
		return nil, err
	}
	if len(addrs) > 0 {
		return addrs, nil
	}
	// NODATA for the usable family: classify with one probe of the
	// other family, bounded by the same per-query timeout. Its
	// result is never dialled on this stack.
	otherAddrs, err := ts.dnsQueryType(server, tcp, host, other, timeout)
	if err != nil {
		return nil, err
	}
	return otherAddrs, nil
}

func (ts *tunStack) dnsQueryType(server netip.Addr, tcp bool, host string, qtype uint16, timeout time.Duration) ([]string, error) {
	id := uint16(rand.Intn(65536))
	query := buildTunnelDNSQuery(id, host, qtype)
	dst := netip.AddrPortFrom(server, 53)
	deadline := time.Now().Add(timeout)
	var resp []byte
	if tcp {
		ctx, cancel := context.WithTimeout(context.Background(), timeout)
		defer cancel()
		conn, err := ts.DialContextTCPAddrPort(ctx, dst)
		if err != nil {
			return nil, err
		}
		defer conn.Close()
		_ = conn.SetDeadline(deadline)
		var framed [2]byte
		binary.BigEndian.PutUint16(framed[:], uint16(len(query)))
		if _, err := conn.Write(append(framed[:], query...)); err != nil {
			return nil, err
		}
		if _, err := io.ReadFull(conn, framed[:]); err != nil {
			return nil, err
		}
		resp = make([]byte, binary.BigEndian.Uint16(framed[:]))
		if _, err := io.ReadFull(conn, resp); err != nil {
			return nil, err
		}
	} else {
		conn, err := ts.DialUDPAddrPort(netip.AddrPort{}, dst)
		if err != nil {
			return nil, err
		}
		defer conn.Close()
		_ = conn.SetDeadline(deadline)
		if _, err := conn.Write(query); err != nil {
			return nil, err
		}
		buf := make([]byte, 2048)
		for {
			n, err := conn.Read(buf)
			if err != nil {
				return nil, err
			}
			if n >= 2 && binary.BigEndian.Uint16(buf[:2]) == id {
				resp = buf[:n]
				break
			}
		}
	}
	return parseTunnelDNSAnswers(resp, id, qtype)
}

func buildTunnelDNSQuery(id uint16, host string, qtype uint16) []byte {
	var b []byte
	var hdr [12]byte
	binary.BigEndian.PutUint16(hdr[0:2], id)
	binary.BigEndian.PutUint16(hdr[2:4], 0x0100) // RD
	binary.BigEndian.PutUint16(hdr[4:6], 1)      // QDCOUNT
	b = append(b, hdr[:]...)
	for _, label := range strings.Split(strings.TrimSuffix(host, "."), ".") {
		b = append(b, byte(len(label)))
		b = append(b, label...)
	}
	b = append(b, 0)
	var tail [4]byte
	binary.BigEndian.PutUint16(tail[0:2], qtype)
	binary.BigEndian.PutUint16(tail[2:4], 1) // IN
	return append(b, tail[:]...)
}

func skipTunnelDNSName(msg []byte, off int) (int, error) {
	for {
		if off >= len(msg) {
			return 0, errors.New("dns name overruns message")
		}
		l := int(msg[off])
		if l == 0 {
			return off + 1, nil
		}
		if l&0xc0 == 0xc0 {
			if off+2 > len(msg) {
				return 0, errors.New("dns pointer overruns message")
			}
			return off + 2, nil
		}
		off += 1 + l
	}
}

func parseTunnelDNSAnswers(msg []byte, id, qtype uint16) ([]string, error) {
	if len(msg) < 12 || binary.BigEndian.Uint16(msg[0:2]) != id {
		return nil, errors.New("dns response id mismatch")
	}
	if rcode := msg[3] & 0x0f; rcode != 0 {
		return nil, fmt.Errorf("dns rcode %d", rcode)
	}
	qd := int(binary.BigEndian.Uint16(msg[4:6]))
	an := int(binary.BigEndian.Uint16(msg[6:8]))
	off := 12
	var err error
	for i := 0; i < qd; i++ {
		if off, err = skipTunnelDNSName(msg, off); err != nil {
			return nil, err
		}
		off += 4
		if off > len(msg) {
			return nil, errors.New("dns question overruns message")
		}
	}
	var out []string
	for i := 0; i < an; i++ {
		if off, err = skipTunnelDNSName(msg, off); err != nil {
			return nil, err
		}
		if off+10 > len(msg) {
			return nil, errors.New("dns answer overruns message")
		}
		typ := binary.BigEndian.Uint16(msg[off : off+2])
		rdlen := int(binary.BigEndian.Uint16(msg[off+8 : off+10]))
		off += 10
		if off+rdlen > len(msg) {
			return nil, errors.New("dns rdata overruns message")
		}
		rdata := msg[off : off+rdlen]
		if typ == qtype {
			if typ == 1 && rdlen == 4 {
				out = append(out, netip.AddrFrom4([4]byte(rdata)).String())
			} else if typ == 28 && rdlen == 16 {
				out = append(out, netip.AddrFrom16([16]byte(rdata)).String())
			}
		}
		off += rdlen
	}
	return out, nil
}
