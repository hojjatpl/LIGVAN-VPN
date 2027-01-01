package main

// Phase 0 step 6 (ROADMAP-FIXES.md): fuzz skeletons for the
// parsers that eat untrusted bytes — DNS (three separate parsers!),
// SOCKS (UDP header + client reply), CONNECT head (Mozilla and
// Windscribe copies), WireGuard config, Proton agent frame, and
// the Amnezia preset JSON. Seed corpus is inline via f.Add, shaped
// like the real traffic in the phone logs (cloudflare trace host,
// api.windscribe.com, Fastly/Mozilla CONNECT, agent status-get).
// Seeds run as ordinary subtests under `go test ./...`; a real
// fuzz run is e.g.:
//
//	go test -run '^$' -fuzz FuzzParseDNSAnswers -fuzztime 60s .
//
// Crashers land in testdata/fuzz/<Target>/ and then run under
// plain `go test` forever. Per Phase 0 rules a crasher is a
// finding for the parser's owning phase (3 core / 4 Proton /
// 6 Mozilla) — report it, do not fix product code in Phase 0.
//
// Invariants asserted here are deliberately only what current
// code already guarantees (no panic, no hang, success implies a
// usable result). Stricter properties that current code does NOT
// guarantee — e.g. socksDial rejecting an unknown reply atyp
// instead of leaking the bound-address bytes into the stream, or
// CONNECT rejecting status "2000"/"2" — are characterization
// findings for Phase 3 (L-10/L-15/L-17), not asserted here, so
// Phase 0 stays green without pretending they are correct.

import (
	"bytes"
	"encoding/base64"
	"encoding/binary"
	"io"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// dnsSeedResponse builds a realistic A-record response for host,
// the shape directdns/windscribe/tunstack parsers see in logs.
func dnsSeedResponse(id uint16, host, ip string) []byte {
	q, _ := buildDNSQuery(host)
	resp := make([]byte, 12)
	binary.BigEndian.PutUint16(resp[0:], id)
	binary.BigEndian.PutUint16(resp[2:], 0x8180)
	binary.BigEndian.PutUint16(resp[4:], 1)
	binary.BigEndian.PutUint16(resp[6:], 1)
	resp = append(resp, q[12:]...)
	resp = append(resp, 0xC0, 0x0C, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4)
	return append(resp, net.ParseIP(ip).To4()...)
}

func dnsSeeds(f *testing.F) {
	f.Helper()
	f.Add(dnsSeedResponse(0x1234, "www.cloudflare.com", "104.16.124.96"))
	f.Add(dnsSeedResponse(0x1234, "api.windscribe.com", "93.184.216.34"))
	f.Add([]byte{})                                          // empty
	f.Add([]byte{0x12, 0x34})                                // truncated header
	f.Add(dnsSeedResponse(0x9999, "example.com", "1.1.1.1")) // wrong id
	// Compression pointer to itself, huge counts, label overrun.
	f.Add([]byte{0x12, 0x34, 0x81, 0x80, 0, 1, 0, 1, 0, 0, 0, 0,
		0xC0, 0x0C, 0, 1, 0, 1})
	f.Add([]byte{0x12, 0x34, 0x81, 0x80, 0xFF, 0xFF, 0xFF, 0xFF,
		0, 0, 0, 0, 3, 'w', 'w', 'w'})
	f.Add([]byte{0x12, 0x34, 0x81, 0x83, 0, 1, 0, 0, 0, 0, 0, 0,
		7, 'e', 'x', 'a', 'm', 'p', 'l', 'e', 0, 0, 1, 0, 1}) // NXDOMAIN
	f.Add([]byte{0x12, 0x34, 0x81, 0x80, 0, 0, 0, 1, 0, 0, 0, 0,
		0x40, 0xFF, 0xFF, 0xFF}) // reserved label type 01xxxxxx
}

func FuzzParseDNSAnswers(f *testing.F) {
	dnsSeeds(f)
	f.Fuzz(func(t *testing.T, resp []byte) {
		if len(resp) > 65536 {
			resp = resp[:65536]
		}
		addrs, err := parseDNSAnswers(resp, 0x1234)
		if err == nil {
			if len(addrs) == 0 {
				t.Fatal("success with no addresses")
			}
			for _, a := range addrs {
				if !wsPublicIP(a) {
					t.Fatalf("non-public address returned: %v", a)
				}
			}
		}
	})
}

func FuzzParseDNSAnswer(f *testing.F) {
	dnsSeeds(f)
	f.Fuzz(func(t *testing.T, resp []byte) {
		if len(resp) > 65536 {
			resp = resp[:65536]
		}
		ip, err := parseDNSAnswer(resp, 0x1234)
		if err == nil && ip == nil {
			t.Fatal("success with nil IP")
		}
	})
}

func FuzzParseTunnelDNSAnswers(f *testing.F) {
	dnsSeeds(f)
	// AAAA-shaped answer through the tunnel parser.
	q := buildTunnelDNSQuery(0x1234, "www.cloudflare.com", 28)
	resp := append([]byte{}, q...)
	binary.BigEndian.PutUint16(resp[2:4], 0x8180)
	binary.BigEndian.PutUint16(resp[6:8], 1)
	resp = append(resp, 0xC0, 0x0C, 0, 28, 0, 1, 0, 0, 0, 60, 0, 16)
	resp = append(resp, net.ParseIP("2606:4700::6810:7c60").To16()...)
	f.Add(resp)
	f.Fuzz(func(t *testing.T, msg []byte) {
		if len(msg) > 65536 {
			msg = msg[:65536]
		}
		for _, qtype := range []uint16{1, 28} {
			out, err := parseTunnelDNSAnswers(msg, 0x1234, qtype)
			if err == nil {
				for _, s := range out {
					if net.ParseIP(s) == nil {
						t.Fatalf("qtype %d: unparsable address %q", qtype, s)
					}
				}
			}
		}
	})
}

func FuzzStripSocksUDP(f *testing.F) {
	f.Add(wrapSocksUDP(netip.MustParseAddrPort("1.1.1.1:53"), []byte("dns-query")))
	f.Add(wrapSocksUDP(netip.MustParseAddrPort("[2606:4700::1]:53"), []byte("dns-query")))
	f.Add([]byte{0, 0, 0, 3, 11}) // domain form, truncated
	f.Add(append([]byte{0, 0, 0, 3, 11}, []byte("example.com")...))
	f.Add([]byte{0, 0, 1, 1, 1, 1, 1, 1, 0, 53}) // FRAG != 0
	f.Add([]byte{0, 0, 0, 2, 1, 2, 3})           // unknown atyp
	f.Add([]byte{})
	f.Fuzz(func(t *testing.T, pkt []byte) {
		if len(pkt) > 65536 {
			pkt = pkt[:65536]
		}
		payload, dst, err := stripSocksUDP(pkt)
		if err == nil {
			if !dst.IsValid() {
				t.Fatal("success with invalid destination")
			}
			if len(payload) > len(pkt) {
				t.Fatal("payload longer than packet")
			}
		}
	})
}

// FuzzSocksDialReply feeds fuzzed bytes as the SOCKS5 server's
// greeting+reply to the real socksDial client parser. The server
// writes the input and closes, so a truncated reply errors fast
// instead of riding the 12s handshake deadline.
func FuzzSocksDialReply(f *testing.F) {
	f.Add([]byte{5, 0, 5, 0, 0, 1, 127, 0, 0, 1, 0, 80})          // atyp 1
	f.Add([]byte{5, 0, 5, 0, 0, 3, 4, 'e', 'x', 'i', 't', 0, 80}) // atyp 3
	v6 := []byte{5, 0, 5, 0, 0, 4}
	v6 = append(v6, net.ParseIP("::1").To16()...)
	f.Add(append(v6, 0, 80))                          // atyp 4
	f.Add([]byte{5, 0, 5, 5, 0, 1, 0, 0, 0, 0, 0, 0}) // REP=5 refused
	f.Add([]byte{5, 0xFF})                            // no acceptable method
	f.Add([]byte{5, 0, 5, 0, 0, 1, 127})              // truncated bound addr
	f.Add([]byte{4, 0, 5, 0, 0, 1, 127, 0, 0, 1, 0, 80})
	f.Add([]byte{})
	f.Fuzz(func(t *testing.T, reply []byte) {
		if len(reply) > 4096 {
			reply = reply[:4096]
		}
		ln, err := net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			t.Skip(err)
		}
		defer ln.Close()
		go func() {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			defer c.Close()
			// Drain the greeting/request so the client never blocks
			// writing, then send the fuzzed reply and close.
			go io.Copy(io.Discard, c)
			c.Write(reply)
			time.Sleep(10 * time.Millisecond)
		}()
		conn, err := socksDial(ln.Addr().String(), "example.com:443")
		if err == nil {
			conn.Close()
		}
	})
}

// connectHeadFuzz drives one CONNECT-head parser copy over a pipe:
// the fake exit answers with fuzzed bytes and closes, so a head
// without \r\n\r\n errors instead of riding the deadline.
func connectHeadFuzz(t *testing.T, head []byte, ws bool) {
	t.Helper()
	if len(head) > 40000 {
		head = head[:40000]
	}
	client, server := net.Pipe()
	go func() {
		buf := make([]byte, 4096)
		server.Read(buf) // CONNECT request
		server.Write(head)
		server.Close()
	}()
	var spare []byte
	var err error
	if ws {
		ex := &wsExit{auth: "dGVzdDp0ZXN0"}
		spare, err = ex.connect(client, "example.com:443", 3*time.Second)
	} else {
		ex := &mozExit{}
		spare, err = ex.connect(client, "example.com:443", 3*time.Second)
	}
	if err == nil && len(spare) > len(head) {
		t.Fatalf("spare %d bytes from %d-byte head", len(spare), len(head))
	}
	client.Close()
}

func connectHeadSeeds(f *testing.F) {
	f.Helper()
	f.Add([]byte("HTTP/1.1 200 OK\r\n\r\n"))
	f.Add([]byte("HTTP/1.1 200 Connection Established\r\nProxy-Agent: fake\r\n\r\nSPARE"))
	f.Add([]byte("HTTP/1.1 407 Proxy Authentication Required\r\n\r\n"))
	f.Add([]byte("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n"))
	f.Add([]byte("garbage\r\n\r\n"))
	f.Add([]byte("HTTP/1.1 200 OK\r\n"))      // no head terminator
	f.Add([]byte("HTTP/1.1 200 OK\n\n"))      // LF only
	f.Add([]byte(strings.Repeat("X", 40000))) // oversize, no terminator
	f.Add([]byte{})
}

func FuzzMozConnectHead(f *testing.F) {
	mozSetPass("test-pass")
	defer mozSetPass("")
	connectHeadSeeds(f)
	f.Fuzz(func(t *testing.T, head []byte) { connectHeadFuzz(t, head, false) })
}

func FuzzWSConnectHead(f *testing.F) {
	connectHeadSeeds(f)
	f.Fuzz(func(t *testing.T, head []byte) { connectHeadFuzz(t, head, true) })
}

func FuzzParseConfig(f *testing.F) {
	key := base64.StdEncoding.EncodeToString(make([]byte, 32))
	valid := "[Interface]\nPrivateKey = " + key + "\nAddress = 10.2.0.2/32\n" +
		"DNS = 10.2.0.1\n[Peer]\nPublicKey = " + key + "\n" +
		"Endpoint = nl-free.example:51820\nAllowedIPs = 0.0.0.0/0\n"
	f.Add([]byte(valid))
	f.Add([]byte(strings.Replace(valid, "Endpoint = nl-free.example:51820\n", "", 1)))
	f.Add([]byte(strings.Replace(valid, key, "not-base64!!", 1)))
	f.Add([]byte("[Interface]\nPrivateKey = " + key + "\n"))
	f.Add([]byte("PrivateKey=" + key + "\nPublicKey=" + key +
		"\nAddress=10.0.0.2\nEndpoint=host:1\nEndpoint=other:2\n"))
	f.Add([]byte{})
	f.Add([]byte(strings.Repeat("x", 1<<20))) // scanner line limit
	dir := f.TempDir()
	path := filepath.Join(dir, "fuzz.conf")
	f.Fuzz(func(t *testing.T, body []byte) {
		if len(body) > 2<<20 {
			body = body[:2<<20]
		}
		if err := os.WriteFile(path, body, 0o600); err != nil {
			t.Fatal(err)
		}
		cfg, err := parseConfig(path)
		if err == nil {
			if cfg.Endpoint == "" || len(cfg.PrivateKeyHex) != 64 ||
				len(cfg.PublicKeyHex) != 64 || !cfg.Address.IsValid() {
				t.Fatalf("success with unusable config: %+v", cfg)
			}
		}
	})
}

func FuzzReadAgentFrame(f *testing.F) {
	frame := func(body string) []byte {
		var buf bytes.Buffer
		var head [4]byte
		binary.BigEndian.PutUint32(head[:], uint32(len(body)))
		buf.Write(head[:])
		buf.WriteString(body)
		return buf.Bytes()
	}
	f.Add(frame(`{"status-get":{"features-statistics":false}}`))
	f.Add(frame(`{"status":"connected","features":{"split-tcp":true}}`))
	f.Add(frame(`null`))
	f.Add(frame(`[1,2,3]`))
	f.Add(frame(`not json`))
	f.Add([]byte{0, 0, 0, 0})             // zero length
	f.Add([]byte{0xFF, 0xFF, 0xFF, 0xFF}) // huge length
	f.Add([]byte{0, 0, 0, 100, '{'})      // truncated body
	f.Add([]byte{})
	f.Fuzz(func(t *testing.T, data []byte) {
		if len(data) > 65536 {
			data = data[:65536]
		}
		msg, err := readAgentFrame(bytes.NewReader(data))
		if err == nil && msg == nil {
			// Current code returns (nil, nil) for a JSON null frame;
			// callers only index the map, which is safe on nil.
			// Characterization, Phase 4 owns strictness if wanted.
			_ = msg["status"]
		}
	})
}

func FuzzParseAmneziaPresets(f *testing.F) {
	f.Add([]byte(`{"data":{"params":[{"id":"a","title":"A preset","jc":4}]}}`))
	f.Add([]byte(`{"params":[{"id":"b","title":"B"}]}`))
	f.Add([]byte(`{"data":{"params":[]}}`))
	f.Add([]byte(`{"error":"unauthorized"}`))
	f.Add([]byte(`not json`))
	f.Add([]byte{})
	f.Fuzz(func(t *testing.T, body []byte) {
		if len(body) > 1<<20 {
			body = body[:1<<20]
		}
		presets, err := parseAmneziaPresets(body)
		if err == nil && len(presets) == 0 {
			t.Fatal("success with no presets")
		}
	})
}
