package main

import (
	"bytes"
	"encoding/base64"
	"math/rand"
	"strings"
	"testing"
)

// Vectors from ProtonMail/go-srp (MIT) srp_test.go: username
// jakubqa, password abc123, salt yKlc5/CvObfoiw==, auth version 4,
// deterministic RandReader = math/rand source 42.
const (
	srpTestServerEphemeral = "l13IQSVFBEV0ZZREuRQ4ZgP6OpGiIfIjbSDYQG3Yp39FkT2B/k3n1ZhwqrAdy+qvPPFq/le0b7UDtayoX4aOTJihoRvifas8Hr3icd9nAHqd0TUBbkZkT6Iy6UpzmirCXQtEhvGQIdOLuwvy+vZWh24G2ahBM75dAqwkP961EJMh67/I5PA5hJdQZjdPT5luCyVa7BS1d9ZdmuR0/VCjUOdJbYjgtIH7BQoZs+KacjhUN8gybu+fsycvTK3eC+9mCN2Y6GdsuCMuR3pFB0RF9eKae7cA6RbJfF1bjm0nNfWLXzgKguKBOeF3GEAsnCgK68q82/pq9etiUDizUlUBcA=="
	srpTestServerProof     = "SLCSIClioSAtozauZZzcJuVPyY+MjnxfJSgEe9y6RafgjlPqnhQTZclRKPGsEhxVyWan7PIzhL+frPyZNaE1QaV5zbqz1yf9RXpGyTjZwU3FuVCJpkhp6iiCK3Wd2SemxawFXC06dgAdJ7I3HKvfkXeMANOUUh5ofjnJtXg42OGp4x1lKoFcH+IbB/CvRNQCmRTyhOiBJmZyUFwxHXLT/h+PlD0XSehcyybIIBIsscQ7ZPVPxQw4BqlqoYzTjjXPJxLxeQUQm2g9bPzT+izuR0VOPDtjt+dXrWny90k2nzS0Bs2YvNIqbJn1aQwFZr42p/O1I9n5S3mYtMgGk/7b1g=="
	srpTestClientProof     = "Qb+1+jEqHRqpJ3nEJX2FEj0kXgCIWHngO0eT4R2Idkwke/ceCIUmQa0RfTYU53ybO1AVergtb7N0W/3bathdHT9FAHhy0vDGQDg/yPnuUneqV76NuU+pQHnO83gcjmZjDq/zvRRSD7dtIORRK97xhdR9W9bG5XRGr2c9Zev40YVcXgUiNUG/0zHSKQfEhUpMKxdauKtGC+dZnZzU6xaU0qvulYEsraawurRf0b1VXwohM6KE52Fj5xlS2FWZ3Mg0WIOC5KW5ziI6QirEUDK2pH/Rxvu4HcW9aMuppUmHk9Bm6kdg99o3vl0G7OgmEI7y6iyEYmXqH44XGORJ2sDMxQ=="
	srpTestSignedModulus   = "-----BEGIN PGP SIGNED MESSAGE-----\nHash: SHA256\n\n" +
		protonSRPModulusB64 +
		"\n-----BEGIN PGP SIGNATURE-----\nVersion: ProtonMail\n\nwl4EARYIABAFAlwB1j0JEDUFhcTpUY8mAAD8CgEAnsFnF4cF0uSHKkXa1GIa\n=q6vu\n-----END PGP SIGNATURE-----"
)

func TestProtonSRPProofsVector(t *testing.T) {
	modulus, err := parseSignedModulus(srpTestSignedModulus)
	if err != nil {
		t.Fatal(err)
	}
	salt, _ := base64.StdEncoding.DecodeString("yKlc5/CvObfoiw==")
	hashed, err := srpHashPassword(4, "jakubqa", []byte("abc123"), salt, modulus)
	if err != nil {
		t.Fatal(err)
	}
	serverEph, _ := base64.StdEncoding.DecodeString(srpTestServerEphemeral)
	old := protonSRPRand
	protonSRPRand = rand.New(rand.NewSource(42))
	defer func() { protonSRPRand = old }()
	proofs, err := srpGenerateProofs(hashed, modulus, serverEph)
	if err != nil {
		t.Fatal(err)
	}
	wantClient, _ := base64.StdEncoding.DecodeString(srpTestClientProof)
	wantServer, _ := base64.StdEncoding.DecodeString(srpTestServerProof)
	if !bytes.Equal(proofs.clientProof, wantClient) {
		t.Fatalf("client proof mismatch:\n got %s\nwant %s",
			base64.StdEncoding.EncodeToString(proofs.clientProof),
			srpTestClientProof)
	}
	if !bytes.Equal(proofs.expectedServerProof, wantServer) {
		t.Fatalf("server proof mismatch:\n got %s\nwant %s",
			base64.StdEncoding.EncodeToString(proofs.expectedServerProof),
			srpTestServerProof)
	}
}

func TestParseSignedModulusRejectsOther(t *testing.T) {
	other := strings.Replace(srpTestSignedModulus, "W2z5", "AAAA", 1)
	if _, err := parseSignedModulus(other); err == nil {
		t.Fatal("expected modulus pin rejection")
	}
}

func TestSRPHashPasswordVersionGate(t *testing.T) {
	if _, err := srpHashPassword(2, "u", []byte("p"),
		make([]byte, 10), make([]byte, 256)); err == nil {
		t.Fatal("expected unsupported version error")
	}
}
