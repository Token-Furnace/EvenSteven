package tsbridge

import (
	"bufio"
	"net"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"
)

// TestIssue52ProxyDownRefusesFailClosedAndRestoredProxyCarriesRegistration
// proves the outage/recovery leg: while the proxy is unreachable the relay's
// loopback leg fails closed per connection (no registrar contact, no direct
// signaling); once a proxy is reachable again a relay for the same account
// shape carries a verified TLS registration through the proxy.
func TestIssue52ProxyDownRefusesFailClosedAndRestoredProxyCarriesRegistration(t *testing.T) {
	cert, _, caPEM := testCAAndLeafDNS(t, []string{"registrar.example"}, []net.IP{net.ParseIP("127.0.0.1")})
	sipAddr, reg, _, closeSip := startIssue52RegistrarServer(t, cert)
	defer closeSip()
	_, sipPortStr, _ := net.SplitHostPort(sipAddr)
	sipPort := atoiStrict(t, sipPortStr)

	register := "REGISTER sip:registrar.example SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK52r4;rport\r\n" +
		"From: <sip:alice@registrar.example>;tag=a1\r\n" +
		"To: <sip:alice@registrar.example>\r\n" +
		"Call-ID: reg52r\r\n" +
		"CSeq: 1 REGISTER\r\n" +
		"Contact: <sip:alice@127.0.0.1:5060;transport=tcp>\r\n" +
		"Expires: 600\r\n" +
		"Content-Length: 0\r\n\r\n"

	// Dead proxy: reserve a port then close it so nothing listens there.
	deadLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	deadAddr := deadLn.Addr().String()
	_ = deadLn.Close()
	deadHost, deadPortStr, _ := net.SplitHostPort(deadAddr)
	deadPortNum, _ := strconv.Atoi(deadPortStr)

	caPath := filepath.Join(t.TempDir(), "ca52.pem")
	if err := os.WriteFile(caPath, caPEM, 0o600); err != nil {
		t.Fatal(err)
	}

	deadRelayPort := EnsureSocksRelay(deadHost, deadPortNum, "socks-user", "socks-pass", false, "registrar.example", sipPort, caPath)
	if deadRelayPort <= 0 {
		t.Fatalf("EnsureSocksRelay lazy relay missing against unreachable proxy: %d", deadRelayPort)
	}
	deadConn, err := net.DialTimeout("tcp", "127.0.0.1:"+strconv.Itoa(deadRelayPort), 5*time.Second)
	if err != nil {
		t.Fatalf("loopback leg not reachable while proxy down: %v", err)
	}
	go func() { _, _ = deadConn.Write([]byte(register)) }()
	_ = deadConn.SetReadDeadline(time.Now().Add(10 * time.Second))
	brd := bufio.NewReader(deadConn)
	if resp, rerr := readSipTcpFrame(brd); rerr == nil {
		t.Fatalf("engine got a response while proxy down (fail-closed violated): %s", string(resp))
	}
	_ = deadConn.Close()
	time.Sleep(200 * time.Millisecond)
	if n := reg.received(); n != 0 {
		t.Fatalf("registrar contacted while proxy down: %d frames", n)
	}
	StopAllRelays()

	// Proxy restored: fake SOCKS5 proxy in front of the TLS registrar.
	socks, socksAddr := startFakeSocksServer(t, sipAddr, "accept")
	proxyHost, proxyPortStr, err := net.SplitHostPort(socksAddr)
	if err != nil {
		t.Fatal(err)
	}
	proxyPort, err := strconv.Atoi(proxyPortStr)
	if err != nil {
		t.Fatal(err)
	}

	port := EnsureSocksRelay(proxyHost, proxyPort, "socks-user", "socks-pass", false, "registrar.example", sipPort, caPath)
	if port <= 0 {
		t.Fatalf("EnsureSocksRelay with live proxy returned %d, want >0", port)
	}

	conn, err := net.DialTimeout("tcp", "127.0.0.1:"+strconv.Itoa(port), 5*time.Second)
	if err != nil {
		t.Fatalf("loopback relay leg not reachable at 127.0.0.1:%d: %v", port, err)
	}
	defer func() { _ = conn.Close() }()

	go func() { _, _ = conn.Write([]byte(register)) }()
	_ = conn.SetReadDeadline(time.Now().Add(8 * time.Second))
	br := bufio.NewReader(conn)
	resp, err := readSipTcpFrame(br)
	if err != nil || !strings.Contains(string(resp), "200 OK") || !strings.Contains(string(resp), "CSeq: 1 REGISTER") {
		t.Fatalf("registration 200 OK never returned over restored proxy: err=%v resp=%s", err, string(resp))
	}
	time.Sleep(300 * time.Millisecond)
	if n := reg.register600(); n != 1 {
		t.Fatalf("registrar saw %d registrations over restored proxy, want exactly 1", n)
	}
	select {
	case target := <-socks.gotTarget:
		if !strings.HasPrefix(target, "registrar.example:") {
			t.Fatalf("SOCKS CONNECT target = %s, want registrar.example:<port>", target)
		}
	default:
		t.Fatal("SOCKS CONNECT never recorded for restored-proxy registration")
	}
	StopAllRelays()
}
