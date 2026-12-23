package tsbridge

import (
	"bufio"
	"context"
	"crypto/tls"
	"net"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// startIssue52RegistrarServer runs a TLS SIP registrar that records every
// frame per Call-ID and answers 200 OK, counting connections.
func startIssue52RegistrarServer(t *testing.T, cert tls.Certificate) (addr string, reg *issue52Registrar, accept func() (net.Conn, error), closeFn func()) {
	t.Helper()
	ln, err := tls.Listen("tcp", "127.0.0.1:0", &tls.Config{Certificates: []tls.Certificate{cert}})
	if err != nil {
		t.Fatal(err)
	}
	reg = newIssue52Registrar()
	var acceptCount atomic.Int32
	go func() {
		for {
			conn, err := ln.Accept()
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
					reg.record(s)
					resp := echo200OK(s)
					if resp == "" {
						return
					}
					_, _ = c.Write([]byte(resp))
				}
			}(conn)
		}
	}()
	closeFn = func() { _ = ln.Close() }
	return ln.Addr().String(), reg, func() (net.Conn, error) { return ln.Accept() }, closeFn
}

// TestIssue52VerifiedTlsRegistrationDialogInDialogAndDeregistrationOverSocksProxy
// is the #52 regression proof: one controlled authenticated SOCKS5 proxy in
// front of a TLS registrar with a synthetic account carries registration,
// dialog setup, an in-dialog re-INVITE, BYE and deregistration over verified
// TLS; the registrar sees exactly-once frames (no duplicate registration,
// no duplicate call) and every leg arrives via the proxy (no direct
// signaling, no duplicate SOCKS CONNECT).
func TestIssue52VerifiedTlsRegistrationDialogInDialogAndDeregistrationOverSocksProxy(t *testing.T) {
	cert, pool, _ := testCAAndLeafDNS(t, []string{"registrar.example"}, []net.IP{net.ParseIP("127.0.0.1")})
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
		key:           "issue52-combined-proof",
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
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK52r1;rport\r\n" +
		"From: <sip:alice@registrar.example>;tag=a1\r\n" +
		"To: <sip:alice@registrar.example>\r\n" +
		"Call-ID: reg52\r\n" +
		"CSeq: 1 REGISTER\r\n" +
		"Contact: <sip:alice@127.0.0.1:5060;transport=tcp>\r\n" +
		"Expires: 600\r\n" +
		"Content-Length: 0\r\n\r\n"
	invite := "INVITE sip:bob@registrar.example SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK52d1;rport\r\n" +
		"From: <sip:alice@registrar.example>;tag=a1\r\n" +
		"To: <sip:bob@registrar.example>\r\n" +
		"Call-ID: call52\r\n" +
		"CSeq: 1 INVITE\r\n" +
		"Contact: <sip:alice@127.0.0.1:5060;transport=tcp>\r\n" +
		"Content-Length: 0\r\n\r\n"
	reinvite := strings.Replace(invite, "CSeq: 1 INVITE", "CSeq: 2 INVITE", 1)
	bye := "BYE sip:bob@registrar.example SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK52b1;rport\r\n" +
		"From: <sip:alice@registrar.example>;tag=a1\r\n" +
		"To: <sip:bob@registrar.example>;tag=b1\r\n" +
		"Call-ID: call52\r\n" +
		"CSeq: 3 BYE\r\n" +
		"Content-Length: 0\r\n\r\n"
	deregister := "REGISTER sip:registrar.example SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK52r2;rport\r\n" +
		"From: <sip:alice@registrar.example>;tag=a1\r\n" +
		"To: <sip:alice@registrar.example>\r\n" +
		"Call-ID: reg52\r\n" +
		"CSeq: 2 REGISTER\r\n" +
		"Contact: <sip:alice@127.0.0.1:5060;transport=tcp>;expires=0\r\n" +
		"Expires: 0\r\n" +
		"Content-Length: 0\r\n\r\n"

	send := func(frame string) {
		t.Helper()
		go func() { _, _ = clientSide.Write([]byte(frame)) }()
	}
	expectResp := func(wantCSeq string) {
		t.Helper()
		_ = clientSide.SetReadDeadline(time.Now().Add(8 * time.Second))
		br := bufio.NewReader(clientSide)
		resp, err := readSipTcpFrame(br)
		if err != nil || !strings.Contains(string(resp), "200 OK") || !strings.Contains(string(resp), wantCSeq) {
			t.Fatalf("engine did not receive 200 OK %s over loopback: err=%v resp=%s", wantCSeq, err, string(resp))
		}
	}

	send(register)
	expectResp("CSeq: 1 REGISTER")
	send(invite)
	expectResp("CSeq: 1 INVITE")
	send(reinvite)
	expectResp("CSeq: 2 INVITE")
	send(bye)
	expectResp("CSeq: 3 BYE")
	send(deregister)
	expectResp("CSeq: 2 REGISTER")

	_ = clientSide.Close()
	select {
	case <-handleDone:
	case <-time.After(5 * time.Second):
		t.Fatal("handler did not exit after client close")
	}

	// Exactly-once assertions at the registrar.
	if n := reg.register600(); n != 1 {
		t.Fatalf("registrar saw %d registrations (Expires: 600), want exactly 1 (no duplicate registration)", n)
	}
	if n := reg.registerZero(); n != 1 {
		t.Fatalf("registrar saw %d deregistrations (expires=0), want exactly 1 (no duplicate deregistration)", n)
	}
	if n := reg.count("invite", "call52"); n != 1 {
		t.Fatalf("registrar saw %d INVITEs for call52, want exactly 1 (no duplicate call)", n)
	}
	if n := reg.count("reinvite", "call52"); n != 1 {
		t.Fatalf("registrar saw %d re-INVITEs for call52, want exactly 1", n)
	}
	if n := reg.count("bye", "call52"); n != 1 {
		t.Fatalf("registrar saw %d BYEs for call52, want exactly 1", n)
	}
	// Every leg via the proxy: one CONNECT per client connection, target pinned.
	select {
	case target := <-socks.gotTarget:
		if target != "registrar.example:"+sipPortStr {
			t.Fatalf("SOCKS CONNECT target = %s, want registrar.example:%s", target, sipPortStr)
		}
	default:
		t.Fatal("SOCKS CONNECT never recorded (proxy did not carry the session)")
	}
	select {
	case extra := <-socks.gotTarget:
		t.Fatalf("duplicate SOCKS CONNECT recorded: %s", extra)
	default:
	}
}
