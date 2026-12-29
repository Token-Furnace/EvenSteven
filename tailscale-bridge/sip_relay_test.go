package tsbridge

import (
	"bufio"
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/rsa"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"tailscale.com/tsnet"
)

// testCAAndLeaf generates a CA and a leaf certificate with IP SAN 127.0.0.1
// signed by it, returning the leaf keypair config and the CA PEM pool.
func testCAAndLeaf(t *testing.T) (tls.Certificate, *x509.CertPool) {
	t.Helper()
	return testCAAndLeafWindow(t, time.Now().Add(-time.Hour), time.Now().Add(time.Hour))
}

// testCAAndLeafWindow is testCAAndLeaf with an explicit leaf validity
// window (issue #625 Go-leg tests: expired / not-yet-valid leaves).
func testCAAndLeafWindow(t *testing.T, notBefore, notAfter time.Time) (tls.Certificate, *x509.CertPool) {
	t.Helper()
	cert, pool, _ := testCAAndLeafWindowPEM(t, notBefore, notAfter)
	return cert, pool
}

func testCAAndLeafWindowPEM(t *testing.T, notBefore, notAfter time.Time) (tls.Certificate, *x509.CertPool, []byte) {
	t.Helper()
	caKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	caTpl := &x509.Certificate{
		SerialNumber:          big.NewInt(1),
		Subject:               pkix.Name{CommonName: "test-ca"},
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
		Subject:      pkix.Name{CommonName: "127.0.0.1"},
		NotBefore:    notBefore,
		NotAfter:     notAfter,
		KeyUsage:     x509.KeyUsageDigitalSignature,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		IPAddresses:  []net.IP{net.ParseIP("127.0.0.1")},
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

func startTestTlsServer(t *testing.T, cert tls.Certificate) (addr string, accept func() (net.Conn, error), closeFn func()) {
	t.Helper()
	ln, err := tls.Listen("tcp", "127.0.0.1:0", &tls.Config{Certificates: []tls.Certificate{cert}})
	if err != nil {
		t.Fatal(err)
	}
	return ln.Addr().String(), ln.Accept, func() { _ = ln.Close() }
}

// TestRelayTLSDateFailureCode pins the Ensure* setup return codes
// (issue #625 Go leg): typed x509 date errors and Go's combined
// verdict text map to -2 (expired) / -3 (not yet valid); anything
// else stays -1. Classification only — no verification is weakened.
func TestRelayTLSDateFailureCode(t *testing.T) {
	cases := []struct {
		name string
		err  error
		want int
	}{
		{"nil", nil, -1},
		{"typed expired", x509.CertificateInvalidError{Detail: "current time 2026-06-01 is after 2026-01-01"}, -2},
		{"typed expired wrapped", fmt.Errorf("dial: %w", x509.CertificateInvalidError{Detail: "x509: certificate has expired or is not yet valid: current time 2026-06-01 is after 2026-01-01"}), -2},
		{"typed not yet valid", x509.CertificateInvalidError{Detail: "current time 2026-01-01 is before 2027-01-01"}, -3},
		{"text expired combined", errors.New("x509: certificate has expired or is not yet valid: current time 2026-06-01 00:00:00 +0000 UTC is after 2026-01-01 00:00:00 +0000 UTC"), -2},
		{"text not yet valid combined", errors.New("x509: certificate has expired or is not yet valid: current time 2026-01-01 00:00:00 +0000 UTC is before 2027-01-01 00:00:00 +0000 UTC"), -3},
		{"text expired marker only", errors.New("tls: failed to verify certificate: x509: certificate has expired"), -2},
		{"text not yet valid marker only", errors.New("tls: failed to verify certificate: x509: certificate is not yet valid"), -3},
		{"text mixed no discriminator", errors.New("x509: certificate has expired or is not yet valid"), -1},
		{"text certificate expired no has", errors.New("x509: certificate expired"), -2},
		{"text bare expired no certificate", errors.New("SIP 403 subscription expired"), -1},
		{"text password has expired", errors.New("password has expired"), -1},
		{"conn refused", errors.New("dial tcp 127.0.0.1:5061: connect: connection refused"), -1},
		{"typed other invalid", x509.CertificateInvalidError{Detail: "x509: cannot verify signature"}, -1},
	}
	for _, tc := range cases {
		if got := relayTLSDateFailureCode(tc.err); got != tc.want {
			t.Fatalf("%s: relayTLSDateFailureCode = %d, want %d", tc.name, got, tc.want)
		}
	}
}

// TestRelayTLSSetupFailureCode pins the combined setup classifier
// (issue #1116 Go leg): date classification first (-2/-3 win, so an
// expired-root + untrusted-leaf shape keeps the clock-skew code and
// date markers never map to trust), then certificate-trust failures
// map to -4 (typed UnknownAuthority, NoValidChains, defensive text
// markers); hostname/system-roots/chain-shape verify failures stay -1.
func TestRelayTLSSetupFailureCode(t *testing.T) {
	cases := []struct {
		name string
		err  error
		want int
	}{
		{"nil", nil, -1},
		{"date expired still wins", x509.CertificateInvalidError{Detail: "current time 2026-06-01 is after 2026-01-01"}, -2},
		{"date not yet valid still wins", x509.CertificateInvalidError{Detail: "current time 2026-01-01 is before 2027-01-01"}, -3},
		// date rows stay -2/-3 even when the same error also matches trust.
		{"date phrase beats wrapped unknown authority", fmt.Errorf("x509: certificate has expired or is not yet valid: current time 2026-06-01 is after 2026-01-01: %w", x509.UnknownAuthorityError{}), -2},
		{"unknown authority root expired is before keeps -3", errors.New("x509: certificate signed by unknown authority (possibly because of \"x509: certificate has expired or is not yet valid: current time 2026-01-01 is before 2027-01-01\")"), -3},
		{"typed unknown authority", x509.UnknownAuthorityError{}, -4},
		{"typed unknown authority wrapped", fmt.Errorf("dial remote tls: %w", x509.UnknownAuthorityError{}), -4},
		{"unknown authority through certificate verification error", &tls.CertificateVerificationError{Err: x509.UnknownAuthorityError{}}, -4},
		{"no valid chains reason", x509.CertificateInvalidError{Reason: x509.NoValidChains, Detail: "distrusted spki"}, -4},
		{"no valid chains wrapped", fmt.Errorf("handshake: %w", x509.CertificateInvalidError{Reason: x509.NoValidChains}), -4},
		{"no valid chains through certificate verification error", &tls.CertificateVerificationError{Err: x509.CertificateInvalidError{Reason: x509.NoValidChains}}, -4},
		{"self-signed text", errors.New("x509: certificate signed by unknown authority"), -4},
		{"verify wrapper text", errors.New("tls: failed to verify certificate: x509: certificate signed by unknown authority (possibly because of \\\"x509: certificate has expired\\\")"), -2},
		{"no valid chains text", errors.New("x509: no valid chains built: certificate signed by unknown authority"), -4},
		{"hostname mismatch stays generic", errors.New("x509: certificate is valid for sip.example.com, not registrar.example.com"), -1},
		{"legacy cn wording stays generic", errors.New("x509: certificate relies on legacy Common Name field, use SANs instead"), -1},
		{"system roots error stays generic", errors.New("x509: failed to load system roots and no roots provided"), -1},
		{"not authorized to sign zero reason stays -1", x509.CertificateInvalidError{Detail: "x509: cannot verify signature"}, -1},
		{"canot authorize chain shape stays -1", x509.CertificateInvalidError{Reason: x509.CANotAuthorizedForThisName, Detail: "name"}, -1},
		{"incompatible usage stays -1", x509.CertificateInvalidError{Reason: x509.IncompatibleUsage}, -1},
		{"conn refused stays -1", errors.New("dial tcp 127.0.0.1:5061: connect: connection refused"), -1},
		{"bare expired no certificate stays -1", errors.New("SIP 403 subscription expired"), -1},
	}
	for _, tc := range cases {
		if got := relayTLSSetupFailureCode(tc.err); got != tc.want {
			t.Fatalf("%s: relayTLSSetupFailureCode = %d, want %d", tc.name, got, tc.want)
		}
	}
}

// TestTurnAllocFailureReason pins the TURN-leg reason mapping
// (issue #625): date-classified allocation failures name the date
// cause; everything else keeps the caller's generic reason.
func TestTurnAllocFailureReason(t *testing.T) {
	expired := x509.CertificateInvalidError{Detail: "current time 2026-06-01 is after 2026-01-01"}
	notYet := x509.CertificateInvalidError{Detail: "current time 2026-01-01 is before 2027-01-01"}
	if got := turnAllocFailureReason(expired, "turn-allocate-failed"); got != "tls-cert-date-expired" {
		t.Fatalf("expired reason = %q, want tls-cert-date-expired", got)
	}
	if got := turnAllocFailureReason(fmt.Errorf("dial: %w", notYet), "turn-rebind-failed"); got != "tls-cert-date-not-yet-valid" {
		t.Fatalf("not-yet-valid reason = %q, want tls-cert-date-not-yet-valid", got)
	}
	if got := turnAllocFailureReason(errors.New("connection refused"), "turn-allocate-failed"); got != "turn-allocate-failed" {
		t.Fatalf("generic reason = %q, want turn-allocate-failed passthrough", got)
	}
	if got := turnAllocFailureReason(nil, "turn-rebind-failed"); got != "turn-rebind-failed" {
		t.Fatalf("nil reason = %q, want turn-rebind-failed passthrough", got)
	}
}

// TestTurnAuthFailureReasonClassification pins the credential/nonce
// rejection mapping (issue #598 TURN auth diagnosability): 401 and 438
// name turn-auth-failed through the allocation-failure mapper and the
// refresh-drop mapper; 403 quota/permission stays generic; wrapped and
// non-TURN errors keep passthrough behavior.
func TestTurnAuthFailureReasonClassification(t *testing.T) {
	cases := []struct {
		name string
		err  error
		auth bool
	}{
		{"401 allocate", &turnError{op: "allocate", code: 401}, true},
		{"438 refresh", &turnError{op: "refresh", code: 438}, true},
		{"438 channel-bind exhausted", &turnError{op: "channel-bind", code: 438}, true},
		{"438 create-permission exhausted", &turnError{op: "create-permission", code: 438}, true},
		{"403 quota stays generic", &turnError{op: "allocate", code: 403}, false},
		{"403 permission stays generic", &turnError{op: "refresh", code: 403}, false},
		{"wrapped 401", fmt.Errorf("refresh: %w", &turnError{op: "refresh", code: 401}), true},
		{"wrapped 438", fmt.Errorf("bind: %w", &turnError{op: "channel-bind", code: 438}), true},
		{"auth-missing stays generic", &turnError{op: "auth-missing"}, false},
		{"nil passthrough", nil, false},
		{"non-TURN error passthrough", errors.New("connection refused"), false},
	}
	for _, tc := range cases {
		want := "turn-allocate-failed"
		if tc.auth {
			want = "turn-auth-failed"
		}
		if got := turnAllocFailureReason(tc.err, "turn-allocate-failed"); got != want {
			t.Fatalf("%s: turnAllocFailureReason = %q, want %q", tc.name, got, want)
		}
		wantDrop := "turn-refresh-failed"
		if tc.auth {
			wantDrop = "turn-auth-failed"
		}
		if got := turnDropReason(tc.err, "turn-refresh-failed"); got != wantDrop {
			t.Fatalf("%s: turnDropReason = %q, want %q", tc.name, got, wantDrop)
		}
		if got := isTurnAuthError(tc.err); got != tc.auth {
			t.Fatalf("%s: isTurnAuthError = %v, want %v", tc.name, got, tc.auth)
		}
	}
}

// TestDialSocksRemoteCertDateCode drives a real setup dial against
// TLS registrars with expired / not-yet-valid leaves (issue #625 Go
// leg): the handshake failure must classify to -2 / -3 so Ensure*
// can return the dedicated clock-skew codes.
func TestDialSocksRemoteCertDateCode(t *testing.T) {
	cases := []struct {
		name      string
		notBefore time.Time
		notAfter  time.Time
		want      int
	}{
		{"expired", time.Now().Add(-2 * time.Hour), time.Now().Add(-time.Hour), -2},
		{"not yet valid", time.Now().Add(time.Hour), time.Now().Add(2 * time.Hour), -3},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			cert, pool := testCAAndLeafWindow(t, tc.notBefore, tc.notAfter)
			tlsAddr, accept, closeFn := startTestTlsServer(t, cert)
			defer closeFn()
			go func() {
				for {
					conn, err := accept()
					if err != nil {
						return
					}
					go func(c net.Conn) {
						defer func() { _ = c.Close() }()
						_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
						buf := make([]byte, 64)
						_, _ = c.Read(buf)
					}(conn)
				}
			}()
			_, socksAddr := startFakeSocksServer(t, tlsAddr, "accept")
			inst := &sipRelayInstance{
				transport:     "SOCKS5TLS",
				remoteHost:    "127.0.0.1",
				remotePort:    5061,
				localPort:     5060,
				tlsRootCAs:    pool,
				socksMode:     true,
				socksProxy:    socksAddr,
				socksUser:     "socks-user",
				socksPassword: "socks-pass",
				key:           "socks-certdate-test",
			}
			ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
			defer cancel()
			// startSocksTunnel only opens the loopback listener; the
			// remote TLS dial (and its date failure) happens here.
			conn, err := inst.dialSocksRemoteOnce(ctx)
			if err == nil {
				_ = conn.Close()
				t.Fatal("dialSocksRemoteOnce succeeded against date-invalid cert, want handshake failure")
			}
			if got := relayTLSDateFailureCode(err); got != tc.want {
				t.Fatalf("relayTLSDateFailureCode(%v) = %d, want %d", err, got, tc.want)
			}
		})
	}
}

// TestEnsureSocksRelayCertDateCodes drives EnsureSocksRelay against
// expired / not-yet-valid / valid TLS registrars (issue #625 Go
// leg): the eager probe in startSocksTunnel must surface date
// failures as -2/-3 at creation time, while a healthy registrar
// returns a loopback port.
func TestEnsureSocksRelayCertDateCodes(t *testing.T) {
	cases := []struct {
		name      string
		notBefore time.Time
		notAfter  time.Time
		label     string
		want      func(int) bool
	}{
		{"expired", time.Now().Add(-2 * time.Hour), time.Now().Add(-time.Hour), "-2", func(c int) bool { return c == -2 }},
		{"not yet valid", time.Now().Add(time.Hour), time.Now().Add(2 * time.Hour), "-3", func(c int) bool { return c == -3 }},
		{"valid", time.Now().Add(-time.Hour), time.Now().Add(time.Hour), ">0", func(c int) bool { return c > 0 }},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			cert, _, caPEM := testCAAndLeafWindowPEM(t, tc.notBefore, tc.notAfter)
			tlsAddr, accept, closeFn := startTestTlsServer(t, cert)
			defer closeFn()
			go func() {
				for {
					conn, err := accept()
					if err != nil {
						return
					}
					go func(c net.Conn) {
						defer func() { _ = c.Close() }()
						_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
						buf := make([]byte, 64)
						_, _ = c.Read(buf)
					}(conn)
				}
			}()
			_, socksAddr := startFakeSocksServer(t, tlsAddr, "accept")
			proxyHost, proxyPortStr, err := net.SplitHostPort(socksAddr)
			if err != nil {
				t.Fatal(err)
			}
			proxyPort, err := strconv.Atoi(proxyPortStr)
			if err != nil {
				t.Fatal(err)
			}
			caPath := filepath.Join(t.TempDir(), "ca.pem")
			if err := os.WriteFile(caPath, caPEM, 0o600); err != nil {
				t.Fatal(err)
			}
			got := EnsureSocksRelay(proxyHost, proxyPort, "socks-user", "socks-pass", false, "127.0.0.1", 5061, caPath)
			if !tc.want(got) {
				t.Fatalf("EnsureSocksRelay = %d, want %s", got, tc.label)
			}
			StopAllRelays()
		})
	}
}

// TestEnsureSocksRelayCertTrustCodes pins the issue #1116 Go leg on the
// SOCKS creation path: an untrusted remote registrar (leaf signed by a
// CA the relay pool does not trust) fails EnsureSocksRelay creation
// with -4 through the eager probe, mirroring the date codes; a refused
// dial stays lazy-port behavior (pinned by the date test's non-date arm).
func TestEnsureSocksRelayCertTrustCodes(t *testing.T) {
	serverCert, _, _ := testCAAndLeafWindowPEM(t, time.Now().Add(-time.Hour), time.Now().Add(time.Hour))
	_, _, otherCaPEM := testCAAndLeafWindowPEM(t, time.Now().Add(-time.Hour), time.Now().Add(time.Hour))
	tlsAddr, accept, closeFn := startTestTlsServer(t, serverCert)
	defer closeFn()
	go func() {
		for {
			conn, err := accept()
			if err != nil {
				return
			}
			go func(c net.Conn) {
				defer func() { _ = c.Close() }()
				_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
				buf := make([]byte, 64)
				_, _ = c.Read(buf)
			}(conn)
		}
	}()
	_, socksAddr := startFakeSocksServer(t, tlsAddr, "accept")
	proxyHost, proxyPortStr, err := net.SplitHostPort(socksAddr)
	if err != nil {
		t.Fatal(err)
	}
	proxyPort, err := strconv.Atoi(proxyPortStr)
	if err != nil {
		t.Fatal(err)
	}
	caPath := filepath.Join(t.TempDir(), "ca.pem")
	if err := os.WriteFile(caPath, otherCaPEM, 0o600); err != nil {
		t.Fatal(err)
	}
	got := EnsureSocksRelay(proxyHost, proxyPort, "socks-user", "socks-pass", false, "127.0.0.1", 5061, caPath)
	if got != -4 {
		t.Fatalf("EnsureSocksRelay untrusted registrar = %d, want -4", got)
	}
	StopAllRelays()
}

// testTlsRegistrar starts a TLS registrar listener; stop closes it so the
// same listen address can be rebound (reuse tests restart the registrar
// behind the same SOCKS address).
func testTlsRegistrar(t *testing.T, addr string, cert tls.Certificate) (string, func() (net.Conn, error), func()) {
	t.Helper()
	ln, err := tls.Listen("tcp", addr, &tls.Config{Certificates: []tls.Certificate{cert}})
	if err != nil {
		t.Fatal(err)
	}
	stop := func() { _ = ln.Close() }
	t.Cleanup(stop)
	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			go func(c net.Conn) {
				defer func() { _ = c.Close() }()
				_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
				buf := make([]byte, 64)
				_, _ = c.Read(buf)
			}(conn)
		}
	}()
	return ln.Addr().String(), ln.Accept, stop
}

// testCAAndRotatedLeaf generates one CA plus two leaves signed by it: a
// valid leaf and a rotated leaf with the given (date-bad) window, so a
// reuse test can rotate the registrar's certificate behind the same CA.
func testCAAndRotatedLeaf(t *testing.T, notBefore, notAfter time.Time) (valid, rotated tls.Certificate, pool *x509.CertPool, caPEM []byte) {
	t.Helper()
	caKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	caTpl := &x509.Certificate{
		SerialNumber:          big.NewInt(1),
		Subject:               pkix.Name{CommonName: "test-ca"},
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
	signLeaf := func(serial int64, notBefore, notAfter time.Time) tls.Certificate {
		t.Helper()
		leafKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
		if err != nil {
			t.Fatal(err)
		}
		leafTpl := &x509.Certificate{
			SerialNumber: big.NewInt(serial),
			Subject:      pkix.Name{CommonName: "127.0.0.1"},
			NotBefore:    notBefore,
			NotAfter:     notAfter,
			KeyUsage:     x509.KeyUsageDigitalSignature,
			ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
			IPAddresses:  []net.IP{net.ParseIP("127.0.0.1")},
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
		return cert
	}
	valid = signLeaf(2, time.Now().Add(-time.Hour), time.Now().Add(time.Hour))
	rotated = signLeaf(3, notBefore, notAfter)
	pool = x509.NewCertPool()
	if !pool.AppendCertsFromPEM(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: caDER})) {
		t.Fatal("CA PEM not appended")
	}
	return valid, rotated, pool, pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: caDER})
}

// TestEnsureSocksRelayReuseDateProbe pins the #598 residual reuse probe:
// a reused relay whose remote TLS certificate rotated expired (or not yet
// valid) must surface the date code from the EnsureSocksRelay fast path
// instead of the cached port, without closing or deleting the relay.
// Creation vs a healthy registrar, then the registrar behind the same
// SOCKS listen address serves the date-bad certificate; the second
// Ensure with identical credentials hits the reuse branch.
func TestEnsureSocksRelayReuseDateProbe(t *testing.T) {
	cases := []struct {
		name      string
		notBefore time.Time
		notAfter  time.Time
		want      int
	}{
		{"expired", time.Now().Add(-2 * time.Hour), time.Now().Add(-time.Hour), -2},
		{"not yet valid", time.Now().Add(time.Hour), time.Now().Add(2 * time.Hour), -3},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			installTestCallbacks(t)
			validCert, badCert, _, caPEM := testCAAndRotatedLeaf(t, tc.notBefore, tc.notAfter)
			regAddr, _, regStop := testTlsRegistrar(t, "127.0.0.1:0", validCert)
			socksLn, err := net.Listen("tcp", "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			socksAddr := socksLn.Addr().String()
			serveFakeSocksListener(t, socksLn, regAddr, "accept")
			proxyHost, proxyPortStr, err := net.SplitHostPort(socksAddr)
			if err != nil {
				t.Fatal(err)
			}
			proxyPort, err := strconv.Atoi(proxyPortStr)
			if err != nil {
				t.Fatal(err)
			}
			_, regPortStr, err := net.SplitHostPort(regAddr)
			if err != nil {
				t.Fatal(err)
			}
			regPort, err := strconv.Atoi(regPortStr)
			if err != nil {
				t.Fatal(err)
			}
			caPath := filepath.Join(t.TempDir(), "ca.pem")
			if err := os.WriteFile(caPath, caPEM, 0o600); err != nil {
				t.Fatal(err)
			}
			first := EnsureSocksRelay(proxyHost, proxyPort, "socks-user", "socks-pass", false, "127.0.0.1", regPort, caPath)
			if first <= 0 {
				t.Fatalf("first EnsureSocksRelay = %d, want > 0", first)
			}
			key := fmt.Sprintf("socks:%s:%d:%s->%s:%d", proxyHost, proxyPort, "socks-user", "127.0.0.1", regPort)
			mu.Lock()
			_, seeded := relays[key]
			mu.Unlock()
			if !seeded {
				t.Fatalf("relay %s missing after creation", key)
			}

			// Rotate the registrar's certificate behind the same SOCKS
			// listen address: stop registrar + SOCKS servers, rebind both
			// on their original addresses with the date-bad certificate.
			regStop()
			_ = socksLn.Close()
			regAddr2, _, regStop2 := testTlsRegistrar(t, regAddr, badCert)
			if regAddr2 != regAddr {
				t.Fatalf("registrar rebind address %s, want %s", regAddr2, regAddr)
			}
			defer regStop2()
			socksLn2, err := net.Listen("tcp", socksAddr)
			if err != nil {
				t.Fatalf("SOCKS rebind %s: %v", socksAddr, err)
			}
			serveFakeSocksListener(t, socksLn2, regAddr2, "accept")

			second := EnsureSocksRelay(proxyHost, proxyPort, "socks-user", "socks-pass", false, "127.0.0.1", regPort, caPath)
			if second != tc.want {
				t.Fatalf("reused EnsureSocksRelay = %d, want date code %d", second, tc.want)
			}
			mu.Lock()
			_, still := relays[key]
			mu.Unlock()
			if !still {
				t.Fatalf("relay %s must persist across the date-failed reuse probe", key)
			}
		})
	}
}

// TestStartTlsTunnelCertDateProbe pins the #598 parity fix under the
// #1209 async test connection: the direct embedded-Tailscale TLS leg
// starts WITHOUT waiting for the certificate-date test, so a
// certificate-date failure surfaces via the cached verdict + relay date
// failure callback instead of being swallowed per-connection and
// rendering as a bare offline detail. A healthy registrar starts and
// the async test reports healthy (no date failure event).
func TestStartTlsTunnelCertDateProbe(t *testing.T) {
	cases := []struct {
		name      string
		notBefore time.Time
		notAfter  time.Time
		want      int // relayTLSDateFailureCode(start error); 0 = success
	}{
		{"expired", time.Now().Add(-2 * time.Hour), time.Now().Add(-time.Hour), -2},
		{"not yet valid", time.Now().Add(time.Hour), time.Now().Add(2 * time.Hour), -3},
		{"valid", time.Now().Add(-time.Hour), time.Now().Add(time.Hour), 0},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			cert, pool, _ := testCAAndLeafWindowPEM(t, tc.notBefore, tc.notAfter)
			tlsAddr, accept, closeFn := startTestTlsServer(t, cert)
			defer closeFn()
			go func() {
				for {
					conn, err := accept()
					if err != nil {
						return
					}
					go func(c net.Conn) {
						defer func() { _ = c.Close() }()
						_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
						buf := make([]byte, 64)
						_, _ = c.Read(buf)
					}(conn)
				}
			}()
			_, portStr, err := net.SplitHostPort(tlsAddr)
			if err != nil {
				t.Fatal(err)
			}
			port, err := strconv.Atoi(portStr)
			if err != nil {
				t.Fatal(err)
			}
			ctx, cancel := context.WithCancel(context.Background())
			defer cancel()
			inst := &sipRelayInstance{
				transport: "TLS", remoteHost: "127.0.0.1", remotePort: port,
				tlsRootCAs: pool,
				ctx:        ctx, cancel: cancel,
				dialTCP: func(ctx context.Context, target string) (net.Conn, error) {
					var d net.Dialer
					return d.DialContext(ctx, "tcp", target)
				},
				key: fmt.Sprintf("127.0.0.1:%d:TLS", port),
			}
			err = inst.startTlsTunnel(ctx)
			if err != nil {
				t.Fatalf("startTlsTunnel = %v, want tentative success even before the async test", err)
			}
			defer inst.close()
			if inst.localPort <= 0 {
				t.Fatalf("localPort = %d, want > 0", inst.localPort)
			}
			// Accept loop is live immediately: registration proceeds
			// without waiting for the test connection (#1209).
			conn, derr := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", inst.localPort), 3*time.Second)
			if derr != nil {
				t.Fatalf("loopback dial right after start = %v, want success", derr)
			}
			_ = conn.Close()

			dc := installDateFailureTestCallback(t)
			mu.Lock()
			oldServer := server
			oldState := curState
			server = &tsnet.Server{}
			curState = "RUNNING"
			runGenAt, stopGenAt := runGen, relayStopGen
			relays[inst.key] = inst
			mu.Unlock()
			defer func() {
				mu.Lock()
				server = oldServer
				curState = oldState
				delete(relays, inst.key)
				mu.Unlock()
			}()
			kickAsyncDateProbe(inst, runGenAt, stopGenAt)
			waitDateProbeDone(t, inst)
			inst.dateMu.Lock()
			got := inst.dateCode
			done := inst.dateProbeDone
			inst.dateMu.Unlock()
			if !done {
				t.Fatal("async date test never completed")
			}
			if tc.want == 0 {
				if got != -1 {
					t.Fatalf("healthy registrar async test code = %d, want -1", got)
				}
				select {
				case <-dc.firedCh:
					t.Fatal("healthy registrar must not fire the date failure callback")
				default:
				}
				return
			}
			if got != tc.want {
				t.Fatalf("async date test code = %d, want %d", got, tc.want)
			}
			select {
			case ev := <-dc.firedCh:
				if ev.code != tc.want {
					t.Fatalf("date failure callback code = %d, want %d", ev.code, tc.want)
				}
			case <-time.After(3 * time.Second):
				t.Fatal("date failure callback never fired for wrong-date certificate")
			}
			// #598 semantics preserved fail-closed without network: the
			// cached verdict returns the code on a later Ensure instead
			// of the port, even with the server gone (no dial at all).
			closeFn()
			gotPort := EnsureSipRelay("127.0.0.1", port, "TLS", "")
			if gotPort != tc.want {
				t.Fatalf("EnsureSipRelay cached reuse = %d, want date code %d", gotPort, tc.want)
			}
		})
	}
}

// TestStartTlsTunnelCertTrustProbe pins the issue #1116 Go leg under the
// #1209 async test connection: the direct embedded-Tailscale TLS leg
// starts WITHOUT waiting for the certificate test, so a
// certificate-not-trusted failure (-4) surfaces via the cached verdict
// + relay failure callback instead of being swallowed per-connection
// and rendering as a bare offline detail. A healthy registrar starts
// and the async test reports healthy (no failure event).
func TestStartTlsTunnelCertTrustProbe(t *testing.T) {
	t.Run("untrusted leaf", func(t *testing.T) {
		serverCert, _ := testCAAndLeaf(t)
		_, otherPool := testCAAndLeaf(t)
		tlsAddr, accept, closeFn := startTestTlsServer(t, serverCert)
		defer closeFn()
		go func() {
			for {
				conn, err := accept()
				if err != nil {
					return
				}
				go func(c net.Conn) {
					defer func() { _ = c.Close() }()
					_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
					buf := make([]byte, 64)
					_, _ = c.Read(buf)
				}(conn)
			}
		}()
		_, portStr, err := net.SplitHostPort(tlsAddr)
		if err != nil {
			t.Fatal(err)
		}
		port, err := strconv.Atoi(portStr)
		if err != nil {
			t.Fatal(err)
		}
		ctx, cancel := context.WithCancel(context.Background())
		defer cancel()
		inst := &sipRelayInstance{
			transport: "TLS", remoteHost: "127.0.0.1", remotePort: port,
			tlsRootCAs: otherPool,
			ctx:        ctx, cancel: cancel,
			dialTCP: func(ctx context.Context, target string) (net.Conn, error) {
				var d net.Dialer
				return d.DialContext(ctx, "tcp", target)
			},
			key: fmt.Sprintf("127.0.0.1:%d:TLS", port),
		}
		if err := inst.startTlsTunnel(ctx); err != nil {
			t.Fatalf("startTlsTunnel = %v, want tentative success even before the async test", err)
		}
		defer inst.close()
		if inst.localPort <= 0 {
			t.Fatalf("localPort = %d, want > 0", inst.localPort)
		}
		// Accept loop is live immediately: registration proceeds
		// without waiting for the test connection (#1209).
		conn, derr := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", inst.localPort), 3*time.Second)
		if derr != nil {
			t.Fatalf("loopback dial right after start = %v, want success", derr)
		}
		_ = conn.Close()

		dc := installDateFailureTestCallback(t)
		mu.Lock()
		oldServer := server
		oldState := curState
		server = &tsnet.Server{}
		curState = "RUNNING"
		runGenAt, stopGenAt := runGen, relayStopGen
		relays[inst.key] = inst
		mu.Unlock()
		defer func() {
			mu.Lock()
			server = oldServer
			curState = oldState
			delete(relays, inst.key)
			mu.Unlock()
		}()
		kickAsyncDateProbe(inst, runGenAt, stopGenAt)
		waitDateProbeDone(t, inst)
		inst.dateMu.Lock()
		got := inst.dateCode
		done := inst.dateProbeDone
		inst.dateMu.Unlock()
		if !done {
			t.Fatal("async trust test never completed")
		}
		if got != -4 {
			t.Fatalf("async trust test code = %d, want -4", got)
		}
		select {
		case ev := <-dc.firedCh:
			if ev.code != -4 {
				t.Fatalf("trust failure callback code = %d, want -4", ev.code)
			}
		case <-time.After(3 * time.Second):
			t.Fatal("trust failure callback never fired for untrusted certificate")
		}
		// Fail-closed without network: the cached verdict returns -4
		// on a later Ensure instead of the port, even with the server gone.
		closeFn()
		if gotPort := EnsureSipRelay("127.0.0.1", port, "TLS", ""); gotPort != -4 {
			t.Fatalf("EnsureSipRelay cached reuse = %d, want trust code -4", gotPort)
		}
	})
	t.Run("healthy still starts", func(t *testing.T) {
		cert, pool := testCAAndLeaf(t)
		tlsAddr, accept, closeFn := startTestTlsServer(t, cert)
		defer closeFn()
		go func() {
			for {
				conn, err := accept()
				if err != nil {
					return
				}
				go func(c net.Conn) {
					defer func() { _ = c.Close() }()
					_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
					buf := make([]byte, 64)
					_, _ = c.Read(buf)
				}(conn)
			}
		}()
		_, portStr, err := net.SplitHostPort(tlsAddr)
		if err != nil {
			t.Fatal(err)
		}
		port, err := strconv.Atoi(portStr)
		if err != nil {
			t.Fatal(err)
		}
		ctx, cancel := context.WithCancel(context.Background())
		defer cancel()
		inst := &sipRelayInstance{
			transport: "TLS", remoteHost: "127.0.0.1", remotePort: port,
			tlsRootCAs: pool,
			ctx:        ctx, cancel: cancel,
			dialTCP: func(ctx context.Context, target string) (net.Conn, error) {
				var d net.Dialer
				return d.DialContext(ctx, "tcp", target)
			},
			key: fmt.Sprintf("127.0.0.1:%d:TLS", port),
		}
		if err := inst.startTlsTunnel(ctx); err != nil {
			t.Fatalf("startTlsTunnel = %v, want success", err)
		}
		defer inst.close()
		if inst.localPort <= 0 {
			t.Fatalf("localPort = %d, want > 0", inst.localPort)
		}
		conn, derr := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", inst.localPort), 3*time.Second)
		if derr != nil {
			t.Fatalf("loopback dial after successful start = %v, want success", derr)
		}
		_ = conn.Close()

		dc := installDateFailureTestCallback(t)
		mu.Lock()
		oldServer := server
		oldState := curState
		server = &tsnet.Server{}
		curState = "RUNNING"
		runGenAt, stopGenAt := runGen, relayStopGen
		relays[inst.key] = inst
		mu.Unlock()
		defer func() {
			mu.Lock()
			server = oldServer
			curState = oldState
			delete(relays, inst.key)
			mu.Unlock()
		}()
		kickAsyncDateProbe(inst, runGenAt, stopGenAt)
		waitDateProbeDone(t, inst)
		inst.dateMu.Lock()
		got := inst.dateCode
		inst.dateMu.Unlock()
		if got != -1 {
			t.Fatalf("healthy registrar async test code = %d, want -1", got)
		}
		select {
		case <-dc.firedCh:
			t.Fatal("healthy registrar must not fire the failure callback")
		default:
		}
	})
}

// TestEnsureSipRelayReuseDateProbe pins the #598 residual reuse test on
// the direct embedded-Tailscale TLS leg under #1209 async semantics: a
// reused relay whose remote certificate rotated date-bad must surface
// the date code from the EnsureSipRelay existing-hit branch instead of
// the cached port — tentatively the port right away (registration
// proceeds without waiting), then fail-closed the cached code once the
// async test completes — without closing or deleting the relay; a
// non-date test failure (dial refused) keeps returning the port (lazy
// per-connection dial unchanged) and fires no date event.
func TestEnsureSipRelayReuseDateProbe(t *testing.T) {
	installTestCallbacks(t)
	cases := []struct {
		name      string
		notBefore time.Time
		notAfter  time.Time
		want      int
	}{
		{"expired", time.Now().Add(-2 * time.Hour), time.Now().Add(-time.Hour), -2},
		{"not yet valid", time.Now().Add(time.Hour), time.Now().Add(2 * time.Hour), -3},
		{"valid", time.Now().Add(-time.Hour), time.Now().Add(time.Hour), 0},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			cert, pool, caPEM := testCAAndLeafWindowPEM(t, tc.notBefore, tc.notAfter)
			tlsAddr, accept, closeFn := startTestTlsServer(t, cert)
			defer closeFn()
			go func() {
				for {
					conn, err := accept()
					if err != nil {
						return
					}
					go func(c net.Conn) {
						defer func() { _ = c.Close() }()
						_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
						buf := make([]byte, 64)
						_, _ = c.Read(buf)
					}(conn)
				}
			}()
			_, portStr, err := net.SplitHostPort(tlsAddr)
			if err != nil {
				t.Fatal(err)
			}
			port, err := strconv.Atoi(portStr)
			if err != nil {
				t.Fatal(err)
			}
			caPath := filepath.Join(t.TempDir(), "ca.pem")
			if err := os.WriteFile(caPath, caPEM, 0o600); err != nil {
				t.Fatal(err)
			}
			seededPort := 18761
			inst := &sipRelayInstance{
				transport:  "TLS",
				remoteHost: "127.0.0.1",
				remotePort: port,
				tlsRootCAs: pool,
				localPort:  seededPort,
				dialTCP: func(ctx context.Context, target string) (net.Conn, error) {
					var d net.Dialer
					return d.DialContext(ctx, "tcp", target)
				},
				key: fmt.Sprintf("127.0.0.1:%d:TLS", port),
			}
			key := inst.key
			mu.Lock()
			relays[key] = inst
			mu.Unlock()
			defer func() {
				mu.Lock()
				delete(relays, key)
				mu.Unlock()
			}()

			mu.Lock()
			oldServer := server
			oldState := curState
			server = &tsnet.Server{}
			curState = "RUNNING"
			mu.Unlock()
			defer func() {
				mu.Lock()
				server = oldServer
				curState = oldState
				mu.Unlock()
			}()

			dc := installDateFailureTestCallback(t)

			// Tentative: the existing-hit branch returns the port right
			// away; registration proceeds without waiting for the test.
			got := EnsureSipRelay("127.0.0.1", port, "TLS", caPath)
			if got != seededPort {
				t.Fatalf("EnsureSipRelay tentative reuse = %d, want seeded port %d (no wait for the test)", got, seededPort)
			}
			waitDateProbeDone(t, inst)
			if tc.want == 0 {
				select {
				case <-dc.firedCh:
					t.Fatal("healthy registrar must not fire the date failure callback")
				default:
				}
				again := EnsureSipRelay("127.0.0.1", port, "TLS", caPath)
				if again != seededPort {
					t.Fatalf("EnsureSipRelay healthy reuse = %d, want port %d", again, seededPort)
				}
				return
			}
			select {
			case ev := <-dc.firedCh:
				if ev.code != tc.want {
					t.Fatalf("date failure callback code = %d, want %d", ev.code, tc.want)
				}
			case <-time.After(3 * time.Second):
				t.Fatal("date failure callback never fired for wrong-date certificate")
			}
			mu.Lock()
			_, still := relays[key]
			mu.Unlock()
			if !still {
				t.Fatalf("relay %s must persist across the date-failed reuse test", key)
			}
			// Fail-closed without network: kill the server; the cached
			// verdict must return the code, not dial again.
			closeFn()
			again := EnsureSipRelay("127.0.0.1", port, "TLS", caPath)
			if again != tc.want {
				t.Fatalf("EnsureSipRelay cached reuse = %d, want date code %d", again, tc.want)
			}
		})
	}

	// Non-date test failure: the seam dials a closed port, the reuse
	// branch must keep returning the port (lazy per-connection unchanged)
	// and fire no date event.
	deadLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	deadAddr := deadLn.Addr().String()
	_ = deadLn.Close()
	_, deadPortStr, err := net.SplitHostPort(deadAddr)
	if err != nil {
		t.Fatal(err)
	}
	deadPort, err := strconv.Atoi(deadPortStr)
	if err != nil {
		t.Fatal(err)
	}
	deadKey := fmt.Sprintf("127.0.0.1:%d:TLS", deadPort)
	deadInst := &sipRelayInstance{
		transport:  "TLS",
		remoteHost: "127.0.0.1",
		remotePort: deadPort,
		localPort:  18762,
		dialTCP: func(ctx context.Context, target string) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, "tcp", target)
		},
		key: deadKey,
	}
	mu.Lock()
	relays[deadKey] = deadInst
	mu.Unlock()
	defer func() {
		mu.Lock()
		delete(relays, deadKey)
		mu.Unlock()
	}()
	mu.Lock()
	oldServer := server
	oldState := curState
	server = &tsnet.Server{}
	curState = "RUNNING"
	mu.Unlock()
	defer func() {
		mu.Lock()
		server = oldServer
		curState = oldState
		mu.Unlock()
	}()
	dc := installDateFailureTestCallback(t)
	got := EnsureSipRelay("127.0.0.1", deadPort, "TLS", "")
	if got != 18762 {
		t.Fatalf("EnsureSipRelay non-date reuse = %d, want seeded port 18762", got)
	}
	waitDateProbeDone(t, deadInst)
	select {
	case <-dc.firedCh:
		t.Fatal("non-date test failure must not fire the date failure callback")
	default:
	}
	again := EnsureSipRelay("127.0.0.1", deadPort, "TLS", "")
	if again != 18762 {
		t.Fatalf("EnsureSipRelay non-date reuse after test = %d, want seeded port 18762", again)
	}
}

type dateFailureEvent struct {
	key  string
	code int
}

type captureDateFailureCallback struct {
	firedCh chan dateFailureEvent
}

func (c *captureDateFailureCallback) OnRelaySetupDateFailure(key string, code int) {
	select {
	case c.firedCh <- dateFailureEvent{key, code}:
	default:
	}
}

func installDateFailureTestCallback(t *testing.T) *captureDateFailureCallback {
	t.Helper()
	dc := &captureDateFailureCallback{firedCh: make(chan dateFailureEvent, 16)}
	mu.Lock()
	oldDC := dateFailureCb
	dateFailureCb = dc
	mu.Unlock()
	t.Cleanup(func() {
		mu.Lock()
		dateFailureCb = oldDC
		mu.Unlock()
	})
	return dc
}

// waitDateProbeDone polls until inst's async date test completed (≤5s).
func waitDateProbeDone(t *testing.T, inst *sipRelayInstance) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		inst.dateMu.Lock()
		done := inst.dateProbeDone
		inst.dateMu.Unlock()
		if done {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatal("async date test never completed within 5s")
}

// TestEnsureSipRelayReuseTrustProbe pins the issue #1116 Go leg on the
// reuse path under #1209 async semantics: a reused relay whose remote
// certificate rotated untrusted must surface -4 from the
// EnsureSipRelay existing-hit branch instead of the cached port —
// tentatively the port right away, then fail-closed the cached -4 once
// the async test completes — WITHOUT closing or deleting the relay,
// exactly like the date codes.
func TestEnsureSipRelayReuseTrustProbe(t *testing.T) {
	installTestCallbacks(t)
	serverCert, _ := testCAAndLeaf(t)
	_, otherPool := testCAAndLeaf(t)
	tlsAddr, accept, closeFn := startTestTlsServer(t, serverCert)
	defer closeFn()
	go func() {
		for {
			conn, err := accept()
			if err != nil {
				return
			}
			go func(c net.Conn) {
				defer func() { _ = c.Close() }()
				_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
				buf := make([]byte, 64)
				_, _ = c.Read(buf)
			}(conn)
		}
	}()
	_, portStr, err := net.SplitHostPort(tlsAddr)
	if err != nil {
		t.Fatal(err)
	}
	port, err := strconv.Atoi(portStr)
	if err != nil {
		t.Fatal(err)
	}
	seededPort := 18771
	key := fmt.Sprintf("127.0.0.1:%d:TLS", port)
	inst := &sipRelayInstance{
		transport:  "TLS",
		remoteHost: "127.0.0.1",
		remotePort: port,
		tlsRootCAs: otherPool,
		localPort:  seededPort,
		dialTCP: func(ctx context.Context, target string) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, "tcp", target)
		},
		key: key,
	}
	mu.Lock()
	relays[key] = inst
	mu.Unlock()
	defer func() {
		mu.Lock()
		delete(relays, key)
		mu.Unlock()
	}()

	mu.Lock()
	oldServer := server
	oldState := curState
	server = &tsnet.Server{}
	curState = "RUNNING"
	mu.Unlock()
	defer func() {
		mu.Lock()
		server = oldServer
		curState = oldState
		mu.Unlock()
	}()

	dc := installDateFailureTestCallback(t)
	// Tentative: the existing-hit branch returns the port right away;
	// registration proceeds without waiting for the test.
	got := EnsureSipRelay("127.0.0.1", port, "TLS", "")
	if got != seededPort {
		t.Fatalf("EnsureSipRelay tentative reuse = %d, want seeded port %d (no wait for the test)", got, seededPort)
	}
	waitDateProbeDone(t, inst)
	select {
	case ev := <-dc.firedCh:
		if ev.code != -4 {
			t.Fatalf("trust failure callback code = %d, want -4", ev.code)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("trust failure callback never fired for untrusted certificate")
	}
	mu.Lock()
	_, still := relays[key]
	mu.Unlock()
	if !still {
		t.Fatalf("relay %s must persist across the trust-failed reuse test", key)
	}
	// Fail-closed without network: kill the server; the cached
	// verdict must return -4, not dial again.
	closeFn()
	again := EnsureSipRelay("127.0.0.1", port, "TLS", "")
	if again != -4 {
		t.Fatalf("EnsureSipRelay cached reuse = %d, want trust code -4", again)
	}
}

func TestDialRemoteTLSVerifiesServerNameAndCA(t *testing.T) {
	cert, pool := testCAAndLeaf(t)
	addr, accept, closeFn := startTestTlsServer(t, cert)
	defer closeFn()
	go func() {
		if conn, err := accept(); err == nil {
			defer func() { _ = conn.Close() }()
			buf := make([]byte, 16)
			_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
			_, _ = conn.Read(buf)
		}
	}()

	plain, err := net.DialTimeout("tcp", addr, 3*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	conn, err := dialRemoteTLS(ctx, plain, "127.0.0.1", pool)
	if err != nil {
		t.Fatalf("dialRemoteTLS with CA pool + IP SAN: %v", err)
	}
	defer func() { _ = conn.Close() }()
	if _, ok := conn.(*tls.Conn); !ok {
		t.Fatalf("expected *tls.Conn, got %T", conn)
	}
}

func TestDialRemoteTLSRejectsUntrustedCA(t *testing.T) {
	cert, _ := testCAAndLeaf(t)
	_, otherPool := testCAAndLeaf(t)
	addr, accept, closeFn := startTestTlsServer(t, cert)
	defer closeFn()
	go func() {
		if conn, err := accept(); err == nil {
			defer func() { _ = conn.Close() }()
			buf := make([]byte, 16)
			_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
			_, _ = conn.Read(buf)
		}
	}()

	plain, err := net.DialTimeout("tcp", addr, 3*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	conn, err := dialRemoteTLS(ctx, plain, "127.0.0.1", otherPool)
	if err == nil {
		_ = conn.Close()
		t.Fatal("expected handshake failure with untrusted CA, got success")
	}
	// Fail-closed: underlying plain connection must be closed by the helper.
	buf := make([]byte, 1)
	_ = plain.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, rerr := plain.Read(buf); rerr == nil {
		t.Fatal("plain connection still readable after failed handshake; helper must close it")
	}
}

func TestServeFramedOverTLSForwardsSipFrames(t *testing.T) {
	cert, pool := testCAAndLeaf(t)
	addr, accept, closeFn := startTestTlsServer(t, cert)
	defer closeFn()

	// Fake SIP server behind TLS: reads one frame, replies 200.
	serverErr := make(chan error, 1)
	received := make(chan string, 1)
	go func() {
		conn, err := accept()
		if err != nil {
			serverErr <- err
			return
		}
		defer func() { _ = conn.Close() }()
		reader := bufio.NewReader(conn)
		frame, err := readSipTcpFrame(reader)
		if err != nil {
			serverErr <- err
			return
		}
		received <- string(frame)
		resp := "SIP/2.0 200 OK\r\n" +
			"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK1\r\n" +
			"From: <sip:101@127.0.0.1>;tag=1\r\n" +
			"To: <sip:101@127.0.0.1>\r\n" +
			"Call-ID: t1\r\n" +
			"CSeq: 1 REGISTER\r\n" +
			"Content-Length: 0\r\n\r\n"
		_, werr := conn.Write([]byte(resp))
		serverErr <- werr
	}()

	plain, err := net.DialTimeout("tcp", addr, 3*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	tlsConn, err := dialRemoteTLS(ctx, plain, "127.0.0.1", pool)
	if err != nil {
		t.Fatalf("dialRemoteTLS: %v", err)
	}
	defer func() { _ = tlsConn.Close() }()

	inst := &sipRelayInstance{transport: "TLS", localPort: 5060}
	clientSide, relaySide := net.Pipe()
	defer func() { _ = clientSide.Close() }()
	defer func() { _ = relaySide.Close() }()
	go inst.serveFramedConnection(ctx, relaySide, tlsConn, "127.0.0.1:5060")

	register := "REGISTER sip:127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK1;rport\r\n" +
		"From: <sip:101@127.0.0.1>;tag=1\r\n" +
		"To: <sip:101@127.0.0.1>\r\n" +
		"Call-ID: t1\r\n" +
		"CSeq: 1 REGISTER\r\n" +
		"Contact: <sip:101@127.0.0.1:5060;transport=tcp>\r\n" +
		"Content-Length: 0\r\n\r\n"

	done := make(chan error, 1)
	go func() {
		if _, err := clientSide.Write([]byte(register)); err != nil {
			done <- err
			return
		}
		_ = clientSide.SetReadDeadline(time.Now().Add(5 * time.Second))
		buf := make([]byte, 4096)
		n, err := clientSide.Read(buf)
		if err != nil {
			done <- err
			return
		}
		if !strings.Contains(string(buf[:n]), "200 OK") {
			done <- errUnexpectedResponse(string(buf[:n]))
			return
		}
		done <- nil
	}()

	select {
	case got := <-received:
		if !strings.Contains(got, "REGISTER") {
			t.Fatalf("server did not receive REGISTER frame over TLS relay:\n%s", got)
		}
	case err := <-serverErr:
		t.Fatalf("server error: %v", err)
	case <-time.After(6 * time.Second):
		t.Fatal("timeout waiting for server to receive frame")
	}

	select {
	case err := <-done:
		if err != nil {
			t.Fatalf("client round-trip: %v", err)
		}
	case <-time.After(6 * time.Second):
		t.Fatal("timeout waiting for client response")
	}
	if err := <-serverErr; err != nil {
		t.Fatalf("server write error: %v", err)
	}
}

// TestHandleTlsConnectionEndToEnd is the regression test for the review
// finding where handleTlsConnection cancelled dialCtx after Dial and then
// reused it for the TLS handshake, failing every production connection
// with context.Canceled. It drives the real handler (injected loopback
// dialer standing in for tsnet) so the ctx lifecycle is covered.
func TestHandleTlsConnectionEndToEnd(t *testing.T) {
	cert, pool := testCAAndLeaf(t)
	addr, accept, closeFn := startTestTlsServer(t, cert)
	defer closeFn()

	received := make(chan string, 1)
	go func() {
		conn, err := accept()
		if err != nil {
			return
		}
		defer func() { _ = conn.Close() }()
		frame, err := readSipTcpFrame(bufio.NewReader(conn))
		if err != nil {
			return
		}
		received <- string(frame)
		resp := "SIP/2.0 200 OK\r\n" +
			"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK1\r\n" +
			"From: <sip:101@127.0.0.1>;tag=1\r\n" +
			"To: <sip:101@127.0.0.1>\r\n" +
			"Call-ID: t1\r\n" +
			"CSeq: 1 REGISTER\r\n" +
			"Content-Length: 0\r\n\r\n"
		_, _ = conn.Write([]byte(resp))
	}()

	inst := &sipRelayInstance{
		transport:  "TLS",
		remoteHost: "127.0.0.1",
		remotePort: 5061,
		localPort:  5060,
		tlsRootCAs: pool,
		dialTCP: func(ctx context.Context, _ string) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, "tcp", addr)
		},
	}

	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	clientSide, relaySide := net.Pipe()
	defer func() { _ = clientSide.Close() }()
	done := make(chan struct{})
	go func() {
		defer close(done)
		inst.handleTlsConnection(ctx, relaySide, "127.0.0.1:5060")
	}()

	register := "REGISTER sip:127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK1;rport\r\n" +
		"From: <sip:101@127.0.0.1>;tag=1\r\n" +
		"To: <sip:101@127.0.0.1>\r\n" +
		"Call-ID: t1\r\n" +
		"CSeq: 1 REGISTER\r\n" +
		"Contact: <sip:101@127.0.0.1:5060;transport=tcp>\r\n" +
		"Content-Length: 0\r\n\r\n"

	go func() { _, _ = clientSide.Write([]byte(register)) }()

	select {
	case got := <-received:
		if !strings.Contains(got, "REGISTER") {
			t.Fatalf("server did not receive REGISTER over TLS-terminating handler:\n%s", got)
		}
	case <-time.After(6 * time.Second):
		t.Fatal("timeout: handler did not forward REGISTER (handshake ctx bug?)")
	}

	_ = clientSide.SetReadDeadline(time.Now().Add(5 * time.Second))
	buf := make([]byte, 4096)
	n, err := clientSide.Read(buf)
	if err != nil {
		t.Fatalf("client read response: %v", err)
	}
	if !strings.Contains(string(buf[:n]), "200 OK") {
		t.Fatalf("unexpected response: %q", string(buf[:n]))
	}
	_ = clientSide.Close()
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatal("handler did not exit after client close")
	}
}

func TestResolveTailIP(t *testing.T) {
	ctx := context.Background()
	// Cached IP wins.
	inst := &sipRelayInstance{getIP: func() string { return "100.64.0.9" }}
	if got := inst.resolveTailIP(ctx); got != "100.64.0.9" {
		t.Fatalf("cached: got %q, want 100.64.0.9", got)
	}
	// Empty cache + no server -> "" (skip path, no panic).
	inst = &sipRelayInstance{getIP: func() string { return "" }}
	if got := inst.resolveTailIP(ctx); got != "" {
		t.Fatalf("empty+nil srv: got %q, want empty", got)
	}
	// Nil getIP + nil server -> "" (no panic).
	inst = &sipRelayInstance{}
	if got := inst.resolveTailIP(ctx); got != "" {
		t.Fatalf("nil getIP/srv: got %q, want empty", got)
	}
}

// TestPumpsDropUntilTargetsLearned pins the cross-learning pump contract
// behind the #377 RX=0 symptom: packets arriving before the opposite
// target is known are dropped; once set (or learned from the reverse
// direction's first packet), forwarding works.
func TestPumpsDropUntilTargetsLearned(t *testing.T) {
	localConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = localConn.Close() }()
	tailConn, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = tailConn.Close() }()

	relay := &rtpRelay{
		localConn:  localConn,
		tailConn:   tailConn,
		localPort:  localConn.LocalAddr().(*net.UDPAddr).Port,
		lastActive: time.Now(),
		kind:       "audio-rtp",
	}
	go relay.pumpLocalToTailnet()
	go relay.pumpTailnetToLocal(tailConn, 0)

	phoneSock, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = phoneSock.Close() }()
	phoneAddr := phoneSock.LocalAddr().(*net.UDPAddr)
	remoteSock, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = remoteSock.Close() }()
	remoteAddr := remoteSock.LocalAddr().(*net.UDPAddr)

	buf := make([]byte, 64)
	expectNone := func(name string) {
		t.Helper()
		_ = phoneSock.SetReadDeadline(time.Now().Add(300 * time.Millisecond))
		_ = remoteSock.SetReadDeadline(time.Now().Add(300 * time.Millisecond))
		if name == "phone" {
			if n, _, err := phoneSock.ReadFromUDP(buf); err == nil {
				t.Fatalf("phone unexpectedly received %d bytes before target learned", n)
			}
		} else {
			if n, _, err := remoteSock.ReadFromUDP(buf); err == nil {
				t.Fatalf("remote unexpectedly received %d bytes before target learned", n)
			}
		}
	}

	// Phone -> tailnet as the very first packet: remoteTarget is nil
	// (outbound SDP processing never sets it), so the packet is dropped
	// at the relay — but the pump learns localTarget from its source.
	if _, err := phoneSock.WriteToUDP([]byte("up0"), localConn.LocalAddr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}
	expectNone("remote")

	// Remote -> tailnet next: remoteTarget is learned from this packet's
	// source, and localTarget is already learned from up0, so the packet
	// is forwarded to the phone (cross-learning contract).
	if _, err := remoteSock.WriteToUDP([]byte("down1"), tailConn.LocalAddr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}
	_ = phoneSock.SetReadDeadline(time.Now().Add(2 * time.Second))
	n, _, err := phoneSock.ReadFromUDP(buf)
	if err != nil {
		t.Fatalf("phone did not receive cross-learned packet: %v", err)
	}
	if string(buf[:n]) != "down1" {
		t.Fatalf("phone got %q, want down1", string(buf[:n]))
	}

	// Now remoteTarget is learned too: phone -> tailnet forwards.
	if _, err := phoneSock.WriteToUDP([]byte("up1"), localConn.LocalAddr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}
	_ = remoteSock.SetReadDeadline(time.Now().Add(2 * time.Second))
	n, _, err = remoteSock.ReadFromUDP(buf)
	if err != nil {
		t.Fatalf("remote did not receive forwarded packet after cross-learning: %v", err)
	}
	if string(buf[:n]) != "up1" {
		t.Fatalf("remote got %q, want up1", string(buf[:n]))
	}

	// Explicit SDP-style target setting also forwards (fresh relay state
	// via setLocalTarget/setRemoteTarget is exercised above implicitly
	// through learning; assert explicit setters accept the same addrs).
	relay.setLocalTarget(phoneAddr.Port)
	relay.setRemoteTarget("127.0.0.1", remoteAddr.Port)
}

// fakePacketConn is a scriptable net.PacketConn for pump tests: the
// first ReadFrom returns readPacket from readAddr, later reads block
// until Close; WriteTo always fails with writeErr (when set).
type fakePacket struct {
	pkt  []byte
	addr net.Addr
}

type fakePacketConn struct {
	mu         sync.Mutex
	readPacket []byte
	readAddr   net.Addr
	readDone   bool
	queue      []fakePacket
	writeErr   error
	writes     int
	writeSizes []int
	closedCh   chan struct{}
	closeOnce  sync.Once
}

func newFakePacketConn() *fakePacketConn {
	return &fakePacketConn{closedCh: make(chan struct{})}
}

// enqueuePacket scripts one queued ReadFrom packet (FIFO, drained
// before the single readPacket/readAddr behavior below).
func (f *fakePacketConn) enqueuePacket(pkt []byte, addr net.Addr) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.queue = append(f.queue, fakePacket{pkt: pkt, addr: addr})
}

func (f *fakePacketConn) ReadFrom(p []byte) (int, net.Addr, error) {
	f.mu.Lock()
	if len(f.queue) > 0 {
		head := f.queue[0]
		f.queue = f.queue[1:]
		n := copy(p, head.pkt)
		addr := head.addr
		f.mu.Unlock()
		return n, addr, nil
	}
	if !f.readDone && f.readPacket != nil {
		f.readDone = true
		n := copy(p, f.readPacket)
		addr := f.readAddr
		f.mu.Unlock()
		return n, addr, nil
	}
	f.mu.Unlock()
	<-f.closedCh
	return 0, nil, fmt.Errorf("fakePacketConn closed")
}

func (f *fakePacketConn) WriteTo(p []byte, addr net.Addr) (int, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.writes++
	f.writeSizes = append(f.writeSizes, len(p))
	if f.writeErr != nil {
		return 0, f.writeErr
	}
	return len(p), nil
}

func (f *fakePacketConn) writeSizesSnapshot() []int {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]int(nil), f.writeSizes...)
}

func (f *fakePacketConn) Close() error {
	f.closeOnce.Do(func() { close(f.closedCh) })
	return nil
}

func (f *fakePacketConn) LocalAddr() net.Addr {
	return &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 9}
}

func (f *fakePacketConn) SetDeadline(time.Time) error      { return nil }
func (f *fakePacketConn) SetReadDeadline(time.Time) error  { return nil }
func (f *fakePacketConn) SetWriteDeadline(time.Time) error { return nil }

func (f *fakePacketConn) writeCount() int {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.writes
}

// TestPumpTxWriteErrorLoggedOnce pins the #377 diagnostics slice: a
// failing tailnet WriteTo in pumpLocalToTailnet is logged one-shot
// (loggedTxErr) instead of being swallowed.
func TestPumpTxWriteErrorLoggedOnce(t *testing.T) {
	localConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = localConn.Close() }()
	tail := newFakePacketConn()
	tail.writeErr = fmt.Errorf("fake tailnet write failure")
	defer func() { _ = tail.Close() }()

	relay := &rtpRelay{
		localConn:    localConn,
		tailConn:     tail,
		localPort:    localConn.LocalAddr().(*net.UDPAddr).Port,
		lastActive:   time.Now(),
		kind:         "audio-rtp",
		remoteTarget: &net.UDPAddr{IP: net.ParseIP("100.64.0.2"), Port: 20000},
	}
	go relay.pumpLocalToTailnet()

	phoneSock, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = phoneSock.Close() }()
	if _, err := phoneSock.WriteToUDP([]byte("up"), localConn.LocalAddr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}

	deadline := time.Now().Add(2 * time.Second)
	for {
		relay.mu.Lock()
		logged := relay.loggedTxErr
		relay.mu.Unlock()
		if logged {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("TX write error never logged (writes=%d)", tail.writeCount())
		}
		time.Sleep(10 * time.Millisecond)
	}
}

// TestPumpTxOversizeDroppedForTailnet pins the fragmentation guard:
// a payload over maxTailnetUDPPayload must never reach a tsnet tail
// conn (the embedded stack would IP-fragment it with Identification
// 0 and the peer would drop the colliding reassembly), while a
// payload exactly at the limit passes unchanged.
func TestPumpTxOversizeDroppedForTailnet(t *testing.T) {
	localConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = localConn.Close() }()
	tail := newFakePacketConn()
	defer func() { _ = tail.Close() }()

	relay := &rtpRelay{
		localConn:    localConn,
		tailConn:     tail,
		localPort:    localConn.LocalAddr().(*net.UDPAddr).Port,
		lastActive:   time.Now(),
		kind:         "video-rtp",
		remoteTarget: &net.UDPAddr{IP: net.ParseIP("100.64.0.2"), Port: 20000},
	}
	go relay.pumpLocalToTailnet()

	phoneSock, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = phoneSock.Close() }()
	dst := localConn.LocalAddr().(*net.UDPAddr)
	for _, pkt := range [][]byte{
		make([]byte, maxTailnetUDPPayload+1), // oversize: must be dropped
		make([]byte, maxTailnetUDPPayload),   // exactly at limit: passes
		[]byte("up"),                         // small: passes
	} {
		if _, err := phoneSock.WriteToUDP(pkt, dst); err != nil {
			t.Fatal(err)
		}
	}

	deadline := time.Now().Add(2 * time.Second)
	for {
		if relay.txDropBig.Load() == 1 && tail.writeCount() == 2 {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("oversize never dropped or passes never landed: dropbig=%d writes=%d sizes=%v",
				relay.txDropBig.Load(), tail.writeCount(), tail.writeSizesSnapshot())
		}
		time.Sleep(10 * time.Millisecond)
	}

	sizes := tail.writeSizesSnapshot()
	if len(sizes) != 2 {
		t.Fatalf("tail writes = %v, want exactly the at-limit and small packets", sizes)
	}
	for _, s := range sizes {
		if s > maxTailnetUDPPayload {
			t.Fatalf("oversize packet reached tail conn: sizes=%v limit=%d", sizes, maxTailnetUDPPayload)
		}
	}
	if got := relay.txBig.Load(); got != 1 {
		t.Fatalf("txBig = %d, want 1 (the dropped oversize packet)", got)
	}
	relay.mu.Lock()
	logged := relay.loggedTxOversize
	relay.mu.Unlock()
	if !logged {
		t.Fatal("oversize drop was never logged")
	}
}

// TestPumpTxOversizeAllowedWhenTailSkipsLimit pins the TURN exemption:
// a relay flagged tailSkipFragLimit (newTurnRtpRelay, whose leg never
// traverses the tsnet TUN) forwards oversize payloads unchanged.
func TestPumpTxOversizeAllowedWhenTailSkipsLimit(t *testing.T) {
	localConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = localConn.Close() }()
	tail := newFakePacketConn()
	defer func() { _ = tail.Close() }()

	relay := &rtpRelay{
		localConn:         localConn,
		tailConn:          tail,
		localPort:         localConn.LocalAddr().(*net.UDPAddr).Port,
		lastActive:        time.Now(),
		kind:              "video-rtp",
		remoteTarget:      &net.UDPAddr{IP: net.ParseIP("192.0.2.2"), Port: 20000},
		tailSkipFragLimit: true,
	}
	go relay.pumpLocalToTailnet()

	phoneSock, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = phoneSock.Close() }()
	big := make([]byte, 2000)
	if _, err := phoneSock.WriteToUDP(big, localConn.LocalAddr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}

	deadline := time.Now().Add(2 * time.Second)
	for tail.writeCount() == 0 {
		if time.Now().After(deadline) {
			t.Fatalf("oversize packet never reached TURN-flagged tail (dropbig=%d)", relay.txDropBig.Load())
		}
		time.Sleep(10 * time.Millisecond)
	}
	if sizes := tail.writeSizesSnapshot(); len(sizes) != 1 || sizes[0] != 2000 {
		t.Fatalf("tail writes = %v, want one 2000-byte packet", sizes)
	}
	if got := relay.txDropBig.Load(); got != 0 {
		t.Fatalf("txDropBig = %d, want 0 for a limit-skipping tail", got)
	}
}

// TestPumpRxWriteErrorLoggedOnce pins the RX side: a failing local
// WriteToUDP in pumpTailnetToLocal is logged one-shot (loggedRxErr).
func TestPumpRxWriteErrorLoggedOnce(t *testing.T) {
	localConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	// Closed local leg: WriteToUDP fails deterministically.
	_ = localConn.Close()

	remoteAddr := &net.UDPAddr{IP: net.ParseIP("100.64.0.2"), Port: 20000}
	tail := newFakePacketConn()
	tail.readPacket = []byte("down")
	tail.readAddr = remoteAddr
	defer func() { _ = tail.Close() }()

	relay := &rtpRelay{
		localConn:    localConn,
		tailConn:     tail,
		lastActive:   time.Now(),
		kind:         "audio-rtp",
		remoteTarget: remoteAddr,
		localTarget:  &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 40000},
	}
	go relay.pumpTailnetToLocal(tail, 0)

	deadline := time.Now().Add(2 * time.Second)
	for {
		relay.mu.Lock()
		logged := relay.loggedRxErr
		relay.mu.Unlock()
		if logged {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("RX write error never logged")
		}
		time.Sleep(10 * time.Millisecond)
	}
}

// TestRelayStatsWindow pins the per-second counter window: pump
// bumps (incl. max/big thresholds) drain to zero on flush, an idle
// closed relay unregisters from the live set, and a second flush of
// an empty window is a no-op.
func TestRelayStatsWindow(t *testing.T) {
	relay := &rtpRelay{kind: "audio-rtp", closed: true}
	trackRelayLive(relay)
	relayLiveMu.Lock()
	_, tracked := relayLive[relay]
	relayLiveMu.Unlock()
	if !tracked {
		t.Fatal("relay not tracked after trackRelayLive")
	}

	// TX: two packets (one over the 1252 threshold), one drop each kind.
	relay.txPkts.Add(2)
	relay.txBytes.Add(300 + 2000)
	relay.txBig.Add(1)
	bumpMax(&relay.txMax, 300)
	bumpMax(&relay.txMax, 2000)
	bumpMax(&relay.txMax, 100) // below current max: must not lower
	if got := relay.txMax.Load(); got != 2000 {
		t.Fatalf("txMax = %d after bumps, want 2000 (monotonic)", got)
	}
	relay.txSpoof.Add(1)
	relay.txNil.Add(1)
	relay.txWerr.Add(1)
	relay.txDropBig.Add(1)
	// RX: one packet, one drop of each kind.
	relay.rxPkts.Add(1)
	relay.rxBytes.Add(640)
	relay.rxBig.Add(1)
	bumpMax(&relay.rxMax, 640)
	bumpMax(&relay.rxMax, 10) // must not lower
	if got := relay.rxMax.Load(); got != 640 {
		t.Fatalf("rxMax = %d after bumps, want 640 (monotonic)", got)
	}
	relay.rxSpoof.Add(1)
	relay.rxNil.Add(1)
	relay.rxWerr.Add(1)

	relay.flushRelayStats()

	// Every counter in the window must drain (checker mutation pin).
	for name, got := range map[string]uint64{
		"txPkts": relay.txPkts.Load(), "txBytes": relay.txBytes.Load(),
		"txBig": relay.txBig.Load(), "txMax": relay.txMax.Load(),
		"txSpoof": relay.txSpoof.Load(), "txNil": relay.txNil.Load(), "txWerr": relay.txWerr.Load(),
		"txDropBig": relay.txDropBig.Load(),
		"rxPkts":    relay.rxPkts.Load(), "rxBytes": relay.rxBytes.Load(),
		"rxBig": relay.rxBig.Load(), "rxMax": relay.rxMax.Load(),
		"rxSpoof": relay.rxSpoof.Load(), "rxNil": relay.rxNil.Load(), "rxWerr": relay.rxWerr.Load(),
	} {
		if got != 0 {
			t.Fatalf("%s = %d after flush, want 0 (window drained)", name, got)
		}
	}

	// The busy window above was emitted, not unregistered; the next
	// (idle) flush unregisters the closed relay — same sequence the
	// 1s ticker drives in production.
	relay.flushRelayStats()
	relayLiveMu.Lock()
	_, tracked = relayLive[relay]
	relayLiveMu.Unlock()
	if tracked {
		t.Fatal("closed relay still tracked after idle flush")
	}

	// Orphaned-bytes window (ccpump DEFECTS on #654 v1): only
	// bytes/big/max moved (pump bumped them after the pkts swap of
	// the previous window) — the flush must emit, not drop them as
	// idle.
	trackRelayLive(relay)
	relay.txBytes.Add(1500)
	relay.txBig.Add(1)
	bumpMax(&relay.txMax, 1500)
	relay.flushRelayStats()
	for name, got := range map[string]uint64{
		"txPkts": relay.txPkts.Load(), "txBytes": relay.txBytes.Load(),
		"txBig": relay.txBig.Load(), "txMax": relay.txMax.Load(),
	} {
		if got != 0 {
			t.Fatalf("%s = %d after orphan-bytes flush, want 0 (emitted, not dropped)", name, got)
		}
	}
	relayLiveMu.Lock()
	_, tracked = relayLive[relay]
	relayLiveMu.Unlock()
	if !tracked {
		t.Fatal("relay unregistered despite emitting orphaned bytes window")
	}
	// Next idle flush unregisters again.
	relay.flushRelayStats()
	relayLiveMu.Lock()
	_, tracked = relayLive[relay]
	relayLiveMu.Unlock()
	if tracked {
		t.Fatal("closed relay still tracked after orphan-window idle flush")
	}

	// Dropbig-only window: an oversize drop with no successful TX in
	// the window must emit, not be discarded as idle.
	trackRelayLive(relay)
	relay.txDropBig.Add(2)
	relay.flushRelayStats()
	if got := relay.txDropBig.Load(); got != 0 {
		t.Fatalf("txDropBig = %d after dropbig-only flush, want 0 (emitted, not dropped)", got)
	}
	relayLiveMu.Lock()
	_, tracked = relayLive[relay]
	relayLiveMu.Unlock()
	if !tracked {
		t.Fatal("relay unregistered despite emitting dropbig window")
	}
	relay.flushRelayStats()
	relayLiveMu.Lock()
	_, tracked = relayLive[relay]
	relayLiveMu.Unlock()
	if tracked {
		t.Fatal("closed relay still tracked after dropbig idle flush")
	}

	// Empty window flush is a harmless no-op.
	relay.flushRelayStats()
}

// blockingWriteConn parks WriteTo until released, so a flush can be
// injected mid-write deterministically (ccpump DEFECTS on #662).
type blockingWriteConn struct {
	net.PacketConn
	entered chan struct{}
	release chan struct{}
}

func (c *blockingWriteConn) WriteTo(p []byte, addr net.Addr) (int, error) {
	close(c.entered)
	<-c.release
	return c.PacketConn.WriteTo(p, addr)
}

// TestPumpMidWriteFlushDoesNotStrand pins ccpump DEFECT 1 on #662:
// statsMu makes track-then-bump atomic against the flush's idle
// delete, so a packet whose WriteTo was in flight during an idle
// flush is still counted and still tracked afterwards.
func TestPumpMidWriteFlushDoesNotStrand(t *testing.T) {
	localConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = localConn.Close() }()
	realTail, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = realTail.Close() }()
	tail := &blockingWriteConn{PacketConn: realTail, entered: make(chan struct{}), release: make(chan struct{})}

	relay := &rtpRelay{
		localConn:    localConn,
		tailConn:     tail,
		localPort:    localConn.LocalAddr().(*net.UDPAddr).Port,
		lastActive:   time.Now(),
		kind:         "audio-rtp",
		remoteTarget: &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 20000},
	}
	trackRelayLive(relay)
	go relay.pumpLocalToTailnet()
	defer relay.close()

	phoneSock, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = phoneSock.Close() }()
	if _, err := phoneSock.WriteToUDP([]byte("up"), localConn.LocalAddr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}
	select {
	case <-tail.entered:
	case <-time.After(2 * time.Second):
		t.Fatal("pump never entered WriteTo")
	}
	// Idle flush while the write is parked (v2 unregistered here).
	relay.flushRelayStats()
	relay.statsMu.Lock()
	preTracked := relay.statsTracked
	relay.statsMu.Unlock()
	if preTracked {
		t.Fatal("precondition broken: relay still tracked after idle flush mid-write")
	}
	close(tail.release)

	deadline := time.Now().Add(2 * time.Second)
	for {
		relay.statsMu.Lock()
		tracked := relay.statsTracked
		relay.statsMu.Unlock()
		if tracked && relay.txPkts.Load() == 1 {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("stranded after mid-write flush: tracked=%v txPkts=%d txBytes=%d",
				tracked, relay.txPkts.Load(), relay.txBytes.Load())
		}
		time.Sleep(10 * time.Millisecond)
	}
	relayLiveMu.Lock()
	_, inLive := relayLive[relay]
	relayLiveMu.Unlock()
	if !inLive {
		t.Fatal("relay not in relayLive after mid-write flush + successful bump")
	}
}

// TestDropOnlyBumpsRetrack pins ccpump DEFECT 2 on #662: drop-path
// bumps (spoof/nil) go through bumpStats, so an idle-unregistered
// relay re-tracks on drop-only activity instead of stranding
// counters until a forwarded packet arrives.
func TestDropOnlyBumpsRetrack(t *testing.T) {
	relay := &rtpRelay{kind: "audio-rtp"}
	trackRelayLive(relay)
	relay.flushRelayStats() // idle window: unregisters
	relay.statsMu.Lock()
	if relay.statsTracked {
		relay.statsMu.Unlock()
		t.Fatal("relay still tracked after idle flush")
	}
	relay.statsMu.Unlock()

	relay.bumpStats(func() { relay.txSpoof.Add(1) })
	relay.bumpStats(func() { relay.rxNil.Add(1) })

	relay.statsMu.Lock()
	tracked := relay.statsTracked
	relay.statsMu.Unlock()
	if !tracked {
		t.Fatal("drop-only bumps did not re-track relay")
	}
	if relay.txSpoof.Load() != 1 || relay.rxNil.Load() != 1 {
		t.Fatalf("drop counters lost: txSpoof=%d rxNil=%d", relay.txSpoof.Load(), relay.rxNil.Load())
	}
	// And the next flush emits (does not unregister) that window.
	relay.flushRelayStats()
	relay.statsMu.Lock()
	tracked = relay.statsTracked
	relay.statsMu.Unlock()
	if !tracked {
		t.Fatal("relay unregistered despite emitting drop window")
	}
}

type testAddr string

func (a testAddr) Network() string { return "test" }
func (a testAddr) String() string  { return string(a) }

func TestAddrToUDPAddrEquality(t *testing.T) {
	// Value equality must not depend on textual Addr formats: a generic
	// Addr and a concrete UDPAddr naming the same endpoint are equal,
	// a different port is not, unparseable/typed-nil normalize to nil.
	if !udpAddrEqual(addrToUDPAddr(testAddr("10.203.63.1:40000")),
		&net.UDPAddr{IP: net.ParseIP("10.203.63.1"), Port: 40000}) {
		t.Fatal("generic and concrete addrs for same endpoint not equal")
	}
	if udpAddrEqual(addrToUDPAddr(testAddr("10.203.63.1:40001")),
		&net.UDPAddr{IP: net.ParseIP("10.203.63.1"), Port: 40000}) {
		t.Fatal("different ports compared equal")
	}
	if addrToUDPAddr(testAddr("garbage")) != nil {
		t.Fatal("unparseable addr normalized non-nil")
	}
	if addrToUDPAddr((*net.UDPAddr)(nil)) != nil {
		t.Fatal("typed-nil addr normalized non-nil")
	}
}

func TestPeerIsLoopback(t *testing.T) {
	cases := []struct {
		addr net.Addr
		want bool
	}{
		{&net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 5060}, true},
		{&net.TCPAddr{IP: net.ParseIP("::1"), Port: 5060}, true},
		{&net.TCPAddr{IP: net.IPv4(10, 0, 0, 5), Port: 5060}, false},
		{&net.TCPAddr{IP: net.IPv4(192, 168, 1, 2), Port: 5060}, false},
		{&net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 5004}, true},
		{&net.UDPAddr{IP: net.IPv4(203, 0, 113, 7), Port: 5004}, false},
		{nil, false},
		{(*net.TCPAddr)(nil), false},
		{(*net.UDPAddr)(nil), false},
		{testAddr("127.0.0.1:9999"), true},
		{testAddr("[::1%lo]:9999"), true},
		{testAddr("203.0.113.9:9999"), false},
		{testAddr("garbage"), false},
	}
	for _, tc := range cases {
		if got := peerIsLoopback(tc.addr); got != tc.want {
			t.Errorf("peerIsLoopback(%v) = %v, want %v", tc.addr, got, tc.want)
		}
	}
}

// TestPumpsRejectSpoofedSourcesAfterSdpBind pins the loopback hardening:
// once SDP processing binds the local/remote targets, packets from any
// other source are dropped (never forwarded, never overwrite the bound
// target), while packets from the bound sources still forward.
// TestIsTailnetAddr pins the CGNAT/ULA ranges used by the RX pump's
// NAT-source learning (#377 hop2).
func TestIsTailnetAddr(t *testing.T) {
	cases := []struct {
		ip   string
		want bool
	}{
		{"100.64.0.1", true},
		{"100.72.205.80", true},
		{"100.127.255.255", true},
		{"100.63.255.255", false},
		{"100.128.0.1", false},
		{"10.203.63.1", false},
		{"192.168.1.1", false},
		{"8.8.8.8", false},
		{"fd7a:115c:a1e0::1", true},
		{"fd7a:115c::1", false},
		{"fd7a:115d::1", false},
		{"fe80::1", false},
		{"2001:db8::1", false},
	}
	for _, tc := range cases {
		if got := isTailnetAddr(net.ParseIP(tc.ip)); got != tc.want {
			t.Fatalf("isTailnetAddr(%s) = %v, want %v", tc.ip, got, tc.want)
		}
	}
	if isTailnetAddr(nil) {
		t.Fatal("isTailnetAddr(nil) = true, want false")
	}
}

// TestPumpTailnetLearnsNatSourceAfterSdpBind is the #377 hop2
// reproduction: SDP binds remoteTarget to the PBX LAN IP
// (10.203.63.1:20016) but return media arrives from the subnet
// router's tailnet IP (100.72.205.80:42441, NAT source). Pre-fix the
// packet is spoof-dropped forever (RX=0); post-fix the pump learns/
// rebinds the tailnet source once and forwards, while a later
// foreign non-tailnet source still drops.
func TestPumpTailnetLearnsNatSourceAfterSdpBind(t *testing.T) {
	localConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = localConn.Close() }()
	phoneSock, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = phoneSock.Close() }()
	phoneAddr := phoneSock.LocalAddr().(*net.UDPAddr)

	tail := newFakePacketConn()
	defer func() { _ = tail.Close() }()
	natSrc := &net.UDPAddr{IP: net.ParseIP("100.72.205.80"), Port: 42441}
	foreignSrc := &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 53000}
	tail.enqueuePacket([]byte("down-nat-1"), natSrc)
	tail.enqueuePacket([]byte("down-nat-2"), natSrc)
	tail.enqueuePacket([]byte("down-foreign"), foreignSrc)

	relay := &rtpRelay{
		localConn:  localConn,
		tailConn:   tail,
		localPort:  localConn.LocalAddr().(*net.UDPAddr).Port,
		lastActive: time.Now(),
		kind:       "audio-rtp",
	}
	relay.setLocalTarget(phoneAddr.Port)
	relay.setRemoteTarget("10.203.63.1", 20016)
	go relay.pumpTailnetToLocal(tail, 0)

	buf := make([]byte, 64)
	readPhone := func(want string) {
		t.Helper()
		_ = phoneSock.SetReadDeadline(time.Now().Add(2 * time.Second))
		n, _, err := phoneSock.ReadFromUDP(buf)
		if err != nil {
			t.Fatalf("phone did not receive %q: %v", want, err)
		}
		if string(buf[:n]) != want {
			t.Fatalf("phone received %q, want %q", buf[:n], want)
		}
	}
	readPhone("down-nat-1")
	readPhone("down-nat-2")

	// Foreign non-tailnet source still drops after learning.
	_ = phoneSock.SetReadDeadline(time.Now().Add(300 * time.Millisecond))
	if n, _, err := phoneSock.ReadFromUDP(buf); err == nil {
		t.Fatalf("foreign source packet forwarded (%d bytes), want drop", n)
	}

	relay.mu.Lock()
	bound := relay.remoteTarget
	relay.mu.Unlock()
	if !udpAddrEqual(addrToUDPAddr(bound), natSrc) {
		t.Fatalf("remoteTarget = %v, want learned NAT source %v", bound, natSrc)
	}
}

func TestPumpsRejectSpoofedSourcesAfterSdpBind(t *testing.T) {
	localConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = localConn.Close() }()
	tailConn, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = tailConn.Close() }()

	relay := &rtpRelay{
		localConn:  localConn,
		tailConn:   tailConn,
		localPort:  localConn.LocalAddr().(*net.UDPAddr).Port,
		lastActive: time.Now(),
		kind:       "audio-rtp",
	}
	go relay.pumpLocalToTailnet()
	go relay.pumpTailnetToLocal(tailConn, 0)

	phoneSock, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = phoneSock.Close() }()
	phoneAddr := phoneSock.LocalAddr().(*net.UDPAddr)
	remoteSock, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = remoteSock.Close() }()
	remoteAddr := remoteSock.LocalAddr().(*net.UDPAddr)
	foreignLocal, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = foreignLocal.Close() }()
	foreignRemote, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = foreignRemote.Close() }()

	// SDP-style binding of both targets.
	relay.setLocalTarget(phoneAddr.Port)
	relay.setRemoteTarget("127.0.0.1", remoteAddr.Port)

	buf := make([]byte, 64)
	expectNone := func(name string, sock *net.UDPConn) {
		t.Helper()
		_ = sock.SetReadDeadline(time.Now().Add(300 * time.Millisecond))
		if n, _, err := sock.ReadFromUDP(buf); err == nil {
			t.Fatalf("%s unexpectedly received %d bytes", name, n)
		}
	}

	// Foreign local source -> relay: dropped, remote receives nothing.
	if _, err := foreignLocal.WriteToUDP([]byte("evil-up"), localConn.LocalAddr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}
	expectNone("remote", remoteSock)

	// Foreign remote source -> relay: dropped, phone receives nothing.
	if _, err := foreignRemote.WriteToUDP([]byte("evil-down"), tailConn.LocalAddr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}
	expectNone("phone", phoneSock)

	// Bound sources still forward both ways.
	if _, err := phoneSock.WriteToUDP([]byte("up-ok"), localConn.LocalAddr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}
	_ = remoteSock.SetReadDeadline(time.Now().Add(2 * time.Second))
	n, _, err := remoteSock.ReadFromUDP(buf)
	if err != nil {
		t.Fatalf("remote did not receive bound-source packet: %v", err)
	}
	if string(buf[:n]) != "up-ok" {
		t.Fatalf("remote got %q, want up-ok", string(buf[:n]))
	}

	if _, err := remoteSock.WriteToUDP([]byte("down-ok"), tailConn.LocalAddr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}
	_ = phoneSock.SetReadDeadline(time.Now().Add(2 * time.Second))
	n, _, err = phoneSock.ReadFromUDP(buf)
	if err != nil {
		t.Fatalf("phone did not receive bound-source packet: %v", err)
	}
	if string(buf[:n]) != "down-ok" {
		t.Fatalf("phone got %q, want down-ok", string(buf[:n]))
	}
}

// fakeSocksServer is a minimal RFC1928/1929 server for tests: it records
// the CONNECT target, optionally verifies credentials, then relays bytes
// to a fixed loopback upstream. Mode decides auth/connect outcomes.
type fakeSocksServer struct {
	ln        net.Listener
	upstream  string
	mode      string // "accept", "deny-auth", "refuse-connect"
	gotTarget chan string
}

func startFakeSocksServer(t *testing.T, upstream, mode string) (*fakeSocksServer, string) {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	return serveFakeSocksListener(t, ln, upstream, mode)
}

func startFakeSocksTlsServer(t *testing.T, cert tls.Certificate, upstream, mode string) (*fakeSocksServer, string) {
	t.Helper()
	ln, err := tls.Listen("tcp", "127.0.0.1:0", &tls.Config{
		Certificates: []tls.Certificate{cert},
		MinVersion:   tls.VersionTLS12,
	})
	if err != nil {
		t.Fatal(err)
	}
	return serveFakeSocksListener(t, ln, upstream, mode)
}

func serveFakeSocksListener(t *testing.T, ln net.Listener, upstream, mode string) (*fakeSocksServer, string) {
	t.Helper()
	s := &fakeSocksServer{ln: ln, upstream: upstream, mode: mode, gotTarget: make(chan string, 16)}
	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			go s.serve(conn)
		}
	}()
	t.Cleanup(func() { _ = ln.Close() })
	return s, ln.Addr().String()
}

func (s *fakeSocksServer) serve(conn net.Conn) {
	defer func() { _ = conn.Close() }()
	// Greeting: VER NMETHODS METHODS
	hdr := make([]byte, 2)
	if _, err := io.ReadFull(conn, hdr); err != nil {
		return
	}
	methods := make([]byte, int(hdr[1]))
	if _, err := io.ReadFull(conn, methods); err != nil {
		return
	}
	if s.mode == "deny-auth" {
		_, _ = conn.Write([]byte{0x05, 0x02})
		authHead := make([]byte, 2)
		if _, err := io.ReadFull(conn, authHead); err != nil {
			return
		}
		ulen := int(authHead[1])
		uname := make([]byte, ulen)
		if _, err := io.ReadFull(conn, uname); err != nil {
			return
		}
		plenB := make([]byte, 1)
		if _, err := io.ReadFull(conn, plenB); err != nil {
			return
		}
		pass := make([]byte, int(plenB[0]))
		if _, err := io.ReadFull(conn, pass); err != nil {
			return
		}
		_, _ = conn.Write([]byte{0x01, 0x01}) // auth failure
		return
	}
	_, _ = conn.Write([]byte{0x05, 0x02})
	authHead := make([]byte, 2)
	if _, err := io.ReadFull(conn, authHead); err != nil {
		return
	}
	ulen := int(authHead[1])
	uname := make([]byte, ulen)
	if _, err := io.ReadFull(conn, uname); err != nil {
		return
	}
	plenB := make([]byte, 1)
	if _, err := io.ReadFull(conn, plenB); err != nil {
		return
	}
	pass := make([]byte, int(plenB[0]))
	if _, err := io.ReadFull(conn, pass); err != nil {
		return
	}
	if string(uname) != "socks-user" || string(pass) != "socks-pass" {
		_, _ = conn.Write([]byte{0x01, 0x01})
		return
	}
	_, _ = conn.Write([]byte{0x01, 0x00})
	// CONNECT request: VER CMD RSV ATYP ...
	req := make([]byte, 4)
	if _, err := io.ReadFull(conn, req); err != nil {
		return
	}
	var target string
	switch req[3] {
	case 0x01:
		b := make([]byte, 4)
		if _, err := io.ReadFull(conn, b); err != nil {
			return
		}
		target = net.IP(b).String()
	case 0x03:
		lb := make([]byte, 1)
		if _, err := io.ReadFull(conn, lb); err != nil {
			return
		}
		b := make([]byte, int(lb[0]))
		if _, err := io.ReadFull(conn, b); err != nil {
			return
		}
		target = string(b)
	default:
		return
	}
	pb := make([]byte, 2)
	if _, err := io.ReadFull(conn, pb); err != nil {
		return
	}
	port := int(pb[0])<<8 | int(pb[1])
	s.gotTarget <- target + ":" + itoa(port)
	if s.mode == "refuse-connect" {
		_, _ = conn.Write([]byte{0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
		return
	}
	up, err := net.DialTimeout("tcp", s.upstream, 3*time.Second)
	if err != nil {
		_, _ = conn.Write([]byte{0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
		return
	}
	defer func() { _ = up.Close() }()
	_, _ = conn.Write([]byte{0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
	go func() { _, _ = io.Copy(up, conn) }()
	_, _ = io.Copy(conn, up)
}

func itoa(v int) string {
	if v == 0 {
		return "0"
	}
	digits := ""
	for v > 0 {
		digits = string(rune('0'+v%10)) + digits
		v /= 10
	}
	return digits
}

// socksProxyRun drives socks5Connect against a scripted proxy and returns
// every byte the client sent plus the client's error. reply holds the proxy's
// answers, one per expected client message of want[i] bytes.
func socksProxyRun(t *testing.T, host string, port int, user, pass string, want []int, reply [][]byte) ([]byte, error) {
	t.Helper()
	client, proxy := net.Pipe()
	_ = client.SetDeadline(time.Now().Add(5 * time.Second))
	_ = proxy.SetDeadline(time.Now().Add(5 * time.Second))
	got := make(chan []byte, 1)
	go func() {
		var seen []byte
		for i, n := range want {
			b := make([]byte, n)
			if _, err := io.ReadFull(proxy, b); err != nil {
				break
			}
			seen = append(seen, b...)
			if _, err := proxy.Write(reply[i]); err != nil {
				break
			}
		}
		_ = proxy.Close()
		got <- seen
	}()
	err := socks5Connect(context.Background(), client, host, port, user, pass)
	_ = client.Close()
	return <-got, err
}

// TestSocks5ConnectRequestBytes pins the client's wire bytes. RFC 1928
// section 3: "The client connects to the server, and sends a version
// identifier/method selection message"; section 4: ATYP "IP V4 address:
// X'01', DOMAINNAME: X'03', IP V6 address: X'04'"; RFC 1929 section 2 for
// the username/password subnegotiation.
func TestSocks5ConnectRequestBytes(t *testing.T) {
	okReply := []byte{0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0}
	v6 := net.ParseIP("::1").To16()
	cases := []struct {
		host string
		addr []byte
	}{
		{"127.0.0.1", []byte{0x01, 127, 0, 0, 1}},
		{"::1", append([]byte{0x04}, v6...)},
		{"sip.example.com", append([]byte{0x03, 15}, "sip.example.com"...)},
	}
	for _, tc := range cases {
		req := append(append([]byte{0x05, 0x01, 0x00}, tc.addr...), 0x13, 0xC5)
		got, err := socksProxyRun(t, tc.host, 5061, "", "", []int{3, len(req)}, [][]byte{{0x05, 0x00}, okReply})
		if err != nil {
			t.Fatalf("%s: %v", tc.host, err)
		}
		if want := append([]byte{0x05, 0x01, 0x00}, req...); !bytes.Equal(got, want) {
			t.Fatalf("%s: sent %v, want %v", tc.host, got, want)
		}
	}

	req := []byte{0x05, 0x01, 0x00, 0x01, 127, 0, 0, 1, 0x13, 0xC5}
	auth := []byte{0x01, 1, 'u', 2, 'p', 'w'}
	got, err := socksProxyRun(t, "127.0.0.1", 5061, "u", "pw", []int{4, len(auth), len(req)},
		[][]byte{{0x05, 0x02}, {0x01, 0x00}, okReply})
	if err != nil {
		t.Fatalf("user/pass: %v", err)
	}
	want := append(append([]byte{0x05, 0x02, 0x00, 0x02}, auth...), req...)
	if !bytes.Equal(got, want) {
		t.Fatalf("user/pass: sent %v, want %v", got, want)
	}
}

// TestSocks5ConnectFailsClosed pins that every refusal or malformed reply is
// an error, that no error carries the password, and that invalid targets are
// rejected before a byte is sent.
func TestSocks5ConnectFailsClosed(t *testing.T) {
	const pass = "s3cret-pw"
	greet, authLen, req := 4, 3+1+len(pass), 10
	sel, authOK := []byte{0x05, 0x02}, []byte{0x01, 0x00}
	cases := []struct {
		name  string
		want  []int
		reply [][]byte
	}{
		{"bad version", []int{greet}, [][]byte{{0x04, 0x00}}},
		{"no acceptable method", []int{greet}, [][]byte{{0x05, 0xFF}}},
		{"unknown method", []int{greet}, [][]byte{{0x05, 0x01}}},
		{"auth refused", []int{greet, authLen}, [][]byte{sel, {0x01, 0x01}}},
		{"connect refused", []int{greet, authLen, req}, [][]byte{sel, authOK, {0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0}}},
		{"bad reserved byte", []int{greet, authLen, req}, [][]byte{sel, authOK, {0x05, 0x00, 0x01, 0x01, 0, 0, 0, 0, 0, 0}}},
		{"bad address type", []int{greet, authLen, req}, [][]byte{sel, authOK, {0x05, 0x00, 0x00, 0x07}}},
		{"truncated reply", []int{greet, authLen, req}, [][]byte{sel, authOK, {0x05, 0x00, 0x00, 0x01, 0}}},
	}
	for _, tc := range cases {
		_, err := socksProxyRun(t, "127.0.0.1", 5061, "u", pass, tc.want, tc.reply)
		if err == nil {
			t.Fatalf("%s: succeeded, want error", tc.name)
		}
		if strings.Contains(err.Error(), pass) {
			t.Fatalf("%s: error carries the password: %v", tc.name, err)
		}
	}
	// A proxy that demands a login we do not have must not get a tunnel.
	if _, err := socksProxyRun(t, "127.0.0.1", 5061, "", "", []int{3}, [][]byte{{0x05, 0x02}}); err == nil {
		t.Fatal("login demanded without credentials: succeeded")
	}
	for _, bad := range []struct {
		host string
		port int
	}{
		{"sip.example.com", 0},
		{"sip.example.com", 65536},
		{"", 5061},
		{strings.Repeat("a", 256), 5061},
	} {
		if _, err := socksProxyRun(t, bad.host, bad.port, "", "", []int{3}, [][]byte{{0x05, 0x00}}); err == nil {
			t.Fatalf("%q:%d succeeded, want error", bad.host, bad.port)
		}
	}
}

// TestSocks5ConnectDomainAtyp03 drives socks5Connect against a fake
// proxy on net.Pipe (issue #53 reconciliation): the CONNECT request
// must carry ATYP=0x03 domain addressing, and an ATYP=0x03
// bound-address reply must parse.
func TestSocks5ConnectDomainAtyp03(t *testing.T) {
	client, proxy := net.Pipe()
	defer func() { _ = client.Close() }()
	defer func() { _ = proxy.Close() }()
	_ = client.SetDeadline(time.Now().Add(5 * time.Second))
	_ = proxy.SetDeadline(time.Now().Add(5 * time.Second))

	errCh := make(chan error, 1)
	go func() {
		greet := make([]byte, 3)
		if _, err := io.ReadFull(proxy, greet); err != nil {
			errCh <- err
			return
		}
		if !bytes.Equal(greet, []byte{0x05, 0x01, 0x00}) {
			errCh <- fmt.Errorf("greeting = %v", greet)
			return
		}
		if _, err := proxy.Write([]byte{0x05, 0x00}); err != nil {
			errCh <- err
			return
		}
		head := make([]byte, 4)
		if _, err := io.ReadFull(proxy, head); err != nil {
			errCh <- err
			return
		}
		if !bytes.Equal(head, []byte{0x05, 0x01, 0x00, 0x03}) {
			errCh <- fmt.Errorf("connect head = %v, want ATYP domain", head)
			return
		}
		lb := make([]byte, 1)
		if _, err := io.ReadFull(proxy, lb); err != nil {
			errCh <- err
			return
		}
		domain := make([]byte, int(lb[0]))
		if _, err := io.ReadFull(proxy, domain); err != nil {
			errCh <- err
			return
		}
		if string(domain) != "sip.example.com" {
			errCh <- fmt.Errorf("connect domain = %q", domain)
			return
		}
		pb := make([]byte, 2)
		if _, err := io.ReadFull(proxy, pb); err != nil {
			errCh <- err
			return
		}
		if !bytes.Equal(pb, []byte{0x13, 0xC5}) {
			errCh <- fmt.Errorf("connect port bytes = %v", pb)
			return
		}
		reply := append([]byte{0x05, 0x00, 0x00, 0x03, 11}, []byte("bound.local")...)
		reply = append(reply, 0x0A, 0x0B)
		if _, err := proxy.Write(reply); err != nil {
			errCh <- err
			return
		}
		errCh <- nil
	}()

	if err := socks5Connect(context.Background(), client, "sip.example.com", 5061, "", ""); err != nil {
		t.Fatalf("socks5Connect domain: %v", err)
	}
	if err := <-errCh; err != nil {
		t.Fatal(err)
	}
}

func TestSocks5ConnectRejectsEmptyDomainBoundAddress(t *testing.T) {
	_, err := socksProxyRun(t, "sip.example.com", 5061, "", "", []int{3, 25}, [][]byte{
		{0x05, 0x00},
		{0x05, 0x00, 0x00, 0x03, 0x00, 0x13, 0xC5},
	})
	if err == nil {
		t.Fatal("empty domain bound address succeeded, want error")
	}
}

func TestSocks5ConnectContextDeadline(t *testing.T) {
	client, proxy := net.Pipe()
	defer client.Close()
	defer proxy.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 100*time.Millisecond)
	defer cancel()
	start := time.Now()
	err := socks5Connect(ctx, client, "sip.example.com", 5061, "", "")
	if err == nil {
		t.Fatal("handshake without a greeting response succeeded")
	}
	if elapsed := time.Since(start); elapsed > 3*time.Second {
		t.Fatalf("handshake did not honor context deadline: returned after %v", elapsed)
	}
}

func TestSocks5ConnectContextCancelled(t *testing.T) {
	client, proxy := net.Pipe()
	defer client.Close()
	defer proxy.Close()
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	start := time.Now()
	err := socks5Connect(ctx, client, "sip.example.com", 5061, "", "")
	if err == nil {
		t.Fatal("cancelled handshake succeeded")
	}
	if elapsed := time.Since(start); elapsed > 3*time.Second {
		t.Fatalf("handshake did not honor context cancellation: returned after %v", elapsed)
	}
}

func TestSocks5ConnectRejectsInvalidPort(t *testing.T) {
	for _, port := range []int{0, -1, 65536} {
		client, server := net.Pipe()
		err := socks5Connect(context.Background(), client, "sip.example.com", port, "", "")
		_ = client.Close()
		_ = server.Close()
		if err == nil {
			t.Errorf("socks5Connect port %d succeeded, want error", port)
		}
	}
}

func TestServeFramedOverSocksForwardsSipFrames(t *testing.T) {
	cert, pool := testCAAndLeaf(t)
	tlsAddr, accept, closeFn := startTestTlsServer(t, cert)
	defer closeFn()

	// Fake TLS SIP registrar: read one frame, reply 200. Accept loop
	// (not single-accept): startSocksTunnel's eager probe dial
	// consumes one connection before the real framed leg (#625).
	received := make(chan string, 1)
	go func() {
		for {
			conn, err := accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer func() { _ = conn.Close() }()
				frame, err := readSipTcpFrame(bufio.NewReader(conn))
				if err != nil {
					return
				}
				select {
				case received <- string(frame):
				default:
				}
				resp := "SIP/2.0 200 OK\r\n" +
					"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK1\r\n" +
					"From: <sip:101@127.0.0.1>;tag=1\r\n" +
					"To: <sip:101@127.0.0.1>\r\n" +
					"Call-ID: t1\r\n" +
					"CSeq: 1 REGISTER\r\n" +
					"Content-Length: 0\r\n\r\n"
				_, _ = conn.Write([]byte(resp))
			}(conn)
		}
	}()

	socks, socksAddr := startFakeSocksServer(t, tlsAddr, "accept")

	inst := &sipRelayInstance{
		transport:     "SOCKS5TLS",
		remoteHost:    "127.0.0.1",
		remotePort:    5061,
		localPort:     5060,
		tlsRootCAs:    pool,
		socksMode:     true,
		socksProxy:    socksAddr,
		socksUser:     "socks-user",
		socksPassword: "socks-pass",
		key:           "socks-test",
	}

	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	clientSide, relaySide := net.Pipe()
	defer func() { _ = clientSide.Close() }()
	defer func() { _ = relaySide.Close() }()
	go inst.handleSocksConnection(ctx, relaySide, "127.0.0.1:5060")

	// INVITE with an SDP body: Slice A is byte-identical passthrough -
	// the registrar must receive exactly what the engine emitted (no
	// header/SDP rewrite in SOCKS mode, unlike the tsnet path).
	sdp := "v=0\r\n" +
		"o=- 1 1 IN IP4 127.0.0.1\r\n" +
		"s=-\r\n" +
		"c=IN IP4 127.0.0.1\r\n" +
		"t=0 0\r\n" +
		"m=audio 40000 RTP/AVP 0\r\n"
	invite := "INVITE sip:102@127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK1;rport\r\n" +
		"From: <sip:101@127.0.0.1>;tag=1\r\n" +
		"To: <sip:102@127.0.0.1>\r\n" +
		"Call-ID: t1\r\n" +
		"CSeq: 1 INVITE\r\n" +
		"Contact: <sip:101@127.0.0.1:5060;transport=tcp>\r\n" +
		"Content-Type: application/sdp\r\n" +
		"Content-Length: " + itoa(len(sdp)) + "\r\n\r\n" + sdp

	go func() { _, _ = clientSide.Write([]byte(invite)) }()

	select {
	case got := <-received:
		if got != invite {
			t.Fatalf("SOCKS passthrough not byte-identical:\ngot:  %q\nwant: %q", got, invite)
		}
	case <-time.After(6 * time.Second):
		t.Fatal("timeout waiting for registrar frame via SOCKS")
	}

	select {
	case target := <-socks.gotTarget:
		if target != "127.0.0.1:5061" {
			t.Fatalf("SOCKS CONNECT target = %s, want 127.0.0.1:5061", target)
		}
	default:
		t.Fatal("SOCKS server never recorded CONNECT")
	}

	_ = clientSide.SetReadDeadline(time.Now().Add(5 * time.Second))
	buf := make([]byte, 4096)
	n, err := clientSide.Read(buf)
	if err != nil {
		t.Fatalf("client read response via SOCKS relay: %v", err)
	}
	if !strings.Contains(string(buf[:n]), "200 OK") {
		t.Fatalf("unexpected response: %q", string(buf[:n]))
	}
}

func TestSocksAuthDeniedFailsClosed(t *testing.T) {
	cert, pool := testCAAndLeaf(t)
	tlsAddr, accept, closeFn := startTestTlsServer(t, cert)
	defer closeFn()
	accepted := make(chan struct{}, 1)
	go func() {
		if conn, err := accept(); err == nil {
			accepted <- struct{}{}
			_ = conn.Close()
		}
	}()

	_, socksAddr := startFakeSocksServer(t, tlsAddr, "deny-auth")
	inst := &sipRelayInstance{
		transport:     "SOCKS5TLS",
		remoteHost:    "127.0.0.1",
		remotePort:    5061,
		localPort:     5060,
		tlsRootCAs:    pool,
		socksMode:     true,
		socksProxy:    socksAddr,
		socksUser:     "socks-user",
		socksPassword: "wrong-pass",
		key:           "socks-test-deny",
	}

	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	clientSide, relaySide := net.Pipe()
	defer func() { _ = clientSide.Close() }()
	done := make(chan struct{})
	go func() {
		defer close(done)
		inst.handleSocksConnection(ctx, relaySide, "127.0.0.1:5060")
	}()

	// Handler must fail closed (close client) without reaching the registrar.
	_ = clientSide.SetReadDeadline(time.Now().Add(5 * time.Second))
	buf := make([]byte, 16)
	if _, err := clientSide.Read(buf); err == nil {
		t.Fatal("expected handler to close client connection on auth denial")
	}
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatal("handler did not exit after auth denial")
	}
	select {
	case <-accepted:
		t.Fatal("registrar received a connection despite SOCKS auth denial")
	default:
	}
}

// TestEnsureSocksRelayConcurrentAndRotation: concurrent ensures for the
// same key converge on one relay/port; a password change replaces the
// relay (new instance carries the new credentials) instead of reusing
// the stale one.
func TestEnsureSocksRelayConcurrentAndRotation(t *testing.T) {
	const proxyPort = 19080
	args := func(pass string) (string, int, string, string, string, int, string) {
		return "127.0.0.1", proxyPort, "socks-user", pass, "127.0.0.1", 5061, ""
	}
	ports := make(chan int, 8)
	for i := 0; i < 8; i++ {
		go func() {
			ph, pp, pu, pw, rh, rp, ca := args("pass-a")
			ports <- EnsureSocksRelay(ph, pp, pu, pw, false, rh, rp, ca)
		}()
	}
	first := <-ports
	if first <= 0 {
		t.Fatalf("EnsureSocksRelay returned %d", first)
	}
	for i := 1; i < 8; i++ {
		if p := <-ports; p != first {
			t.Fatalf("concurrent ensure returned %d, want shared %d", p, first)
		}
	}

	ph, pp, pu, _, rh, rp, ca := args("pass-b")
	rotated := EnsureSocksRelay(ph, pp, pu, "pass-b", false, rh, rp, ca)
	if rotated <= 0 {
		t.Fatalf("rotated EnsureSocksRelay returned %d", rotated)
	}
	key := fmt.Sprintf("socks:%s:%d:%s->%s:%d", ph, pp, pu, rh, rp)
	mu.Lock()
	inst, ok := relays[key]
	mu.Unlock()
	if !ok {
		t.Fatalf("relay %q missing after rotation", key)
	}
	if inst.socksPassword != "pass-b" {
		t.Fatalf("relay still carries old credentials after rotation")
	}
	if inst.localPort != rotated {
		t.Fatalf("map relay port %d != returned %d", inst.localPort, rotated)
	}

	StopAllRelays()
	// After stop, the shared port must refuse new loopback connections.
	// Listener close happens on the instance ctx goroutine, so poll
	// briefly instead of asserting on the first dial.
	refused := false
	for i := 0; i < 50 && !refused; i++ {
		conn, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", rotated), 100*time.Millisecond)
		if err != nil {
			refused = true
			break
		}
		_ = conn.Close()
		time.Sleep(40 * time.Millisecond)
	}
	if !refused {
		t.Fatal("loopback listener still accepting after StopAllRelays")
	}
}

func TestIsVoipMsHost(t *testing.T) {
	cases := []struct {
		host string
		want bool
	}{
		{"voip.ms", true},
		{"toronto3.voip.ms", true},
		{"atlanta.voip.ms", true},
		{"VOIP.MS", true},
		{"Toronto3.VoIP.MS.", true},
		{"notvoip.ms", false},
		{"voip.ms.example.com", false},
		{"examplevoip.ms", false},
		{"voip.ms.evil.com", false},
		{"127.0.0.1", false},
		{"", false},
	}
	for _, tc := range cases {
		if got := isVoipMsHost(tc.host); got != tc.want {
			t.Errorf("isVoipMsHost(%q) = %v, want %v", tc.host, got, tc.want)
		}
	}
}

// TestDialSipRemoteTLSLegacyRsaScoping pins DECISION-voipms-rsa: an
// RSA-kex-only server completes only for voip.ms hostnames (single
// AES-256-GCM suite, after ECDHE), still fails for other hosts, and
// certificate verification still applies on the voip.ms path.
func TestDialSipRemoteTLSLegacyRsaScoping(t *testing.T) {
	rsaKey, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatal(err)
	}
	tmpl := &x509.Certificate{
		SerialNumber: big.NewInt(7),
		Subject:      pkix.Name{CommonName: "toronto3.voip.ms"},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature | x509.KeyUsageKeyEncipherment,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		DNSNames:     []string{"toronto3.voip.ms"},
		IPAddresses:  []net.IP{net.IPv4(127, 0, 0, 1)},
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &rsaKey.PublicKey, rsaKey)
	if err != nil {
		t.Fatal(err)
	}
	certPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
	keyPEM := pem.EncodeToMemory(&pem.Block{Type: "RSA PRIVATE KEY", Bytes: x509.MarshalPKCS1PrivateKey(rsaKey)})
	pair, err := tls.X509KeyPair(certPEM, keyPEM)
	if err != nil {
		t.Fatal(err)
	}
	pool := x509.NewCertPool()
	if !pool.AppendCertsFromPEM(certPEM) {
		t.Fatal("pool append failed")
	}

	startRsaOnly := func(t *testing.T) string {
		t.Helper()
		ln, err := tls.Listen("tcp", "127.0.0.1:0", &tls.Config{
			Certificates: []tls.Certificate{pair},
			CipherSuites: []uint16{tls.TLS_RSA_WITH_AES_256_GCM_SHA384},
			MinVersion:   tls.VersionTLS12,
			MaxVersion:   tls.VersionTLS12,
		})
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = ln.Close() })
		go func() {
			for {
				c, err := ln.Accept()
				if err != nil {
					return
				}
				go func(c net.Conn) {
					defer func() { _ = c.Close() }()
					_ = c.SetReadDeadline(time.Now().Add(10 * time.Second))
					_, _ = io.Copy(io.Discard, c)
				}(c)
			}
		}()
		return ln.Addr().String()
	}

	dial := func(t *testing.T, addr, serverName string, p *x509.CertPool) (uint16, error) {
		t.Helper()
		raw, err := net.DialTimeout("tcp", addr, 5*time.Second)
		if err != nil {
			t.Fatal(err)
		}
		conn, err := dialSipRemoteTLS(context.Background(), raw, serverName, p)
		if err != nil {
			return 0, err
		}
		defer func() { _ = conn.Close() }()
		return conn.(*tls.Conn).ConnectionState().CipherSuite, nil
	}

	// voip.ms hostname: RSA-only server completes with the legacy suite.
	addr := startRsaOnly(t)
	suite, err := dial(t, addr, "toronto3.voip.ms", pool)
	if err != nil {
		t.Fatalf("voip.ms dial vs RSA-only server: %v", err)
	}
	if suite != tls.TLS_RSA_WITH_AES_256_GCM_SHA384 {
		t.Fatalf("voip.ms negotiated %#x, want TLS_RSA_WITH_AES_256_GCM_SHA384", suite)
	}

	// Same server, non-voip.ms hostname: still fails (defaults only).
	addr2 := startRsaOnly(t)
	if _, err := dial(t, addr2, "127.0.0.1", pool); err == nil {
		t.Fatal("RSA-only server completed for non-voip.ms host (must fail)")
	}

	// Bad certificate refused even on the voip.ms path.
	addr3 := startRsaOnly(t)
	if _, err := dial(t, addr3, "toronto3.voip.ms", x509.NewCertPool()); err == nil {
		t.Fatal("bad-CA voip.ms dial completed (must fail verification)")
	}
}

// TestDialSipRemoteTLSModernPreferred pins that a voip.ms server also
// offering ECDHE negotiates ECDHE, never the legacy RSA suite.
func TestDialSipRemoteTLSModernPreferred(t *testing.T) {
	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	tmpl := &x509.Certificate{
		SerialNumber: big.NewInt(8),
		Subject:      pkix.Name{CommonName: "toronto3.voip.ms"},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		DNSNames:     []string{"toronto3.voip.ms"},
		IPAddresses:  []net.IP{net.IPv4(127, 0, 0, 1)},
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &priv.PublicKey, priv)
	if err != nil {
		t.Fatal(err)
	}
	certPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
	keyDER, err := x509.MarshalECPrivateKey(priv)
	if err != nil {
		t.Fatal(err)
	}
	keyPEM := pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyDER})
	pair, err := tls.X509KeyPair(certPEM, keyPEM)
	if err != nil {
		t.Fatal(err)
	}
	ln, err := tls.Listen("tcp", "127.0.0.1:0", &tls.Config{
		Certificates: []tls.Certificate{pair},
		MinVersion:   tls.VersionTLS12,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = ln.Close() }()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func(c net.Conn) {
				defer func() { _ = c.Close() }()
				_ = c.SetReadDeadline(time.Now().Add(10 * time.Second))
				_, _ = io.Copy(io.Discard, c)
			}(c)
		}
	}()
	pool := x509.NewCertPool()
	if !pool.AppendCertsFromPEM(certPEM) {
		t.Fatal("pool append failed")
	}
	raw, err := net.DialTimeout("tcp", ln.Addr().String(), 5*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	conn, err := dialSipRemoteTLS(context.Background(), raw, "toronto3.voip.ms", pool)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = conn.Close() }()
	suite := conn.(*tls.Conn).ConnectionState().CipherSuite
	if suite == tls.TLS_RSA_WITH_AES_256_GCM_SHA384 {
		t.Fatal("modern server negotiated legacy RSA suite (must prefer ECDHE)")
	}
}

// TestInboundAnswerAdoptedOntoInviteConnection pins the 32s inbound
// bug cure: when the engine answers an inbound INVITE on a NEW local
// connection (instead of reusing the INVITE's connection), the relay
// must splice that reply onto the original session's remote leg —
// not dial a second remote connection (the PBX kills reply-only
// connections after 32s, losing hold/BYE). Fails before the fix:
// the 200 arrives on a second dialed remote connection.
func TestInboundAnswerAdoptedOntoInviteConnection(t *testing.T) {
	var dials atomic.Int32
	registrarConns := make(chan net.Conn, 4)
	inst := &sipRelayInstance{
		transport:  "TCP",
		remoteHost: "127.0.0.1",
		remotePort: 5061,
		dialTCP: func(ctx context.Context, _ string) (net.Conn, error) {
			dials.Add(1)
			a, b := net.Pipe()
			registrarConns <- b
			return a, nil
		},
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	inst.ctx = ctx
	inst.cancel = cancel
	if err := inst.startTcp(ctx); err != nil {
		t.Fatal(err)
	}
	defer inst.close()
	relayAddr := fmt.Sprintf("127.0.0.1:%d", inst.localPort)

	// Engine connection A: like a real engine it REGISTERs first; the
	// INVITE later arrives on this connection's remote leg.
	engineA, err := net.Dial("tcp", relayAddr)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = engineA.Close() }()
	register := "REGISTER sip:127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-reg1\r\n" +
		"From: <sip:100@127.0.0.1>;tag=e0\r\n" +
		"To: <sip:100@127.0.0.1>\r\n" +
		"Call-ID: reg-1\r\nCSeq: 1 REGISTER\r\nContent-Length: 0\r\n\r\n"
	go func() { _, _ = engineA.Write([]byte(register)) }()

	var registrar net.Conn
	select {
	case registrar = <-registrarConns:
	case <-time.After(5 * time.Second):
		t.Fatal("relay never dialed the remote leg")
	}
	defer func() { _ = registrar.Close() }()

	_ = registrar.SetReadDeadline(time.Now().Add(5 * time.Second))
	regGot, err := readSipTcpFrame(bufio.NewReader(registrar))
	if err != nil {
		t.Fatalf("registrar never received REGISTER: %v", err)
	}
	if !strings.Contains(string(regGot), "REGISTER") {
		t.Fatalf("registrar got:\n%s", regGot)
	}
	reg200 := "SIP/2.0 200 OK\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-reg1\r\n" +
		"From: <sip:100@127.0.0.1>;tag=e0\r\n" +
		"To: <sip:100@127.0.0.1>\r\n" +
		"Call-ID: reg-1\r\nCSeq: 1 REGISTER\r\nContent-Length: 0\r\n\r\n"
	go func() { _, _ = registrar.Write([]byte(reg200)) }()
	_ = engineA.SetReadDeadline(time.Now().Add(5 * time.Second))
	if _, err := readSipTcpFrame(bufio.NewReader(engineA)); err != nil {
		t.Fatalf("engine A never received REGISTER 200: %v", err)
	}

	invite := "INVITE sip:100@127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TLS 10.0.0.1:5061;branch=z9hG4bK-inv1\r\n" +
		"From: <sip:200@10.0.0.1>;tag=p1\r\n" +
		"To: <sip:100@127.0.0.1>\r\n" +
		"Call-ID: adopt-1\r\nCSeq: 1 INVITE\r\n" +
		"Contact: <sip:200@10.0.0.1:5061;transport=tls>\r\nContent-Length: 0\r\n\r\n"
	go func() { _, _ = registrar.Write([]byte(invite)) }()

	_ = engineA.SetReadDeadline(time.Now().Add(5 * time.Second))
	gotInv, err := readSipTcpFrame(bufio.NewReader(engineA))
	if err != nil {
		t.Fatalf("engine A never received INVITE: %v", err)
	}
	if !strings.Contains(string(gotInv), "INVITE") {
		t.Fatalf("engine A got:\n%s", gotInv)
	}

	// Engine answers on a NEW connection (the bug shape).
	engineB, err := net.Dial("tcp", relayAddr)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = engineB.Close() }()
	ok200 := "SIP/2.0 200 OK\r\n" +
		"Via: SIP/2.0/TLS 10.0.0.1:5061;branch=z9hG4bK-inv1\r\n" +
		"From: <sip:200@10.0.0.1>;tag=p1\r\n" +
		"To: <sip:100@127.0.0.1>;tag=e1\r\n" +
		"Call-ID: adopt-1\r\nCSeq: 1 INVITE\r\n" +
		"Contact: <sip:100@127.0.0.1:5060;transport=tcp>\r\nContent-Length: 0\r\n\r\n"
	go func() { _, _ = engineB.Write([]byte(ok200)) }()

	_ = registrar.SetReadDeadline(time.Now().Add(5 * time.Second))
	back, err := readSipTcpFrame(bufio.NewReader(registrar))
	if err != nil {
		t.Fatalf("answer never reached registrar on first leg: %v (dials=%d)", err, dials.Load())
	}
	if !strings.Contains(string(back), "200 OK") {
		t.Fatalf("registrar first leg got:\n%s", back)
	}
	if n := dials.Load(); n != 1 {
		t.Fatalf("relay dialed remote %d times, want exactly 1 (adoption)", n)
	}

	// BYE from the registrar on the first leg must reach engine B.
	bye := "BYE sip:100@127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TLS 10.0.0.1:5061;branch=z9hG4bK-bye1\r\n" +
		"From: <sip:200@10.0.0.1>;tag=p1\r\n" +
		"To: <sip:100@127.0.0.1>;tag=e1\r\n" +
		"Call-ID: adopt-1\r\nCSeq: 2 BYE\r\nContent-Length: 0\r\n\r\n"
	go func() { _, _ = registrar.Write([]byte(bye)) }()
	_ = engineB.SetReadDeadline(time.Now().Add(5 * time.Second))
	gotBye, err := readSipTcpFrame(bufio.NewReader(engineB))
	if err != nil {
		t.Fatalf("engine B never received BYE: %v", err)
	}
	if !strings.Contains(string(gotBye), "BYE") {
		t.Fatalf("engine B got:\n%s", gotBye)
	}
}

// TestIdleConnectionDialsAfterPeekGrace pins the grace path: a
// loopback connection whose engine sends nothing first still gets
// its remote leg dialed after adoptPeekGrace (checker find on #574:
// peek-before-dial must not strand send-nothing-first connections).
func TestIdleConnectionDialsAfterPeekGrace(t *testing.T) {
	oldGrace := adoptPeekGrace
	adoptPeekGrace = 30 * time.Millisecond
	defer func() { adoptPeekGrace = oldGrace }()

	registrarConns := make(chan net.Conn, 2)
	inst := &sipRelayInstance{
		transport:  "TCP",
		remoteHost: "127.0.0.1",
		remotePort: 5061,
		dialTCP: func(ctx context.Context, _ string) (net.Conn, error) {
			a, b := net.Pipe()
			registrarConns <- b
			return a, nil
		},
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	inst.ctx = ctx
	inst.cancel = cancel
	if err := inst.startTcp(ctx); err != nil {
		t.Fatal(err)
	}
	defer inst.close()

	// Connect and send nothing.
	engine, err := net.Dial("tcp", fmt.Sprintf("127.0.0.1:%d", inst.localPort))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = engine.Close() }()

	select {
	case registrar := <-registrarConns:
		_ = registrar.Close()
	case <-time.After(3 * time.Second):
		t.Fatal("idle connection never dialed its remote leg after the peek grace")
	}
}

// TestRelayTokenGate pins the #491 first-frame gate: when armed, a
// tokenless first frame is refused before anything reaches the remote
// leg, and a tokened frame is forwarded with the token stripped.
func TestRelayTokenGate(t *testing.T) {
	token := "0123456789abcdef0123456789abcdef"
	frame := func(contact string) string {
		return "REGISTER sip:pbx.example SIP/2.0\r\n" +
			"Via: SIP/2.0/TCP 127.0.0.1:50612;branch=z9hG4bK1\r\n" +
			"From: <sip:101@pbx.example>;tag=1\r\n" +
			"To: <sip:101@pbx.example>\r\n" +
			"Call-ID: tok1\r\n" +
			"CSeq: 1 REGISTER\r\n" +
			"Contact: " + contact + "\r\n" +
			"Content-Length: 0\r\n\r\n"
	}

	run := func(t *testing.T, firstFrame string) (forwarded chan string, clientClosed chan struct{}) {
		t.Helper()
		ln, err := net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		defer func() { _ = ln.Close() }()
		forwarded = make(chan string, 1)
		accepted := make(chan net.Conn, 1)
		go func() {
			conn, err := ln.Accept()
			if err != nil {
				accepted <- nil
				return
			}
			accepted <- conn
			defer func() { _ = conn.Close() }()
			f, err := readSipTcpFrame(bufio.NewReader(conn))
			if err == nil {
				forwarded <- string(f)
			}
		}()
		remoteConn, err := net.Dial("tcp", ln.Addr().String())
		if err != nil {
			t.Fatal(err)
		}
		// The listener is closed when run() returns (defer above), before the
		// caller waits on forwarded: accept must have completed first, or the
		// pending connection is reset and the frame can never reach the remote
		// reader (CI flake: tokened frame never reached remote).
		select {
		case c := <-accepted:
			if c == nil {
				t.Fatal("remote listener accept failed")
			}
		case <-time.After(5 * time.Second):
			t.Fatal("remote listener accept did not complete")
		}

		inst := &sipRelayInstance{
			key:       "token-gate-test",
			socksMode: true,
			authToken: token,
		}
		if got := inst.relayToken(); got != token {
			t.Fatalf("relayToken() = %q, want armed token", got)
		}
		clientSide, relaySide := net.Pipe()
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		done := make(chan struct{})
		go func() {
			defer close(done)
			defer cancel()
			inst.serveFramedConnection(ctx, relaySide, remoteConn, "127.0.0.1:5060")
		}()
		clientClosed = make(chan struct{})
		go func() {
			defer close(clientClosed)
			_ = clientSide.SetReadDeadline(time.Now().Add(6 * time.Second))
			buf := make([]byte, 64)
			_, _ = clientSide.Read(buf)
		}()
		go func() { _, _ = clientSide.Write([]byte(firstFrame)) }()
		return forwarded, clientClosed
	}

	// Tokenless first frame: refused, nothing forwarded.
	forwarded, _ := run(t, frame("<sip:101@127.0.0.1:50612;transport=tcp>"))
	select {
	case got := <-forwarded:
		t.Fatalf("tokenless frame forwarded to remote:\n%s", got)
	case <-time.After(700 * time.Millisecond):
	}

	// Tokened first frame: forwarded, token stripped.
	forwarded, _ = run(t, frame("<sip:101@127.0.0.1:50612;transport=tcp;xev="+token+">"))
	select {
	case got := <-forwarded:
		if strings.Contains(got, "xev=") || strings.Contains(got, token) {
			t.Fatalf("token leaked toward remote:\n%s", got)
		}
		if !strings.Contains(got, "REGISTER") {
			t.Fatalf("forwarded frame malformed:\n%s", got)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("tokened frame never reached remote")
	}
}

func TestRelayTokenHelpers(t *testing.T) {
	token := newRelayToken()
	if len(token) != 32 {
		t.Fatalf("token len = %d, want 32 hex chars", len(token))
	}
	frame := []byte("Contact: <sip:101@127.0.0.1;xev=" + token + ">\r\n")
	if !frameHasRelayToken(frame, token) {
		t.Fatal("own token not detected")
	}
	if frameHasRelayToken(frame, "ffffffffffffffffffffffffffffffff") {
		t.Fatal("foreign token detected")
	}
	stripped := stripRelayToken(frame, token)
	if strings.Contains(string(stripped), "xev=") {
		t.Fatalf("token not stripped: %s", stripped)
	}
	if frameHasRelayToken(frame, "") {
		t.Fatal("empty token matched")
	}
}

func TestUdpTokenGate(t *testing.T) {
	token := "0123456789abcdef0123456789abcdef"
	src := &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 50612}
	other := &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 9999}
	withTok := []byte("REGISTER sip:x SIP/2.0\r\nContact: <sip:a@127.0.0.1;xev=" + token + ">\r\n\r\n")
	without := []byte("REGISTER sip:x SIP/2.0\r\n\r\n")

	// Unarmed: everything passes, no authorization learned.
	if pass, auth := udpTokenGate(src, without, "", nil); !pass || auth != nil {
		t.Fatalf("unarmed: pass=%v auth=%v, want pass + nil", pass, auth)
	}
	// Armed, first packet tokenless (authorized==nil must not panic): drop.
	if pass, _ := udpTokenGate(src, without, token, nil); pass {
		t.Fatal("armed tokenless first packet passed")
	}
	// Armed, first packet tokened: pass + authorize source.
	pass, auth := udpTokenGate(src, withTok, token, nil)
	if !pass || !udpAddrEqual(auth, src) {
		t.Fatalf("armed tokened first packet: pass=%v auth=%v", pass, auth)
	}
	// Authorized source passes without token thereafter.
	if pass, _ := udpTokenGate(src, without, token, auth); !pass {
		t.Fatal("authorized source without token was dropped")
	}
	// Different source still needs the token.
	if pass, _ := udpTokenGate(other, without, token, auth); pass {
		t.Fatal("foreign source without token passed")
	}
	if pass, na := udpTokenGate(other, withTok, token, auth); !pass || !udpAddrEqual(na, other) {
		t.Fatalf("foreign source with token: pass=%v auth=%v", pass, na)
	}
}

func TestSipRelayTokenGetters(t *testing.T) {
	// SOCKS getter against a real EnsureSocksRelay instance (no tsnet
	// needed; the relay only listens until a client connects).
	port := EnsureSocksRelay("127.0.0.1", 19081, "socks-user", "socks-pass", false, "127.0.0.1", 5061, "")
	if port <= 0 {
		t.Fatal("EnsureSocksRelay failed")
	}
	defer StopAllRelays()
	got := SocksRelayToken("127.0.0.1", 19081, "socks-user", false, "127.0.0.1", 5061)
	if len(got) != 32 {
		t.Fatalf("SocksRelayToken = %q, want 32-char token", got)
	}
	// Wrong username / absent relay: empty, and must not arm anything.
	if SocksRelayToken("127.0.0.1", 19081, "wrong-user", false, "127.0.0.1", 5061) != "" {
		t.Fatal("wrong-user lookup returned a token")
	}
	// TLS-wrapped legs are distinct relays (+tls key suffix, #501):
	// the plain getter must not return the TLS relay's token.
	portTLS := EnsureSocksRelay("127.0.0.1", 19082, "socks-user", "socks-pass", true, "127.0.0.1", 5061, "")
	if portTLS <= 0 {
		t.Fatal("EnsureSocksRelay (tls) failed")
	}
	if gotTLS := SocksRelayToken("127.0.0.1", 19082, "socks-user", true, "127.0.0.1", 5061); len(gotTLS) != 32 {
		t.Fatalf("SocksRelayToken(tls) = %q, want 32-char token", gotTLS)
	}
	if SocksRelayToken("127.0.0.1", 19082, "socks-user", false, "127.0.0.1", 5061) != "" {
		t.Fatal("plain lookup returned the TLS relay token")
	}
	if SipRelayToken("127.0.0.1", 5061, "TLS") != "" {
		t.Fatal("absent tailnet relay returned a token")
	}
	// SipRelayToken key reconstruction against a manually registered
	// instance (host casing + transport normalization).
	mu.Lock()
	relays["pbx.example:5061:TLS"] = &sipRelayInstance{key: "pbx.example:5061:TLS", authToken: "fedcba9876543210fedcba9876543210"}
	mu.Unlock()
	defer func() {
		mu.Lock()
		delete(relays, "pbx.example:5061:TLS")
		mu.Unlock()
	}()
	if SipRelayToken("PBX.Example", 5061, "tls") == "" {
		t.Fatal("SipRelayToken did not resolve normalized key")
	}
}

// TestRelayTokenGatePreArmGrandfather pins the arming race: a
// connection opened and used before the gate arms must re-authenticate
// on its next frame after arming instead of being grandfathered.
func TestRelayTokenGatePreArmGrandfather(t *testing.T) {
	token := "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = ln.Close() }()
	forwarded := make(chan string, 4)
	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer func() { _ = conn.Close() }()
				r := bufio.NewReader(conn)
				for {
					f, err := readSipTcpFrame(r)
					if err != nil {
						return
					}
					forwarded <- string(f)
				}
			}(conn)
		}
	}()
	remoteConn, err := net.Dial("tcp", ln.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	inst := &sipRelayInstance{key: "prearm-test", socksMode: true, authToken: token}
	clientSide, relaySide := net.Pipe()
	defer func() { _ = clientSide.Close() }()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	go inst.serveFramedConnection(ctx, relaySide, remoteConn, "127.0.0.1:5060")

	frame := func(contact string) string {
		return "REGISTER sip:pbx.example SIP/2.0\r\nVia: SIP/2.0/TCP 127.0.0.1:50612;branch=z9hG4bK1\r\nFrom: <sip:101@pbx.example>;tag=1\r\nTo: <sip:101@pbx.example>\r\nCall-ID: pre1\r\nCSeq: 1 REGISTER\r\nContact: " + contact + "\r\nContent-Length: 0\r\n\r\n"
	}
	// Pre-arm: tokenless frame forwards (gate off).
	go func() { _, _ = clientSide.Write([]byte(frame("<sip:101@127.0.0.1:50612>"))) }()
	select {
	case <-forwarded:
	case <-time.After(5 * time.Second):
		t.Fatal("pre-arm frame not forwarded")
	}
	// Arm, then a tokenless frame on the SAME connection must be refused.
	inst.relayToken()
	go func() { _, _ = clientSide.Write([]byte(frame("<sip:101@127.0.0.1:50612>"))) }()
	select {
	case got := <-forwarded:
		t.Fatalf("post-arm tokenless frame forwarded (grandfathered):\n%s", got)
	case <-time.After(700 * time.Millisecond):
	}
}

type unexpectedResponseError string

func (e unexpectedResponseError) Error() string { return "unexpected response: " + string(e) }
func errUnexpectedResponse(s string) error      { return unexpectedResponseError(s) }
