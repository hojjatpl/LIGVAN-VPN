package main

// Steady-state throughput measurement for the [speed] log line.
//
// The v1.40 meter downloaded 1MB in 4 flows and divided by total
// elapsed time, which mostly measured TCP+TLS handshakes and
// slow-start (initcwnd=10, doubling per RTT on a 200-700ms path):
// every path reported ~4Mbps regardless of its real ceiling.
// This meter separates the phases: connect+TLS is timed on its
// own, each flow warms up uncounted, then bytes are counted only
// inside a shared steady window (time- and volume-capped so a
// fast line cannot burn much of the user's data).

import (
	"context"
	"crypto/tls"
	"fmt"
	"io"
	"log"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"
	"time"
)

const (
	speedFlows       = 2
	speedWarmupBytes = 128 << 10 // per flow, uncounted
	speedWindow      = 4 * time.Second
	speedWindowCap   = 512 << 10 // per flow counted cap (1MB total max)
	speedRequestSize = 16 << 20
)

// speedDial opens a raw TCP connection to speed.cloudflare.com:443
// through whatever path is being measured.
type speedDial func(ctx context.Context) (net.Conn, error)

func measureSpeed(label string, dial speedDial) {
	type flow struct {
		conn      net.Conn
		connectMs int64
		ready     chan struct{}
		bytes     atomic.Int64
	}
	flows := make([]*flow, speedFlows)
	var wg sync.WaitGroup
	for i := range flows {
		f := &flow{ready: make(chan struct{})}
		flows[i] = f
		wg.Add(1)
		go func(f *flow) {
			defer wg.Done()
			defer close(f.ready)
			ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
			defer cancel()
			start := time.Now()
			raw, err := dial(ctx)
			if err != nil {
				return
			}
			tlsConn := tls.Client(raw, &tls.Config{
				ServerName: "speed.cloudflare.com", MinVersion: tls.VersionTLS12, RootCAs: mozRootPool()})
			tlsConn.SetDeadline(time.Now().Add(20 * time.Second))
			if err := tlsConn.HandshakeContext(ctx); err != nil {
				raw.Close()
				return
			}
			f.connectMs = time.Since(start).Milliseconds()
			req := fmt.Sprintf("GET /__down?bytes=%d HTTP/1.1\r\nHost: speed.cloudflare.com\r\nConnection: close\r\n\r\n", speedRequestSize)
			if _, err := io.WriteString(tlsConn, req); err != nil {
				raw.Close()
				return
			}
			f.conn = tlsConn
			// Warmup: swallow the slow-start ramp uncounted.
			buf := make([]byte, 64<<10)
			warm := 0
			for warm < speedWarmupBytes {
				n, err := tlsConn.Read(buf)
				warm += n
				if err != nil {
					break
				}
			}
		}(f)
	}
	wg.Wait()
	var live []*flow
	var connectMs int64
	for _, f := range flows {
		if f.conn != nil {
			live = append(live, f)
			if f.connectMs > connectMs {
				connectMs = f.connectMs
			}
		}
	}
	if len(live) == 0 {
		log.Printf("[speed] %s measurement got no connection", label)
		return
	}
	// Steady window: count only bytes arriving from now on.
	deadline := time.Now().Add(speedWindow)
	var rwg sync.WaitGroup
	for _, f := range live {
		rwg.Add(1)
		go func(f *flow) {
			defer rwg.Done()
			defer f.conn.Close()
			f.conn.SetReadDeadline(deadline)
			buf := make([]byte, 64<<10)
			for f.bytes.Load() < speedWindowCap {
				n, err := f.conn.Read(buf)
				if n > 0 {
					f.bytes.Add(int64(n))
				}
				if err != nil {
					return
				}
			}
		}(f)
	}
	windowStart := time.Now()
	rwg.Wait()
	elapsed := time.Since(windowStart)
	var total int64
	for _, f := range live {
		total += f.bytes.Load()
	}
	if total == 0 || elapsed <= 0 {
		log.Printf("[speed] %s measurement got no steady data", label)
		return
	}
	mbps := float64(total) * 8 / elapsed.Seconds() / 1e6
	log.Printf("[speed] %s down=%.1f Mbps steady (%d KB in %dms window, %d flows, connect ~%dms)",
		label, mbps, total>>10, elapsed.Milliseconds(), len(live), connectMs)
}

// measureChainSpeed measures through the WireGuard netstack
// (Proton / Windscribe WG / AmneziaWG). It also warms the tunnel:
// Proton felt dead for the first 30-50s on cold congestion windows.
func measureChainSpeed(tnet *tunStack, label string) {
	addrs, err := tnet.LookupHostTimeout("speed.cloudflare.com", 6*time.Second)
	if err != nil || len(addrs) == 0 {
		log.Printf("[speed] %s measurement skipped: dns %v", label, err)
		return
	}
	ip, err := netip.ParseAddr(addrs[0])
	if err != nil {
		return
	}
	measureSpeed(label, func(ctx context.Context) (net.Conn, error) {
		return tnet.DialContextTCPAddrPort(ctx, netip.AddrPortFrom(ip, 443))
	})
}

// measureSpeedViaSocks measures through a local SOCKS5 listener
// (Windscribe TCP exit), with a domain connect so resolution
// happens at the exit, exactly like app traffic.
func measureSpeedViaSocks(label, socksAddr string) {
	measureSpeed(label, func(ctx context.Context) (net.Conn, error) {
		var d net.Dialer
		c, err := d.DialContext(ctx, "tcp", socksAddr)
		if err != nil {
			return nil, err
		}
		tuneTCPConn(c)
		c.SetDeadline(time.Now().Add(15 * time.Second))
		if _, err := c.Write([]byte{5, 1, 0}); err != nil {
			c.Close()
			return nil, err
		}
		greet := make([]byte, 2)
		if _, err := io.ReadFull(c, greet); err != nil || greet[0] != 5 || greet[1] != 0 {
			c.Close()
			return nil, fmt.Errorf("socks greeting failed")
		}
		host := "speed.cloudflare.com"
		req := []byte{5, 1, 0, 3, byte(len(host))}
		req = append(req, host...)
		req = append(req, 0x01, 0xbb) // 443
		if _, err := c.Write(req); err != nil {
			c.Close()
			return nil, err
		}
		head := make([]byte, 4)
		if _, err := io.ReadFull(c, head); err != nil || head[0] != 5 || head[1] != 0 || head[2] != 0 {
			c.Close()
			return nil, fmt.Errorf("socks connect failed")
		}
		var skip int
		switch head[3] {
		case 1:
			skip = 4 + 2
		case 4:
			skip = 16 + 2
		case 3:
			lb := make([]byte, 1)
			if _, err := io.ReadFull(c, lb); err != nil {
				c.Close()
				return nil, err
			}
			skip = int(lb[0]) + 2
		default:
			c.Close()
			return nil, fmt.Errorf("socks bad atyp")
		}
		if _, err := io.ReadFull(c, make([]byte, skip)); err != nil {
			c.Close()
			return nil, err
		}
		c.SetDeadline(time.Time{})
		return c, nil
	})
}
