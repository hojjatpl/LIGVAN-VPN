package main

// Paid/free Proton account login (SRP), separate from the guest
// credentialless flow. The account session lives in its own state
// directory (app passes proton-account/), so a failed or removed
// account login can never destroy the working guest session, and
// vice versa. Credentials arrive on stdin only — never argv, never
// the log. The password itself is never sent: Proton SRP proves
// knowledge of it (bcrypt + expandHash, SRP-6a variant, little-endian
// 2048-bit group, generator 2), following ProtonMail/go-srp (MIT).
// The modulus is pinned to Proton's published production modulus
// instead of verifying its PGP clear-signature (no OpenPGP dep);
// a different modulus is refused honestly. After login the normal
// /vpn/v2 MaxTier drives the server directory, so a paid account
// automatically gets its paid-tier servers (collectNodes filters
// Tier > MaxTier); a free account gets tier 0 exactly like guest.

import (
	"bytes"
	"crypto/rand"
	"crypto/sha512"
	"crypto/subtle"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"math/big"
	"os"
	"strings"

	"golang.org/x/crypto/blowfish"
)

// Proton's published SRP modulus (little-endian bytes, base64),
// clear-signed by proton@srp.modulus in the auth/info response.
const protonSRPModulusB64 = "W2z5HBi8RvsfYzZTS7qBaUxxPhsfHJFZpu3Kd6s1JafNrCCH9rfvPLrfuqocxWPgWDH2R8neK7PkNvjxto9TStuY5z7jAzWRvFWN9cQhAKkdWgy0JY6ywVn22+HFpF4cYesHrqFIKUPDMSSIlWjBVmEJZ/MusD44ZT29xcPrOqeZvwtCffKtGAIjLYPZIEbZKnDM1Dm3q2K/xS5h+xdhjnndhsrkwm9U9oyA2wxzSXFL+pdfj2fOdRwuR5nW0J2NFrq3kJjkRmpO/Genq1UW+TEknIWAb6VzJJJA244K/H8cnSx2+nSNZO3bbo6Ys228ruV9A8m6DhxmS+bihN3ttQ=="

var protonSRPRand io.Reader = rand.Reader

func srpExpandHash(data []byte) []byte {
	out := make([]byte, 0, 256)
	for i := byte(0); i < 4; i++ {
		part := sha512.Sum512(append(append([]byte{}, data...), i))
		out = append(out, part[:]...)
	}
	return out
}

var bcryptB64 = base64.NewEncoding(
	"./ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789").
	WithPadding(base64.NoPadding)

// bcryptFixedSalt reproduces ProtonMail/bcrypt HashBytes with the
// "$2y$10$"+encodedSalt prefix: full 60-char hash string bytes.
// x/crypto/bcrypt has no fixed-salt API, so the expensive setup is
// done directly on x/crypto/blowfish (same algorithm).
func bcryptFixedSalt(password []byte, encodedSalt string) ([]byte, error) {
	if len(encodedSalt) != 22 {
		return nil, errors.New("proton srp: bad bcrypt salt length")
	}
	salt, err := bcryptB64.DecodeString(encodedSalt)
	if err != nil || len(salt) != 16 {
		return nil, errors.New("proton srp: bad bcrypt salt")
	}
	ckey := append(append([]byte{}, password...), 0)
	c, err := blowfish.NewSaltedCipher(ckey, salt)
	if err != nil {
		return nil, err
	}
	for i := 0; i < 1<<10; i++ {
		blowfish.ExpandKey(ckey, c)
		blowfish.ExpandKey(salt, c)
	}
	cipherData := []byte("OrpheanBeholderScryDoubt")
	for i := 0; i < 24; i += 8 {
		for j := 0; j < 64; j++ {
			c.Encrypt(cipherData[i:i+8], cipherData[i:i+8])
		}
	}
	hash := bcryptB64.EncodeToString(cipherData[:23])
	return []byte("$2y$10$" + encodedSalt + hash), nil
}

func srpHashPassword(version int, username string, password, salt, modulus []byte) ([]byte, error) {
	if version != 3 && version != 4 {
		return nil, fmt.Errorf("proton srp: unsupported auth version %d "+
			"(only 3/4; sign in once on proton.me to upgrade the account)", version)
	}
	encodedSalt := bcryptB64.EncodeToString(
		append(append([]byte{}, salt...), []byte("proton")...))
	crypted, err := bcryptFixedSalt(password, encodedSalt)
	if err != nil {
		return nil, err
	}
	return srpExpandHash(append(crypted, modulus...)), nil
}

func srpToInt(le []byte) *big.Int {
	rev := make([]byte, len(le))
	for i, b := range le {
		rev[len(le)-1-i] = b
	}
	return new(big.Int).SetBytes(rev)
}

func srpFromInt(num *big.Int) []byte {
	arr := num.Bytes()
	out := make([]byte, 256)
	for i := 0; i < len(arr) && i < 256; i++ {
		out[len(arr)-1-i] = arr[i]
	}
	return out
}

type srpProofs struct {
	clientEphemeral, clientProof, expectedServerProof []byte
}

// srpGenerateProofs is Proton's SRP-6a client side. All wire
// integers are little-endian 256-byte values.
func srpGenerateProofs(hashedPassword, modulusBytes, serverEphemeral []byte) (*srpProofs, error) {
	modulus := srpToInt(modulusBytes)
	serverEph := srpToInt(serverEphemeral)
	generator := big.NewInt(2)
	modulusMinusOne := new(big.Int).Sub(modulus, big.NewInt(1))
	if modulus.BitLen() != 2048 || modulus.Bit(0) != 1 ||
		modulus.Bit(1) != 1 || modulus.Bit(2) != 0 {
		return nil, errors.New("proton srp: modulus is not the 2048-bit 3-mod-8 group")
	}
	if serverEph.Cmp(big.NewInt(1)) <= 0 ||
		serverEph.Cmp(modulusMinusOne) >= 0 {
		return nil, errors.New("proton srp: server ephemeral out of bounds")
	}
	half := new(big.Int).Rsh(modulus, 1)
	if !half.ProbablyPrime(10) ||
		new(big.Int).Exp(generator, half, modulus).Cmp(modulusMinusOne) != 0 {
		return nil, errors.New("proton srp: modulus is not a safe prime")
	}
	// Client secret/ephemeral; secret in (4096, N-1) like go-srp.
	var secret *big.Int
	var clientEphBytes []byte
	for {
		s, err := rand.Int(protonSRPRand, modulusMinusOne)
		if err != nil {
			return nil, err
		}
		if s.Cmp(big.NewInt(4096)) <= 0 {
			continue
		}
		secret = s
		clientEphBytes = srpFromInt(new(big.Int).Exp(generator, secret, modulus))
		break
	}
	scramble := srpToInt(srpExpandHash(
		append(append([]byte{}, clientEphBytes...), serverEphemeral...)))
	if scramble.Sign() == 0 {
		return nil, errors.New("proton srp: zero scramble parameter")
	}
	multiplier := srpToInt(srpExpandHash(append(
		srpFromInt(generator), modulusBytes...)))
	multiplier.Mod(multiplier, modulus)
	if multiplier.Cmp(big.NewInt(1)) <= 0 ||
		multiplier.Cmp(modulusMinusOne) >= 0 {
		return nil, errors.New("proton srp: multiplier out of bounds")
	}
	hashed := srpToInt(hashedPassword)
	// base = B - k*g^x (mod N); exponent = a + u*x (mod N-1)
	base := new(big.Int).Exp(generator, hashed, modulus)
	base.Mul(base, multiplier).Mod(base, modulus)
	base.Sub(serverEph, base).Mod(base, modulus)
	exponent := new(big.Int).Mul(scramble, hashed)
	exponent.Add(exponent, secret).Mod(exponent, modulusMinusOne)
	shared := srpFromInt(new(big.Int).Exp(base, exponent, modulus))
	clientProof := srpExpandHash(bytes.Join(
		[][]byte{clientEphBytes, serverEphemeral, shared}, nil))
	serverProof := srpExpandHash(bytes.Join(
		[][]byte{clientEphBytes, clientProof, shared}, nil))
	return &srpProofs{clientEphBytes, clientProof, serverProof}, nil
}

// parseSignedModulus extracts the base64 modulus from Proton's PGP
// clear-signed message and pins it to the published production one.
func parseSignedModulus(signed string) ([]byte, error) {
	lines := strings.Split(strings.ReplaceAll(signed, "\r\n", "\n"), "\n")
	var b64 string
	for _, line := range lines {
		line = strings.TrimSpace(line)
		if strings.HasPrefix(line, "-----BEGIN PGP SIGNATURE-----") {
			break
		}
		if len(line) > 100 && !strings.Contains(line, " ") &&
			!strings.Contains(line, ":") {
			b64 = line
		}
	}
	if b64 == "" {
		// Some responses carry the raw base64 without clear-sign.
		b64 = strings.TrimSpace(signed)
	}
	if b64 != protonSRPModulusB64 {
		return nil, errors.New("proton srp: modulus does not match " +
			"Proton's published modulus — refusing to log in")
	}
	return base64.StdEncoding.DecodeString(b64)
}

type protonLoginInput struct {
	Username string `json:"username"`
	Password string `json:"password"`
	TOTP     string `json:"totp"`
}

// accountLogin runs SRP login and, on success, finalizes exactly
// like guestSetup (scopes, /vpn/v2 MaxTier, server directory) so
// paid-tier servers appear. State is saved only after the server
// proof verifies; any failure leaves the previous account/guest
// state untouched. Error strings carry stable markers the app
// maps to UI: "proton-2fa-required", "proton-fido2-only".
func (a *protonAPI) accountLogin(username, password, totp string) error {
	a.ensureIdentity()
	username = strings.TrimSpace(username)
	if username == "" || password == "" {
		return errors.New("proton login: username and password required")
	}
	// Unauthenticated session first, like the official apps and
	// our guest flow; kept in memory until login fully succeeds.
	log.Printf("[proton] stage=account_anonymous_session")
	a.state.UID, a.state.AccessToken, a.state.RefreshToken = "", "", ""
	resp, err := a.request("POST", "/auth/v4/sessions",
		a.dev.payload(false), "account_anonymous_session")
	if err == nil {
		err = a.acceptSessionMemory(resp)
	}
	if err != nil {
		return err
	}
	log.Printf("[proton] stage=account_auth_info")
	info, err := a.request("POST", "/auth/v4/info",
		map[string]interface{}{"Username": username}, "account_auth_info")
	if err != nil {
		return err
	}
	version := int(num(info["Version"]))
	modulusStr, _ := info["Modulus"].(string)
	serverEphB64, _ := info["ServerEphemeral"].(string)
	saltB64, _ := info["Salt"].(string)
	srpSession, _ := info["SRPSession"].(string)
	if modulusStr == "" || serverEphB64 == "" || srpSession == "" {
		return errors.New("proton login: auth info response incomplete")
	}
	modulus, err := parseSignedModulus(modulusStr)
	if err != nil {
		return err
	}
	salt, err := base64.StdEncoding.DecodeString(saltB64)
	if err != nil {
		return errors.New("proton login: bad salt in auth info")
	}
	serverEph, err := base64.StdEncoding.DecodeString(serverEphB64)
	if err != nil || len(serverEph) != 256 {
		return errors.New("proton login: bad server ephemeral in auth info")
	}
	hashed, err := srpHashPassword(version, username,
		[]byte(password), salt, modulus)
	if err != nil {
		return err
	}
	proofs, err := srpGenerateProofs(hashed, modulus, serverEph)
	if err != nil {
		return err
	}
	log.Printf("[proton] stage=account_auth")
	body := map[string]interface{}{
		"Username":        username,
		"ClientEphemeral": base64.StdEncoding.EncodeToString(proofs.clientEphemeral),
		"ClientProof":     base64.StdEncoding.EncodeToString(proofs.clientProof),
		"SRPSession":      srpSession,
	}
	if payload, ok := a.dev.payload(true)["Payload"]; ok {
		body["Payload"] = payload
	}
	auth, err := a.request("POST", "/auth/v4", body, "account_auth")
	if err != nil {
		return err
	}
	serverProofB64, _ := auth["ServerProof"].(string)
	serverProof, derr := base64.StdEncoding.DecodeString(serverProofB64)
	if derr != nil || subtle.ConstantTimeCompare(
		serverProof, proofs.expectedServerProof) != 1 {
		return errors.New("proton login: server proof mismatch — " +
			"refusing the session")
	}
	if err := a.acceptSessionMemory(auth); err != nil {
		return err
	}
	// Second factor: bit 1 = TOTP, bit 2 = FIDO2.
	if twoFA, ok := auth["2FA"].(map[string]interface{}); ok {
		enabled := int(num(twoFA["Enabled"]))
		if enabled != 0 {
			if enabled&1 == 0 {
				return errors.New("proton-fido2-only: this account " +
					"requires a security key, which LIGVAN cannot use yet")
			}
			if strings.TrimSpace(totp) == "" {
				return errors.New("proton-2fa-required")
			}
			log.Printf("[proton] stage=account_2fa")
			if _, err := a.request("POST", "/auth/v4/2fa",
				map[string]interface{}{"TwoFactorCode": strings.TrimSpace(totp)},
				"account_2fa"); err != nil {
				return err
			}
		}
	}
	a.state.Username = username
	a.state.Account = true
	// New session = new identity for certificates; drop any cert
	// minted under a previous session in this directory.
	a.state.CertPEM, a.state.CertExpiry, a.state.CertRefresh = "", 0, 0
	a.state.Servers, a.state.ServersAt = nil, 0
	if err := a.saveState(); err != nil {
		return err
	}
	log.Printf("[proton] account-login-ok")
	return a.finalizeSession()
}

// finalizeSession is the shared tail of guestSetup/accountLogin:
// scopes, VPN permission + MaxTier, server directory refresh.
func (a *protonAPI) finalizeSession() error {
	log.Printf("[proton] stage=session_scopes")
	if _, err := a.request("GET", "/auth/v4/scopes", nil, "session_scopes"); err != nil {
		return err
	}
	log.Printf("[proton] stage=vpn_permissions")
	resp, err := a.request("GET", "/vpn/v2", nil, "vpn_permissions")
	if err != nil {
		return err
	}
	vpn, _ := resp["VPN"].(map[string]interface{})
	if int(num(vpn["Status"])) != 1 || int(num(vpn["MaxConnect"])) < 1 ||
		int(num(resp["Delinquent"])) != 0 {
		return errors.New("proton vpn permission denied for this account")
	}
	a.state.MaxTier = int(num(vpn["MaxTier"]))
	if err := a.saveState(); err != nil {
		return err
	}
	log.Printf("[proton] max-tier=%d", a.state.MaxTier)
	return a.refreshServers()
}

func runProtonLogin(upstream, stateDir string, dev deviceContext) error {
	data, err := io.ReadAll(io.LimitReader(os.Stdin, 64*1024))
	if err != nil {
		return err
	}
	var in protonLoginInput
	if json.Unmarshal(data, &in) != nil {
		return errors.New("proton login: bad credential input")
	}
	api := newProtonAPI(upstream, stateDir, dev)
	api.loadState() // identity/seed continuity; session replaced on success
	if err := api.accountLogin(in.Username, in.Password, in.TOTP); err != nil {
		return err
	}
	fmt.Printf("[proton-account] {\"username\":%q,\"maxTier\":%d,\"servers\":%d}\n",
		api.state.Username, api.state.MaxTier, len(api.state.Servers))
	return nil
}
