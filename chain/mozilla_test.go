package main

import (
	"crypto/x509"
	"encoding/base64"
	"encoding/pem"
	"fmt"
	"io"
	"net"
	"net/netip"
	"strings"
	"testing"
	"time"
)

func TestMozCandidatesFilterAndAutoCap(t *testing.T) {
	servers := []mozServer{
		{Country: "US", Host: "us1.m1.fastly-masque.net", Port: 2499},
		{Country: "DE", Host: "de1.m1.fastly-masque.net", Port: 2499},
		{Country: "REC", Host: "rec.m1.fastly-masque.net", Port: 2499},
		{Country: "DE", Host: "de1.m1.fastly-masque.net", Port: 2499},
		{Country: "DE", Host: "evil.example.com", Port: 2499},
	}
	auto := mozCandidates(servers, "")
	if len(auto) != 2 || auto[0].Country != "DE" {
		t.Fatalf("auto = %+v", auto)
	}
	de := mozCandidates(servers, "de")
	if len(de) != 1 {
		t.Fatalf("de = %+v", de)
	}
}

func TestMozPassExpiryClockSkew(t *testing.T) {
	now := time.Unix(1_700_000_000, 0)
	claims := fmt.Sprintf(`{"nbf":%d,"exp":%d}`, now.Unix()-3600, now.Unix()-3000)
	tok := "x." + base64.RawURLEncoding.EncodeToString([]byte(claims)) + ".y"
	if got := mozPassExpiry(tok, now); got != now.Unix()+600 {
		t.Fatalf("skewed expiry = %d", got)
	}
}

func TestMozConnectBearer(t *testing.T) {
	mozSetPass("test-pass")
	defer mozSetPass("")
	client, server := net.Pipe()
	go func() {
		buf := make([]byte, 4096)
		n, _ := server.Read(buf)
		req := string(buf[:n])
		if !strings.Contains(req, "CONNECT example.com:443") ||
			!strings.Contains(req, "Proxy-Authorization: Bearer test-pass") {
			t.Errorf("bad CONNECT: %q", req)
		}
		server.Write([]byte("HTTP/1.1 200 OK\r\n\r\n"))
	}()
	ex := &mozExit{}
	if _, err := ex.connect(client, "example.com:443", 5*time.Second); err != nil {
		t.Fatal(err)
	}
}

func TestMozConnectTargetsResolveHostnameToIP(t *testing.T) {
	resolve := func(name string) ([]netip.Addr, error) {
		if name != "speed.cloudflare.com" {
			t.Fatalf("resolve %s", name)
		}
		return []netip.Addr{netip.MustParseAddr("104.16.1.1"), netip.MustParseAddr("104.16.2.1")}, nil
	}
	got, err := mozConnectTargets("speed.cloudflare.com", 443, resolve)
	if err != nil || len(got) != 2 || got[0] != "104.16.1.1:443" {
		t.Fatalf("targets = %v err=%v", got, err)
	}
	// IP literal passes through without resolving.
	got, err = mozConnectTargets("1.1.1.1", 443, func(string) ([]netip.Addr, error) {
		t.Fatal("must not resolve IP literal")
		return nil, nil
	})
	if err != nil || len(got) != 1 || got[0] != "1.1.1.1:443" {
		t.Fatalf("ip targets = %v err=%v", got, err)
	}
}

// Fake CONNECT exit + real SOCKS client, mirroring Java SocksTrace:
// greeting, domain CONNECT, read the FULL 10-byte reply, then HTTP.
// v1.84's 9-byte reply deadlocked exactly here (client waited for
// the 10th byte, handler waited for the request). Both pipelined
// (request sent with the SOCKS request, before the reply) and
// delayed payloads must relay both ways.
func TestMozSocksRelayThroughFakeExit(t *testing.T) {
	for _, pipelined := range []bool{false, true} {
		// Fake exit: reads CONNECT head, answers 200, then echoes
		// an HTTP response once it sees the request.
		exitLn, err := net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		go func() {
			for {
				c, err := exitLn.Accept()
				if err != nil {
					return
				}
				go func(c net.Conn) {
					defer c.Close()
					buf := make([]byte, 4096)
					var got []byte
					for !strings.Contains(string(got), "\r\n\r\n") {
						n, err := c.Read(buf)
						if err != nil {
							return
						}
						got = append(got, buf[:n]...)
					}
					if !strings.HasPrefix(string(got), "CONNECT 104.16.124.96:80 ") {
						t.Errorf("exit CONNECT = %q", got)
					}
					c.Write([]byte("HTTP/1.1 200 OK\r\n\r\n"))
					// Any pipelined request bytes already read past
					// the CONNECT head count as the request.
					rest := string(got[strings.Index(string(got), "\r\n\r\n")+4:])
					for !strings.Contains(rest, "\r\n\r\n") {
						n, err := c.Read(buf)
						if err != nil {
							return
						}
						rest += string(buf[:n])
					}
					if !strings.Contains(rest, "GET /cdn-cgi/trace") {
						t.Errorf("exit request = %q", rest)
					}
					c.Write([]byte("HTTP/1.0 200 OK\r\n\r\nip=203.0.113.7\n"))
				}(c)
			}
		}()
		cacheDNS("www.cloudflare.com", []netip.Addr{netip.MustParseAddr("104.16.124.96")})
		srv := &mozSocksServer{openTarget: func(target string) (net.Conn, error) {
			c, err := net.Dial("tcp", exitLn.Addr().String())
			if err != nil {
				return nil, err
			}
			ex := &mozExit{}
			spare, err := ex.connect(c, target, 5*time.Second)
			if err != nil {
				c.Close()
				return nil, err
			}
			if len(spare) > 0 {
				return &wsEarlyConn{Conn: c, early: spare}, nil
			}
			return c, nil
		}}
		ln, err := net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		go func() {
			for {
				c, err := ln.Accept()
				if err != nil {
					return
				}
				go srv.handle(c)
			}
		}()
		c, err := net.Dial("tcp", ln.Addr().String())
		if err != nil {
			t.Fatal(err)
		}
		c.SetDeadline(time.Now().Add(5 * time.Second))
		host := "www.cloudflare.com"
		req := []byte{5, 1, 0, 3, byte(len(host))}
		req = append(req, host...)
		req = append(req, 0, 80)
		httpReq := "GET /cdn-cgi/trace HTTP/1.0\r\nHost: " + host + "\r\nConnection: close\r\n\r\n"
		c.Write([]byte{5, 1, 0})
		greet := make([]byte, 2)
		if _, err := io.ReadFull(c, greet); err != nil || greet[0] != 5 || greet[1] != 0 {
			t.Fatalf("pipelined=%v greeting %v err=%v", pipelined, greet, err)
		}
		if pipelined {
			c.Write(append(req, httpReq...))
		} else {
			c.Write(req)
		}
		reply := make([]byte, 10)
		if _, err := io.ReadFull(c, reply); err != nil {
			t.Fatalf("pipelined=%v reply read: %v (9-byte reply deadlock?)", pipelined, err)
		}
		if reply[0] != 5 || reply[1] != 0 || reply[3] != 1 {
			t.Fatalf("pipelined=%v reply = %v", pipelined, reply)
		}
		if !pipelined {
			c.Write([]byte(httpReq))
		}
		body, err := io.ReadAll(c)
		if err != nil || !strings.Contains(string(body), "ip=203.0.113.7") {
			t.Fatalf("pipelined=%v body=%q err=%v", pipelined, body, err)
		}
		c.Close()
		ln.Close()
		exitLn.Close()
	}
}

// v2.32: CONNECT failure classification drives failover — gateway
// errors retry/next-exit, policy prohibitions cache and stop.
func TestMozConnectErrorClassification(t *testing.T) {
	gw := &mozConnectError{code: "502", status: "502 Gateway Error"}
	if !isMozGatewayError(gw) || isMozProhibited(gw) {
		t.Fatalf("gateway misclassified: %v", gw)
	}
	pro := &mozConnectError{code: "502", status: "502 Destination IP Prohibited"}
	if isMozGatewayError(pro) || !isMozProhibited(pro) {
		t.Fatalf("prohibited misclassified: %v", pro)
	}
	if isMozGatewayError(errMoz407) || mozConnectErrCode(errMoz407) != "" {
		t.Fatal("407 must not classify as gateway")
	}
}

// v2.32: repeated CONNECT failures cool an exit down and demote
// it behind healthy exits; one success restores it.
func TestMozExitCooldownOrdering(t *testing.T) {
	bad := &mozExit{srv: mozServer{Host: "bad.m1.fastly-masque.net"}}
	good := &mozExit{srv: mozServer{Host: "good.m1.fastly-masque.net"}}
	for i := 0; i < 3; i++ {
		bad.noteConnectResult(false)
	}
	ordered := mozOrderedExits([]*mozExit{bad, good}, time.Now())
	if ordered[0] != good {
		t.Fatal("cooled-down exit must be demoted")
	}
	bad.noteConnectResult(true)
	ordered = mozOrderedExits([]*mozExit{bad, good}, time.Now())
	if ordered[0] != bad {
		t.Fatal("recovered exit must return to probe order")
	}
}

// v2.32: probe wave returns on first success + grace, not after
// every hanging candidate (the ~9.8s connect in Alireza's log).
func TestMozProbeWaveEarlyExit(t *testing.T) {
	old := mozProbeOneFn
	defer func() { mozProbeOneFn = old }()
	mozProbeOneFn = func(s mozServer) mozProbeResult {
		if strings.HasPrefix(s.Host, "slow") {
			time.Sleep(6 * time.Second)
			return mozProbeResult{err: fmt.Errorf("late")}
		}
		return mozProbeResult{
			exit: &mozExit{srv: s}, ip: "1.2.3.4", rtt: 100 * time.Millisecond}
	}
	cands := []mozServer{
		{Country: "IT", Host: "it1.m1.fastly-masque.net"},
		{Country: "IT", Host: "slow1.m1.fastly-masque.net"},
		{Country: "DE", Host: "slow2.m1.fastly-masque.net"},
	}
	start := time.Now()
	results := mozProbeWave(cands, "")
	if elapsed := time.Since(start); elapsed > 4*time.Second {
		t.Fatalf("wave waited %v for hanging candidates", elapsed)
	}
	if !mozAnyProbeOK(results) {
		t.Fatal("wave lost the successful probe")
	}
}

// v2.32: identical failure lines aggregate instead of spamming.
func TestMozAggLog(t *testing.T) {
	now := time.Unix(1_700_000_000, 0)
	agg := &mozAggLog{seen: map[string]*mozAggEntry{},
		nowFn: func() time.Time { return now }}
	if !agg.logf("k", "first") {
		t.Fatal("first occurrence must print")
	}
	for i := 0; i < 5; i++ {
		if agg.logf("k", "repeat") {
			t.Fatal("repeat inside window must aggregate")
		}
	}
	now = now.Add(31 * time.Second)
	if !agg.logf("k", "summary") {
		t.Fatal("summary after window must print")
	}
}

// v2.32: policy-prohibited destinations are remembered briefly.
func TestMozProhibitedCache(t *testing.T) {
	var c mozProhibitedCache
	now := time.Unix(1_700_000_000, 0)
	c.mark("1.2.3.4:5228", now)
	if !c.has("1.2.3.4:5228", now.Add(time.Minute)) {
		t.Fatal("prohibited target not cached")
	}
	if c.has("1.2.3.4:5228", now.Add(6*time.Minute)) {
		t.Fatal("prohibited cache must expire")
	}
	if c.has("1.2.3.4:443", now) {
		t.Fatal("other ports must not be blocked")
	}
}

// v2.44: the embedded Mozilla root bundle must parse into many
// roots and the pool must build without a system store (Galaxy
// M62: every Fastly probe died on unknown authority).
func TestMozRootPoolEmbeddedBundle(t *testing.T) {
	pool := mozRootPool()
	if pool == nil {
		t.Fatal("mozRootPool returned nil")
	}
	rest := mozRootBundlePEM
	n := 0
	for {
		var block *pem.Block
		block, rest = pem.Decode(rest)
		if block == nil {
			break
		}
		if block.Type != "CERTIFICATE" {
			continue
		}
		if _, err := x509.ParseCertificate(block.Bytes); err != nil {
			t.Fatalf("embedded root %d does not parse: %v", n, err)
		}
		n++
	}
	if n < 100 {
		t.Fatalf("embedded bundle has only %d roots, want >=100", n)
	}
	// The Fastly Sectigo root must be in the embedded material.
	if !strings.Contains(string(mozFastlyRootPEM), "BEGIN CERTIFICATE") {
		t.Fatal("fastly root PEM missing")
	}
}
