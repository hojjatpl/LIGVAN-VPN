package main

import (
	"net"
	"net/netip"
	"testing"
	"time"
)

func TestReservedDestIP(t *testing.T) {
	blocked := []string{"127.0.0.1", "10.0.0.5", "172.16.1.1",
		"192.168.1.1", "100.64.1.1", "198.18.0.2", "169.254.1.1",
		"192.0.2.1", "198.51.100.1", "203.0.113.1", "240.0.0.1",
		"255.255.255.255", "0.0.0.0", "::1", "fe80::1", "fd00::1",
		"ff02::1"}
	for _, s := range blocked {
		if !reservedDestIP(netip.MustParseAddr(s)) {
			t.Errorf("%s should be blocked", s)
		}
	}
	allowed := []string{"10.2.0.1", "1.1.1.1", "8.8.8.8", "93.184.216.34"}
	for _, s := range allowed {
		if reservedDestIP(netip.MustParseAddr(s)) {
			t.Errorf("%s should be allowed", s)
		}
	}
}

func TestLoopbackListenOnly(t *testing.T) {
	for _, ok := range []string{"127.0.0.1:1820", "[::1]:1820", "localhost:1820"} {
		if err := validateLoopbackListen(ok); err != nil {
			t.Errorf("%s: %v", ok, err)
		}
	}
	for _, bad := range []string{"0.0.0.0:1820", ":1820", "192.168.1.5:1820", "1820", ""} {
		if err := validateLoopbackListen(bad); err == nil {
			t.Errorf("%s should be rejected", bad)
		}
	}
}

func TestSocksHandshakeValidation(t *testing.T) {
	// No-auth not offered -> reject, reply 0xFF.
	c1, c2 := net.Pipe()
	done := make(chan []byte, 1)
	go func() {
		c2.Write([]byte{5, 1, 2})
		buf := make([]byte, 2)
		c2.SetReadDeadline(time.Now().Add(2 * time.Second))
		c2.Read(buf)
		done <- buf
		c2.Close()
	}()
	if err := socksHandshake(c1); err == nil {
		t.Fatal("handshake without no-auth should fail")
	}
	<-done
	c1.Close()

	d1, d2 := net.Pipe()
	done2 := make(chan []byte, 1)
	go func() {
		d2.Write([]byte{5, 2, 0, 2})
		buf := make([]byte, 2)
		d2.Read(buf)
		done2 <- buf
		d2.Close()
	}()
	if err := socksHandshake(d1); err != nil {
		t.Fatalf("valid handshake: %v", err)
	}
	if buf := <-done2; buf[0] != 5 || buf[1] != 0 {
		t.Errorf("reply %v", buf)
	}
	d1.Close()
}

func TestValidDomainName(t *testing.T) {
	for _, ok := range []string{"example.com", "a-b.c-d.example", "localhost"} {
		if !validDomainName(ok) {
			t.Errorf("%s valid", ok)
		}
	}
	for _, bad := range []string{"", "a b.com", "a\r\nInjected: x",
		"-bad.com", "bad-.com", "a..b", "under_score.com"} {
		if validDomainName(bad) {
			t.Errorf("%q invalid", bad)
		}
	}
}
