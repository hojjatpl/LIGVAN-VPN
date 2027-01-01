package main

import (
	"encoding/binary"
	"net"
	"net/netip"
	"testing"
	"time"
)

func TestParseDNSAnswers(t *testing.T) {
	q, id := buildDNSQuery("api.windscribe.com")
	resp := make([]byte, 12)
	binary.BigEndian.PutUint16(resp[0:], id)
	binary.BigEndian.PutUint16(resp[2:], 0x8180)
	binary.BigEndian.PutUint16(resp[4:], 1)
	binary.BigEndian.PutUint16(resp[6:], 3)
	resp = append(resp, q[12:]...)
	answer := func(ip string) []byte {
		a := []byte{0xC0, 0x0C, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4}
		return append(a, net.ParseIP(ip).To4()...)
	}
	resp = append(resp, answer("93.184.216.34")...)
	resp = append(resp, answer("10.0.0.5")...) // reserved: rejected
	resp = append(resp, answer("93.184.216.34")...)
	addrs, err := parseDNSAnswers(resp, id)
	if err != nil {
		t.Fatal(err)
	}
	if len(addrs) != 1 || addrs[0] != netip.MustParseAddr("93.184.216.34") {
		t.Fatalf("addrs=%v", addrs)
	}
	if _, err := parseDNSAnswers(resp, id^0xFFFF); err == nil {
		t.Fatal("wrong id accepted")
	}
}

func TestDirectResolveIPLiteralAndDial(t *testing.T) {
	addrs, err := directResolve("1.1.1.1")
	if err != nil || len(addrs) != 1 {
		t.Fatalf("addrs=%v err=%v", addrs, err)
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	conn, err := dialDirect(ln.Addr().String(), 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	conn.Close()
}

// v2.21: direct resolve failures are negative-cached (AAAA-only /
// dead names fail fast on retry), and a known-bad IPv6 literal
// dial fails fast from the IPv6 failure cache.
func TestDirectResolveNegativeCacheAndIPv6DialCache(t *testing.T) {
	cacheDNSNegative("v6only-direct.example",
		errOtherFamilyOnly)
	defer func() {
		dnsCacheMu.Lock()
		delete(dnsCache, "v6only-direct.example")
		dnsCacheMu.Unlock()
	}()
	start := time.Now()
	if _, err := directResolve("v6only-direct.example"); err == nil {
		t.Fatal("negative entry must error")
	}
	if elapsed := time.Since(start); elapsed > time.Second {
		t.Fatalf("negative resolve took %v, want fast", elapsed)
	}

	ipv6Fails.mark("2606:4700:4700::2222")
	defer ipv6Fails.clear("2606:4700:4700::2222")
	start = time.Now()
	if _, err := dialDirect("[2606:4700:4700::2222]:443", 10*time.Second); err == nil {
		t.Fatal("cached IPv6 dial must error")
	}
	if elapsed := time.Since(start); elapsed > time.Second {
		t.Fatalf("cached IPv6 dial took %v, want fast", elapsed)
	}
}
