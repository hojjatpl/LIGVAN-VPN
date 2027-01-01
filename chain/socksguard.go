package main

import (
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"strings"
	"time"
)

// Phase 3 shared SOCKS guards (M-20/M-28/L-15): one reserved-range
// list, loopback-only listen validation, strict greeting handling
// with a handshake deadline, and domain charset validation so a
// raw SOCKS hostname can never inject into an HTTP CONNECT line.

var reservedPrefixes = []netip.Prefix{
	netip.MustParsePrefix("0.0.0.0/8"),
	netip.MustParsePrefix("10.0.0.0/8"),
	netip.MustParsePrefix("100.64.0.0/10"),
	netip.MustParsePrefix("127.0.0.0/8"),
	netip.MustParsePrefix("169.254.0.0/16"),
	netip.MustParsePrefix("172.16.0.0/12"),
	netip.MustParsePrefix("192.0.0.0/24"),
	netip.MustParsePrefix("192.0.2.0/24"),
	netip.MustParsePrefix("192.88.99.0/24"),
	netip.MustParsePrefix("192.168.0.0/16"),
	netip.MustParsePrefix("198.18.0.0/15"),
	netip.MustParsePrefix("198.51.100.0/24"),
	netip.MustParsePrefix("203.0.113.0/24"),
	netip.MustParsePrefix("224.0.0.0/4"),
	netip.MustParsePrefix("240.0.0.0/4"),
	netip.MustParsePrefix("255.255.255.255/32"),
	netip.MustParsePrefix("::1/128"),
	netip.MustParsePrefix("64:ff9b::/96"),
	netip.MustParsePrefix("100::/64"),
	netip.MustParsePrefix("2001:db8::/32"),
	netip.MustParsePrefix("fc00::/7"),
	netip.MustParsePrefix("fe80::/10"),
	netip.MustParsePrefix("ff00::/8"),
}

// reservedDestIP: destinations that must never be dialled through
// an exit tunnel, literal or resolved (DNS rebinding included).
// Sole exception: the Proton local agent at 10.2.0.1.
func reservedDestIP(ip netip.Addr) bool {
	if !ip.IsValid() {
		return true
	}
	ip = ip.Unmap()
	if ip == netip.MustParseAddr("10.2.0.1") {
		return false
	}
	if ip.IsUnspecified() || ip.IsLoopback() || ip.IsMulticast() ||
		ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast() ||
		ip.IsPrivate() {
		return true
	}
	for _, p := range reservedPrefixes {
		if p.Contains(ip) {
			return true
		}
	}
	return false
}

func validateLoopbackListen(addr string) error {
	host, port, err := net.SplitHostPort(addr)
	if err != nil {
		return fmt.Errorf("bad listen %q: %v", addr, err)
	}
	if port == "" {
		return fmt.Errorf("bad listen %q: no port", addr)
	}
	if host == "localhost" {
		return nil
	}
	ip, err := netip.ParseAddr(host)
	if err != nil || !ip.IsLoopback() {
		return fmt.Errorf("listen %q is not loopback", addr)
	}
	return nil
}

func listenLoopback(addr string) (net.Listener, error) {
	if err := validateLoopbackListen(addr); err != nil {
		return nil, err
	}
	return net.Listen("tcp", addr)
}

// socksHandshake reads the greeting with a 10s deadline, requires
// the no-auth method to be offered, and replies {5,0} (or {5,0xFF}
// and an error). Deadline is cleared on success; the caller sets
// its own request deadline.
func socksHandshake(c net.Conn) error {
	c.SetReadDeadline(time.Now().Add(10 * time.Second))
	head := make([]byte, 2)
	if _, err := io.ReadFull(c, head); err != nil {
		return err
	}
	if head[0] != 5 {
		return errors.New("bad socks version")
	}
	methods := make([]byte, int(head[1]))
	if len(methods) == 0 {
		return errors.New("no socks methods")
	}
	if _, err := io.ReadFull(c, methods); err != nil {
		return err
	}
	for _, m := range methods {
		if m == 0 {
			if _, err := c.Write([]byte{5, 0}); err != nil {
				return err
			}
			c.SetReadDeadline(time.Time{})
			return nil
		}
	}
	c.Write([]byte{5, 0xFF})
	return errors.New("no-auth not offered")
}

// readSocksRequest reads VER/CMD/RSV/ATYP + address + port with a
// 10s deadline. Returns cmd, host (domain or IP literal), port.
func readSocksRequest(c net.Conn) (byte, string, uint16, error) {
	c.SetReadDeadline(time.Now().Add(10 * time.Second))
	defer c.SetReadDeadline(time.Time{})
	head := make([]byte, 4)
	if _, err := io.ReadFull(c, head); err != nil {
		return 0, "", 0, err
	}
	if head[0] != 5 || head[2] != 0 {
		return 0, "", 0, errors.New("bad socks request header")
	}
	cmd, atyp := head[1], head[3]
	var host string
	switch atyp {
	case 1:
		b := make([]byte, 4)
		if _, err := io.ReadFull(c, b); err != nil {
			return 0, "", 0, err
		}
		host = netip.AddrFrom4([4]byte(b)).String()
	case 4:
		b := make([]byte, 16)
		if _, err := io.ReadFull(c, b); err != nil {
			return 0, "", 0, err
		}
		host = netip.AddrFrom16([16]byte(b)).String()
	case 3:
		lb := make([]byte, 1)
		if _, err := io.ReadFull(c, lb); err != nil {
			return 0, "", 0, err
		}
		if lb[0] == 0 {
			return 0, "", 0, errors.New("empty socks hostname")
		}
		b := make([]byte, int(lb[0]))
		if _, err := io.ReadFull(c, b); err != nil {
			return 0, "", 0, err
		}
		host = string(b)
	default:
		return 0, "", 0, errors.New("bad socks atyp")
	}
	pb := make([]byte, 2)
	if _, err := io.ReadFull(c, pb); err != nil {
		return 0, "", 0, err
	}
	port := uint16(pb[0])<<8 | uint16(pb[1])
	if port == 0 {
		return 0, "", 0, errors.New("socks port zero")
	}
	return cmd, host, port, nil
}

func validDomainName(name string) bool {
	if len(name) == 0 || len(name) > 253 {
		return false
	}
	name = strings.TrimSuffix(name, ".")
	for _, label := range strings.Split(name, ".") {
		if len(label) == 0 || len(label) > 63 {
			return false
		}
		if label[0] == '-' || label[len(label)-1] == '-' {
			return false
		}
		for _, r := range label {
			if !(r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' ||
				r >= '0' && r <= '9' || r == '-') {
				return false
			}
		}
	}
	return true
}

// sanitizeLogField caps and de-controls server-controlled strings
// before they reach the log (L-15).
func sanitizeLogField(s string, max int) string {
	if max <= 0 {
		max = 200
	}
	var b strings.Builder
	for _, r := range s {
		if b.Len() >= max {
			b.WriteString("…")
			break
		}
		if r < 0x20 || r == 0x7f {
			b.WriteByte('?')
		} else {
			b.WriteRune(r)
		}
	}
	return b.String()
}
