package tsbridge

import (
	"bufio"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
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
)

type captureStatusCallback struct {
	mu   sync.Mutex
	logs []string
}

func (c *captureStatusCallback) OnStateChanged(state, ip, loginURL, detail string) {}
func (c *captureStatusCallback) OnLog(line string) {
	c.mu.Lock()
	c.logs = append(c.logs, line)
	c.mu.Unlock()
}
func (c *captureStatusCallback) allLogs() string {
	c.mu.Lock()
	defer c.mu.Unlock()
	return strings.Join(c.logs, "\n")
}

type captureRelayEventCallback struct {
	reboundCh chan string
	failedCh  chan string
}

func newCaptureRelayEventCallback() *captureRelayEventCallback {
	return &captureRelayEventCallback{
		reboundCh: make(chan string, 16),
		failedCh:  make(chan string, 16),
	}
}

func (c *captureRelayEventCallback) OnRelayRebound(key string) {
	select {
	case c.reboundCh <- key:
	default:
	}
}

func (c *captureRelayEventCallback) OnRelayMediaFailed(key, reason string) {
	select {
	case c.failedCh <- key + ":" + reason:
	default:
	}
}

func installTestCallbacks(t *testing.T) (*captureStatusCallback, *captureRelayEventCallback) {
	t.Helper()
	sc := &captureStatusCallback{}
	rc := newCaptureRelayEventCallback()
	mu.Lock()
	oldSC := callback
	oldRC := relayEventCb
	callback = sc
	relayEventCb = rc
	mu.Unlock()
	t.Cleanup(func() {
		StopAllRelays()
		mu.Lock()
		callback = oldSC
		relayEventCb = oldRC
		mu.Unlock()
	})
	return sc, rc
}

func writeTestCAFile(t *testing.T) (tls.Certificate, *x509.CertPool, string) {
	t.Helper()
	caKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	caTpl := &x509.Certificate{
		SerialNumber:          big.NewInt(1),
		Subject:               pkix.Name{CommonName: "test-socks-turn-ca"},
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
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(time.Hour),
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
	caPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: caDER})
	pool := x509.NewCertPool()
	if !pool.AppendCertsFromPEM(caPEM) {
		t.Fatal("CA PEM not appended")
	}
	caPath := filepath.Join(t.TempDir(), "test-ca.pem")
	if err := os.WriteFile(caPath, caPEM, 0o600); err != nil {
		t.Fatal(err)
	}
	return cert, pool, caPath
}

func buildTestInvite(callID string, cseq int, localRtpPort, localRtcpPort int, withVideo bool) string {
	sdpLines := []string{
		"v=0",
		"o=101 1 1 IN IP4 127.0.0.1",
		"s=Call",
		"c=IN IP4 127.0.0.1",
		"t=0 0",
		fmt.Sprintf("m=audio %d RTP/AVP 0", localRtpPort),
		fmt.Sprintf("a=rtcp:%d", localRtcpPort),
		"a=candidate:1 1 UDP 2130706431 192.168.1.5 50000 typ host",
	}
	if withVideo {
		sdpLines = append(sdpLines,
			fmt.Sprintf("m=video %d RTP/AVP 96", localRtpPort+100),
			fmt.Sprintf("a=rtcp:%d", localRtcpPort+100),
			"a=candidate:2 1 UDP 2130706431 192.168.1.5 50100 typ host",
		)
	}
	sdp := strings.Join(sdpLines, "\r\n") + "\r\n"
	return fmt.Sprintf("INVITE sip:200@pbx.example SIP/2.0\r\n"+
		"Via: SIP/2.0/TCP 127.0.0.1:50612;branch=z9hG4bK-%s-%d\r\n"+
		"From: <sip:101@pbx.example>;tag=t1\r\n"+
		"To: <sip:200@pbx.example>\r\n"+
		"Call-ID: %s\r\n"+
		"CSeq: %d INVITE\r\n"+
		"Contact: <sip:101@127.0.0.1:50612;transport=tcp>\r\n"+
		"Content-Type: application/sdp\r\n"+
		"Content-Length: %d\r\n\r\n%s",
		callID, cseq, callID, cseq, len(sdp), sdp)
}

func TestEnsureSocksTurnRelayValidation(t *testing.T) {
	installTestCallbacks(t)
	if p := EnsureSocksTurnRelay("127.0.0.1", 443, "u", "p", true, "sip.example", 5061, "", 443, "tu", "tp", "", "TLS", ""); p != -1 {
		t.Fatalf("expected -1 for blank turnHost, got %d", p)
	}
	if p := EnsureSocksTurnRelay("127.0.0.1", 443, "u", "p", true, "sip.example", 5061, "turn.example", 0, "tu", "tp", "", "TLS", ""); p != -1 {
		t.Fatalf("expected -1 for invalid turnPort, got %d", p)
	}
	if p := EnsureSocksTurnRelay("127.0.0.1", 443, "u", "p", true, "sip.example", 5061, "turn.example", 443, "tu", "tp", "", "SCTP", ""); p != -1 {
		t.Fatalf("expected -1 for invalid turnTransport, got %d", p)
	}
	if p := EnsureSocksTurnRelay("127.0.0.1", 443, "u", "p", true, "sip.example", 5061, "turn.example", 443, "tu", "tp", "", "TLS", "/nonexistent/ca.pem"); p != -1 {
		t.Fatalf("expected -1 for unreadable CA file, got %d", p)
	}
}

func TestLoadSipRelayCAPoolPreservesSystemRootsAndLabCA(t *testing.T) {
	installTestCallbacks(t)
	// Empty path or non-TLS yields nil (default system roots).
	if pool, err := loadSipRelayCAPool("", true, "test"); err != nil || pool != nil {
		t.Fatalf("empty CA path: got pool=%v err=%v, want nil,nil", pool, err)
	}
	if pool, err := loadSipRelayCAPool("/nonexistent/ca.pem", false, "test"); err != nil || pool != nil {
		t.Fatalf("non-TLS CA path: got pool=%v err=%v, want nil,nil", pool, err)
	}
	// Unreadable and empty PEM files fail closed.
	if _, err := loadSipRelayCAPool("/nonexistent/ca.pem", true, "test"); err == nil {
		t.Fatal("expected error for unreadable CA file")
	}
	emptyFile := filepath.Join(t.TempDir(), "empty.pem")
	if err := os.WriteFile(emptyFile, []byte("not a cert"), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := loadSipRelayCAPool(emptyFile, true, "test"); err == nil {
		t.Fatal("expected error for CA file containing no certificates")
	}

	// Custom lab CA is appended on top of system roots.
	labCert, labOnlyPool, caPath := writeTestCAFile(t)
	caPEM, err := os.ReadFile(caPath)
	if err != nil {
		t.Fatal(err)
	}
	pool, err := loadSipRelayCAPool(caPath, true, "test")
	if err != nil || pool == nil {
		t.Fatalf("loadSipRelayCAPool: pool=%v err=%v", pool, err)
	}

	sysPool, sysErr := x509.SystemCertPool()
	if sysErr == nil && sysPool != nil && !sysPool.Equal(x509.NewCertPool()) {
		expected := sysPool.Clone()
		expected.AppendCertsFromPEM(caPEM)
		if !pool.Equal(expected) {
			t.Fatal("returned pool does not match SystemCertPool + lab CA")
		}
		if pool.Equal(labOnlyPool) {
			t.Fatal("returned pool dropped platform system roots")
		}
	}

	// Lab CA leaf succeeds; unrelated untrusted CA leaf is rejected.
	labAddr, labAccept, labClose := startTestTlsServer(t, labCert)
	defer labClose()
	go func() {
		if c, err := labAccept(); err == nil {
			defer func() { _ = c.Close() }()
			buf := make([]byte, 16)
			_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
			_, _ = c.Read(buf)
		}
	}()
	rawLab, err := net.DialTimeout("tcp", labAddr, 3*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	tlsLab, err := dialRemoteTLS(ctx, rawLab, "127.0.0.1", pool)
	if err != nil {
		t.Fatalf("dialRemoteTLS failed for custom lab CA leaf: %v", err)
	}
	_ = tlsLab.Close()

	untrustedCert, _ := testCAAndLeaf(t)
	badAddr, badAccept, badClose := startTestTlsServer(t, untrustedCert)
	defer badClose()
	go func() {
		if c, err := badAccept(); err == nil {
			defer func() { _ = c.Close() }()
			buf := make([]byte, 16)
			_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
			_, _ = c.Read(buf)
		}
	}()
	rawBad, err := net.DialTimeout("tcp", badAddr, 3*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	if tlsBad, err := dialRemoteTLS(ctx, rawBad, "127.0.0.1", pool); err == nil {
		_ = tlsBad.Close()
		t.Fatal("expected dialRemoteTLS to reject untrusted CA leaf")
	}
}

func TestEnsureSocksTurnRelayConcurrentAndRotation(t *testing.T) {
	sc, _ := installTestCallbacks(t)
	_, _, caPath := writeTestCAFile(t)

	ports := make(chan int, 8)
	for i := 0; i < 8; i++ {
		go func() {
			ports <- EnsureSocksTurnRelay(
				"127.0.0.1", 19443, "PROXY_USER_SENTINEL", "PROXY_PASS_SENTINEL", true,
				"127.0.0.1", 5061,
				"127.0.0.1", 19444, "TURN_USER_SENTINEL", "TURN_PASS_SENTINEL", "lab.realm",
				"", caPath,
			)
		}()
	}
	first := <-ports
	if first <= 0 {
		t.Fatalf("EnsureSocksTurnRelay returned %d", first)
	}
	for i := 1; i < 8; i++ {
		if p := <-ports; p != first {
			t.Fatalf("concurrent EnsureSocksTurnRelay returned %d, want %d", p, first)
		}
	}

	// Rotating TURN credentials (same SOCKS leg) must refresh the relay in
	// place: same loopback port, same instance, refreshed creds — no
	// close+recreate, which would churn the port and tear down sessions.
	mu.Lock()
	var preRotInst *sipRelayInstance
	var preRotHash string
	for _, inst := range relays {
		if inst.turnMode {
			preRotInst = inst
			preRotHash = inst.socksCredHash
		}
	}
	mu.Unlock()
	rotated := EnsureSocksTurnRelay(
		"127.0.0.1", 19443, "PROXY_USER_SENTINEL", "PROXY_PASS_SENTINEL", true,
		"127.0.0.1", 5061,
		"127.0.0.1", 19444, "TURN_USER_ROTATED", "TURN_PASS_ROTATED", "lab.realm",
		"TLS", caPath,
	)
	if rotated <= 0 {
		t.Fatalf("rotated EnsureSocksTurnRelay returned %d", rotated)
	}
	if rotated != first {
		t.Fatalf("TURN-cred rotation changed the loopback port: got %d, want same %d (in-place refresh, no recreate)", rotated, first)
	}
	mu.Lock()
	var count int
	var rotatedKey string
	var gotTurnPass string
	var postRotInst *sipRelayInstance
	var postRotHash string
	for k, inst := range relays {
		if inst.turnMode {
			count++
			rotatedKey = k
			gotTurnPass = inst.turnCfg.pass
			postRotInst = inst
			postRotHash = inst.socksCredHash
		}
	}
	mu.Unlock()
	if count != 1 {
		t.Fatalf("expected 1 active SOCKS+TURN relay after rotation, got %d", count)
	}
	if postRotInst != preRotInst {
		t.Fatalf("TURN-cred rotation recreated the relay instance instead of refreshing in place")
	}
	if postRotHash == preRotHash {
		t.Fatalf("socksCredHash not re-stamped after TURN-cred rotation")
	}
	if gotTurnPass != "TURN_PASS_ROTATED" {
		t.Fatalf("TURN credentials did not rotate")
	}
	if strings.Contains(rotatedKey, "PROXY_USER_SENTINEL") || strings.Contains(rotatedKey, "TURN_USER_ROTATED") ||
		strings.Contains(rotatedKey, "PROXY_PASS_SENTINEL") || strings.Contains(rotatedKey, "TURN_PASS_ROTATED") {
		t.Fatalf("relay key leaked username or password: %s", rotatedKey)
	}
	logs := sc.allLogs()
	for _, secret := range []string{"PROXY_USER_SENTINEL", "PROXY_PASS_SENTINEL", "TURN_USER_SENTINEL", "TURN_PASS_SENTINEL", "TURN_USER_ROTATED", "TURN_PASS_ROTATED"} {
		if strings.Contains(logs, secret) {
			t.Fatalf("emitLog leaked %s: %s", secret, logs)
		}
	}

	StopAllRelays()
	conn, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", rotated), 400*time.Millisecond)
	if err == nil {
		_ = conn.Close()
		t.Fatal("loopback listener still accepting after StopAllRelays")
	}
}

// TestEnsureSocksTurnRelayReuseDateProbe pins the #598 residual reuse
// probe on the SOCKS+TURN relay: only the SIP leg is re-probed (TURN-leg
// certificate failures already surface via allocation reasons), so a
// reused relay whose SIP registrar certificate rotated date-bad behind
// the same SOCKS listen address must surface the date code instead of
// the cached port, without closing or deleting the relay.
func TestEnsureSocksTurnRelayReuseDateProbe(t *testing.T) {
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
			first := EnsureSocksTurnRelay(
				proxyHost, proxyPort, "socks-user", "socks-pass", false,
				"127.0.0.1", regPort,
				"127.0.0.1", 19444, "turn-user", "turn-pass", "lab.realm",
				"", caPath,
			)
			if first <= 0 {
				t.Fatalf("first EnsureSocksTurnRelay = %d, want > 0", first)
			}

			// Rotate the SIP registrar's certificate behind the same SOCKS
			// listen address; TURN stays untouched (not probed on reuse).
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

			second := EnsureSocksTurnRelay(
				proxyHost, proxyPort, "socks-user", "socks-pass", false,
				"127.0.0.1", regPort,
				"127.0.0.1", 19444, "turn-user", "turn-pass", "lab.realm",
				"", caPath,
			)
			if second != tc.want {
				t.Fatalf("reused EnsureSocksTurnRelay = %d, want date code %d", second, tc.want)
			}
			mu.Lock()
			var still int
			for _, inst := range relays {
				if inst.turnMode && inst.remoteHost == "127.0.0.1" && inst.remotePort == regPort {
					still++
				}
			}
			mu.Unlock()
			if still != 1 {
				t.Fatalf("SIP+TURN relay for registrar port %d must persist across the date-failed reuse probe, found %d", regPort, still)
			}
		})
	}
}

// TestEnsureSocksTurnRelayRotationReuseDateProbe pins the #598 residual reuse
// probe on the TURN-credential-rotation path (PR #1068 socks-only in-place
// refresh): rotating only the TURN credentials (same SOCKS leg) refreshes the
// existing relay in place, and that refresh arm carries the same SIP-leg reuse
// probe as the hash-match arm, so a registrar certificate rotated date-bad
// behind the same SOCKS listen address must surface the date code (-2/-3)
// instead of the cached port — with the rotated credentials stamped despite
// the date refusal and the relay instance kept (same pointer/port, no
// close+recreate).
func TestEnsureSocksTurnRelayRotationReuseDateProbe(t *testing.T) {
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
			first := EnsureSocksTurnRelay(
				proxyHost, proxyPort, "socks-user", "socks-pass", false,
				"127.0.0.1", regPort,
				"127.0.0.1", 19444, "turn-user", "OLD_TURN_PASS", "lab.realm",
				"", caPath,
			)
			if first <= 0 {
				t.Fatalf("first EnsureSocksTurnRelay = %d, want > 0", first)
			}
			mu.Lock()
			var preRot *sipRelayInstance
			for _, inst := range relays {
				if inst.turnMode && inst.remoteHost == "127.0.0.1" && inst.remotePort == regPort {
					preRot = inst
				}
			}
			mu.Unlock()
			if preRot == nil {
				t.Fatal("SOCKS+TURN relay missing from map after EnsureSocksTurnRelay")
			}
			if preRot.localPort != first {
				t.Fatalf("created relay port %d, map holds %d", first, preRot.localPort)
			}

			// Rotate the SIP registrar's certificate behind the same SOCKS
			// listen address; TURN stays untouched (not probed on reuse).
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

			// Same SOCKS creds/hosts, rotated TURN credentials: the
			// socks-only fingerprint matches, so this refreshes the relay
			// in place instead of close+recreate.
			rotated := EnsureSocksTurnRelay(
				proxyHost, proxyPort, "socks-user", "socks-pass", false,
				"127.0.0.1", regPort,
				"127.0.0.1", 19444, "turn-user", "ROTATED_TURN_PASS", "lab.realm",
				"", caPath,
			)
			if rotated != tc.want {
				t.Fatalf("rotated-cred EnsureSocksTurnRelay = %d, want date code %d, not the cached port %d", rotated, tc.want, first)
			}
			mu.Lock()
			var postRot *sipRelayInstance
			var still int
			for _, inst := range relays {
				if inst.turnMode && inst.remoteHost == "127.0.0.1" && inst.remotePort == regPort {
					still++
					postRot = inst
				}
			}
			mu.Unlock()
			if still != 1 {
				t.Fatalf("SIP+TURN relay for registrar port %d must persist across the date-failed rotation reuse probe, found %d", regPort, still)
			}
			if postRot != preRot {
				t.Fatal("TURN-cred rotation recreated the relay instance instead of refreshing in place")
			}
			if postRot.localPort != first {
				t.Fatalf("TURN-cred rotation churned the loopback port %d -> %d", first, postRot.localPort)
			}
			postRot.mu.Lock()
			gotPass := postRot.turnCfg.pass
			postRot.mu.Unlock()
			if gotPass != "ROTATED_TURN_PASS" {
				t.Fatalf("inst.turnCfg.pass = %q, want rotated %q (refresh stamped despite date refusal)", gotPass, "ROTATED_TURN_PASS")
			}
		})
	}
}

// TestSocksTurnCredRotationInPlaceRebindReadsRefreshedCfg pins #598 residual 1:
// rotating only the TURN credentials (same SOCKS leg) refreshes the existing
// relay in place — same port, same instance — and the rebind path re-allocates
// with the rotated credentials: the fake TURN server, rotated to expect them,
// only accepts the re-allocation after the in-place refresh. A SOCKS-password
// change still recreates the relay (negative control).
func TestSocksTurnCredRotationInPlaceRebindReadsRefreshedCfg(t *testing.T) {
	installTestCallbacks(t)
	cert, _, caPath := writeTestCAFile(t)
	turnSrv := startFakeTurnServer(t, cert, "turn-user", "OLD_TURN_PASS", "lab.realm")

	port1 := EnsureSocksTurnRelay(
		"127.0.0.1", 19443, "proxy-user", "proxy-pass", true,
		"127.0.0.1", 5061,
		turnSrv.host, turnSrv.port, "turn-user", "OLD_TURN_PASS", "lab.realm",
		"TLS", caPath,
	)
	if port1 <= 0 {
		t.Fatalf("EnsureSocksTurnRelay returned %d", port1)
	}
	mu.Lock()
	var inst *sipRelayInstance
	var preHash string
	for _, r := range relays {
		if r.turnMode && r.localPort == port1 {
			inst = r
			preHash = r.socksCredHash
		}
	}
	mu.Unlock()
	if inst == nil {
		t.Fatal("SOCKS+TURN relay missing from map after EnsureSocksTurnRelay")
	}

	stubRelay := func() *rtpRelay {
		t.Helper()
		lc, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
		if err != nil {
			t.Fatal(err)
		}
		tc, err := net.ListenPacket("udp4", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		return &rtpRelay{localConn: lc, tailConn: tc, lastActive: time.Now()}
	}
	pair := &mediaRelayPair{callID: "rot-call", rtp: stubRelay(), rtcp: stubRelay()}
	inst.mu.Lock()
	inst.audioRelays = append(inst.audioRelays, pair)
	inst.mu.Unlock()

	// Baseline: pre-rotation rebind allocates against the fake TURN with the
	// construction-time credentials.
	baseAllocs := atomic.LoadInt64(&turnSrv.allocCount)
	inst.rebindSocksTurn()
	deadline := time.Now().Add(5 * time.Second)
	for atomic.LoadInt64(&turnSrv.allocCount) < baseAllocs+2 {
		if time.Now().After(deadline) {
			allocs := atomic.LoadInt64(&turnSrv.allocCount) - baseAllocs
			t.Fatalf("baseline rebind allocated %d TURN allocs, want >= 2", allocs)
		}
		time.Sleep(20 * time.Millisecond)
	}
	if u := turnSrv.lastSeenUser(); u != "turn-user" {
		t.Fatalf("fake TURN saw username %q, want turn-user", u)
	}

	// Rotate ONLY the TURN credentials; the SOCKS leg is unchanged.
	rotated := EnsureSocksTurnRelay(
		"127.0.0.1", 19443, "proxy-user", "proxy-pass", true,
		"127.0.0.1", 5061,
		turnSrv.host, turnSrv.port, "turn-user-rotated", "NEW_TURN_PASS", "lab.realm-rotated",
		"TLS", caPath,
	)
	if rotated <= 0 {
		t.Fatalf("rotated EnsureSocksTurnRelay returned %d", rotated)
	}
	if rotated != port1 {
		t.Fatalf("TURN-cred rotation changed loopback port %d -> %d, want in-place refresh", port1, rotated)
	}
	mu.Lock()
	var postInst *sipRelayInstance
	var postHash string
	for _, r := range relays {
		if r.turnMode && r.localPort == rotated {
			postInst = r
			postHash = r.socksCredHash
		}
	}
	mu.Unlock()
	if postInst != inst {
		t.Fatal("TURN-cred rotation recreated the relay instance instead of refreshing in place")
	}
	if postHash == preHash {
		t.Fatal("socksCredHash not re-stamped after TURN-cred rotation")
	}
	inst.mu.Lock()
	gotPass := inst.turnCfg.pass
	gotUser := inst.turnCfg.user
	gotRealm := inst.turnCfg.realm
	inst.mu.Unlock()
	if gotPass != "NEW_TURN_PASS" || gotUser != "turn-user-rotated" || gotRealm != "lab.realm-rotated" {
		t.Fatalf("inst.turnCfg not refreshed: user=%q pass=%q realm=%q", gotUser, gotPass, gotRealm)
	}

	// The fake TURN now expects the rotated credentials; the rebind
	// re-allocation can only succeed if it reads the refreshed inst.turnCfg
	// (USERNAME attr recorded by the harness, pass/realm proven by the
	// MESSAGE-INTEGRITY key md5(user:realm:pass) verification).
	turnSrv.setTurnCreds("turn-user-rotated", "NEW_TURN_PASS", "lab.realm-rotated")
	before := atomic.LoadInt64(&turnSrv.allocCount)
	inst.rebindSocksTurn()
	deadline = time.Now().Add(5 * time.Second)
	for atomic.LoadInt64(&turnSrv.allocCount) < before+2 {
		if time.Now().After(deadline) {
			allocs := atomic.LoadInt64(&turnSrv.allocCount) - before
			t.Fatalf("rebind after rotation allocated %d new TURN allocs against the rotated-cred server, want >= 2 (stale credentials reused?)", allocs)
		}
		time.Sleep(20 * time.Millisecond)
	}
	if u := turnSrv.lastSeenUser(); u != "turn-user-rotated" {
		t.Fatalf("fake TURN saw username %q after rotation, want turn-user-rotated", u)
	}

	// Negative control: a SOCKS-password change still recreates the relay.
	rotSocks := EnsureSocksTurnRelay(
		"127.0.0.1", 19443, "proxy-user", "proxy-pass-rotated", true,
		"127.0.0.1", 5061,
		turnSrv.host, turnSrv.port, "turn-user-rotated", "NEW_TURN_PASS", "lab.realm-rotated",
		"TLS", caPath,
	)
	if rotSocks <= 0 {
		t.Fatalf("socks-rotated EnsureSocksTurnRelay returned %d", rotSocks)
	}
	mu.Lock()
	var socksInst *sipRelayInstance
	for _, r := range relays {
		if r.turnMode && r.localPort == rotSocks {
			socksInst = r
		}
	}
	mu.Unlock()
	if socksInst == nil {
		t.Fatal("relay missing after SOCKS-cred rotation")
	}
	if socksInst == inst {
		t.Fatal("SOCKS-password change reused the old relay instance; want close+recreate")
	}
}

func TestSocksTurnOutboundHeadersPublicProxyHostAndInboundViaRestore(t *testing.T) {
	inst := &sipRelayInstance{
		localPort:      5060,
		socksProxyHost: "socks.example.com",
	}
	hdrs := strings.Join([]string{
		"INVITE sip:200@127.0.0.1 SIP/2.0",
		"Via: SIP/2.0/TCP 127.0.0.1:50612;branch=z9hG4bK-hdr-1",
		"From: <sip:101@pbx.example>;tag=t1",
		"To: <sip:200@pbx.example>",
		"Call-ID: hdr-1",
		"CSeq: 1 INVITE",
		"Contact: <sip:101@127.0.0.1:50612;transport=tcp>",
		"Content-Length: 0",
	}, "\r\n")
	headerAddr := inst.socksTurnHeaderAddr("")
	if headerAddr != "socks.example.com:5060" {
		t.Fatalf("headerAddr = %q, want socks.example.com:5060", headerAddr)
	}
	out := rewriteSocksTurnOutboundHeaders(hdrs, "127.0.0.1:50612", "127.0.0.1:5060", headerAddr)
	if !strings.Contains(out, "Via: SIP/2.0/TLS socks.example.com:5060;branch=z9hG4bK-hdr-1;rport\r\n") {
		t.Fatalf("unexpected rewritten Via:\n%s", out)
	}
	if !strings.Contains(out, "Contact: <sip:101@socks.example.com:5060;transport=tls>\r\n") {
		t.Fatalf("unexpected rewritten Contact:\n%s", out)
	}
	if !strings.Contains(out, "INVITE sip:200@127.0.0.1 SIP/2.0\r\n") {
		t.Fatalf("Request-URI unexpectedly modified:\n%s", out)
	}

	resp := strings.Join([]string{
		"SIP/2.0 200 OK",
		"Via: SIP/2.0/TLS socks.example.com:5060;branch=z9hG4bK-hdr-1;rport",
		"Call-ID: hdr-1",
		"CSeq: 1 INVITE",
		"Content-Length: 0",
	}, "\r\n")
	in := rewriteSocksTurnInboundVia(resp, "127.0.0.1:50612", "TCP", headerAddr)
	if !strings.Contains(in, "Via: SIP/2.0/TCP 127.0.0.1:50612;branch=z9hG4bK-hdr-1;rport\r\n") {
		t.Fatalf("inbound Via not restored:\n%s", in)
	}
}

func TestSocksOverTlsHandshakeAndAuthRefusalFailClosed(t *testing.T) {
	sc, _ := installTestCallbacks(t)
	cert, pool := testCAAndLeaf(t)
	sipAddr, acceptSip, closeSip := startTestTlsServer(t, cert)
	defer closeSip()
	sipAccepted := make(chan struct{}, 1)
	go func() {
		if c, err := acceptSip(); err == nil {
			sipAccepted <- struct{}{}
			_ = c.Close()
		}
	}()

	_, socksTlsAddr := startFakeSocksTlsServer(t, cert, sipAddr, "deny-auth")
	turnSrv := startFakeTurnServer(t, cert, "turn-user", "TURN_SECRET_SENTINEL", "lab.realm")
	sh, spStr, _ := net.SplitHostPort(socksTlsAddr)
	_ = atoiStrict(t, spStr)

	inst := &sipRelayInstance{
		key:            "socksturn-deny-test",
		transport:      "SOCKS5TURN",
		remoteHost:     "127.0.0.1",
		remotePort:     5061,
		localPort:      5060,
		tlsRootCAs:     pool,
		socksMode:      true,
		socksProxyTls:  true,
		socksProxyHost: sh,
		socksProxy:     socksTlsAddr,
		socksUser:      "socks-user",
		socksPassword:  "SOCKS_SECRET_SENTINEL",
		turnMode:       true,
		turnCfg: &turnConfig{
			host:      turnSrv.host,
			port:      turnSrv.port,
			user:      "turn-user",
			pass:      "TURN_SECRET_SENTINEL",
			realm:     "lab.realm",
			transport: "TLS",
			rootCAs:   pool,
		},
	}

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	clientSide, relaySide := net.Pipe()
	defer func() { _ = clientSide.Close() }()
	done := make(chan struct{})
	go func() {
		defer close(done)
		inst.handleSocksConnection(ctx, relaySide, "127.0.0.1:5060")
	}()
	_ = clientSide.SetReadDeadline(time.Now().Add(3 * time.Second))
	buf := make([]byte, 16)
	if _, err := clientSide.Read(buf); err == nil {
		t.Fatal("expected close on SOCKS5-over-TLS auth refusal")
	}
	<-done
	select {
	case <-sipAccepted:
		t.Fatal("SIP server accepted connection despite SOCKS5-over-TLS auth refusal")
	default:
	}
	logs := sc.allLogs()
	if strings.Contains(logs, "SOCKS_SECRET_SENTINEL") || strings.Contains(logs, "TURN_SECRET_SENTINEL") {
		t.Fatalf("secret leaked in emitLog: %s", logs)
	}
}

func TestSocksTurnEndToEndTwoWayMediaAndCleanup(t *testing.T) {
	sc, rc := installTestCallbacks(t)
	cert, pool := testCAAndLeaf(t)
	sipAddr, acceptSip, closeSip := startTestTlsServer(t, cert)
	defer closeSip()

	turnSrv := startFakeTurnServer(t, cert, "turn-user", "TURN_SECRET_SENTINEL", "lab.realm")
	_, socksTlsAddr := startFakeSocksTlsServer(t, cert, sipAddr, "accept")

	phoneRtp, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = phoneRtp.Close() }()
	phoneRtcp, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = phoneRtcp.Close() }()

	remoteRtp, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = remoteRtp.Close() }()
	remoteRtcp, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = remoteRtcp.Close() }()

	spoofLocal, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = spoofLocal.Close() }()

	gotInvite := make(chan string, 1)
	gotBye := make(chan string, 1)
	go func() {
		conn, err := acceptSip()
		if err != nil {
			return
		}
		defer func() { _ = conn.Close() }()
		br := bufio.NewReader(conn)
		invFrame, err := readSipTcpFrame(br)
		if err != nil {
			return
		}
		gotInvite <- string(invFrame)

		sdp200 := fmt.Sprintf("v=0\r\no=200 1 1 IN IP4 127.0.0.1\r\ns=Call\r\nc=IN IP4 127.0.0.1\r\nt=0 0\r\nm=audio %d RTP/AVP 0\r\na=rtcp:%d IN IP4 127.0.0.1\r\na=candidate:1 1 UDP 1 10.0.0.9 5555 typ host\r\n",
			remoteRtp.LocalAddr().(*net.UDPAddr).Port,
			remoteRtcp.LocalAddr().(*net.UDPAddr).Port)
		resp := fmt.Sprintf("SIP/2.0 200 OK\r\n"+
			"Via: SIP/2.0/TLS relay.invalid:5060;branch=z9hG4bK-c1-1;rport\r\n"+
			"From: <sip:101@pbx.example>;tag=t1\r\n"+
			"To: <sip:200@pbx.example>;tag=t2\r\n"+
			"Call-ID: c1\r\n"+
			"CSeq: 1 INVITE\r\n"+
			"Content-Type: application/sdp\r\n"+
			"Content-Length: %d\r\n\r\n%s", len(sdp200), sdp200)
		_, _ = conn.Write([]byte(resp))

		byeFrame, err := readSipTcpFrame(br)
		if err == nil {
			gotBye <- string(byeFrame)
		}
	}()

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	inst := &sipRelayInstance{
		key:            "socksturn-e2e",
		transport:      "SOCKS5TURN",
		remoteHost:     "127.0.0.1",
		remotePort:     5061,
		localPort:      5060,
		ctx:            ctx,
		cancel:         cancel,
		tlsRootCAs:     pool,
		socksMode:      true,
		socksProxyTls:  true,
		socksProxyHost: "127.0.0.1",
		socksProxy:     socksTlsAddr,
		socksUser:      "socks-user",
		socksPassword:  "socks-pass",
		turnMode:       true,
		turnCfg: &turnConfig{
			host:      turnSrv.host,
			port:      turnSrv.port,
			user:      "turn-user",
			pass:      "TURN_SECRET_SENTINEL",
			realm:     "lab.realm",
			transport: "TLS",
			rootCAs:   pool,
		},
	}

	before := readStats(t)
	clientSide, relaySide := net.Pipe()
	defer func() { _ = clientSide.Close() }()
	go inst.handleSocksConnection(ctx, relaySide, "127.0.0.1:5060")

	inv := buildTestInvite("c1", 1, phoneRtp.LocalAddr().(*net.UDPAddr).Port, phoneRtcp.LocalAddr().(*net.UDPAddr).Port, false)
	go func() { _, _ = clientSide.Write([]byte(inv)) }()

	var invGot string
	select {
	case invGot = <-gotInvite:
	case <-time.After(5 * time.Second):
		t.Fatal("timeout waiting for rewritten INVITE")
	}
	invHeaders, invBody, _ := splitSipMessage([]byte(invGot))
	if strings.Contains(invHeaders, "127.0.0.1") {
		t.Fatalf("outbound SIP headers leaked 127.0.0.1:\n%s", invHeaders)
	}
	if !strings.Contains(invHeaders, "SIP/2.0/TLS") || !strings.Contains(invHeaders, ";rport") {
		t.Fatalf("outbound Via missing TLS/rport:\n%s", invHeaders)
	}
	if strings.Contains(string(invBody), "a=candidate:") {
		t.Fatalf("outbound SDP did not strip a=candidate:\n%s", string(invBody))
	}
	if parseContentLength(invHeaders) != len(invBody) {
		t.Fatalf("Content-Length mismatch: header=%d body=%d", parseContentLength(invHeaders), len(invBody))
	}
	invEp := extractSdpEndpoints(invBody)
	if invEp.Audio == nil || invEp.Audio.Port == phoneRtp.LocalAddr().(*net.UDPAddr).Port {
		t.Fatalf("outbound audio port not rewritten to TURN port: %+v", invEp.Audio)
	}
	if !strings.Contains(string(invBody), fmt.Sprintf("a=rtcp:%d IN IP4 %s", invEp.Audio.RtcpPort, invEp.Audio.IP)) {
		t.Fatalf("outbound SDP missing explicit a=rtcp:<port> IN IP4 <ip>:\n%s", string(invBody))
	}

	brClient := bufio.NewReader(clientSide)
	_ = clientSide.SetReadDeadline(time.Now().Add(5 * time.Second))
	respFrame, err := readSipTcpFrame(brClient)
	if err != nil {
		t.Fatalf("client read 200 OK: %v", err)
	}
	respHeaders, respBody, _ := splitSipMessage(respFrame)
	if !strings.Contains(respHeaders, "SIP/2.0/TCP 127.0.0.1:50612") {
		t.Fatalf("inbound Via not restored to original engine Via:\n%s", respHeaders)
	}
	if strings.Contains(string(respBody), "a=candidate:") {
		t.Fatalf("inbound SDP did not strip a=candidate:\n%s", string(respBody))
	}
	respEp := extractSdpEndpoints(respBody)
	if respEp.Audio == nil || respEp.Audio.IP != "127.0.0.1" {
		t.Fatalf("inbound SDP not rewritten to 127.0.0.1: %+v", respEp.Audio)
	}

	relayLocalRtp := &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: respEp.Audio.Port}
	relayLocalRtcp := &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: respEp.Audio.RtcpPort}
	turnRtp := &net.UDPAddr{IP: net.ParseIP(invEp.Audio.IP), Port: invEp.Audio.Port}
	turnRtcp := &net.UDPAddr{IP: net.ParseIP(invEp.Audio.IP), Port: invEp.Audio.RtcpPort}

	if _, err := phoneRtp.WriteToUDP([]byte("rtp-up-1"), relayLocalRtp); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 128)
	_ = remoteRtp.SetReadDeadline(time.Now().Add(3 * time.Second))
	n, _, err := remoteRtp.ReadFromUDP(buf)
	if err != nil || string(buf[:n]) != "rtp-up-1" {
		t.Fatalf("remoteRtp got %q err=%v", string(buf[:n]), err)
	}
	if _, err := remoteRtp.WriteToUDP([]byte("rtp-down-1"), turnRtp); err != nil {
		t.Fatal(err)
	}
	_ = phoneRtp.SetReadDeadline(time.Now().Add(3 * time.Second))
	n, _, err = phoneRtp.ReadFromUDP(buf)
	if err != nil || string(buf[:n]) != "rtp-down-1" {
		t.Fatalf("phoneRtp got %q err=%v", string(buf[:n]), err)
	}
	if _, err := phoneRtcp.WriteToUDP([]byte("rtcp-up-1"), relayLocalRtcp); err != nil {
		t.Fatal(err)
	}
	_ = remoteRtcp.SetReadDeadline(time.Now().Add(3 * time.Second))
	n, _, err = remoteRtcp.ReadFromUDP(buf)
	if err != nil || string(buf[:n]) != "rtcp-up-1" {
		t.Fatalf("remoteRtcp got %q err=%v", string(buf[:n]), err)
	}
	if _, err := remoteRtcp.WriteToUDP([]byte("rtcp-down-1"), turnRtcp); err != nil {
		t.Fatal(err)
	}
	_ = phoneRtcp.SetReadDeadline(time.Now().Add(3 * time.Second))
	n, _, err = phoneRtcp.ReadFromUDP(buf)
	if err != nil || string(buf[:n]) != "rtcp-down-1" {
		t.Fatalf("phoneRtcp got %q err=%v", string(buf[:n]), err)
	}

	if _, err := spoofLocal.WriteToUDP([]byte("spoof-up"), relayLocalRtp); err != nil {
		t.Fatal(err)
	}
	_ = remoteRtp.SetReadDeadline(time.Now().Add(250 * time.Millisecond))
	if n, _, err := remoteRtp.ReadFromUDP(buf); err == nil {
		t.Fatalf("spoofed TX leaked %d bytes to remoteRtp", n)
	}

	bye := "BYE sip:200@pbx.example SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:50612;branch=z9hG4bK-bye\r\n" +
		"From: <sip:101@pbx.example>;tag=t1\r\n" +
		"To: <sip:200@pbx.example>;tag=t2\r\n" +
		"Call-ID: c1\r\n" +
		"CSeq: 2 BYE\r\n" +
		"Content-Length: 0\r\n\r\n"
	_, _ = clientSide.Write([]byte(bye))
	select {
	case <-gotBye:
	case <-time.After(3 * time.Second):
		t.Fatal("timeout waiting for BYE on remote")
	}

	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		after := readStats(t)
		if after.AllocationsActive == before.AllocationsActive {
			break
		}
		time.Sleep(25 * time.Millisecond)
	}
	after := readStats(t)
	if after.AllocationsTotal-before.AllocationsTotal != 2 {
		t.Fatalf("expected 2 allocs (RTP+RTCP), got %d", after.AllocationsTotal-before.AllocationsTotal)
	}
	if after.WithdrawalsTotal-before.WithdrawalsTotal != 2 {
		t.Fatalf("expected 2 withdrawals after BYE, got %d", after.WithdrawalsTotal-before.WithdrawalsTotal)
	}
	if after.AllocationsActive != before.AllocationsActive {
		t.Fatalf("allocationsActive leaked after BYE: before=%d after=%d", before.AllocationsActive, after.AllocationsActive)
	}
	select {
	case f := <-rc.failedCh:
		t.Fatalf("unexpected failure callback during clean BYE: %s", f)
	default:
	}
	logs := sc.allLogs()
	if strings.Contains(logs, "TURN_SECRET_SENTINEL") || strings.Contains(logs, "socks-pass") {
		t.Fatalf("secret leaked in emitLog: %s", logs)
	}
}

func TestSocksTurnAllocationFailureSynthesizes503FailClosed(t *testing.T) {
	_, rc := installTestCallbacks(t)
	cert, pool := testCAAndLeaf(t)
	sipAddr, acceptSip, closeSip := startTestTlsServer(t, cert)
	defer closeSip()
	sipGotFrame := make(chan string, 1)
	go func() {
		conn, err := acceptSip()
		if err != nil {
			return
		}
		defer func() { _ = conn.Close() }()
		if f, err := readSipTcpFrame(bufio.NewReader(conn)); err == nil {
			sipGotFrame <- string(f)
		}
	}()

	turnSrv := startFakeTurnServer(t, cert, "turn-user", "turn-pass", "lab.realm")
	turnSrv.allocateErrCode = 403
	_, socksTlsAddr := startFakeSocksTlsServer(t, cert, sipAddr, "accept")

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	inst := &sipRelayInstance{
		key:            "socksturn-503",
		transport:      "SOCKS5TURN",
		remoteHost:     "127.0.0.1",
		remotePort:     5061,
		localPort:      5060,
		ctx:            ctx,
		cancel:         cancel,
		tlsRootCAs:     pool,
		socksMode:      true,
		socksProxyTls:  true,
		socksProxyHost: "127.0.0.1",
		socksProxy:     socksTlsAddr,
		socksUser:      "socks-user",
		socksPassword:  "socks-pass",
		turnMode:       true,
		turnCfg: &turnConfig{
			host:      turnSrv.host,
			port:      turnSrv.port,
			user:      "turn-user",
			pass:      "turn-pass",
			realm:     "lab.realm",
			transport: "TLS",
			rootCAs:   pool,
		},
	}

	clientSide, relaySide := net.Pipe()
	defer func() { _ = clientSide.Close() }()
	go inst.handleSocksConnection(ctx, relaySide, "127.0.0.1:5060")

	inv := buildTestInvite("c-fail", 1, 41000, 41001, false)
	go func() { _, _ = clientSide.Write([]byte(inv)) }()

	_ = clientSide.SetReadDeadline(time.Now().Add(4 * time.Second))
	resp, err := readSipTcpFrame(bufio.NewReader(clientSide))
	if err != nil {
		t.Fatalf("expected synthesized 503 response, got err: %v", err)
	}
	if !strings.HasPrefix(string(resp), "SIP/2.0 503 Audio relay unavailable or refused") {
		t.Fatalf("expected 503, got:\n%s", string(resp))
	}
	select {
	case f := <-sipGotFrame:
		t.Fatalf("unrewritten INVITE leaked to remote SIP server:\n%s", f)
	case <-time.After(250 * time.Millisecond):
	}
	select {
	case <-rc.failedCh:
	case <-time.After(2 * time.Second):
		t.Fatal("expected OnRelayMediaFailed callback on TURN allocate failure")
	}
}

// TestTurnRefusedWhileRegistrationStaysOn is the #53 planner ruling shape:
// TURN refuses every allocation (403) even with valid auth; registration
// STAYS ON over the authenticated SOCKS5 proxy to the verified-TLS registrar
// (200 OK, exactly one REGISTER, no duplicate), the call is refused clearly
// (synthesized 503 + turn-allocate-failed event), and the INVITE never leaves
// the proxy leg (no signaling outside).
func TestTurnRefusedWhileRegistrationStaysOn(t *testing.T) {
	_, rc := installTestCallbacks(t)
	cert, pool, _ := testCAAndLeafDNS(t, []string{"registrar.example"}, []net.IP{net.ParseIP("127.0.0.1")})
	sipAddr, reg, _, closeSip := startIssue52RegistrarServer(t, cert)
	defer closeSip()
	_, sipPortStr, _ := net.SplitHostPort(sipAddr)
	sipPort := atoiStrict(t, sipPortStr)

	turnSrv := startFakeTurnServer(t, cert, "turn-user", "turn-pass", "lab.realm")
	turnSrv.allocateErrCode = 403
	_, socksTlsAddr := startFakeSocksTlsServer(t, cert, sipAddr, "accept")

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	inst := &sipRelayInstance{
		key:            "turn-refused-reg-stays",
		transport:      "SOCKS5TURN",
		remoteHost:     "registrar.example",
		remotePort:     sipPort,
		localPort:      5060,
		ctx:            ctx,
		cancel:         cancel,
		tlsRootCAs:     pool,
		socksMode:      true,
		socksProxyTls:  true,
		socksProxyHost: "127.0.0.1",
		socksProxy:     socksTlsAddr,
		socksUser:      "socks-user",
		socksPassword:  "socks-pass",
		turnMode:       true,
		turnCfg: &turnConfig{
			host:      turnSrv.host,
			port:      turnSrv.port,
			user:      "turn-user",
			pass:      "turn-pass",
			realm:     "lab.realm",
			transport: "TLS",
			rootCAs:   pool,
		},
	}

	clientSide, relaySide := net.Pipe()
	defer func() { _ = clientSide.Close() }()
	go inst.handleSocksConnection(ctx, relaySide, "127.0.0.1:5060")

	register := "REGISTER sip:registrar.example SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK53reg;rport\r\n" +
		"From: <sip:alice@registrar.example>;tag=a1\r\n" +
		"To: <sip:alice@registrar.example>\r\n" +
		"Call-ID: reg53\r\n" +
		"CSeq: 1 REGISTER\r\n" +
		"Contact: <sip:alice@127.0.0.1:5060;transport=tcp>\r\n" +
		"Expires: 600\r\n" +
		"Content-Length: 0\r\n\r\n"
	go func() { _, _ = clientSide.Write([]byte(register)) }()

	_ = clientSide.SetReadDeadline(time.Now().Add(5 * time.Second))
	resp, err := readSipTcpFrame(bufio.NewReader(clientSide))
	if err != nil {
		t.Fatalf("registration 200 OK missing: %v", err)
	}
	if !strings.Contains(string(resp), "200 OK") {
		t.Fatalf("registration did not succeed, got:\n%s", string(resp))
	}
	_ = clientSide.SetReadDeadline(time.Time{})

	inv := buildTestInvite("c-refuse53", 1, 41000, 41001, false)
	go func() { _, _ = clientSide.Write([]byte(inv)) }()

	_ = clientSide.SetReadDeadline(time.Now().Add(5 * time.Second))
	resp2, err2 := readSipTcpFrame(bufio.NewReader(clientSide))
	if err2 != nil {
		t.Fatalf("expected synthesized 503 response, got err: %v", err2)
	}
	if !strings.HasPrefix(string(resp2), "SIP/2.0 503 Audio relay unavailable or refused") {
		t.Fatalf("expected 503, got:\n%s", string(resp2))
	}
	select {
	case ev := <-rc.failedCh:
		if !strings.Contains(ev, "turn-allocate-failed") {
			t.Fatalf("OnRelayMediaFailed reason missing turn-allocate-failed, got: %s", ev)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("expected OnRelayMediaFailed callback with turn-allocate-failed")
	}
	time.Sleep(300 * time.Millisecond)
	if n := reg.count("reg", "reg53"); n != 1 {
		t.Fatalf("registrar saw %d REGISTER(s) for reg53, want exactly 1 (registration stays on, no duplicate)", n)
	}
	if n := reg.count("invite", "c-refuse53"); n != 0 {
		t.Fatalf("registrar saw %d INVITE(s), want 0 (no signaling outside proxy)", n)
	}
}

// TestSocksTurnExpiredTurnCertFailsWithDateReason is the TURN-leg
// twin of the 403 allocation-failure test (issue #625): a TURN
// server presenting an expired certificate fails allocation at
// setup, synthesizes 503 fail-closed, and emits the dedicated
// tls-cert-date-expired relay failure reason (not the generic
// turn-allocate-failed).
func TestSocksTurnExpiredTurnCertFailsWithDateReason(t *testing.T) {
	_, rc := installTestCallbacks(t)
	cert, pool := testCAAndLeaf(t)
	sipAddr, acceptSip, closeSip := startTestTlsServer(t, cert)
	defer closeSip()
	go func() {
		conn, err := acceptSip()
		if err != nil {
			return
		}
		defer func() { _ = conn.Close() }()
		_, _ = readSipTcpFrame(bufio.NewReader(conn))
	}()

	expiredTurnCert, expiredTurnPool := testCAAndLeafWindow(
		t, time.Now().Add(-2*time.Hour), time.Now().Add(-time.Hour),
	)
	turnSrv := startFakeTurnServer(t, expiredTurnCert, "turn-user", "turn-pass", "lab.realm")
	_, socksTlsAddr := startFakeSocksTlsServer(t, cert, sipAddr, "accept")

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	inst := &sipRelayInstance{
		key:            "socksturn-certdate",
		transport:      "SOCKS5TURN",
		remoteHost:     "127.0.0.1",
		remotePort:     5061,
		localPort:      5060,
		ctx:            ctx,
		cancel:         cancel,
		tlsRootCAs:     pool,
		socksMode:      true,
		socksProxyTls:  true,
		socksProxyHost: "127.0.0.1",
		socksProxy:     socksTlsAddr,
		socksUser:      "socks-user",
		socksPassword:  "socks-pass",
		turnMode:       true,
		turnCfg: &turnConfig{
			host:      turnSrv.host,
			port:      turnSrv.port,
			user:      "turn-user",
			pass:      "turn-pass",
			realm:     "lab.realm",
			transport: "TLS",
			rootCAs:   expiredTurnPool,
		},
	}

	clientSide, relaySide := net.Pipe()
	defer func() { _ = clientSide.Close() }()
	go inst.handleSocksConnection(ctx, relaySide, "127.0.0.1:5060")

	inv := buildTestInvite("c-certdate", 1, 41000, 41001, false)
	go func() { _, _ = clientSide.Write([]byte(inv)) }()

	_ = clientSide.SetReadDeadline(time.Now().Add(4 * time.Second))
	resp, err := readSipTcpFrame(bufio.NewReader(clientSide))
	if err != nil {
		t.Fatalf("expected synthesized 503 response, got err: %v", err)
	}
	if !strings.HasPrefix(string(resp), "SIP/2.0 503 Audio relay certificate has expired") {
		t.Fatalf("expected 503, got:\n%s", string(resp))
	}
	select {
	case reason := <-rc.failedCh:
		// Capture callback formats key+":"+reason; production emits
		// the bare reason code to Kotlin.
		if !strings.HasSuffix(reason, "tls-cert-date-expired") {
			t.Fatalf("relay failure reason = %q, want suffix tls-cert-date-expired", reason)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("expected OnRelayMediaFailed callback on TURN cert-date failure")
	}
}

func TestSocksTurnMidCallRefreshLossEmitsFailureAndClosesPair(t *testing.T) {
	_, rc := installTestCallbacks(t)
	cert, pool := testCAAndLeaf(t)
	sipAddr, acceptSip, closeSip := startTestTlsServer(t, cert)
	defer closeSip()
	go func() {
		conn, err := acceptSip()
		if err != nil {
			return
		}
		defer func() { _ = conn.Close() }()
		br := bufio.NewReader(conn)
		for {
			if _, err := readSipTcpFrame(br); err != nil {
				return
			}
		}
	}()

	turnSrv := startFakeTurnServer(t, cert, "turn-user", "turn-pass", "lab.realm")
	turnSrv.lifetimeSec = 1
	turnSrv.refreshErrCode = 403
	turnSrv.refreshErrAfter = 0
	_, socksTlsAddr := startFakeSocksTlsServer(t, cert, sipAddr, "accept")

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	inst := &sipRelayInstance{
		key:            "socksturn-refresh-loss",
		transport:      "SOCKS5TURN",
		remoteHost:     "127.0.0.1",
		remotePort:     5061,
		localPort:      5060,
		ctx:            ctx,
		cancel:         cancel,
		tlsRootCAs:     pool,
		socksMode:      true,
		socksProxyTls:  true,
		socksProxyHost: "127.0.0.1",
		socksProxy:     socksTlsAddr,
		socksUser:      "socks-user",
		socksPassword:  "socks-pass",
		turnMode:       true,
		turnCfg: &turnConfig{
			host:      turnSrv.host,
			port:      turnSrv.port,
			user:      "turn-user",
			pass:      "turn-pass",
			realm:     "lab.realm",
			transport: "TLS",
			rootCAs:   pool,
		},
	}

	before := readStats(t)
	clientSide, relaySide := net.Pipe()
	defer func() { _ = clientSide.Close() }()
	go inst.handleSocksConnection(ctx, relaySide, "127.0.0.1:5060")

	_, _ = clientSide.Write([]byte(buildTestInvite("rl-1", 1, 44000, 44001, false)))

	select {
	case ev := <-rc.failedCh:
		// Pin the exact reason code, not just event presence or the
		// key prefix: turn refresh failure surfaces handleTransportDrop's
		// reason verbatim through the pair's first-loss callback into
		// OnRelayMediaFailed.
		want := inst.key + ":turn-refresh-failed"
		if ev != want {
			t.Fatalf("failed event = %q, want %q", ev, want)
		}
	case <-time.After(4 * time.Second):
		t.Fatal("timeout waiting for OnRelayMediaFailed on refresh loss")
	}

	dl := time.Now().Add(3 * time.Second)
	for time.Now().Before(dl) && readStats(t).AllocationsActive != before.AllocationsActive {
		time.Sleep(25 * time.Millisecond)
	}
	after := readStats(t)
	if after.AllocationsTotal-before.AllocationsTotal != 2 ||
		after.WithdrawalsTotal-before.WithdrawalsTotal != 2 ||
		after.AllocationsActive != before.AllocationsActive {
		t.Fatalf("refresh loss cleanup mismatch: alloc=%d wd=%d active=%d->%d",
			after.AllocationsTotal-before.AllocationsTotal,
			after.WithdrawalsTotal-before.WithdrawalsTotal,
			before.AllocationsActive, after.AllocationsActive)
	}
	if after.FailuresTotal-before.FailuresTotal < 1 {
		t.Fatalf("expected failuresTotal increment on refresh loss")
	}
	inst.close()
}

// TestSocksTurnMidCallAuthRefreshLossEmitsFailureAndClosesPair is the
// credential-rejection twin of TestSocksTurnMidCallRefreshLossEmitsFailureAndClosesPair
// (issue #598 TURN auth diagnosability): the fake TURN server refuses the
// allocation Refresh with 401 Unauthorized, so the fatal refresh drop must
// surface as turn-auth-failed instead of the generic turn-refresh-failed.
func TestSocksTurnMidCallAuthRefreshLossEmitsFailureAndClosesPair(t *testing.T) {
	_, rc := installTestCallbacks(t)
	cert, pool := testCAAndLeaf(t)
	sipAddr, acceptSip, closeSip := startTestTlsServer(t, cert)
	defer closeSip()
	go func() {
		conn, err := acceptSip()
		if err != nil {
			return
		}
		defer func() { _ = conn.Close() }()
		br := bufio.NewReader(conn)
		for {
			if _, err := readSipTcpFrame(br); err != nil {
				return
			}
		}
	}()

	turnSrv := startFakeTurnServer(t, cert, "turn-user", "turn-pass", "lab.realm")
	turnSrv.lifetimeSec = 1
	turnSrv.refreshErrCode = 401
	turnSrv.refreshErrAfter = 0
	_, socksTlsAddr := startFakeSocksTlsServer(t, cert, sipAddr, "accept")

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	inst := &sipRelayInstance{
		key:            "socksturn-refresh-auth-loss",
		transport:      "SOCKS5TURN",
		remoteHost:     "127.0.0.1",
		remotePort:     5061,
		localPort:      5060,
		ctx:            ctx,
		cancel:         cancel,
		tlsRootCAs:     pool,
		socksMode:      true,
		socksProxyTls:  true,
		socksProxyHost: "127.0.0.1",
		socksProxy:     socksTlsAddr,
		socksUser:      "socks-user",
		socksPassword:  "socks-pass",
		turnMode:       true,
		turnCfg: &turnConfig{
			host:      turnSrv.host,
			port:      turnSrv.port,
			user:      "turn-user",
			pass:      "turn-pass",
			realm:     "lab.realm",
			transport: "TLS",
			rootCAs:   pool,
		},
	}

	before := readStats(t)
	clientSide, relaySide := net.Pipe()
	defer func() { _ = clientSide.Close() }()
	go inst.handleSocksConnection(ctx, relaySide, "127.0.0.1:5060")

	_, _ = clientSide.Write([]byte(buildTestInvite("rl-auth-1", 1, 44000, 44001, false)))

	select {
	case ev := <-rc.failedCh:
		if ev != inst.key+":turn-auth-failed" {
			t.Fatalf("relay failure event = %q, want exactly %q", ev, inst.key+":turn-auth-failed")
		}
	case <-time.After(4 * time.Second):
		t.Fatal("timeout waiting for OnRelayMediaFailed on auth refresh loss")
	}

	dl := time.Now().Add(3 * time.Second)
	for time.Now().Before(dl) && readStats(t).AllocationsActive != before.AllocationsActive {
		time.Sleep(25 * time.Millisecond)
	}
	after := readStats(t)
	if after.AllocationsTotal-before.AllocationsTotal != 2 ||
		after.WithdrawalsTotal-before.WithdrawalsTotal != 2 ||
		after.AllocationsActive != before.AllocationsActive {
		t.Fatalf("auth refresh loss cleanup mismatch: alloc=%d wd=%d active=%d->%d",
			after.AllocationsTotal-before.AllocationsTotal,
			after.WithdrawalsTotal-before.WithdrawalsTotal,
			before.AllocationsActive, after.AllocationsActive)
	}
	if after.FailuresTotal-before.FailuresTotal < 1 {
		t.Fatalf("expected failuresTotal increment on auth refresh loss")
	}
	inst.close()
}

func TestSocksTurnCancelAndErrorResponseReleaseImmediately(t *testing.T) {
	installTestCallbacks(t)
	cert, pool := testCAAndLeaf(t)
	sipAddr, acceptSip, closeSip := startTestTlsServer(t, cert)
	defer closeSip()
	turnSrv := startFakeTurnServer(t, cert, "turn-user", "turn-pass", "lab.realm")
	_, socksTlsAddr := startFakeSocksTlsServer(t, cert, sipAddr, "accept")

	for _, mode := range []string{"cancel", "invite-486", "video-and-repeat"} {
		t.Run(mode, func(t *testing.T) {
			before := readStats(t)
			go func() {
				conn, err := acceptSip()
				if err != nil {
					return
				}
				defer func() { _ = conn.Close() }()
				br := bufio.NewReader(conn)
				if _, err := readSipTcpFrame(br); err != nil {
					return
				}
				if mode == "invite-486" {
					resp := "SIP/2.0 486 Busy Here\r\n" +
						"Via: SIP/2.0/TLS relay.invalid:5060;branch=z9hG4bK-x-1;rport\r\n" +
						"From: <sip:101@pbx.example>;tag=t1\r\n" +
						"To: <sip:200@pbx.example>;tag=t2\r\n" +
						"Call-ID: x\r\n" +
						"CSeq: 1 INVITE\r\n" +
						"Content-Length: 0\r\n\r\n"
					_, _ = conn.Write([]byte(resp))
					return
				}
				_, _ = readSipTcpFrame(br)
			}()

			ctx, cancel := context.WithCancel(context.Background())
			defer cancel()
			inst := &sipRelayInstance{
				key:            "socksturn-" + mode,
				transport:      "SOCKS5TURN",
				remoteHost:     "127.0.0.1",
				remotePort:     5061,
				localPort:      5060,
				ctx:            ctx,
				cancel:         cancel,
				tlsRootCAs:     pool,
				socksMode:      true,
				socksProxyTls:  true,
				socksProxyHost: "127.0.0.1",
				socksProxy:     socksTlsAddr,
				socksUser:      "socks-user",
				socksPassword:  "socks-pass",
				turnMode:       true,
				turnCfg: &turnConfig{
					host:      turnSrv.host,
					port:      turnSrv.port,
					user:      "turn-user",
					pass:      "turn-pass",
					realm:     "lab.realm",
					transport: "TLS",
					rootCAs:   pool,
				},
			}
			clientSide, relaySide := net.Pipe()
			defer func() { _ = clientSide.Close() }()
			go inst.handleSocksConnection(ctx, relaySide, "127.0.0.1:5060")

			withVideo := mode == "video-and-repeat"
			inv := buildTestInvite("x", 1, 42000, 42001, withVideo)
			_, _ = clientSide.Write([]byte(inv))

			wantAllocs := int64(2)
			if withVideo {
				wantAllocs = 4
			}
			waitFor := func(cond func() bool) {
				t.Helper()
				dl := time.Now().Add(3 * time.Second)
				for time.Now().Before(dl) {
					if cond() {
						return
					}
					time.Sleep(20 * time.Millisecond)
				}
			}
			waitFor(func() bool {
				return readStats(t).AllocationsTotal-before.AllocationsTotal == wantAllocs
			})

			switch mode {
			case "cancel":
				c := "CANCEL sip:200@pbx.example SIP/2.0\r\n" +
					"Via: SIP/2.0/TCP 127.0.0.1:50612;branch=z9hG4bK-x-1\r\n" +
					"From: <sip:101@pbx.example>;tag=t1\r\n" +
					"To: <sip:200@pbx.example>\r\n" +
					"Call-ID: x\r\nCSeq: 1 CANCEL\r\nContent-Length: 0\r\n\r\n"
				_, _ = clientSide.Write([]byte(c))
			case "invite-486":
				_ = clientSide.SetReadDeadline(time.Now().Add(3 * time.Second))
				_, _ = readSipTcpFrame(bufio.NewReader(clientSide))
			case "video-and-repeat":
				b := "BYE sip:200@pbx.example SIP/2.0\r\n" +
					"Via: SIP/2.0/TCP 127.0.0.1:50612;branch=z9hG4bK-b\r\n" +
					"From: <sip:101@pbx.example>;tag=t1\r\n" +
					"To: <sip:200@pbx.example>;tag=t2\r\n" +
					"Call-ID: x\r\nCSeq: 2 BYE\r\nContent-Length: 0\r\n\r\n"
				_, _ = clientSide.Write([]byte(b))
			}

			waitFor(func() bool {
				return readStats(t).AllocationsActive == before.AllocationsActive
			})
			after := readStats(t)
			if after.AllocationsTotal-before.AllocationsTotal != wantAllocs ||
				after.WithdrawalsTotal-before.WithdrawalsTotal != wantAllocs ||
				after.AllocationsActive != before.AllocationsActive {
				t.Fatalf("cleanup mismatch for %s: allocDelta=%d wdDelta=%d active=%d->%d",
					mode,
					after.AllocationsTotal-before.AllocationsTotal,
					after.WithdrawalsTotal-before.WithdrawalsTotal,
					before.AllocationsActive, after.AllocationsActive)
			}
			inst.close()
		})
	}
}

// TestLiveCallSurvivesOutage: a live call loses TURN, a rebind during the
// outage fails, and the call still recovers once the network is back. If it
// never comes back, the call ends after the grace window, not before.
func TestLiveCallSurvivesOutage(t *testing.T) {
	for _, comesBack := range []bool{true, false} {
		t.Run(fmt.Sprintf("comesBack=%v", comesBack), func(t *testing.T) { testLiveCallOutage(t, comesBack) })
	}
}

func testLiveCallOutage(t *testing.T, comesBack bool) {
	oldGrace, oldRetry := turnFailGrace, turnRetryEvery
	turnFailGrace, turnRetryEvery = 1500*time.Millisecond, 100*time.Millisecond
	defer func() { turnFailGrace, turnRetryEvery = oldGrace, oldRetry }()
	var down atomic.Bool
	_, rc := installTestCallbacks(t)
	cert, pool := testCAAndLeaf(t)
	sipAddr, acceptSip, closeSip := startTestTlsServer(t, cert)
	defer closeSip()

	turnSrv := startFakeTurnServer(t, cert, "turn-user", "turn-pass", "lab.realm")
	turnSrv.advertisedIPSequence = []string{"198.51.100.10", "198.51.100.10", "198.51.100.20", "198.51.100.20"}
	_, socksTlsAddr := startFakeSocksTlsServer(t, cert, sipAddr, "accept")

	frames := make(chan string, 4)
	go func() {
		for {
			conn, err := acceptSip()
			if err != nil {
				return
			}
			go func(c net.Conn) {
				defer func() { _ = c.Close() }()
				br := bufio.NewReader(c)
				for {
					f, err := readSipTcpFrame(br)
					if err != nil {
						return
					}
					frames <- string(f)
				}
			}(conn)
		}
	}()

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	inst := &sipRelayInstance{
		key:            "socksturn-outage",
		transport:      "SOCKS5TURN",
		remoteHost:     "127.0.0.1",
		remotePort:     5061,
		localPort:      5060,
		ctx:            ctx,
		cancel:         cancel,
		tlsRootCAs:     pool,
		socksMode:      true,
		socksProxyTls:  true,
		socksProxyHost: "127.0.0.1",
		socksProxy:     socksTlsAddr,
		socksUser:      "socks-user",
		socksPassword:  "socks-pass",
		turnMode:       true,
		turnCfg: &turnConfig{
			host:      turnSrv.host,
			port:      turnSrv.port,
			user:      "turn-user",
			pass:      "turn-pass",
			realm:     "lab.realm",
			transport: "TLS",
			rootCAs:   pool,
			dialContext: func(c context.Context, n, a string) (net.Conn, error) {
				if down.Load() {
					return nil, fmt.Errorf("network is unreachable")
				}
				var d net.Dialer
				return d.DialContext(c, n, a)
			},
		},
	}
	mu.Lock()
	relays[inst.key] = inst
	mu.Unlock()

	before := readStats(t)
	clientSide, relaySide := net.Pipe()
	defer func() { _ = clientSide.Close() }()
	go inst.handleSocksConnection(ctx, relaySide, "127.0.0.1:5060")

	inv1 := buildTestInvite("outage-1", 1, 43000, 43001, false)
	_, _ = clientSide.Write([]byte(inv1))

	var firstGot string
	select {
	case firstGot = <-frames:
	case <-time.After(5 * time.Second):
		t.Fatal("timeout waiting for initial INVITE")
	}
	_, b1, _ := splitSipMessage([]byte(firstGot))
	ep1 := extractSdpEndpoints(b1)
	if ep1.Audio == nil || ep1.Audio.IP != "198.51.100.10" {
		t.Fatalf("expected initial relayed IP 198.51.100.10, got %+v", ep1.Audio)
	}

	inst.markCallEstablished("outage-1")
	down.Store(true)
	inst.mu.Lock()
	pair := inst.audioRelays[0]
	inst.mu.Unlock()
	a, b := pair.turnAllocs()
	_ = a.conn.Close()
	_ = b.conn.Close()
	RebindSocksTurnRelays() // e.g. registration recovery, network still down
	select {
	case ev := <-rc.failedCh:
		t.Fatalf("call ended during the grace window: %s", ev)
	case <-rc.reboundCh:
		t.Fatal("rebound reported while the network is down")
	case <-time.After(500 * time.Millisecond):
	}
	if comesBack {
		down.Store(false)
		select {
		case <-rc.reboundCh:
		case ev := <-rc.failedCh:
			t.Fatalf("call ended although the network came back: %s", ev)
		case <-time.After(5 * time.Second):
			t.Fatal("no rebound after the network came back")
		}
		select {
		case ev := <-rc.failedCh:
			t.Fatalf("stale grace timer ended a recovered call: %s", ev)
		case <-time.After(2 * time.Second):
		}
	} else {
		select {
		case <-rc.failedCh:
		case <-time.After(5 * time.Second):
			t.Fatal("call never ended although the network stayed down")
		}
	}
	StopAllRelays()
	if after := readStats(t); after.AllocationsActive != before.AllocationsActive {
		t.Fatalf("TURN allocations leaked: %d->%d", before.AllocationsActive, after.AllocationsActive)
	}
}

func TestRebindSocksTurnRelaysAllocatesFreshAndRewritesReinvite(t *testing.T) {
	_, rc := installTestCallbacks(t)
	cert, pool := testCAAndLeaf(t)
	sipAddr, acceptSip, closeSip := startTestTlsServer(t, cert)
	defer closeSip()

	turnSrv := startFakeTurnServer(t, cert, "turn-user", "turn-pass", "lab.realm")
	turnSrv.advertisedIPSequence = []string{"198.51.100.10", "198.51.100.10", "198.51.100.20", "198.51.100.20"}
	_, socksTlsAddr := startFakeSocksTlsServer(t, cert, sipAddr, "accept")

	frames := make(chan string, 4)
	go func() {
		for {
			conn, err := acceptSip()
			if err != nil {
				return
			}
			go func(c net.Conn) {
				defer func() { _ = c.Close() }()
				br := bufio.NewReader(c)
				for {
					f, err := readSipTcpFrame(br)
					if err != nil {
						return
					}
					frames <- string(f)
				}
			}(conn)
		}
	}()

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	inst := &sipRelayInstance{
		key:            "socksturn-rebind",
		transport:      "SOCKS5TURN",
		remoteHost:     "127.0.0.1",
		remotePort:     5061,
		localPort:      5060,
		ctx:            ctx,
		cancel:         cancel,
		tlsRootCAs:     pool,
		socksMode:      true,
		socksProxyTls:  true,
		socksProxyHost: "127.0.0.1",
		socksProxy:     socksTlsAddr,
		socksUser:      "socks-user",
		socksPassword:  "socks-pass",
		turnMode:       true,
		turnCfg: &turnConfig{
			host:      turnSrv.host,
			port:      turnSrv.port,
			user:      "turn-user",
			pass:      "turn-pass",
			realm:     "lab.realm",
			transport: "TLS",
			rootCAs:   pool,
		},
	}
	mu.Lock()
	relays[inst.key] = inst
	mu.Unlock()

	before := readStats(t)
	clientSide, relaySide := net.Pipe()
	defer func() { _ = clientSide.Close() }()
	go inst.handleSocksConnection(ctx, relaySide, "127.0.0.1:5060")

	inv1 := buildTestInvite("rebind-1", 1, 43000, 43001, false)
	_, _ = clientSide.Write([]byte(inv1))

	var firstGot string
	select {
	case firstGot = <-frames:
	case <-time.After(5 * time.Second):
		t.Fatal("timeout waiting for initial INVITE")
	}
	_, b1, _ := splitSipMessage([]byte(firstGot))
	ep1 := extractSdpEndpoints(b1)
	if ep1.Audio == nil || ep1.Audio.IP != "198.51.100.10" {
		t.Fatalf("expected initial relayed IP 198.51.100.10, got %+v", ep1.Audio)
	}

	RebindSocksTurnRelays()

	select {
	case k := <-rc.reboundCh:
		if k != inst.key {
			t.Fatalf("OnRelayRebound key = %q, want %q", k, inst.key)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("timeout waiting for OnRelayRebound")
	}

	reinv := buildTestInvite("rebind-1", 2, 43000, 43001, false)
	_, _ = clientSide.Write([]byte(reinv))

	var secondGot string
	select {
	case secondGot = <-frames:
	case <-time.After(5 * time.Second):
		t.Fatal("timeout waiting for re-INVITE after rebind")
	}
	_, b2, _ := splitSipMessage([]byte(secondGot))
	ep2 := extractSdpEndpoints(b2)
	if ep2.Audio == nil || ep2.Audio.IP != "198.51.100.20" {
		t.Fatalf("expected rebound relayed IP 198.51.100.20, got %+v", ep2.Audio)
	}
	if ep2.Audio.Port == ep1.Audio.Port {
		t.Fatalf("expected fresh relayed port on rebind, got same %d", ep2.Audio.Port)
	}

	StopAllRelays()
	after := readStats(t)
	if after.AllocationsTotal-before.AllocationsTotal != 4 || after.WithdrawalsTotal-before.WithdrawalsTotal != 4 || after.AllocationsActive != before.AllocationsActive {
		t.Fatalf("expected 4 allocs == 4 withdrawals and active restored: alloc=%d wd=%d active=%d->%d",
			after.AllocationsTotal-before.AllocationsTotal,
			after.WithdrawalsTotal-before.WithdrawalsTotal,
			before.AllocationsActive, after.AllocationsActive)
	}
	if atomic.LoadInt64(&turnSrv.zeroRefreshCount) != 4 {
		t.Fatalf("expected 4 Refresh(0) releases, got %d", atomic.LoadInt64(&turnSrv.zeroRefreshCount))
	}
}

// TestRebindSocksTurnAuthRejectionEmitsAuthFailureReason is the
// credential-rejection twin of TestRebindSocksTurnRelaysAllocatesFreshAndRewritesReinvite
// (issue #598 TURN auth diagnosability): a live relay against a healthy fake
// TURN server is established first, then the config password is swapped to a
// wrong value so the rebind allocate is refused with 401 Unauthorized; the
// aggregated rebind failure must surface exactly turn-auth-failed instead of
// the generic turn-rebind-failed.
func TestRebindSocksTurnAuthRejectionEmitsAuthFailureReason(t *testing.T) {
	_, rc := installTestCallbacks(t)
	cert, pool := testCAAndLeaf(t)
	sipAddr, acceptSip, closeSip := startTestTlsServer(t, cert)
	defer closeSip()

	turnSrv := startFakeTurnServer(t, cert, "turn-user", "turn-pass", "lab.realm")
	_, socksTlsAddr := startFakeSocksTlsServer(t, cert, sipAddr, "accept")

	frames := make(chan string, 4)
	go func() {
		for {
			conn, err := acceptSip()
			if err != nil {
				return
			}
			go func(c net.Conn) {
				defer func() { _ = c.Close() }()
				br := bufio.NewReader(c)
				for {
					f, err := readSipTcpFrame(br)
					if err != nil {
						return
					}
					frames <- string(f)
				}
			}(conn)
		}
	}()

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	inst := &sipRelayInstance{
		key:            "socksturn-rebind-auth",
		transport:      "SOCKS5TURN",
		remoteHost:     "127.0.0.1",
		remotePort:     5061,
		localPort:      5060,
		ctx:            ctx,
		cancel:         cancel,
		tlsRootCAs:     pool,
		socksMode:      true,
		socksProxyTls:  true,
		socksProxyHost: "127.0.0.1",
		socksProxy:     socksTlsAddr,
		socksUser:      "socks-user",
		socksPassword:  "socks-pass",
		turnMode:       true,
		turnCfg: &turnConfig{
			host:      turnSrv.host,
			port:      turnSrv.port,
			user:      "turn-user",
			pass:      "turn-pass",
			realm:     "lab.realm",
			transport: "TLS",
			rootCAs:   pool,
		},
	}
	mu.Lock()
	relays[inst.key] = inst
	mu.Unlock()

	clientSide, relaySide := net.Pipe()
	defer func() { _ = clientSide.Close() }()
	go inst.handleSocksConnection(ctx, relaySide, "127.0.0.1:5060")

	inv1 := buildTestInvite("rebind-auth-1", 1, 43000, 43001, false)
	_, _ = clientSide.Write([]byte(inv1))

	select {
	case <-frames:
	case <-time.After(5 * time.Second):
		t.Fatal("timeout waiting for initial INVITE")
	}

	// Swap the credential so the rebind allocate is refused (401), then
	// drive the rebind; the aggregated failure must name the auth cause.
	inst.mu.Lock()
	inst.turnCfg.pass = "turn-pass-wrong"
	inst.mu.Unlock()
	inst.rebindSocksTurn()

	select {
	case ev := <-rc.failedCh:
		if ev != inst.key+":turn-auth-failed" {
			t.Fatalf("relay failure event = %q, want exactly %q", ev, inst.key+":turn-auth-failed")
		}
	case <-time.After(5 * time.Second):
		t.Fatal("timeout waiting for OnRelayMediaFailed on auth-rejected rebind")
	}

	StopAllRelays()
}

// TestRewriteInboundContactLoopback pins the dialog-routing fix from
// the live S20 proof: the remote's advertised Contact (e.g. voip.ms
// 208.100.60.52:5061, no Record-Route) must be rewritten to the
// loopback relay endpoint so ACK/BYE re-enter the bridge.
func TestRewriteInboundContactLoopback(t *testing.T) {
	cases := []struct {
		name     string
		headers  string
		forceTcp bool
		want     string
	}{
		{
			name:     "angle uri with tls transport",
			headers:  "Contact: <sip:109587@208.100.60.52:5061;transport=tls>\r\n",
			forceTcp: true,
			want:     "Contact: <sip:109587@127.0.0.1:5123;transport=tcp>\r\n",
		},
		{
			name:     "display name angle uri",
			headers:  "Contact: \"VoIP\"<sip:bob@10.203.63.1:5060>\r\n",
			forceTcp: true,
			want:     "Contact: \"VoIP\"<sip:bob@127.0.0.1:5123;transport=tcp>\r\n",
		},
		{
			name:     "sips scheme normalized to sip with tcp transport",
			headers:  "Contact: <sips:bob@208.100.60.52:5061>\r\n",
			forceTcp: true,
			want:     "Contact: <sip:bob@127.0.0.1:5123;transport=tcp>\r\n",
		},
		{
			name:     "sips scheme compact m header with tls normalized",
			headers:  "m: <sips:alice@208.100.60.52:5061;transport=tls;ob>\r\n",
			forceTcp: true,
			want:     "m: <sip:alice@127.0.0.1:5123;transport=tcp;ob>\r\n",
		},
		{
			name:     "bare sips with transport=tls avoids duplicate transport param",
			headers:  "Contact: sips:bob@208.100.60.52:5061;transport=tls;expires=300\r\n",
			forceTcp: true,
			want:     "Contact: sip:bob@127.0.0.1:5123;transport=tcp;expires=300\r\n",
		},
		{
			name:     "bare sips with transport=tls preserves URI query headers",
			headers:  "Contact: sips:bob@208.100.60.52:5061;transport=tls?subject=keep\r\n",
			forceTcp: true,
			want:     "Contact: sip:bob@127.0.0.1:5123;transport=tcp?subject=keep\r\n",
		},
		{
			name:     "folded multi-entry Contact rewrites continuation URI",
			headers:  "Contact: <sip:a@208.100.60.51:5061;transport=tls>,\r\n <sips:b@208.100.60.52:5061>\r\n",
			forceTcp: true,
			want:     "Contact: <sip:a@127.0.0.1:5123;transport=tcp>, <sip:b@127.0.0.1:5123;transport=tcp>\r\n",
		},
		{
			name:     "bare uri keeps udp transport when not forced",
			headers:  "Contact: sip:bob@10.203.63.1:5060;transport=udp\r\n",
			forceTcp: false,
			want:     "Contact: sip:bob@127.0.0.1:5123;transport=udp\r\n",
		},
		{
			name:     "no contact header unchanged",
			headers:  "Via: SIP/2.0/TLS 10.0.0.1:5061\r\n",
			forceTcp: true,
			want:     "Via: SIP/2.0/TLS 10.0.0.1:5061\r\n",
		},
		{
			name:     "contact params preserved",
			headers:  "Contact: <sip:bob@10.203.63.1:5060;transport=tcp;xev=abc123>\r\n",
			forceTcp: true,
			want:     "Contact: <sip:bob@127.0.0.1:5123;transport=tcp;xev=abc123>\r\n",
		},
	}
	for _, tc := range cases {
		if got := rewriteInboundContactLoopback(tc.headers, 5123, tc.forceTcp); got != tc.want {
			t.Errorf("%s:\ngot  %q\nwant %q", tc.name, got, tc.want)
		}
	}
}

// TestRewriteOutboundRequestUriRemote pins the cursor-found dialog
// routing completion: ACK/BYE whose Request-URI still carries the
// loopback leg endpoint (from the inbound Contact rewrite) are
// restored to the provider target; provider-targeted URIs unchanged.
func TestRewriteOutboundRequestUriRemote(t *testing.T) {
	cases := []struct {
		name    string
		headers string
		want    string
	}{
		{
			name:    "ack to loopback contact restored",
			headers: "ACK sip:109587@127.0.0.1:5123 SIP/2.0\r\n",
			want:    "ACK sip:109587@toronto3.voip.ms:5061 SIP/2.0\r\n",
		},
		{
			name:    "bye loopback with params preserved",
			headers: "BYE sip:127.0.0.1:5123;transport=tcp SIP/2.0\r\n",
			want:    "BYE sip:toronto3.voip.ms:5061;transport=tcp SIP/2.0\r\n",
		},
		{
			name:    "initial invite to provider unchanged",
			headers: "INVITE sip:200@toronto3.voip.ms:5061 SIP/2.0\r\n",
			want:    "INVITE sip:200@toronto3.voip.ms:5061 SIP/2.0\r\n",
		},
		{
			name:    "other loopback port unchanged",
			headers: "ACK sip:109587@127.0.0.1:9999 SIP/2.0\r\n",
			want:    "ACK sip:109587@127.0.0.1:9999 SIP/2.0\r\n",
		},
	}
	for _, tc := range cases {
		if got := rewriteOutboundRequestUriRemote(tc.headers, 5123, "toronto3.voip.ms", 5061); got != tc.want {
			t.Errorf("%s:\ngot  %q\nwant %q", tc.name, got, tc.want)
		}
	}
	// IPv6 remote host is bracketed.
	got := rewriteOutboundRequestUriRemote("ACK sip:u@127.0.0.1:5123 SIP/2.0\r\n", 5123, "2001:db8::1", 5061)
	if got != "ACK sip:u@[2001:db8::1]:5061 SIP/2.0\r\n" {
		t.Fatalf("ipv6 remote: got %q", got)
	}
}

// TestDialSocksRemoteRetriesTransientFailures pins the retry from the
// live S20 proof: first SOCKS connections dropped outright, third
// attempt (through the drop-proxy to the fake TLS SOCKS server)
// succeeds.
func TestDialSocksRemoteRetriesTransientFailures(t *testing.T) {
	cert, pool := testCAAndLeaf(t)
	sipAddr, acceptSip, closeSip := startTestTlsServer(t, cert)
	defer closeSip()
	go func() {
		if conn, err := acceptSip(); err == nil {
			defer func() { _ = conn.Close() }()
			_ = conn.SetReadDeadline(time.Now().Add(10 * time.Second))
			_, _ = io.Copy(io.Discard, conn)
		}
	}()
	_, socksTlsAddr := startFakeSocksTlsServer(t, cert, sipAddr, "accept")

	dropLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = dropLn.Close() }()
	var attempts atomic.Int32
	go func() {
		for {
			c, err := dropLn.Accept()
			if err != nil {
				return
			}
			n := attempts.Add(1)
			if n <= 2 {
				_ = c.Close()
				continue
			}
			go func(c net.Conn) {
				defer func() { _ = c.Close() }()
				up, err := net.Dial("tcp", socksTlsAddr)
				if err != nil {
					return
				}
				defer func() { _ = up.Close() }()
				go func() { _, _ = io.Copy(up, c) }()
				_, _ = io.Copy(c, up)
			}(c)
		}
	}()

	_, sipPortStr, _ := net.SplitHostPort(sipAddr)
	sipPort, _ := strconv.Atoi(sipPortStr)
	inst := &sipRelayInstance{
		key:            "retry-test",
		transport:      "SOCKS5TLS",
		socksProxy:     dropLn.Addr().String(),
		socksProxyHost: "127.0.0.1",
		socksProxyTls:  true,
		socksUser:      "socks-user",
		socksPassword:  "socks-pass",
		remoteHost:     "127.0.0.1",
		remotePort:     sipPort,
		tlsRootCAs:     pool,
	}
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	conn, err := inst.dialSocksRemote(ctx)
	if err != nil {
		t.Fatalf("dialSocksRemote after transient drops: %v (attempts=%d)", err, attempts.Load())
	}
	_ = conn.Close()
	if attempts.Load() < 3 {
		t.Fatalf("attempts = %d, want >= 3 (2 drops + success)", attempts.Load())
	}
}

// TestTurnAllocationFailedGrace pins overnight §2 Wi-Fi-drop survival:
// an ESTABLISHED pair's allocation loss waits out the grace period
// (a successful rebind clears it silently), while an unestablished
// pair still fails immediately (setup stays fail-closed).
func TestTurnAllocationFailedGrace(t *testing.T) {
	_, rc := installTestCallbacks(t)
	oldGrace := turnFailGrace
	turnFailGrace = 150 * time.Millisecond
	defer func() { turnFailGrace = oldGrace }()

	inst := &sipRelayInstance{key: "grace-test"}

	// Established pair: no event during grace; recovery (failed
	// cleared by rebind) suppresses the failure entirely.
	pair := stubRelayPair(t, "call-grace")
	pair.markEstablished()
	inst.audioRelays = []*mediaRelayPair{pair}
	inst.onTurnAllocationFailed(pair, "turn-transport-lost")
	select {
	case ev := <-rc.failedCh:
		t.Fatalf("established failure fired during grace: %s", ev)
	case <-time.After(60 * time.Millisecond):
	}
	if len(inst.audioRelays) != 1 {
		t.Fatal("established pair removed during grace (should stay for rebind)")
	}
	pair.failed.Store(false) // simulate successful replaceTurnAllocs
	select {
	case ev := <-rc.failedCh:
		t.Fatalf("failure fired despite recovery: %s", ev)
	case <-time.After(400 * time.Millisecond):
	}
	if len(inst.audioRelays) != 1 {
		t.Fatal("recovered pair was removed")
	}
	pair.close()

	// Established pair, no recovery: failure fires after grace.
	pair2 := stubRelayPair(t, "call-grace2")
	pair2.markEstablished()
	inst.audioRelays = []*mediaRelayPair{pair2}
	inst.onTurnAllocationFailed(pair2, "turn-transport-lost")
	select {
	case <-rc.failedCh:
	case <-time.After(3 * time.Second):
		t.Fatal("established failure never fired after grace")
	}
	if len(inst.audioRelays) != 0 {
		t.Fatal("pair still registered after grace expiry")
	}

	// Unestablished pair: immediate failure, no grace.
	pair3 := stubRelayPair(t, "call-grace3")
	inst.audioRelays = []*mediaRelayPair{pair3}
	inst.onTurnAllocationFailed(pair3, "turn-allocate-failed")
	select {
	case <-rc.failedCh:
	case <-time.After(2 * time.Second):
		t.Fatal("unestablished failure did not fire immediately")
	}
	if len(inst.audioRelays) != 0 {
		t.Fatal("unestablished pair still registered")
	}
}

func TestLiveCallEndsThoughRebindsRepeat(t *testing.T) {
	oldGrace, oldRetry := turnFailGrace, turnRetryEvery
	turnFailGrace, turnRetryEvery = 1500*time.Millisecond, 100*time.Millisecond
	defer func() { turnFailGrace, turnRetryEvery = oldGrace, oldRetry }()
	var down atomic.Bool
	_, rc := installTestCallbacks(t)
	cert, pool := testCAAndLeaf(t)
	sipAddr, acceptSip, closeSip := startTestTlsServer(t, cert)
	defer closeSip()

	turnSrv := startFakeTurnServer(t, cert, "turn-user", "turn-pass", "lab.realm")
	turnSrv.advertisedIPSequence = []string{"198.51.100.10", "198.51.100.10", "198.51.100.20", "198.51.100.20"}
	_, socksTlsAddr := startFakeSocksTlsServer(t, cert, sipAddr, "accept")

	frames := make(chan string, 4)
	go func() {
		for {
			conn, err := acceptSip()
			if err != nil {
				return
			}
			go func(c net.Conn) {
				defer func() { _ = c.Close() }()
				br := bufio.NewReader(c)
				for {
					f, err := readSipTcpFrame(br)
					if err != nil {
						return
					}
					frames <- string(f)
				}
			}(conn)
		}
	}()

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	inst := &sipRelayInstance{
		key:            "socksturn-outage",
		transport:      "SOCKS5TURN",
		remoteHost:     "127.0.0.1",
		remotePort:     5061,
		localPort:      5060,
		ctx:            ctx,
		cancel:         cancel,
		tlsRootCAs:     pool,
		socksMode:      true,
		socksProxyTls:  true,
		socksProxyHost: "127.0.0.1",
		socksProxy:     socksTlsAddr,
		socksUser:      "socks-user",
		socksPassword:  "socks-pass",
		turnMode:       true,
		turnCfg: &turnConfig{
			host:      turnSrv.host,
			port:      turnSrv.port,
			user:      "turn-user",
			pass:      "turn-pass",
			realm:     "lab.realm",
			transport: "TLS",
			rootCAs:   pool,
			dialContext: func(c context.Context, n, a string) (net.Conn, error) {
				if down.Load() {
					return nil, fmt.Errorf("network is unreachable")
				}
				var d net.Dialer
				return d.DialContext(c, n, a)
			},
		},
	}
	mu.Lock()
	relays[inst.key] = inst
	mu.Unlock()

	clientSide, relaySide := net.Pipe()
	defer func() { _ = clientSide.Close() }()
	go inst.handleSocksConnection(ctx, relaySide, "127.0.0.1:5060")

	inv1 := buildTestInvite("outage-1", 1, 43000, 43001, false)
	_, _ = clientSide.Write([]byte(inv1))

	var firstGot string
	select {
	case firstGot = <-frames:
	case <-time.After(5 * time.Second):
		t.Fatal("timeout waiting for initial INVITE")
	}
	_, b1, _ := splitSipMessage([]byte(firstGot))
	ep1 := extractSdpEndpoints(b1)
	if ep1.Audio == nil || ep1.Audio.IP != "198.51.100.10" {
		t.Fatalf("expected initial relayed IP 198.51.100.10, got %+v", ep1.Audio)
	}

	inst.markCallEstablished("outage-1")
	down.Store(true)
	inst.mu.Lock()
	pair := inst.audioRelays[0]
	inst.mu.Unlock()
	a, b := pair.turnAllocs()
	_ = a.conn.Close()
	_ = b.conn.Close()
	start := time.Now()
	for time.Since(start) < 6*time.Second { // registration retries keep calling rebind
		RebindSocksTurnRelays()
		select {
		case <-rc.failedCh:
			if d := time.Since(start); d > 3*time.Second {
				t.Fatalf("call ended only after %v, grace is %v", d, turnFailGrace)
			}
			StopAllRelays()
			return
		case <-time.After(300 * time.Millisecond):
		}
	}
	t.Fatalf("call never ended: every failed rebind restarts the %v grace window", turnFailGrace)
}

// TestInboundCallAnsweredOnLoopbackLeg: the engine must see a TCP return path (its
// reply otherwise leaves on a new TLS connection), the remote must get its TLS Via
// back, and the answered call counts as established.
func TestInboundCallAnsweredOnLoopbackLeg(t *testing.T) {
	_, _ = installTestCallbacks(t)
	cert, pool := testCAAndLeaf(t)
	sipAddr, acceptSip, closeSip := startTestTlsServer(t, cert)
	defer closeSip()

	turnSrv := startFakeTurnServer(t, cert, "turn-user", "turn-pass", "lab.realm")
	turnSrv.advertisedIPSequence = []string{"198.51.100.10", "198.51.100.10", "198.51.100.20", "198.51.100.20"}
	_, socksTlsAddr := startFakeSocksTlsServer(t, cert, sipAddr, "accept")

	remote := make(chan net.Conn, 1)
	go func() {
		if c, err := acceptSip(); err == nil {
			remote <- c
		}
	}()

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	inst := &sipRelayInstance{
		key:            "socksturn-inbound",
		transport:      "SOCKS5TURN",
		remoteHost:     "127.0.0.1",
		remotePort:     5061,
		localPort:      5060,
		ctx:            ctx,
		cancel:         cancel,
		tlsRootCAs:     pool,
		socksMode:      true,
		socksProxyTls:  true,
		socksProxyHost: "127.0.0.1",
		socksProxy:     socksTlsAddr,
		socksUser:      "socks-user",
		socksPassword:  "socks-pass",
		turnMode:       true,
		turnCfg: &turnConfig{
			host:      turnSrv.host,
			port:      turnSrv.port,
			user:      "turn-user",
			pass:      "turn-pass",
			realm:     "lab.realm",
			transport: "TLS",
			rootCAs:   pool,
		},
	}
	mu.Lock()
	relays[inst.key] = inst
	mu.Unlock()

	defer StopAllRelays()
	clientSide, relaySide := net.Pipe()
	defer func() { _ = clientSide.Close() }()
	go inst.handleSocksConnection(ctx, relaySide, "127.0.0.1:5060")
	sendSip(t, clientSide, engineRegister)
	var rc net.Conn
	select {
	case rc = <-remote:
	case <-time.After(5 * time.Second):
		t.Fatal("no remote leg")
	}
	rcIn := bufio.NewReader(rc)
	readSip(t, rc, rcIn, "REGISTER ")
	inv := strings.Replace(buildTestInvite("inbound-1", 1, 43000, 43001, false), "SIP/2.0/TCP", "SIP/2.0/TLS", 1)
	const sentVia = "203.0.113.9:5061"
	if addr, _ := extractTopVia(inv); addr != "" {
		inv = strings.Replace(inv, addr, sentVia, 1) // Via is the first address in the message
	}
	if addr, _ := extractTopVia(inv); addr != sentVia {
		t.Fatalf("test setup: Via %q", addr)
	}
	go func() { _, _ = rc.Write([]byte(inv)) }()
	_ = clientSide.SetDeadline(time.Now().Add(5 * time.Second))
	br := bufio.NewReader(clientSide)
	got, err := readSipTcpFrame(br)
	if err != nil {
		t.Fatal(err)
	}
	h, body, _ := splitSipMessage(got)
	if _, proto := extractTopVia(h); !strings.EqualFold(proto, "TCP") {
		t.Fatalf("engine sees a %s return path, want TCP:\n%s", proto, h)
	}
	if inst.callEstablished("inbound-1") {
		t.Fatal("ringing call must not count as established")
	}
	ok := strings.Replace(string(got), strings.SplitN(h, "\r\n", 2)[0], "SIP/2.0 200 OK", 1)
	_ = body
	go func() { _, _ = clientSide.Write([]byte(ok)) }()
	_ = rc.SetDeadline(time.Now().Add(5 * time.Second))
	back, err := readSipTcpFrame(rcIn)
	if err != nil {
		t.Fatalf("answer never reached the remote: %v", err)
	}
	h, _, _ = splitSipMessage(back)
	// RFC 3261 18.1.2: the remote drops a response whose top Via sent-by is not its own.
	if addr, _ := extractTopVia(h); addr != sentVia {
		t.Fatalf("remote sent Via %q, its answer carries %q", sentVia, addr)
	}
	if _, proto := extractTopVia(h); !strings.EqualFold(proto, "TLS") || !strings.HasPrefix(h, "SIP/2.0 200") {
		t.Fatalf("remote got:\n%s", h)
	}
	if !inst.callEstablished("inbound-1") {
		t.Fatal("answered inbound call is not established")
	}
}
func atoiStrict(t *testing.T, s string) int {
	t.Helper()
	var n int
	if _, err := fmt.Sscanf(s, "%d", &n); err != nil {
		t.Fatal(err)
	}
	return n
}

// TestEnsureSocksRelayProxyTlsHonored pins defect 1 from the #501
// review: signalingProxyTls must reach the SOCKS dial (never silently
// cleartext), and TLS/plaintext legs to the same proxy are distinct
// relays.
func TestEnsureSocksRelayProxyTlsHonored(t *testing.T) {
	plain := EnsureSocksRelay("127.0.0.1", 19082, "u", "p", false, "127.0.0.1", 5061, "")
	if plain <= 0 {
		t.Fatalf("plain EnsureSocksRelay = %d", plain)
	}
	tlsPort := EnsureSocksRelay("127.0.0.1", 19082, "u", "p", true, "127.0.0.1", 5061, "")
	if tlsPort <= 0 {
		t.Fatalf("TLS EnsureSocksRelay = %d", tlsPort)
	}
	if tlsPort == plain {
		t.Fatal("TLS and plaintext legs collided on one relay")
	}
	mu.Lock()
	plainInst := relays["socks:127.0.0.1:19082:u->127.0.0.1:5061"]
	tlsInst := relays["socks:127.0.0.1:19082:u->127.0.0.1:5061+tls"]
	mu.Unlock()
	if plainInst == nil || plainInst.socksProxyTls {
		t.Fatalf("plain instance missing or TLS-flagged: %+v", plainInst)
	}
	if tlsInst == nil || !tlsInst.socksProxyTls {
		t.Fatalf("TLS instance missing or not TLS-flagged: %+v", tlsInst)
	}
	StopAllRelays()
}

// TestStopPreservesSocksTurnRelays pins defect 3 from the #501 review:
// stopping the embedded tailnet must not destroy SOCKS5+TURN relays
// (independent of tsnet); explicit StopAllRelays still closes them.
func TestStopPreservesSocksTurnRelays(t *testing.T) {
	turnInst := &sipRelayInstance{
		key:       "socksturn:test-preserve",
		transport: "SOCKS5TURN",
		cancel:    func() {},
	}
	plainInst := &sipRelayInstance{
		key:       "socks:test-preserve",
		transport: "SOCKS5TLS",
		cancel:    func() {},
	}
	mu.Lock()
	relays[turnInst.key] = turnInst
	relays[plainInst.key] = plainInst
	mu.Unlock()

	Stop()

	mu.Lock()
	_, turnKept := relays[turnInst.key]
	_, plainKept := relays[plainInst.key]
	mu.Unlock()
	if !turnKept {
		t.Fatal("Stop() closed the SOCKS5TURN relay")
	}
	if plainKept {
		t.Fatal("Stop() kept the plain SOCKS relay (should close it)")
	}

	// Logout routes through Stop(): TURN relays survive it too.
	Logout()
	mu.Lock()
	_, turnKeptAfterLogout := relays[turnInst.key]
	mu.Unlock()
	if !turnKeptAfterLogout {
		t.Fatal("Logout() closed the SOCKS5TURN relay (should preserve like Stop)")
	}

	StopAllRelays()
	mu.Lock()
	_, turnKeptAfterAll := relays[turnInst.key]
	mu.Unlock()
	if turnKeptAfterAll {
		t.Fatal("StopAllRelays kept the SOCKS5TURN relay (should close it)")
	}
}

// TestSocksTurnSdpNoEndpointFailsClosed pins the strict-relay invariant
// from the #500 review: in TURN mode an SDP offer with ACTIVE media
// this bridge cannot relay/bind must never be forwarded unrewritten -
// outbound requests get a synthesized 503, inbound responses are
// dropped, and unparseable frames are dropped. All-disabled SDP
// (hold: every m= port 0) carries no receivable endpoint and forwards
// as-is - failing it closed would break hold/re-INVITE flows.
func TestSocksTurnSdpNoEndpointFailsClosed(t *testing.T) {
	inst := &sipRelayInstance{key: "socks-turn-sdp-test", localPort: 5060, turnMode: true}
	c1, c2 := net.Pipe()
	defer func() { _ = c1.Close() }()
	defer func() { _ = c2.Close() }()
	sess := newFramedSession(c1, c2)

	sdp := "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nc=IN IP4 127.0.0.1\r\nt=0 0\r\nm=audio 0 RTP/AVP 0\r\n"
	invite := "INVITE sip:200@pbx.example SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:50612;branch=z9hG4bK-sdp1\r\n" +
		"From: <sip:101@pbx.example>;tag=t1\r\n" +
		"To: <sip:200@pbx.example>\r\n" +
		"Call-ID: sdp-1\r\n" +
		"CSeq: 1 INVITE\r\n" +
		"Content-Type: application/sdp\r\n" +
		"Content-Length: " + itoa(len(sdp)) + "\r\n\r\n" + sdp

	// All-disabled SDP (hold): forwards, no failure, both directions.
	rewritten, failResp, reason := inst.processOutboundSocksTurnSip(context.Background(), sess, []byte(invite), "127.0.0.1:50612", "127.0.0.1:5060")
	if reason != "" || failResp != nil {
		t.Fatalf("outbound all-disabled SDP: reason=%q failResp=%q, want clean forward", reason, failResp)
	}
	if !strings.Contains(string(rewritten), "m=audio 0") {
		t.Fatalf("outbound all-disabled SDP not forwarded:\n%s", rewritten)
	}

	ok200 := "SIP/2.0 200 OK\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:50612;branch=z9hG4bK-sdp1\r\n" +
		"From: <sip:101@pbx.example>;tag=t1\r\n" +
		"To: <sip:200@pbx.example>\r\n" +
		"Call-ID: sdp-1\r\n" +
		"CSeq: 1 INVITE\r\n" +
		"Content-Type: application/sdp\r\n" +
		"Content-Length: " + itoa(len(sdp)) + "\r\n\r\n" + sdp

	rewritten, failResp, reason = inst.processInboundSocksTurnSip(context.Background(), sess, []byte(ok200))
	if reason != "" || failResp != nil {
		t.Fatalf("inbound all-disabled SDP: reason=%q failResp=%q, want clean forward", reason, failResp)
	}
	if !strings.Contains(string(rewritten), "m=audio 0") {
		t.Fatalf("inbound all-disabled SDP not forwarded:\n%s", rewritten)
	}

	// Active media with no qualifying endpoint fails closed: outbound
	// application-only SDP (extractor sees no audio/video), inbound
	// audio SDP with an active port but no connection address.
	appSdp := "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nc=IN IP4 127.0.0.1\r\nt=0 0\r\nm=application 5000 DTLS/SCTP 5000\r\n"
	appInvite := strings.Replace(invite, sdp, appSdp, 1)
	appInvite = strings.Replace(appInvite, "Content-Length: "+itoa(len(sdp)), "Content-Length: "+itoa(len(appSdp)), 1)
	rewritten, failResp, reason = inst.processOutboundSocksTurnSip(context.Background(), sess, []byte(appInvite), "127.0.0.1:50612", "127.0.0.1:5060")
	if reason != "turn-sdp-no-relayed-endpoint" {
		t.Fatalf("outbound active-unqualified reason = %q, want turn-sdp-no-relayed-endpoint", reason)
	}
	if rewritten != nil {
		t.Fatalf("outbound unexpectedly forwarded active unrewritten SDP:\n%s", rewritten)
	}
	if !strings.Contains(string(failResp), "503") {
		t.Fatalf("outbound failResp = %q, want synthesized 503", failResp)
	}

	noAddrSdp := "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\nm=audio 40000 RTP/AVP 0\r\n"
	noAddr200 := strings.Replace(ok200, sdp, noAddrSdp, 1)
	noAddr200 = strings.Replace(noAddr200, "Content-Length: "+itoa(len(sdp)), "Content-Length: "+itoa(len(noAddrSdp)), 1)
	rewritten, failResp, reason = inst.processInboundSocksTurnSip(context.Background(), sess, []byte(noAddr200))
	if reason != "turn-sdp-no-relayed-endpoint" {
		t.Fatalf("inbound active-unqualified reason = %q, want turn-sdp-no-relayed-endpoint", reason)
	}
	if rewritten != nil || failResp != nil {
		t.Fatalf("inbound unexpectedly forwarded: rewritten=%q failResp=%q", rewritten, failResp)
	}

	// Unparseable frame (no header/body separator) drops both ways.
	if _, _, reason := inst.processOutboundSocksTurnSip(context.Background(), sess, []byte("garbage-no-separator"), "", ""); reason != "turn-unparsed-message" {
		t.Fatalf("outbound unparsed reason = %q", reason)
	}
	if _, _, reason := inst.processInboundSocksTurnSip(context.Background(), sess, []byte("garbage-no-separator")); reason != "turn-unparsed-message" {
		t.Fatalf("inbound unparsed reason = %q", reason)
	}

	// Bare CRLF keepalives (RFC 5626) forward untouched, never a
	// media failure (#500 ccpump defect 1).
	for _, ka := range []string{"\r\n", "\n"} {
		out, failResp, reason := inst.processOutboundSocksTurnSip(context.Background(), sess, []byte(ka), "", "")
		if reason != "" || failResp != nil || string(out) != ka {
			t.Fatalf("outbound keepalive %q: out=%q failResp=%q reason=%q", ka, out, failResp, reason)
		}
		in, failResp, reason := inst.processInboundSocksTurnSip(context.Background(), sess, []byte(ka))
		if reason != "" || failResp != nil || string(in) != ka {
			t.Fatalf("inbound keepalive %q: in=%q failResp=%q reason=%q", ka, in, failResp, reason)
		}
	}
}

// TestSocksTurnMixedNonAudioVideoRefusedReleasesAllocs pins #53 case-5:
// a mixed offer whose SDP carries an active non-audio/video section
// (m=application/m=text, port > 0) next to relayable audio/video nominates
// an endpoint no TURN allocation covers. Both SOCKS+TURN paths must refuse
// it fail-closed - outbound requests get a synthesized 503 and nothing is
// forwarded unrewritten, inbound frames never reach the engine (no
// direct-media fallback to a non-relay nomination) - and the call's
// allocations are released on the setup failure. Inactive (port 0)
// non-audio/video sections stay forwardable like all-disabled hold SDP.
func TestSocksTurnMixedNonAudioVideoRefusedReleasesAllocs(t *testing.T) {
	cert, pool := testCAAndLeaf(t)
	turnSrv := startFakeTurnServer(t, cert, "turn-user", "turn-pass", "lab.realm")

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	inst := &sipRelayInstance{
		key:        "socks-turn-mixed",
		transport:  "SOCKS5TURN",
		remoteHost: "127.0.0.1",
		remotePort: 5061,
		localPort:  5060,
		ctx:        ctx,
		cancel:     cancel,
		turnMode:   true,
		turnCfg: &turnConfig{
			host:      turnSrv.host,
			port:      turnSrv.port,
			user:      "turn-user",
			pass:      "turn-pass",
			realm:     "lab.realm",
			transport: "TLS",
			rootCAs:   pool,
		},
	}
	c1, c2 := net.Pipe()
	defer func() { _ = c1.Close() }()
	defer func() { _ = c2.Close() }()
	sess := newFramedSession(c1, c2)

	mixedSdp := "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nc=IN IP4 127.0.0.1\r\nt=0 0\r\nm=audio 40000 RTP/AVP 0\r\nm=application 5000 DTLS/SCTP 5000\r\n"
	mixedInvite := func(callID string) []byte {
		h := "INVITE sip:200@pbx.example SIP/2.0\r\n" +
			"Via: SIP/2.0/TCP 127.0.0.1:50612;branch=z9hG4bK-mix-" + callID + "\r\n" +
			"From: <sip:101@pbx.example>;tag=t1\r\n" +
			"To: <sip:200@pbx.example>\r\n" +
			"Call-ID: " + callID + "\r\n" +
			"CSeq: 1 INVITE\r\n" +
			"Content-Type: application/sdp\r\n" +
			"Content-Length: " + itoa(len(mixedSdp)) + "\r\n\r\n" + mixedSdp
		return []byte(h)
	}

	// Outbound mixed offer: refused fail-closed, 503 to the engine, nothing
	// forwarded, no allocation created or leaked.
	base := readStats(t)
	rewritten, failResp, reason := inst.processOutboundSocksTurnSip(ctx, sess, mixedInvite("mixed-out-1"), "127.0.0.1:50612", "127.0.0.1:5060")
	if reason != "turn-sdp-no-relayed-endpoint" {
		t.Fatalf("outbound mixed reason = %q, want turn-sdp-no-relayed-endpoint", reason)
	}
	if rewritten != nil {
		t.Fatalf("outbound mixed forwarded unrewritten SDP:\n%s", rewritten)
	}
	if !strings.Contains(string(failResp), "SIP/2.0 503") || !strings.Contains(string(failResp), "turn-sdp-no-relayed-endpoint") {
		t.Fatalf("outbound mixed failResp = %q, want synthesized 503 naming turn-sdp-no-relayed-endpoint", failResp)
	}
	if cur := readStats(t); cur.AllocationsActive != base.AllocationsActive || cur.WithdrawalsTotal != base.WithdrawalsTotal {
		t.Fatalf("outbound mixed leaked allocations: active %d->%d withdrawals %d->%d",
			base.AllocationsActive, cur.AllocationsActive, base.WithdrawalsTotal, cur.WithdrawalsTotal)
	}
	if len(inst.audioRelays) != 0 || len(inst.videoRelays) != 0 {
		t.Fatalf("outbound mixed left relay pairs behind: audio=%d video=%d", len(inst.audioRelays), len(inst.videoRelays))
	}

	// Release proof: a clean audio-only INVITE allocates, the mixed
	// re-INVITE of the same (still unestablished) call is refused and the
	// call's allocations are released.
	cleanSdp := "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nc=IN IP4 127.0.0.1\r\nt=0 0\r\nm=audio 40000 RTP/AVP 0\r\n"
	cleanInvite := "INVITE sip:200@pbx.example SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:50612;branch=z9hG4bK-clean-rel\r\n" +
		"From: <sip:101@pbx.example>;tag=t1\r\n" +
		"To: <sip:200@pbx.example>\r\n" +
		"Call-ID: mixed-rel-1\r\n" +
		"CSeq: 1 INVITE\r\n" +
		"Content-Type: application/sdp\r\n" +
		"Content-Length: " + itoa(len(cleanSdp)) + "\r\n\r\n" + cleanSdp
	preClean := readStats(t)
	cleanOut, cleanResp, cleanReason := inst.processOutboundSocksTurnSip(ctx, sess, []byte(cleanInvite), "127.0.0.1:50612", "127.0.0.1:5060")
	if cleanReason != "" || cleanResp != nil {
		t.Fatalf("clean audio INVITE refused reason=%q resp=%q, want forwarded", cleanReason, cleanResp)
	}
	if cleanOut == nil || !strings.Contains(string(cleanOut), "m=audio") {
		t.Fatalf("clean audio INVITE not forwarded:\n%s", cleanOut)
	}
	allocated := false
	for dl := time.Now().Add(3 * time.Second); time.Now().Before(dl); {
		if cur := readStats(t); cur.AllocationsActive == preClean.AllocationsActive+2 {
			allocated = true
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if !allocated {
		t.Fatalf("clean audio INVITE did not allocate 2 TURN allocations")
	}
	beforeMixed := readStats(t)
	rewritten, failResp, reason = inst.processOutboundSocksTurnSip(ctx, sess, mixedInvite("mixed-rel-1"), "127.0.0.1:50612", "127.0.0.1:5060")
	if reason != "turn-sdp-no-relayed-endpoint" || rewritten != nil {
		t.Fatalf("mixed re-INVITE reason=%q rewritten=%v, want refusal with nothing forwarded", reason, rewritten != nil)
	}
	released := false
	for dl := time.Now().Add(3 * time.Second); time.Now().Before(dl); {
		cur := readStats(t)
		if cur.AllocationsActive == preClean.AllocationsActive && cur.WithdrawalsTotal == beforeMixed.WithdrawalsTotal+2 {
			released = true
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if !released {
		cur := readStats(t)
		t.Fatalf("mixed re-INVITE refusal did not release both allocations: active=%d withdrawals=%d (want active=%d withdrawals=%d)",
			cur.AllocationsActive, cur.WithdrawalsTotal, preClean.AllocationsActive, beforeMixed.WithdrawalsTotal+2)
	}
	if len(inst.audioRelays) != 0 {
		t.Fatalf("mixed re-INVITE refusal left the call's relay pair registered")
	}

	// Inbound mixed response: dropped fail-closed, engine never sees the
	// non-relay nomination, nothing allocated or leaked.
	mixedResp := func(callID string) []byte {
		h := "SIP/2.0 200 OK\r\n" +
			"Via: SIP/2.0/TLS relay.invalid:5060;branch=z9hG4bK-mixr-" + callID + ";rport\r\n" +
			"From: <sip:101@pbx.example>;tag=t1\r\n" +
			"To: <sip:200@pbx.example>;tag=t2\r\n" +
			"Call-ID: " + callID + "\r\n" +
			"CSeq: 1 INVITE\r\n" +
			"Content-Type: application/sdp\r\n" +
			"Content-Length: " + itoa(len(mixedSdp)) + "\r\n\r\n" + mixedSdp
		return []byte(h)
	}
	baseIn := readStats(t)
	toClient, toRemote, reason := inst.processInboundSocksTurnSip(ctx, sess, mixedResp("mixed-in-1"))
	if reason != "turn-sdp-no-relayed-endpoint" {
		t.Fatalf("inbound mixed response reason = %q, want turn-sdp-no-relayed-endpoint", reason)
	}
	if toClient != nil {
		t.Fatalf("inbound mixed response reached the engine:\n%s", toClient)
	}
	if toRemote != nil {
		t.Fatalf("inbound mixed response relayed a synthesized response: %q", toRemote)
	}
	if cur := readStats(t); cur.AllocationsActive != baseIn.AllocationsActive || cur.WithdrawalsTotal != baseIn.WithdrawalsTotal {
		t.Fatalf("inbound mixed response leaked allocations")
	}
	if len(inst.audioRelays) != 0 || len(inst.videoRelays) != 0 {
		t.Fatalf("inbound mixed response left relay pairs behind")
	}

	// Inbound mixed request: refused, synthesized 503 toward the remote,
	// engine untouched, nothing allocated.
	mixedReq := func(callID string) []byte {
		h := "INVITE sip:101@pbx.example SIP/2.0\r\n" +
			"Via: SIP/2.0/TLS 10.9.9.9:5061;branch=z9hG4bK-mixq-" + callID + "\r\n" +
			"From: <sip:200@pbx.example>;tag=t2\r\n" +
			"To: <sip:101@pbx.example>\r\n" +
			"Call-ID: " + callID + "\r\n" +
			"CSeq: 1 INVITE\r\n" +
			"Content-Type: application/sdp\r\n" +
			"Content-Length: " + itoa(len(mixedSdp)) + "\r\n\r\n" + mixedSdp
		return []byte(h)
	}
	baseReq := readStats(t)
	toClient, toRemote, reason = inst.processInboundSocksTurnSip(ctx, sess, mixedReq("mixed-in-req-1"))
	if reason != "turn-sdp-no-relayed-endpoint" {
		t.Fatalf("inbound mixed request reason = %q, want turn-sdp-no-relayed-endpoint", reason)
	}
	if toClient != nil {
		t.Fatalf("inbound mixed request reached the engine:\n%s", toClient)
	}
	if !strings.Contains(string(toRemote), "SIP/2.0 503") || !strings.Contains(string(toRemote), "turn-sdp-no-relayed-endpoint") {
		t.Fatalf("inbound mixed request toRemote = %q, want synthesized 503 naming turn-sdp-no-relayed-endpoint", toRemote)
	}
	if cur := readStats(t); cur.AllocationsActive != baseReq.AllocationsActive || cur.WithdrawalsTotal != baseReq.WithdrawalsTotal {
		t.Fatalf("inbound mixed request leaked allocations")
	}
	if len(inst.audioRelays) != 0 || len(inst.videoRelays) != 0 {
		t.Fatalf("inbound mixed request left relay pairs behind")
	}

	// Over-refusal guard: inactive (port 0) non-audio/video sections keep
	// forwarding with the audio rewrite, like all-disabled hold SDP.
	inactiveSdp := "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nc=IN IP4 127.0.0.1\r\nt=0 0\r\nm=audio 40000 RTP/AVP 0\r\nm=application 0 DTLS/SCTP 5000\r\n"
	inactiveInvite := "INVITE sip:200@pbx.example SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:50612;branch=z9hG4bK-inact\r\n" +
		"From: <sip:101@pbx.example>;tag=t1\r\n" +
		"To: <sip:200@pbx.example>\r\n" +
		"Call-ID: mixed-inact-1\r\n" +
		"CSeq: 1 INVITE\r\n" +
		"Content-Type: application/sdp\r\n" +
		"Content-Length: " + itoa(len(inactiveSdp)) + "\r\n\r\n" + inactiveSdp
	baseInact := readStats(t)
	inactOut, inactResp, inactReason := inst.processOutboundSocksTurnSip(ctx, sess, []byte(inactiveInvite), "127.0.0.1:50612", "127.0.0.1:5060")
	if inactReason != "" || inactResp != nil {
		t.Fatalf("inactive-application mixed INVITE refused reason=%q resp=%v, want forwarded", inactReason, inactResp != nil)
	}
	if inactOut == nil || !strings.Contains(string(inactOut), "m=application 0") {
		t.Fatalf("inactive-application mixed INVITE not forwarded:\n%s", inactOut)
	}
	inactAlloc := false
	for dl := time.Now().Add(3 * time.Second); time.Now().Before(dl); {
		if cur := readStats(t); cur.AllocationsActive == baseInact.AllocationsActive+2 {
			inactAlloc = true
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if !inactAlloc {
		t.Fatalf("inactive-application mixed INVITE did not allocate for the relayable audio")
	}
	inst.releaseCallMediaRelays("mixed-inact-1")
	for dl := time.Now().Add(3 * time.Second); time.Now().Before(dl); {
		if cur := readStats(t); cur.AllocationsActive == baseInact.AllocationsActive {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
}

// TestReleaseCallMediaIfDialogEndedEstablished pins defect 2 from the
// #500 ccpump review: a failed re-INVITE or its CANCEL must not release
// established dialog media; BYE always releases; an unestablished
// dialog's INVITE failure still releases.
func stubRelayPair(t *testing.T, callID string) *mediaRelayPair {
	t.Helper()
	lc, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	tc, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	return &mediaRelayPair{
		callID: callID,
		rtp:    &rtpRelay{localConn: lc, tailConn: tc, lastActive: time.Now()},
	}
}

func TestReleaseCallMediaIfDialogEndedEstablished(t *testing.T) {
	inst := &sipRelayInstance{key: "established-test"}
	pair := stubRelayPair(t, "call-1")
	inst.audioRelays = []*mediaRelayPair{pair}

	// 488 to the initial INVITE (not established): releases.
	inst.releaseCallMediaIfDialogEnded(sipMeta{isResponse: true, statusCode: 488, cseqMethod: "INVITE", callID: "call-1"})
	if len(inst.audioRelays) != 0 {
		t.Fatal("unestablished 488 did not release media")
	}

	// Re-establish a fresh pair, mark established, then 488 to a
	// re-INVITE and a CANCEL: media survives both.
	pair2 := stubRelayPair(t, "call-1")
	inst.audioRelays = []*mediaRelayPair{pair2}
	pair2.markEstablished()
	inst.releaseCallMediaIfDialogEnded(sipMeta{isResponse: true, statusCode: 488, cseqMethod: "INVITE", callID: "call-1"})
	if len(inst.audioRelays) != 1 {
		t.Fatal("488 to established dialog released media")
	}
	inst.releaseCallMediaIfDialogEnded(sipMeta{method: "CANCEL", callID: "call-1"})
	if len(inst.audioRelays) != 1 {
		t.Fatal("CANCEL of re-INVITE released established media")
	}
	// BYE always releases.
	inst.releaseCallMediaIfDialogEnded(sipMeta{method: "BYE", callID: "call-1"})
	if len(inst.audioRelays) != 0 {
		t.Fatal("BYE did not release established media")
	}
}

// TestPruneRelaysReturnsExpired pins defect 5 from the #500 ccpump
// review: pruneRelays only drains under the caller's lock and returns
// the expired pairs for closing outside it.
func TestPruneRelaysReturnsExpired(t *testing.T) {
	stale := &mediaRelayPair{callID: "old", rtp: &rtpRelay{lastActive: time.Now().Add(-11 * time.Minute)}}
	fresh := &mediaRelayPair{callID: "new", rtp: &rtpRelay{lastActive: time.Now()}}
	list := []*mediaRelayPair{stale, fresh}
	expired := pruneRelays(&list, 10*time.Minute, false)
	if len(expired) != 1 || expired[0] != stale {
		t.Fatalf("expired = %v, want [stale]", expired)
	}
	if len(list) != 1 || list[0] != fresh {
		t.Fatalf("kept = %v, want [fresh]", list)
	}
}

// TestPruneRelaysKeepsEstablishedIdlePair pins the #53
// reconciliation: an established (200 OK) pair survives idle pruning
// even when its media has been silent past maxIdle (held call);
// unestablished idle pairs still expire. Dialog-end release paths
// remove established pairs; prune is only the leak backstop for
// unestablished pairs.
func TestPruneRelaysKeepsEstablishedIdlePair(t *testing.T) {
	established := &mediaRelayPair{callID: "answered", rtp: &rtpRelay{lastActive: time.Now().Add(-11 * time.Minute)}}
	established.markEstablished()
	stale := &mediaRelayPair{callID: "leaked", rtp: &rtpRelay{lastActive: time.Now().Add(-11 * time.Minute)}}
	fresh := &mediaRelayPair{callID: "new", rtp: &rtpRelay{lastActive: time.Now()}}
	list := []*mediaRelayPair{established, stale, fresh}
	expired := pruneRelays(&list, 10*time.Minute, false)
	if len(expired) != 1 || expired[0] != stale {
		t.Fatalf("expired = %v, want [leaked]", expired)
	}
	if len(list) != 2 || list[0] != established || list[1] != fresh {
		t.Fatalf("kept = %v, want [answered new]", list)
	}
}

// TestPruneRelaysReapsEstablishedWhenNoLiveSessions pins the #53
// watchdog follow-up: with reapEstablished set (cleanupLoop passes
// it only when the instance has no live framed sessions), an idle
// established pair whose dialog was abandoned (engine gone, no
// BYE/CANCEL ever observed) is reaped; a fresh established pair is
// still kept by the idle check.
func TestPruneRelaysReapsEstablishedWhenNoLiveSessions(t *testing.T) {
	abandoned := &mediaRelayPair{callID: "answered", rtp: &rtpRelay{lastActive: time.Now().Add(-11 * time.Minute)}}
	abandoned.markEstablished()
	live := &mediaRelayPair{callID: "flowing", rtp: &rtpRelay{lastActive: time.Now()}}
	live.markEstablished()
	list := []*mediaRelayPair{abandoned, live}
	expired := pruneRelays(&list, 10*time.Minute, true)
	if len(expired) != 1 || expired[0] != abandoned {
		t.Fatalf("expired = %v, want [answered]", expired)
	}
	if len(list) != 1 || list[0] != live {
		t.Fatalf("kept = %v, want [flowing]", list)
	}
}

// TestReplaceTurnAllocsOnClosedPairReleasesNewAllocs pins the stale
// rebind case (issue #53 reconciliation): a rebind that finishes
// allocating fresh TURN allocations for a pair closed in the
// meantime must release both new allocations exactly once and report
// ErrClosed — never leak them or resurrect the pair.
func TestReplaceTurnAllocsOnClosedPairReleasesNewAllocs(t *testing.T) {
	cert, pool := testCAAndLeaf(t)
	srv := startFakeTurnServer(t, cert, "turn-user", "turn-pass-secret", "lab.realm")
	cfg := turnConfig{
		host:      srv.host,
		port:      srv.port,
		user:      "turn-user",
		pass:      "turn-pass-secret",
		realm:     "lab.realm",
		transport: "TLS",
		rootCAs:   pool,
	}
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()

	pair := stubRelayPair(t, "stale-rebind")
	pair.close()
	if !pair.isClosed() {
		t.Fatal("stub pair not closed")
	}

	before := readStats(t)
	newRtp, err := newTurnAllocation(ctx, cfg, nil)
	if err != nil {
		t.Fatalf("newTurnAllocation rtp: %v", err)
	}
	defer func() { _ = newRtp.Close() }()
	newRtcp, err := newTurnAllocation(ctx, cfg, nil)
	if err != nil {
		t.Fatalf("newTurnAllocation rtcp: %v", err)
	}
	defer func() { _ = newRtcp.Close() }()

	err = pair.replaceTurnAllocs(newRtp, newRtcp)
	if err != net.ErrClosed {
		t.Fatalf("replaceTurnAllocs on closed pair = %v, want ErrClosed", err)
	}
	after := readStats(t)
	if after.AllocationsActive != before.AllocationsActive {
		t.Fatalf("allocationsActive leaked: before=%d after=%d", before.AllocationsActive, after.AllocationsActive)
	}
	if after.WithdrawalsTotal != before.WithdrawalsTotal+2 {
		t.Fatalf("withdrawals = %d, want %d (both new allocs released)", after.WithdrawalsTotal, before.WithdrawalsTotal+2)
	}
	if !pair.isClosed() {
		t.Fatal("closed pair was resurrected")
	}
}

// TestCleanupPruneReapsEstablishedOnlyWithoutLiveSessions pins the
// cleanupLoop wiring (issue #53 watchdog): pruneIdlePairs reaps an
// idle established pair only when the turnMode instance has no live
// framed sessions; with a live session it is kept. A plain Tailscale
// instance registers no sessions, so there idleness alone decides (#377):
// a call whose BYE was lost must not hold its sockets forever.
func TestCleanupPruneReapsEstablishedOnlyWithoutLiveSessions(t *testing.T) {
	mkEstablishedIdle := func(callID string) *mediaRelayPair {
		p := stubRelayPair(t, callID)
		t.Cleanup(func() { p.close() })
		p.rtp.lastActive = time.Now().Add(-11 * time.Minute)
		p.markEstablished()
		return p
	}

	// No live sessions: abandoned established pair is reaped+closed.
	inst := &sipRelayInstance{key: "watchdog-test", turnMode: true, socksMode: true}
	abandoned := mkEstablishedIdle("abandoned")
	inst.audioRelays = []*mediaRelayPair{abandoned}
	inst.pruneIdlePairs()
	if len(inst.audioRelays) != 0 {
		t.Fatalf("audioRelays = %v, want empty (abandoned reaped)", inst.audioRelays)
	}
	if !abandoned.isClosed() {
		t.Fatal("reaped pair was not closed")
	}

	// Live session present: held established pair is kept.
	held := mkEstablishedIdle("held")
	inst.audioRelays = []*mediaRelayPair{held}
	inst.sessions = []*framedSession{{}}
	inst.pruneIdlePairs()
	if len(inst.audioRelays) != 1 || inst.audioRelays[0] != held {
		t.Fatalf("audioRelays = %v, want [held] kept", inst.audioRelays)
	}
	if held.isClosed() {
		t.Fatal("held pair was closed")
	}

	plain := &sipRelayInstance{key: "plain-test"}
	plainPair := mkEstablishedIdle("plain-established")
	plain.audioRelays = []*mediaRelayPair{plainPair}
	plain.pruneIdlePairs()
	if len(plain.audioRelays) != 0 || !plainPair.isClosed() {
		t.Fatalf("audioRelays = %v, want the idle pair reaped and closed", plain.audioRelays)
	}
}

// TestHangupWhileSocksDead: the proxy is down, so the BYE cannot reach the remote; the
// call's media must be released all the same.
func TestHangupWhileSocksDead(t *testing.T) {
	_, _ = installTestCallbacks(t)
	dead, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	proxy := dead.Addr().String()
	_ = dead.Close()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	inst := &sipRelayInstance{
		key: "socks-dead", transport: "SOCKS5TURN", remoteHost: "127.0.0.1", remotePort: 5061,
		ctx: ctx, cancel: cancel, socksMode: true, turnMode: true, turnCfg: &turnConfig{},
		socksProxyHost: "127.0.0.1", socksProxy: proxy,
	}
	ended, other := stubRelayPair(t, "ended-call"), stubRelayPair(t, "other-call")
	defer other.close()
	ended.markEstablished()
	other.markEstablished()
	inst.audioRelays = []*mediaRelayPair{ended, other}

	engine, relaySide := net.Pipe()
	defer func() { _ = engine.Close() }()
	done := make(chan struct{})
	go func() { inst.handleSocksConnection(ctx, relaySide, "127.0.0.1:5060"); close(done) }()
	bye := "BYE sip:echo@example.invalid SIP/2.0\r\nVia: SIP/2.0/TCP 127.0.0.1:40000;branch=z9hG4bK-bye\r\n" +
		"Call-ID: ended-call\r\nCSeq: 3 BYE\r\nContent-Length: 0\r\n\r\n"
	_ = engine.SetWriteDeadline(time.Now().Add(2 * time.Second))
	if _, err := engine.Write([]byte(bye)); err != nil {
		t.Fatalf("BYE not read while the proxy is down: %v", err)
	}
	select {
	case <-done:
	case <-time.After(10 * time.Second):
		t.Fatal("connection not closed after the dial failed")
	}
	if !ended.isClosed() {
		t.Fatal("media of the ended call still allocated")
	}
	if other.isClosed() {
		t.Fatal("media of another call released")
	}
}

// gatedConn parks engine bytes behind a gate so #573's race window can be
// driven deterministically: the BYE sits unread in the socket buffer until
// the test opens the gate, which happens only after the SOCKS dial failed.
// A read deadline that is already past closes deadCh, so a blocked reader
// fails out without ever touching the buffered bytes.
type gatedConn struct {
	net.Conn
	gate     chan struct{}
	mu       sync.Mutex
	deadline time.Time
	dead     chan struct{}
	deadHit  chan struct{}
}

func newGatedConn(c net.Conn) *gatedConn {
	return &gatedConn{Conn: c, gate: make(chan struct{}), dead: make(chan struct{}), deadHit: make(chan struct{}, 1)}
}

// SetReadDeadline wakes a Read that is already waiting, as net.Conn does.
func (g *gatedConn) SetReadDeadline(t time.Time) error {
	g.mu.Lock()
	g.deadline = t
	past := !t.IsZero() && !t.After(time.Now())
	if past {
		if g.dead != nil {
			close(g.dead)
			g.dead = nil
		}
		select {
		case g.deadHit <- struct{}{}:
		default:
		}
	} else if g.dead == nil {
		g.dead = make(chan struct{})
	}
	g.mu.Unlock()
	return g.Conn.SetReadDeadline(t)
}

func (g *gatedConn) Read(b []byte) (int, error) {
	g.mu.Lock()
	dead := g.dead
	dl := g.deadline
	g.mu.Unlock()
	if dead == nil {
		return 0, os.ErrDeadlineExceeded
	}
	select {
	case <-g.gate:
	case <-dead:
		return 0, os.ErrDeadlineExceeded
	}
	g.mu.Lock()
	past := !dl.IsZero() && !dl.After(time.Now())
	g.mu.Unlock()
	if past {
		return 0, os.ErrDeadlineExceeded
	}
	return g.Conn.Read(b)
}

// TestByeAfterSocksDialFailureReleasesMedia pins #573: the SOCKS dial fails
// at a controlled time while the engine's BYE is still parked in the socket
// buffer behind the gate; the BYE arrives after the dial failure and must
// still be parsed so the call's media/TURN allocation is released.
func TestByeAfterSocksDialFailureReleasesMedia(t *testing.T) {
	_, _ = installTestCallbacks(t)
	oldGrace := adoptPeekGrace
	adoptPeekGrace = 30 * time.Millisecond // nothing is sent before the dial here
	defer func() { adoptPeekGrace = oldGrace }()
	dialStarted := make(chan struct{})
	failDial := make(chan error, 1)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	inst := &sipRelayInstance{
		key: "bye-after-dial-fail", transport: "SOCKS5TURN",
		remoteHost: "127.0.0.1", remotePort: 5061,
		ctx: ctx, cancel: cancel, socksMode: true, turnMode: true, turnCfg: &turnConfig{},
		socksProxyHost: "127.0.0.1", socksProxy: "127.0.0.1:1",
		dialSocksRemoteFn: func(context.Context) (net.Conn, error) {
			close(dialStarted)
			err := <-failDial
			return nil, err
		},
	}
	ended, other := stubRelayPair(t, "ended-call"), stubRelayPair(t, "other-call")
	defer other.close()
	ended.markEstablished()
	other.markEstablished()
	inst.audioRelays = []*mediaRelayPair{ended, other}

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	engine, err := net.Dial("tcp", ln.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer engine.Close()
	relayRaw, err := ln.Accept()
	if err != nil {
		t.Fatal(err)
	}
	relaySide := newGatedConn(relayRaw)

	handleDone := make(chan struct{})
	go func() {
		inst.handleSocksConnection(ctx, relaySide, "127.0.0.1:5060")
		close(handleDone)
	}()

	<-dialStarted
	select { // the relay looked for a first message before it dialled; that deadline is not the one below
	case <-relaySide.deadHit:
	default:
	}
	bye := "BYE sip:echo@example.invalid SIP/2.0\r\nVia: SIP/2.0/TCP 127.0.0.1:40000;branch=z9hG4bK-bye\r\n" +
		"Call-ID: ended-call\r\nCSeq: 3 BYE\r\nContent-Length: 0\r\n\r\n"
	if _, err := engine.Write([]byte(bye)); err != nil {
		t.Fatalf("BYE not parked: %v", err)
	}
	failDial <- io.EOF
	select {
	case <-relaySide.deadHit:
	case <-time.After(5 * time.Second):
		t.Fatal("bridge never stopped reading after the dial failed")
	}
	close(relaySide.gate)
	<-handleDone
	if !ended.isClosed() {
		t.Fatal("#573 race: BYE after the failed SOCKS dial never parsed, media of the ended call still allocated")
	}
	if other.isClosed() {
		t.Fatal("media of another call released")
	}
}

// TestByeAsFirstMessageReleasesMediaWhenSocksDialFails: the relay reads the
// engine's first message before it dials (#1020). A BYE in that message must
// still end the media of its call when the proxy is down (#573).
func TestByeAsFirstMessageReleasesMediaWhenSocksDialFails(t *testing.T) {
	_, _ = installTestCallbacks(t)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	inst := &sipRelayInstance{
		key: "bye-first", transport: "SOCKS5TURN",
		remoteHost: "127.0.0.1", remotePort: 5061,
		ctx: ctx, cancel: cancel, socksMode: true, turnMode: true, turnCfg: &turnConfig{},
		dialSocksRemoteFn: func(context.Context) (net.Conn, error) { return nil, io.EOF },
	}
	ended, other := stubRelayPair(t, "ended-call"), stubRelayPair(t, "other-call")
	defer other.close()
	ended.markEstablished()
	other.markEstablished()
	inst.audioRelays = []*mediaRelayPair{ended, other}

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	engine, err := net.Dial("tcp", ln.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer engine.Close()
	relaySide, err := ln.Accept()
	if err != nil {
		t.Fatal(err)
	}
	if _, err := engine.Write([]byte("BYE sip:echo@example.invalid SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:40000;branch=z9hG4bK-bye\r\n" +
		"Call-ID: ended-call\r\nCSeq: 3 BYE\r\nContent-Length: 0\r\n\r\n")); err != nil {
		t.Fatal(err)
	}
	inst.handleSocksConnection(ctx, relaySide, "127.0.0.1:5060")
	if !ended.isClosed() {
		t.Fatal("BYE read before the failed dial did not release the media of its call")
	}
	if other.isClosed() {
		t.Fatal("media of another call released")
	}
}

// TestSocksDeregistrationExpiresZeroOverLoopbackPath pins audit remainder
// #52c2: deregistration (REGISTER expires=0) must traverse the loopback
// SOCKS slice-A path (handleSocksConnection -> serveFramedConnection) like
// registration does - byte-identical passthrough to the registrar through
// the proxy, exactly one proxied connection per leg (no direct signaling),
// and the registrar's 200 OK must return to the engine on the same leg.
func TestSocksDeregistrationExpiresZeroOverLoopbackPath(t *testing.T) {
	cert, pool := testCAAndLeaf(t)
	sipAddr, acceptSip, closeSip := startTestTlsServer(t, cert)
	defer closeSip()

	var acceptCount atomic.Int32
	registrarFrames := make(chan string, 8)
	go func() {
		for {
			conn, err := acceptSip()
			if err != nil {
				return
			}
			acceptCount.Add(1)
			go func(c net.Conn) {
				defer func() { _ = c.Close() }()
				br := bufio.NewReader(c)
				for {
					f, err := readSipTcpFrame(br)
					if err != nil {
						return
					}
					registrarFrames <- string(f)
					resp := echo200OK(string(f))
					if resp == "" {
						return
					}
					_, _ = c.Write([]byte(resp))
				}
			}(conn)
		}
	}()

	socks, socksAddr := startFakeSocksServer(t, sipAddr, "accept")
	_, sipPortStr, _ := net.SplitHostPort(sipAddr)
	sipPort := atoiStrict(t, sipPortStr)

	inst := &sipRelayInstance{
		transport:     "SOCKS5TLS",
		remoteHost:    "127.0.0.1",
		remotePort:    sipPort,
		localPort:     5060,
		tlsRootCAs:    pool,
		socksMode:     true,
		socksProxy:    socksAddr,
		socksUser:     "socks-user",
		socksPassword: "socks-pass",
		key:           "dereg-loopback-test",
	}

	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	clientSide, relaySide := net.Pipe()
	defer func() { _ = clientSide.Close() }()
	defer func() { _ = relaySide.Close() }()
	handleDone := make(chan struct{})
	go func() {
		defer close(handleDone)
		inst.handleSocksConnection(ctx, relaySide, "127.0.0.1:5060")
	}()

	register := "REGISTER sip:127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-reg1;rport\r\n" +
		"From: <sip:101@127.0.0.1>;tag=1\r\n" +
		"To: <sip:101@127.0.0.1>\r\n" +
		"Call-ID: dereg-1\r\n" +
		"CSeq: 1 REGISTER\r\n" +
		"Contact: <sip:101@127.0.0.1:5060;transport=tcp>\r\n" +
		"Expires: 600\r\n" +
		"Content-Length: 0\r\n\r\n"
	deregister := "REGISTER sip:127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-reg2;rport\r\n" +
		"From: <sip:101@127.0.0.1>;tag=1\r\n" +
		"To: <sip:101@127.0.0.1>\r\n" +
		"Call-ID: dereg-1\r\n" +
		"CSeq: 2 REGISTER\r\n" +
		"Contact: <sip:101@127.0.0.1:5060;transport=tcp>;expires=0\r\n" +
		"Expires: 0\r\n" +
		"Content-Length: 0\r\n\r\n"

	go func() { _, _ = clientSide.Write([]byte(register)) }()

	select {
	case got := <-registrarFrames:
		if !strings.Contains(got, "REGISTER") || strings.Contains(got, "expires=0") {
			t.Fatalf("registration frame not carried as sent:\n%s", got)
		}
		if got != register {
			t.Fatalf("registration not byte-identical passthrough:\ngot:  %q\nwant: %q", got, register)
		}
	case <-time.After(6 * time.Second):
		t.Fatal("timeout: registration REGISTER never reached registrar via SOCKS")
	}

	// Deregistration (expires=0) on the same leg.
	go func() { _, _ = clientSide.Write([]byte(deregister)) }()
	select {
	case got := <-registrarFrames:
		if !strings.Contains(got, "REGISTER") {
			t.Fatalf("deregistration frame malformed:\n%s", got)
		}
		if !strings.Contains(got, "Expires: 0") || !strings.Contains(got, "expires=0") {
			t.Fatalf("deregistration lost expires=0:\n%s", got)
		}
		if got != deregister {
			t.Fatalf("deregistration not byte-identical passthrough:\ngot:  %q\nwant: %q", got, deregister)
		}
	case <-time.After(6 * time.Second):
		t.Fatal("timeout: expires=0 REGISTER never reached registrar via SOCKS")
	}

	// Both 200 OKs must return to the engine over the loopback leg.
	br := bufio.NewReader(clientSide)
	for cseq := 1; cseq <= 2; cseq++ {
		_ = clientSide.SetReadDeadline(time.Now().Add(5 * time.Second))
		resp, err := readSipTcpFrame(br)
		if err != nil {
			t.Fatalf("engine never received REGISTER 200 (CSeq %d): %v", cseq, err)
		}
		if !strings.Contains(string(resp), "200 OK") || !strings.Contains(string(resp), fmt.Sprintf("CSeq: %d REGISTER", cseq)) {
			t.Fatalf("engine response %d malformed:\n%s", cseq, string(resp))
		}
	}

	_ = clientSide.Close()
	select {
	case <-handleDone:
	case <-time.After(3 * time.Second):
		t.Fatal("handler did not exit after client close")
	}

	// Account-removal shape: deregistration alone on a fresh loopback
	// connection must traverse the same proxied path.
	deregOnly := "REGISTER sip:127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-reg3;rport\r\n" +
		"From: <sip:101@127.0.0.1>;tag=1\r\n" +
		"To: <sip:101@127.0.0.1>\r\n" +
		"Call-ID: dereg-2\r\n" +
		"CSeq: 1 REGISTER\r\n" +
		"Contact: <sip:101@127.0.0.1:5060;transport=tcp>;expires=0\r\n" +
		"Expires: 0\r\n" +
		"Content-Length: 0\r\n\r\n"
	client2, relay2 := net.Pipe()
	defer func() { _ = client2.Close() }()
	defer func() { _ = relay2.Close() }()
	handleDone2 := make(chan struct{})
	go func() {
		defer close(handleDone2)
		inst.handleSocksConnection(ctx, relay2, "127.0.0.1:5060")
	}()
	go func() { _, _ = client2.Write([]byte(deregOnly)) }()
	select {
	case got := <-registrarFrames:
		if got != deregOnly {
			t.Fatalf("fresh-connection deregistration not byte-identical passthrough:\ngot:  %q\nwant: %q", got, deregOnly)
		}
		if !strings.Contains(got, "Expires: 0") {
			t.Fatalf("fresh-connection deregistration lost expires=0:\n%s", got)
		}
	case <-time.After(6 * time.Second):
		t.Fatal("timeout: fresh-connection expires=0 REGISTER never reached registrar via SOCKS")
	}
	_ = client2.SetReadDeadline(time.Now().Add(5 * time.Second))
	resp2, err := readSipTcpFrame(bufio.NewReader(client2))
	if err != nil || !strings.Contains(string(resp2), "200 OK") {
		t.Fatalf("fresh-connection deregistration 200 never returned: %v %s", err, string(resp2))
	}
	_ = client2.Close()
	select {
	case <-handleDone2:
	case <-time.After(3 * time.Second):
		t.Fatal("handler 2 did not exit after client close")
	}

	if n := acceptCount.Load(); n != 2 {
		t.Fatalf("registrar accepted %d connections, want exactly 2 (both via the proxy, no direct signaling)", n)
	}
	for i := 0; i < 2; i++ {
		select {
		case target := <-socks.gotTarget:
			if target != "127.0.0.1:"+sipPortStr {
				t.Fatalf("SOCKS CONNECT target = %s, want 127.0.0.1:%s", target, sipPortStr)
			}
		default:
			t.Fatalf("SOCKS CONNECT %d never recorded", i+1)
		}
	}
	select {
	case extra := <-socks.gotTarget:
		t.Fatalf("duplicate SOCKS CONNECT recorded: %s", extra)
	default:
	}
}

// echo200OK rebuilds a 200 OK for a REGISTER/INVITE request frame by echoing
// its Via/From/To/Call-ID/CSeq, so the relayed response round-trips.
func echo200OK(frame string) string {
	var via, from, to, callID, cseq string
	for _, line := range strings.Split(frame, "\r\n") {
		switch {
		case strings.HasPrefix(line, "Via:"):
			via = line
		case strings.HasPrefix(line, "From:"):
			from = line
		case strings.HasPrefix(line, "To:"):
			to = line
		case strings.HasPrefix(line, "Call-ID:"):
			callID = line
		case strings.HasPrefix(line, "CSeq:"):
			cseq = line
		}
	}
	if via == "" || cseq == "" {
		return ""
	}
	return "SIP/2.0 200 OK\r\n" + via + "\r\n" + from + "\r\n" + to + "\r\n" + callID + "\r\n" + cseq + "\r\nContent-Length: 0\r\n\r\n"
}

func callIDOf(frame string) string {
	for _, line := range strings.Split(frame, "\r\n") {
		if strings.HasPrefix(line, "Call-ID:") {
			return strings.TrimSpace(strings.TrimPrefix(line, "Call-ID:"))
		}
	}
	return ""
}

// killSocks is a controllable SOCKS5 proxy for the duplicate-call test: it
// authenticates socks-user/socks-pass, CONNECTs to a fixed upstream and
// relays; kill() closes the listener and every relayed leg so the proxy
// "disconnects" mid-call deterministically.
type killSocks struct {
	ln        net.Listener
	upstream  string
	mu        sync.Mutex
	conns     map[net.Conn]bool
	gotTarget chan string
}

func startKillSocks(t *testing.T, upstream string) (*killSocks, string) {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	k := &killSocks{ln: ln, upstream: upstream, conns: map[net.Conn]bool{}, gotTarget: make(chan string, 16)}
	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			k.track(conn)
			go k.serve(conn)
		}
	}()
	t.Cleanup(func() { k.kill() })
	return k, ln.Addr().String()
}

func (k *killSocks) track(c net.Conn) {
	k.mu.Lock()
	k.conns[c] = true
	k.mu.Unlock()
}

func (k *killSocks) untrack(c net.Conn) {
	k.mu.Lock()
	delete(k.conns, c)
	k.mu.Unlock()
}

func (k *killSocks) kill() {
	k.mu.Lock()
	cs := make([]net.Conn, 0, len(k.conns))
	for c := range k.conns {
		cs = append(cs, c)
	}
	k.mu.Unlock()
	_ = k.ln.Close()
	for _, c := range cs {
		_ = c.Close()
	}
}

func (k *killSocks) serve(conn net.Conn) {
	defer func() { _ = conn.Close() }()
	defer k.untrack(conn)
	hdr := make([]byte, 2)
	if _, err := io.ReadFull(conn, hdr); err != nil {
		return
	}
	methods := make([]byte, int(hdr[1]))
	if _, err := io.ReadFull(conn, methods); err != nil {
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
	k.gotTarget <- target + ":" + itoa(port)
	up, err := net.DialTimeout("tcp", k.upstream, 3*time.Second)
	if err != nil {
		_, _ = conn.Write([]byte{0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
		return
	}
	k.track(up)
	defer func() { k.untrack(up); _ = up.Close() }()
	_, _ = conn.Write([]byte{0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
	done := make(chan struct{}, 2)
	go func() { _, _ = io.Copy(up, conn); done <- struct{}{} }()
	go func() { _, _ = io.Copy(conn, up); done <- struct{}{} }()
	<-done
}

// TestProxyFailureSingleTerminalOutcomeNoDuplicateCall pins audit remainder
// #52c3: after a mid-dialog proxy disconnect the bridge must deliver exactly
// one terminal outcome to the engine leg and must not duplicate the call -
// the registrar never sees a second INVITE (retransmission while the proxy
// is down is fail-closed, not re-dialled), no second dialog/200 exists and
// no direct leg appears.
func TestProxyFailureSingleTerminalOutcomeNoDuplicateCall(t *testing.T) {
	cert, pool := testCAAndLeaf(t)
	sipAddr, acceptSip, closeSip := startTestTlsServer(t, cert)
	defer closeSip()

	var mu sync.Mutex
	invites := map[string]int{}
	oks := map[string]int{}
	var acceptCount atomic.Int32
	registrarFrames := make(chan string, 16)
	go func() {
		for {
			conn, err := acceptSip()
			if err != nil {
				return
			}
			acceptCount.Add(1)
			go func(c net.Conn) {
				defer func() { _ = c.Close() }()
				br := bufio.NewReader(c)
				for {
					f, err := readSipTcpFrame(br)
					if err != nil {
						return
					}
					s := string(f)
					registrarFrames <- s
					mu.Lock()
					if strings.Contains(s, "INVITE") {
						cid := callIDOf(s)
						invites[cid]++
					}
					mu.Unlock()
					resp := echo200OK(s)
					if resp == "" {
						return
					}
					mu.Lock()
					if strings.Contains(resp, "200 OK") {
						cid := callIDOf(s)
						oks[cid]++
					}
					mu.Unlock()
					_, _ = c.Write([]byte(resp))
				}
			}(conn)
		}
	}()

	k, socksAddr := startKillSocks(t, sipAddr)
	_, sipPortStr, _ := net.SplitHostPort(sipAddr)
	sipPort := atoiStrict(t, sipPortStr)

	newInst := func(key string) *sipRelayInstance {
		return &sipRelayInstance{
			transport:     "SOCKS5TLS",
			remoteHost:    "127.0.0.1",
			remotePort:    sipPort,
			localPort:     5060,
			tlsRootCAs:    pool,
			socksMode:     true,
			socksProxy:    socksAddr,
			socksUser:     "socks-user",
			socksPassword: "socks-pass",
			key:           key,
		}
	}

	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	// Phase 1: dialog setup over the live proxy.
	instA := newInst("dup-call-a")
	clientA, relayA := net.Pipe()
	defer func() { _ = clientA.Close() }()
	handleDoneA := make(chan struct{})
	go func() {
		defer close(handleDoneA)
		instA.handleSocksConnection(ctx, relayA, "127.0.0.1:5060")
	}()
	inv := buildTestInvite("dup-1", 1, 41000, 41001, false)
	go func() { _, _ = clientA.Write([]byte(inv)) }()
	deadline := time.Now().Add(5 * time.Second)
	for {
		mu.Lock()
		n := invites["dup-1"]
		mu.Unlock()
		if n == 1 {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("registrar never saw the INVITE (count=%d)", n)
		}
		time.Sleep(10 * time.Millisecond)
	}
	_ = clientA.SetReadDeadline(time.Now().Add(5 * time.Second))
	brA := bufio.NewReader(clientA)
	respA, err := readSipTcpFrame(brA)
	if err != nil || !strings.Contains(string(respA), "200 OK") {
		t.Fatalf("engine never received dialog 200 OK: %v %s", err, string(respA))
	}

	// Phase 2: disconnect the proxy mid-dialog.
	k.kill()
	// Exactly one terminal outcome: no further frames, then EOF once.
	_ = clientA.SetReadDeadline(time.Now().Add(5 * time.Second))
	extra, rerr := readSipTcpFrame(brA)
	if rerr == nil {
		t.Fatalf("engine received a second frame after proxy disconnect (duplicate terminal?):\n%s", string(extra))
	}
	select {
	case <-handleDoneA:
	case <-time.After(5 * time.Second):
		t.Fatal("session A never terminated after proxy disconnect")
	}

	// Phase 3: engine retransmission while the proxy stays down must not
	// duplicate the call at the registrar.
	instB := newInst("dup-call-b")
	clientB, relayB := net.Pipe()
	defer func() { _ = clientB.Close() }()
	handleDoneB := make(chan struct{})
	go func() {
		defer close(handleDoneB)
		instB.handleSocksConnection(ctx, relayB, "127.0.0.1:5060")
	}()
	go func() { _, _ = clientB.Write([]byte(inv)) }()
	_ = clientB.SetReadDeadline(time.Now().Add(8 * time.Second))
	brB := bufio.NewReader(clientB)
	if _, rerr := readSipTcpFrame(brB); rerr == nil {
		t.Fatal("retry leg delivered a frame although the proxy is down")
	}
	select {
	case <-handleDoneB:
	case <-time.After(8 * time.Second):
		t.Fatal("retry session B never terminated")
	}
	time.Sleep(300 * time.Millisecond)
	mu.Lock()
	invCount := invites["dup-1"]
	okCount := oks["dup-1"]
	mu.Unlock()
	if invCount != 1 {
		t.Fatalf("registrar saw %d INVITEs for dup-1, want exactly 1 (no duplicate call)", invCount)
	}
	if okCount != 1 {
		t.Fatalf("registrar sent %d 200 OKs for dup-1, want exactly 1 (no duplicate dialog)", okCount)
	}
	if n := acceptCount.Load(); n != 1 {
		t.Fatalf("registrar accepted %d connections, want exactly 1 (no direct signaling or duplicate leg)", n)
	}
}

// TestRebindSocksTurnDateCertAggregatesDateReason pins the rebind
// date-cause aggregation (issue #598 audit residuals, #625 TURN leg):
// rebindSocksTurn captures the first certificate-date-classified cause
// across pairs/SIP-leg redial and emits the media-failed event with
// exactly that reason instead of the generic turn-rebind-failed. Each
// case brings up a live SOCKS+TURN relay/pair, swaps the instance's TURN
// listener to a certificate-date-bad one (existing seam: turnCfg/roots,
// no production test hooks), then drives the rebind entry point.
func TestRebindSocksTurnDateCertAggregatesDateReason(t *testing.T) {
	cases := []struct {
		name       string
		notBefore  time.Time
		notAfter   time.Time
		wantReason string
	}{
		{"expired-turn-cert", time.Now().Add(-2 * time.Hour), time.Now().Add(-time.Hour), "tls-cert-date-expired"},
		{"not-yet-valid-turn-cert", time.Now().Add(time.Hour), time.Now().Add(2 * time.Hour), "tls-cert-date-not-yet-valid"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			_, rc := installTestCallbacks(t)
			cert, pool := testCAAndLeaf(t)
			sipAddr, acceptSip, closeSip := startTestTlsServer(t, cert)
			defer closeSip()
			frames := make(chan string, 8)
			go func() {
				for {
					conn, err := acceptSip()
					if err != nil {
						return
					}
					go func(c net.Conn) {
						defer func() { _ = c.Close() }()
						br := bufio.NewReader(c)
						for {
							if _, err := readSipTcpFrame(br); err != nil {
								return
							}
							select {
							case frames <- "invite":
							default:
							}
						}
					}(conn)
				}
			}()

			turnSrv := startFakeTurnServer(t, cert, "turn-user", "turn-pass", "lab.realm")
			_, socksTlsAddr := startFakeSocksTlsServer(t, cert, sipAddr, "accept")

			ctx, cancel := context.WithCancel(context.Background())
			defer cancel()
			inst := &sipRelayInstance{
				key:            "socksturn-rebind-dated",
				transport:      "SOCKS5TURN",
				remoteHost:     "127.0.0.1",
				remotePort:     5061,
				localPort:      5060,
				ctx:            ctx,
				cancel:         cancel,
				tlsRootCAs:     pool,
				socksMode:      true,
				socksProxyTls:  true,
				socksProxyHost: "127.0.0.1",
				socksProxy:     socksTlsAddr,
				socksUser:      "socks-user",
				socksPassword:  "socks-pass",
				turnMode:       true,
				turnCfg: &turnConfig{
					host:      turnSrv.host,
					port:      turnSrv.port,
					user:      "turn-user",
					pass:      "turn-pass",
					realm:     "lab.realm",
					transport: "TLS",
					rootCAs:   pool,
				},
			}
			clientSide, relaySide := net.Pipe()
			defer func() { _ = clientSide.Close() }()
			go inst.handleSocksConnection(ctx, relaySide, "127.0.0.1:5060")

			_, _ = clientSide.Write([]byte(buildTestInvite("rebind-date-1", 1, 45000, 45001, false)))
			select {
			case <-frames:
			case <-time.After(5 * time.Second):
				t.Fatal("timeout waiting for initial INVITE at the remote SIP server")
			}

			// Swap the instance's TURN listener to a certificate-date-bad one
			// before the rebind re-allocates.
			dateCert, datePool := testCAAndLeafWindow(t, tc.notBefore, tc.notAfter)
			badTurn := startFakeTurnServer(t, dateCert, "turn-user", "turn-pass", "lab.realm")
			inst.turnCfg = &turnConfig{
				host:      badTurn.host,
				port:      badTurn.port,
				user:      "turn-user",
				pass:      "turn-pass",
				realm:     "lab.realm",
				transport: "TLS",
				rootCAs:   datePool,
			}

			inst.rebindSocksTurn()

			select {
			case ev := <-rc.failedCh:
				want := inst.key + ":" + tc.wantReason
				if ev != want {
					t.Fatalf("rebind media-failed event = %q, want %q", ev, want)
				}
			case <-time.After(5 * time.Second):
				t.Fatalf("timeout waiting for aggregated media-failed reason %s on date-cert rebind failure", tc.wantReason)
			}
			inst.close()
		})
	}
}
