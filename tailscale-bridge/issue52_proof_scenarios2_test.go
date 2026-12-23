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

// TestIssue52RegistrarHostnameMismatchFailClosedNoRegistrarContact proves the
// invalid-certificate leg at bridge level: the registrar presents a valid
// certificate for other.example while the relay verifies registrar.example
// (the intended destination), so the TLS handshake fails fail-closed: the
// engine leg is closed, no SIP frame ever reaches the registrar (no direct
// signaling either) and no 200 OK returns.
func TestIssue52RegistrarHostnameMismatchFailClosedNoRegistrarContact(t *testing.T) {
	cert, pool, _ := testCAAndLeafDNS(t, []string{"other.example"}, nil)
	sipAddr, reg, _, closeSip := startIssue52RegistrarServer(t, cert)
	defer closeSip()
	_, sipPortStr, _ := net.SplitHostPort(sipAddr)
	sipPort := atoiStrict(t, sipPortStr)

	socks, socksAddr := startFakeSocksServer(t, sipAddr, "accept")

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
		key:           "issue52-hostname-mismatch",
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

	register := "REGISTER sip:registrar.example SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK52hm;rport\r\n" +
		"From: <sip:alice@registrar.example>;tag=a1\r\n" +
		"To: <sip:alice@registrar.example>\r\n" +
		"Call-ID: hm52\r\n" +
		"CSeq: 1 REGISTER\r\n" +
		"Contact: <sip:alice@127.0.0.1:5060;transport=tcp>\r\n" +
		"Expires: 600\r\n" +
		"Content-Length: 0\r\n\r\n"
	go func() { _, _ = clientSide.Write([]byte(register)) }()

	// Fail-closed: the engine leg must close without a 200 OK.
	closed := false
	deadline := time.Now().Add(8 * time.Second)
	for time.Now().Before(deadline) {
		_ = clientSide.SetReadDeadline(time.Now().Add(500 * time.Millisecond))
		br := bufio.NewReader(clientSide)
		_, err := readSipTcpFrame(br)
		if err != nil {
			// A read deadline timeout means still open, not closed
			// (ccpump #875 defect 4); only EOF/ErrClosed proves closure.
			var nerr net.Error
			if errors.As(err, &nerr) && nerr.Timeout() {
				continue
			}
			closed = true
			break
		}
	}
	if !closed {
		t.Fatal("engine leg stayed open after hostname-mismatch TLS failure (fail-closed violated)")
	}
	select {
	case <-handleDone:
	case <-time.After(3 * time.Second):
		t.Fatal("handler did not exit after TLS failure")
	}
	// Give the registrar goroutine a moment, then assert no SIP contact.
	time.Sleep(300 * time.Millisecond)
	if n := reg.received(); n != 0 {
		t.Fatalf("registrar received %d SIP frames despite hostname mismatch (no fail-closed)", n)
	}
	select {
	case target := <-socks.gotTarget:
		if !strings.HasPrefix(target, "registrar.example:") {
			t.Fatalf("SOCKS CONNECT target = %s, want registrar.example:<port>", target)
		}
	default:
		t.Fatal("SOCKS CONNECT never recorded")
	}
}


