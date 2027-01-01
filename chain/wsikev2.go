package main

// Windscribe IKEv2 profile fetch.
//
// The app drives Android's built-in IKEv2 (VpnManager platform
// profile, UDP 500 then NAT-T 4500 by the OS) instead of the
// chain SOCKS exit, so this mode hands the app the account's
// IKEv2 credential pair plus two gateway forms to try, bounded:
//
//  1. Country gateway (v2.37, Alireza's Muse finding, verified
//     against the official source + manual guide): the official
//     app is strongSwan, not the system profile — gateway =
//     node IP, Remote ID = node hostname, strict proposal
//     aes256gcm16-sha256-ecp384, Let's Encrypt server cert
//     (Android-App VPNProfileCreator.kt). The simple system
//     profile has no gateway/Remote-ID separation, and the node
//     hostname does not resolve to the node's IKEv2 IP, so
//     v2.36's hostname-only profile failed fast on every try.
//     Windscribe's own native-client guide instead uses a
//     country gateway host under windscribe.com
//     (de.windscribe.com, uk.windscribe.com) with the system CA
//     and IPSec identifier = Username = the IKEv2 username.
//  2. Node-IP exact form (API 33+ IkeTunnelConnectionParams):
//     serverAddr = node `ip`, remote identification = node
//     hostname, local identification = username — the official
//     strongSwan fields, as far as the platform allows (it has
//     no ECP-384 DH group, so proposals stay platform defaults).
//
// Credential classes (v2.35): ServerCredentials without a type
// is the browser-extension HTTPS-proxy pair; wsnet asks
// type=ikev2 for IKEv2 and type=openvpn for OpenVPN. The
// in-app type=ikev2 pair is issued to free accounts too; only
// the manual config-generator pair is Pro/Build-a-Plan.
// Response is base64 username/password, decoded once, exactly
// like the official app. Credentials travel on stdin/stdout
// tagged lines only, never argv/log; the pair is cached 24h
// in the private 0600 connect cache (same file as the proxy
// pair) so a connect does not bring WARP up just to fetch a
// profile (v2.37: ~5s per attempt before).
//
// Hostnames/IPs come from the mob-v2 list (real Windscribe
// nodes, same list AmneziaWG uses), NOT the firefox list —
// those are totallyacdn.com TCP-proxy hosts. Cached WG hosts
// are reused when they carry the IKEv2 IP; a fresh list is
// saved back into the WG cache section (merge-safe).

import (
	"crypto/subtle"
	"errors"
	"log"
	"strings"
	"sync"
	"time"
)

// wsIkev2Gateway is the country gateway host of Windscribe's
// native IKEv2 guide: lowercase country under windscribe.com,
// with GB served as uk.
func wsIkev2Gateway(country string) string {
	cc := strings.ToLower(strings.TrimSpace(country))
	if cc == "gb" {
		cc = "uk"
	}
	if len(cc) != 2 {
		return ""
	}
	return cc + ".windscribe.com"
}

const wsIkev2CredCacheTTL = 24 * time.Hour

// wsCredentialProofInput carries two already-issued sessions on
// stdin only. Neither session is logged, cached, or echoed.
type wsCredentialProofInput struct {
	ExtensionSession string `json:"extension_session"`
	MobileSession    string `json:"mobile_session"`
}

// wsCredentialProof is intentionally the complete result shape:
// equality booleans only, never credential values or lengths.
type wsCredentialProof struct {
	UsernameEqual bool `json:"username_equal"`
	PasswordEqual bool `json:"password_equal"`
}

type wsCredentialFetcher func(session string) (string, string, error)

func wsCredentialEqual(a, b string) bool {
	if len(a) != len(b) {
		return false
	}
	return subtle.ConstantTimeCompare([]byte(a), []byte(b)) == 1
}

// wsCredentialEqualityProof fetches the no-type proxy pair with
// the extension session and the type=ikev2 pair with a distinct
// mobile session, then compares them in memory. It writes no
// cache and logs no credential/session material. Requiring two
// distinct sessions prevents an extension-session fallback from
// being misreported as a mobile-session proof.
func wsCredentialEqualityProof(extensionSession, mobileSession string,
	fetchProxy, fetchIkev2 wsCredentialFetcher) (wsCredentialProof, error) {
	if extensionSession == "" || mobileSession == "" {
		return wsCredentialProof{}, errors.New(
			"credential proof requires extension and mobile sessions")
	}
	if wsCredentialEqual(extensionSession, mobileSession) {
		return wsCredentialProof{}, errors.New(
			"credential proof requires a distinct mobile session")
	}
	proxyUser, proxyPass, err := fetchProxy(extensionSession)
	if err != nil {
		return wsCredentialProof{}, err
	}
	ikev2User, ikev2Pass, err := fetchIkev2(mobileSession)
	if err != nil {
		return wsCredentialProof{}, err
	}
	if proxyUser == "" || proxyPass == "" || ikev2User == "" || ikev2Pass == "" {
		return wsCredentialProof{}, errors.New(
			"credential proof received an incomplete credential pair")
	}
	return wsCredentialProof{
		UsernameEqual: wsCredentialEqual(proxyUser, ikev2User),
		PasswordEqual: wsCredentialEqual(proxyPass, ikev2Pass),
	}, nil
}

// runWSIkev2CredentialProof is a standalone diagnostic mode. Its
// only stdout result is:
//
//	[ws-ikev2-credential-proof] {"username_equal":...,"password_equal":...}
func runWSIkev2CredentialProof(upstream string) error {
	var in wsCredentialProofInput
	if err := readStdinJSON(&in); err != nil {
		return err
	}
	proof, err := wsCredentialEqualityProof(
		in.ExtensionSession, in.MobileSession,
		func(session string) (string, string, error) {
			return wsProxyCreds(upstream, session)
		},
		func(session string) (string, string, error) {
			return wsIkev2Creds(upstream, session)
		})
	if err != nil {
		return err
	}
	emitJSON("ws-ikev2-credential-proof", proof)
	return nil
}

// runWSIkev2Profile reads {session, country, server, cache_file}
// on stdin and emits one [ws-ikev2] JSON line: {hostname,
// ikev2_ip, gateway, country, city, username, password}.
func runWSIkev2Profile(upstream string) error {
	var in wsLoginInput
	if err := readStdinJSON(&in); err != nil {
		return err
	}
	if in.Session == "" {
		return errors.New("نشست Windscribe خالی است — دوباره وارد شو")
	}
	want := strings.ToUpper(strings.TrimSpace(in.Country))
	cache, _ := wsLoadCacheRaw(in.CacheFile)

	// Cache-first: fresh credential + cached WG hosts carrying
	// the IKEv2 IP means zero network (and zero WARP) here.
	user, pass := cache.Ikev2User, cache.Ikev2Pass
	credFresh := cache.Ikev2CredV >= 2 && user != "" && pass != "" &&
		time.Since(time.Unix(cache.Ikev2At, 0)) < wsIkev2CredCacheTTL
	var hosts []wsWGHost
	if cache.WG != nil {
		hosts = cache.WG.Hosts
	}
	hostsUsable := false
	for _, h := range hosts {
		if h.Ikev2IP != "" && (want == "" || want == "AUTO" || h.Country == want) {
			hostsUsable = true
			break
		}
	}

	plan := cache.Plan
	if !credFresh || !hostsUsable {
		// Fetch what is missing in parallel; the plan call also
		// re-checks quota/ban before any attempt.
		var wg sync.WaitGroup
		var planErr, credErr, listErr error
		var freshHosts []wsWGHost
		wg.Add(1)
		go func() {
			defer wg.Done()
			plan, planErr = wsAccountPlan(upstream, in.Session)
		}()
		if !credFresh {
			wg.Add(1)
			go func() {
				defer wg.Done()
				user, pass, credErr = wsIkev2Creds(upstream, in.Session)
			}()
		}
		wg.Wait()
		if planErr != nil {
			return planErr
		}
		if lerr := plan.limitError(); lerr != nil {
			return lerr
		}
		if credErr != nil {
			return credErr
		}
		if !credFresh {
			wsSaveCache(in.CacheFile, wsCache{
				Ikev2User: user, Ikev2Pass: pass,
				Ikev2At: time.Now().Unix(), Ikev2CredV: 2,
			})
		}
		if !hostsUsable {
			freshHosts, listErr = wsWGServerList(upstream, plan.Premium)
			if listErr == nil {
				hosts = freshHosts
				// Persist (merge-safe: registration/last-good/
				// port stats survive) so the next connect is
				// cache-first.
				wsSaveCache(in.CacheFile, wsCache{
					WG: &wsWGCache{Hosts: freshHosts, Premium: plan.Premium},
				})
			} else {
				log.Printf("[windscribe] ikev2 server list failed (%v); trying cache", listErr)
			}
		}
	} else if lerr := plan.limitError(); lerr != nil {
		return lerr
	}

	cands := wsWGCandidates(hosts, want)
	if len(cands) == 0 {
		// Last resort: cached TCP hosts minus totallyacdn, for
		// the country-gateway form only (no node IP known).
		for _, h := range cache.Hosts {
			if strings.HasSuffix(strings.ToLower(h.Hostname), ".totallyacdn.com") {
				continue
			}
			if want != "" && want != "AUTO" && h.Country != want {
				continue
			}
			cands = append(cands, wsWGHost{
				Country: h.Country, City: h.City,
				Hostname: h.Hostname, Health: h.Load,
			})
		}
	}
	if len(cands) == 0 {
		return errors.New("برای IKEv2 سرور Windscribe پیدا نشد — کشور را عوض کن")
	}
	// Pinned server first, same-country fallback after (the
	// location-sheet contract every other path keeps).
	if pin := strings.ToLower(strings.TrimSpace(in.Server)); pin != "" {
		for i, h := range cands {
			if strings.ToLower(h.Hostname) == pin && i > 0 {
				cands = append([]wsWGHost{h},
					append(cands[:i], cands[i+1:]...)...)
				break
			}
		}
	}
	h := cands[0]
	gateway := wsIkev2Gateway(h.Country)
	// Diagnostic booleans/lengths only — never the credential.
	// equals_proxy_pair=true would prove the API ignored
	// type=ikev2 for this (extension-type) session.
	log.Printf("[windscribe] ikev2 profile host=%s ikev2_ip=%s gateway=%s country=%s premium=%v credential=type-ikev2-mobile-request source=%s user_len=%d username_equal_proxy=%v password_equal_proxy=%v (values not logged)",
		h.Hostname, h.Ikev2IP, gateway, h.Country, plan.Premium,
		map[bool]string{true: "cache", false: "fresh"}[credFresh],
		len(user), cache.User != "" && user == cache.User,
		cache.Pass != "" && pass == cache.Pass)
	emitJSON("ws-ikev2", map[string]any{
		"hostname": h.Hostname,
		"ikev2_ip": h.Ikev2IP,
		"gateway":  gateway,
		"country":  h.Country,
		"city":     h.City,
		"premium":  plan.Premium,
		"username": user,
		"password": pass,
	})
	return nil
}
