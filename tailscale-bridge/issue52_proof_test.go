package tsbridge

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"math/big"
	"net"
	"strings"
	"sync"
	"testing"
	"time"
)

// testCAAndLeafDNS issues a leaf valid for the given DNS names and IPs
// (issue #52 proof: registrar identity binding needs a named endpoint).
func testCAAndLeafDNS(t *testing.T, dns []string, ips []net.IP) (tls.Certificate, *x509.CertPool, []byte) {
	t.Helper()
	caKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	caTpl := &x509.Certificate{
		SerialNumber:          big.NewInt(1),
		Subject:               pkix.Name{CommonName: "test-ca-52"},
		NotBefore:             time.Now().Add(-time.Hour),
		NotAfter:              time.Now().Add(time.Hour),
		IsCA:                  true,
		BasicConstraintsValid: true,
		KeyUsage:              x509.KeyUsageCertSign,
	}
	caDER, err := x509.CreateCertificate(rand.Reader, caTpl, caTpl, &caKey.PublicKey, caKey)
	if err != nil {
		t.Fatal(err)
	}
	caCert, err := x509.ParseCertificate(caDER)
	if err != nil {
		t.Fatal(err)
	}
	leafKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	leafTpl := &x509.Certificate{
		SerialNumber: big.NewInt(2),
		Subject:      pkix.Name{CommonName: dns[0]},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		DNSNames:     dns,
		IPAddresses:  ips,
	}
	leafDER, err := x509.CreateCertificate(rand.Reader, leafTpl, caCert, &leafKey.PublicKey, caKey)
	if err != nil {
		t.Fatal(err)
	}
	leafKeyDER, err := x509.MarshalECPrivateKey(leafKey)
	if err != nil {
		t.Fatal(err)
	}
	cert, err := tls.X509KeyPair(
		pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: leafDER}),
		pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: leafKeyDER}),
	)
	if err != nil {
		t.Fatal(err)
	}
	pool := x509.NewCertPool()
	if !pool.AppendCertsFromPEM(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: caDER})) {
		t.Fatal("CA PEM not appended")
	}
	return cert, pool, pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: caDER})
}

// issue52Registrar counts SIP frames per Call-ID so the proof can assert
// exactly-once delivery (no duplicate registration, no duplicate call).
type issue52Registrar struct {
	mu        sync.Mutex
	regs      map[string]int
	invites   map[string]int
	byes      map[string]int
	reinvites map[string]int
	reg600    int
	regZero   int
	frames    []string
}

func newIssue52Registrar() *issue52Registrar {
	return &issue52Registrar{
		regs:      map[string]int{},
		invites:   map[string]int{},
		byes:      map[string]int{},
		reinvites: map[string]int{},
	}
}

func (r *issue52Registrar) record(frame string) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.frames = append(r.frames, frame)
	cid := callIDOf(frame)
	switch {
	case strings.Contains(frame, "REGISTER"):
		r.regs[cid]++
		if strings.Contains(frame, "Expires: 600") {
			r.reg600++
		}
		if strings.Contains(frame, "expires=0") || strings.Contains(frame, "Expires: 0") {
			r.regZero++
		}
	case strings.Contains(frame, "INVITE"):
		if strings.Contains(frame, "CSeq: 1 INVITE") {
			r.invites[cid]++
		}
		if strings.Contains(frame, "CSeq: 2 INVITE") {
			r.reinvites[cid]++
		}
	case strings.Contains(frame, "BYE"):
		r.byes[cid]++
	}
}

func (r *issue52Registrar) count(kind, cid string) int {
	r.mu.Lock()
	defer r.mu.Unlock()
	switch kind {
	case "reg":
		return r.regs[cid]
	case "invite":
		return r.invites[cid]
	case "bye":
		return r.byes[cid]
	case "reinvite":
		return r.reinvites[cid]
	}
	return 0
}

func (r *issue52Registrar) received() int {
	r.mu.Lock()
	defer r.mu.Unlock()
	return len(r.frames)
}

func (r *issue52Registrar) register600() int {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.reg600
}

func (r *issue52Registrar) registerZero() int {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.regZero
}

// TestRedactSocksUsernameEdgeShapes pins the ccpump #875 defect-3 shapes:
// usernames containing ':' or '->' must be fully redacted.
func TestRedactSocksUsernameEdgeShapes(t *testing.T) {
	cases := []struct{ in, want string }{
		{"socks:proxy.example:1080:alice->registrar.example:5061",
			"socks:proxy.example:1080:<redacted>->registrar.example:5061"},
		{"socks:proxy.example:1080:alice:bob->registrar.example:5061",
			"socks:proxy.example:1080:<redacted>->registrar.example:5061"},
		{"socks:proxy.example:1080:alice->x->registrar.example:5061",
			"socks:proxy.example:1080:<redacted>->registrar.example:5061"},
		{"socks:[2001:db8::1]:1080:alice->registrar.example:5061",
			"socks:[2001:db8::1]:1080:<redacted>->registrar.example:5061"},
		{"socks:proxy.example:1080:->registrar.example:5061",
			"socks:proxy.example:1080:<redacted>->registrar.example:5061"},
		{"socks:proxy.example:1080->registrar.example:5061",
			"socks:proxy.example:1080->registrar.example:5061"},
		{"socksturn:abc123:1080->registrar.example:5061",
			"socksturn:abc123:1080->registrar.example:5061"},
	}
	for _, tc := range cases {
		if got := redactSocksUsername(tc.in); got != tc.want {
			t.Errorf("redactSocksUsername(%q) = %q, want %q", tc.in, got, tc.want)
		}
	}
}
