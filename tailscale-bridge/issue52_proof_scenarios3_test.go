package tsbridge

import (
	"bufio"
	"context"
	"errors"
	"net"
	"strings"
	"testing"
	"time"
)

// TestIssue52ProxyDisconnectWhileRegisteredFailClosedNoDirectNoDuplicateRegistration
// proves the path-loss leg while registered: after the proxy disconnects
// mid-session the engine leg fails closed (no re-dial to the registrar
// directly, no retransmission escaping), the registrar keeps exactly one
// registration for the account (no duplicate registration) and a fresh
// loopback connection while the proxy is down fails closed without touching
// the registrar.
func TestIssue52ProxyDisconnectWhileRegisteredFailClosedNoDirectNoDuplicateRegistration(t *testing.T) {
	cert, pool, _ := testCAAndLeafDNS(t, []string{"registrar.example"}, []net.IP{net.ParseIP("127.0.0.1")})
	sipAddr, reg, _, closeSip := startIssue52RegistrarServer(t, cert)
	defer closeSip()
	_, sipPortStr, _ := net.SplitHostPort(sipAddr)
	sipPort := atoiStrict(t, sipPortStr)

	k, socksAddr := startKillSocks(t, sipAddr)

	inst := &sipRelayInstance{
		transport:     "SOCKS5TLS",
		remoteHost:    "registrar.example",
		remotePort:    sipPort,
		localPort:     5060,
		tlsRootCAs:    pool,
		socksMode:     true,
		socksProxy:    socksAddr,
		socksUser:     "socks-user",
		socksPassword: "socks-pass",
		key:           "issue52-disconnect-while-registered",
	}

	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()
	clientSide, relaySide := net.Pipe()
	defer func() { _ = clientSide.Close() }()
	defer func() { _ = relaySide.Close() }()
	handleDone := make(chan struct{})
	go func() {
		defer close(handleDone)
		inst.handleSocksConnection(ctx, relaySide, "127.0.0.1:5060")
	}()

	register := "REGISTER sip:registrar.example SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK52d1;rport\r\n" +
		"From: <sip:alice@registrar.example>;tag=a1\r\n" +
		"To: <sip:alice@registrar.example>\r\n" +
		"Call-ID: reg52d\r\n" +
		"CSeq: 1 REGISTER\r\n" +
		"Contact: <sip:alice@127.0.0.1:5060;transport=tcp>\r\n" +
		"Expires: 600\r\n" +
		"Content-Length: 0\r\n\r\n"
	go func() { _, _ = clientSide.Write([]byte(register)) }()
	_ = clientSide.SetReadDeadline(time.Now().Add(8 * time.Second))
	br := bufio.NewReader(clientSide)
	resp, err := readSipTcpFrame(br)
	if err != nil || !strings.Contains(string(resp), "200 OK") || !strings.Contains(string(resp), "CSeq: 1 REGISTER") {
		t.Fatalf("registration 200 OK never returned over proxy: err=%v resp=%s", err, string(resp))
	}
	if n := reg.register600(); n != 1 {
		t.Fatalf("registrar saw %d registrations before disconnect, want exactly 1", n)
	}
	// Drain the registration's CONNECT record before the kill.
	select {
	case target := <-k.gotTarget:
		if !strings.HasPrefix(target, "registrar.example:") {
			t.Fatalf("SOCKS CONNECT target = %s, want registrar.example:<port>", target)
		}
	default:
		t.Fatal("SOCKS CONNECT never recorded for the registration leg")
	}

	// Mid-session path loss: kill the proxy (listener + every relayed leg).
	k.kill()

	// Fail-closed: the engine leg must die without any further registrar contact.
	closed := false
	deadline := time.Now().Add(8 * time.Second)
	for time.Now().Before(deadline) {
		_ = clientSide.SetReadDeadline(time.Now().Add(500 * time.Millisecond))
		br2 := bufio.NewReader(clientSide)
		if _, err := readSipTcpFrame(br2); err != nil {
			var nerr net.Error
			if errors.As(err, &nerr) && nerr.Timeout() {
				continue
			}
			closed = true
			break
		}
	}
	if !closed {
		t.Fatal("engine leg stayed open after proxy disconnect (fail-closed violated)")
	}
	select {
	case <-handleDone:
	case <-time.After(3 * time.Second):
		t.Fatal("handler did not exit after proxy disconnect")
	}
	time.Sleep(300 * time.Millisecond)
	if n := reg.register600(); n != 1 {
		t.Fatalf("registrar saw %d registrations after disconnect retry, want exactly 1 (no duplicate registration, no direct re-dial)", n)
	}

	// A fresh loopback connection while the proxy is down must fail closed:
	// bounded retries against the dead proxy, registrar untouched.
	client2, relay2 := net.Pipe()
	defer func() { _ = client2.Close() }()
	defer func() { _ = relay2.Close() }()
	handleDone2 := make(chan struct{})
	go func() {
		defer close(handleDone2)
		inst.handleSocksConnection(ctx, relay2, "127.0.0.1:5060")
	}()
	go func() { _, _ = client2.Write([]byte(register)) }()
	closed2 := false
	deadline2 := time.Now().Add(15 * time.Second)
	for time.Now().Before(deadline2) {
		_ = client2.SetReadDeadline(time.Now().Add(500 * time.Millisecond))
		br3 := bufio.NewReader(client2)
		if _, err := readSipTcpFrame(br3); err != nil {
			var nerr net.Error
			if errors.As(err, &nerr) && nerr.Timeout() {
				continue
			}
			closed2 = true
			break
		}
	}
	if !closed2 {
		t.Fatal("fresh connection while proxy down stayed open (fail-closed violated)")
	}
	select {
	case <-handleDone2:
	case <-time.After(5 * time.Second):
		t.Fatal("handler 2 did not exit after dead-proxy dial failure")
	}
	time.Sleep(300 * time.Millisecond)
	if n := reg.register600(); n != 1 {
		t.Fatalf("registrar saw %d registrations after dead-proxy retry, want exactly 1 (retransmission while proxy down is fail-closed, not re-dialled)", n)
	}
	if n := reg.received(); n != 1 {
		t.Fatalf("registrar received %d frames total, want exactly 1 (the original registration; no direct signaling)", n)
	}
	select {
	case extra := <-k.gotTarget:
		t.Fatalf("unexpected successful SOCKS CONNECT after kill: %s", extra)
	default:
	}
}