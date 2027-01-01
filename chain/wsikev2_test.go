package main

import (
	"encoding/json"
	"strings"
	"testing"
)

// v2.35 credential-class guard: the no-type ServerCredentials
// pair is the HTTPS-proxy credential and must never be fed to
// IKEv2 again (v2.32/v2.33: every variant FAILED). IKEv2 asks
// type=ikev2 exactly as Windscribe's open-source wsnet does;
// the proxy path keeps sending no type, unchanged.
func TestWSServerCredsQueryClasses(t *testing.T) {
	proxy := wsServerCredsQuery("session-x", "")
	if proxy["session_auth_hash"] != "session-x" {
		t.Fatalf("proxy query lost session: %v", proxy)
	}
	if _, has := proxy["type"]; has {
		t.Fatalf("proxy query must carry no type, got %v", proxy)
	}
	ike := wsServerCredsQuery("session-x", "ikev2")
	if ike["type"] != "ikev2" || ike["session_auth_hash"] != "session-x" {
		t.Fatalf("ikev2 query = %v, want type=ikev2 with session", ike)
	}
	ovpn := wsServerCredsQuery("session-x", "openvpn")
	if ovpn["type"] != "openvpn" {
		t.Fatalf("openvpn query = %v, want type=openvpn", ovpn)
	}
}

// v2.37 gateway guard: the native-guide country gateway is
// lowercase country under windscribe.com, GB served as uk;
// the node hostname alone is not an IKEv2 gateway.
func TestWSIkev2Gateway(t *testing.T) {
	for cc, want := range map[string]string{
		"DE":   "de.windscribe.com",
		"GB":   "uk.windscribe.com",
		"gb":   "uk.windscribe.com",
		"CH":   "ch.windscribe.com",
		"":     "",
		"AUTO": "",
	} {
		if got := wsIkev2Gateway(cc); got != want {
			t.Fatalf("gateway(%q) = %q, want %q", cc, got, want)
		}
	}
}

// The separate mobile-session proof must use each session only
// for its own credential class and expose exactly two booleans.
func TestWSCredentialEqualityProof(t *testing.T) {
	var proxySession, ikev2Session string
	proof, err := wsCredentialEqualityProof(
		"extension-session", "mobile-session",
		func(session string) (string, string, error) {
			proxySession = session
			return "same-user", "proxy-pass", nil
		},
		func(session string) (string, string, error) {
			ikev2Session = session
			return "same-user", "ikev2-pass", nil
		})
	if err != nil {
		t.Fatal(err)
	}
	if proxySession != "extension-session" || ikev2Session != "mobile-session" {
		t.Fatalf("sessions crossed: proxy=%q ikev2=%q", proxySession, ikev2Session)
	}
	if !proof.UsernameEqual || proof.PasswordEqual {
		t.Fatalf("proof = %+v, want username true/password false", proof)
	}
	encoded, err := json.Marshal(proof)
	if err != nil {
		t.Fatal(err)
	}
	var fields map[string]any
	if err := json.Unmarshal(encoded, &fields); err != nil {
		t.Fatal(err)
	}
	if len(fields) != 2 {
		t.Fatalf("proof fields = %v, want exactly two booleans", fields)
	}
	for _, forbidden := range []string{
		"extension-session", "mobile-session", "same-user",
		"proxy-pass", "ikev2-pass",
	} {
		if strings.Contains(string(encoded), forbidden) {
			t.Fatalf("proof leaked %q in %s", forbidden, encoded)
		}
	}
}

func TestWSCredentialEqualityProofRejectsNonMobileInput(t *testing.T) {
	called := false
	fetch := func(string) (string, string, error) {
		called = true
		return "user", "pass", nil
	}
	for _, tc := range [][2]string{
		{"", "mobile-session"},
		{"extension-session", ""},
		{"same-session", "same-session"},
	} {
		called = false
		if _, err := wsCredentialEqualityProof(tc[0], tc[1], fetch, fetch); err == nil {
			t.Fatalf("sessions %q/%q unexpectedly accepted", tc[0], tc[1])
		}
		if called {
			t.Fatalf("fetcher called for invalid sessions %q/%q", tc[0], tc[1])
		}
	}
}
