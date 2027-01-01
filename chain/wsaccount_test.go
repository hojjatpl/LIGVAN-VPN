package main

import (
	"errors"
	"net/netip"
	"testing"
	"time"
)

func TestWSPlanOf(t *testing.T) {
	p := wsPlanOf(map[string]any{
		"is_premium": float64(0), "status": float64(1),
		"traffic_used": float64(123), "traffic_max": float64(10737418240),
		"last_reset": "2026-12-01",
	})
	if p.Premium || p.Status != 1 || p.Used != 123 || p.Max != 10737418240 {
		t.Fatalf("bad plan %+v", p)
	}
	if err := p.limitError(); err != nil {
		t.Fatalf("ok plan limited: %v", err)
	}
	out := wsPlanOf(map[string]any{"status": "2", "is_premium": "0"})
	if out.limitError() == nil {
		t.Fatal("out-of-data plan not limited")
	}
}

func TestWSPublicIP(t *testing.T) {
	for _, s := range []string{"10.10.34.35", "192.168.1.1", "127.0.0.1", "172.16.0.5"} {
		if wsPublicIP(netip.MustParseAddr(s)) {
			t.Fatalf("%s accepted as public", s)
		}
	}
	if !wsPublicIP(netip.MustParseAddr("185.199.108.1")) {
		t.Fatal("public address rejected")
	}
}

func TestWSCacheRoundTrip(t *testing.T) {
	path := t.TempDir() + "/ws-cache.json"
	wsSaveCache(path, wsCache{
		Plan:  wsPlan{Status: 1},
		User:  "u",
		Pass:  "p",
		Hosts: []wsHost{{Country: "NL", City: "Amsterdam", Hostname: "nl.example", Load: 10}},
	})
	c, ok := wsLoadCache(path)
	if !ok || c.User != "u" || len(c.Hosts) != 1 || c.Hosts[0].Hostname != "nl.example" {
		t.Fatalf("cache round trip failed: %+v ok=%v", c, ok)
	}
	if _, ok := wsLoadCache(path + ".missing"); ok {
		t.Fatal("missing cache reported present")
	}
}

func TestWSChooseLoginRouteFallback(t *testing.T) {
	old := wsProbeAPI
	defer func() { wsProbeAPI = old }()
	// WARP probe fails (stale Gool tunnel), direct works.
	wsProbeAPI = func(upstream, host string, timeout time.Duration) error {
		if upstream == "direct" {
			return nil
		}
		return errors.New("tls api.windscribe.com: i/o timeout")
	}
	route, _, err := wsChooseLoginRoute("127.0.0.1:1821", "", "")
	if err != nil || route != "direct" {
		t.Fatalf("expected direct fallback, got %q err=%v", route, err)
	}
	// Preferred route (captcha issued on direct) is tried first.
	var order []string
	wsProbeAPI = func(upstream, host string, timeout time.Duration) error {
		order = append(order, upstream)
		return nil
	}
	route, _, err = wsChooseLoginRoute("127.0.0.1:1821", "direct", "")
	if err != nil || route != "direct" || len(order) != 1 {
		t.Fatalf("preferred route not first: %q %v %v", route, order, err)
	}
	// Both fail: error names both routes, no credential was sent.
	wsProbeAPI = func(upstream, host string, timeout time.Duration) error {
		return errors.New("boom")
	}
	if _, _, err := wsChooseLoginRoute("127.0.0.1:1821", "", ""); err == nil {
		t.Fatal("expected error when all routes fail")
	}
}

func TestWSSessionPayloadCaptcha(t *testing.T) {
	p := wsSessionPayload(wsLoginInput{
		Username: "u", Password: "p", Token: "tok",
		Solution: "123", TrailX: []int{1, 2, 3}, TrailY: []int{4, 5},
	})
	if n, ok := p["captcha_solution"].(int); !ok || n != 123 {
		t.Fatalf("slider solution must be a number, got %#v", p["captcha_solution"])
	}
	trail := p["captcha_trail"].(map[string][]int)
	if len(trail["x"]) != len(trail["y"]) {
		t.Fatalf("trail counts differ: %v", trail)
	}
	p = wsSessionPayload(wsLoginInput{Solution: "abc"})
	if p["captcha_solution"] != "abc" {
		t.Fatalf("ascii solution must stay a string, got %#v", p["captcha_solution"])
	}
	p = wsSessionPayload(wsLoginInput{})
	if _, has := p["captcha_solution"]; has {
		t.Fatal("no puzzle asked, but captcha fields present")
	}
}
