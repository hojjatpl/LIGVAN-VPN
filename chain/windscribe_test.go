package main

import (
	"encoding/base64"
	"encoding/binary"
	"net"
	"os"
	"path/filepath"
	"testing"
)

func testKey(b byte) string {
	raw := make([]byte, 32)
	for i := range raw {
		raw[i] = b
	}
	return base64.StdEncoding.EncodeToString(raw)
}

func writeConf(t *testing.T, dir, name, endpoint string) {
	t.Helper()
	content := "[Interface]\nPrivateKey = " + testKey(1) +
		"\nAddress = 10.200.0.2/32\nDNS = 10.255.255.1\n\n[Peer]\nPublicKey = " +
		testKey(2) + "\nPresharedKey = " + testKey(3) +
		"\nAllowedIPs = 0.0.0.0/0\nEndpoint = " + endpoint + "\n"
	if err := os.WriteFile(filepath.Join(dir, name), []byte(content), 0600); err != nil {
		t.Fatal(err)
	}
}

func TestLoadWindscribeConfigsCountryFilter(t *testing.T) {
	dir := t.TempDir()
	writeConf(t, dir, "CA-toronto.conf", "ca-tor.windscribe.com:443")
	writeConf(t, dir, "CA-vancouver.conf", "ca-van.windscribe.com:443")
	writeConf(t, dir, "NL-amsterdam.conf", "nl-ams.windscribe.com:443")

	ca, err := loadWindscribeConfigs(dir, "CA")
	if err != nil || len(ca) != 2 {
		t.Fatalf("CA: %v %d", err, len(ca))
	}
	if ca[0].cfg.PresharedKeyHex == "" {
		t.Fatal("preshared key not parsed")
	}
	all, err := loadWindscribeConfigs(dir, "auto")
	if err != nil || len(all) != 3 {
		t.Fatalf("auto: %v %d", err, len(all))
	}
	if _, err := loadWindscribeConfigs(dir, "DE"); err == nil {
		t.Fatal("DE should error: no imported config")
	}
}

func TestParseDNSAnswer(t *testing.T) {
	// Header + question (example.com A) + answer with compression pointer.
	resp := []byte{0x12, 0x34, 0x81, 0x80, 0, 1, 0, 1, 0, 0, 0, 0}
	resp = append(resp, 7)
	resp = append(resp, "example"...)
	resp = append(resp, 3)
	resp = append(resp, "com"...)
	resp = append(resp, 0, 0, 1, 0, 1)
	resp = append(resp, 0xC0, 0x0C, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4)
	resp = append(resp, 93, 184, 216, 34)
	ip, err := parseDNSAnswer(resp, 0x1234)
	if err != nil || !ip.Equal(net.IPv4(93, 184, 216, 34)) {
		t.Fatalf("ip=%v err=%v", ip, err)
	}
	_ = binary.BigEndian
}
