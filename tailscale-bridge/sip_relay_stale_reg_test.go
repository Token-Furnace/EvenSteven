package tsbridge

import (
	"bufio"
	"context"
	"crypto/x509"
	"net"
	"strings"
	"testing"
	"time"
)

// #1241 second cause stale-contact guard: a delayed REGISTER for a line that
// already registered on a newer connection must never travel on the old flow.
// RED on base (the old flow stays open and forwards it upstream); green with
// the guard plus the supersede-old-flows reset.

type staleFlow struct {
	sr     net.Conn
	frames chan string
	dead   chan struct{}
}

func watchStaleFlow(conn net.Conn) *staleFlow {
	f := &staleFlow{sr: conn, frames: make(chan string, 8), dead: make(chan struct{})}
	go func() {
		r := bufio.NewReader(conn)
		for {
			frame, err := readSipTcpFrame(r)
			if err != nil {
				close(f.dead)
				return
			}
			f.frames <- string(frame)
		}
	}()
	return f
}

func staleRegInst(t *testing.T, addr string, pool *x509.CertPool) *sipRelayInstance {
	t.Helper()
	return &sipRelayInstance{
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
}

func staleRegMsg(cseq, aor string) string {
	return "REGISTER sip:127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK" + cseq + "\r\n" +
		"From: <sip:" + aor + ">;tag=1\r\n" +
		"To: <sip:" + aor + ">\r\n" +
		"Call-ID: c" + cseq + "\r\n" +
		"CSeq: " + cseq + " REGISTER\r\n" +
		"Contact: <sip:" + aor + "@127.0.0.1:5060;transport=tcp>\r\n" +
		"Content-Length: 0\r\n\r\n"
}

func staleRegOk(cseq, aor string) string {
	return "SIP/2.0 200 OK\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK" + cseq + "\r\n" +
		"From: <sip:" + aor + ">;tag=1\r\n" +
		"To: <sip:" + aor + ">\r\n" +
		"Call-ID: c" + cseq + "\r\n" +
		"CSeq: " + cseq + " REGISTER\r\n" +
		"Content-Length: 0\r\n\r\n"
}

func TestStaleContactGuardDelayedOldRegister(t *testing.T) {
	cert, pool := testCAAndLeaf(t)
	addr, accept, closeFn := startTestTlsServer(t, cert)
	defer closeFn()

	inst := staleRegInst(t, addr, pool)
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	oldClient, oldRelay := net.Pipe()
	defer oldClient.Close()
	go inst.handleTlsConnection(ctx, oldRelay, "127.0.0.1:5060")

	r1conn, err := accept()
	if err != nil {
		t.Fatalf("accept r1: %v", err)
	}
	r1 := watchStaleFlow(r1conn)

	// 1. line registers on the old flow first.
	go func() { _, _ = oldClient.Write([]byte(staleRegMsg("1", "lineA@pbx.example"))) }()
	select {
	case got := <-r1.frames:
		if !strings.Contains(got, "REGISTER") {
			t.Fatalf("old flow did not carry REGISTER: %s", got)
		}
	case <-time.After(6 * time.Second):
		t.Fatal("timeout waiting old flow REGISTER")
	}
	_, _ = r1conn.Write([]byte(staleRegOk("1", "lineA@pbx.example")))

	// 2. network switch: engine re-registers on a new connection (new flow R2).
	newClient, newRelay := net.Pipe()
	defer newClient.Close()
	go inst.handleTlsConnection(ctx, newRelay, "127.0.0.1:5060")
	r2conn, err := accept()
	if err != nil {
		t.Fatalf("accept r2: %v", err)
	}
	r2 := watchStaleFlow(r2conn)
	go func() { _, _ = newClient.Write([]byte(staleRegMsg("2", "lineA@pbx.example"))) }()
	select {
	case got := <-r2.frames:
		if !strings.Contains(got, "REGISTER") {
			t.Fatalf("new flow did not carry REGISTER: %s", got)
		}
	case <-time.After(6 * time.Second):
		t.Fatal("timeout waiting new flow REGISTER")
	}
	_, _ = r2conn.Write([]byte(staleRegOk("2", "lineA@pbx.example")))

	// 3. supersede: the old flow must be reset so bytes still waiting there are
	// discarded instead of replacing the newer registration late. The reset
	// itself is pinned by TestSupersedeOldFlowResetOnConfirm; here the delayed
	// delivery is the RED core, so a missing reset only logs.
	select {
	case <-r1.dead:
	case <-time.After(5 * time.Second):
		t.Log("old flow remote leg still open (reset owed)")
	}

	// 4. delayed REGISTER arriving late on the old engine connection must never
	// reach the PBX on the old flow (nor leak onto the new flow).
	go func() { _, _ = oldClient.Write([]byte(staleRegMsg("3", "lineA@pbx.example"))) }()
	select {
	case got := <-r1.frames:
		t.Fatalf("delayed old-flow REGISTER forwarded upstream (RED on base): %s", strings.SplitN(got, "\r\n", 2)[0])
	case got := <-r2.frames:
		t.Fatalf("delayed old-flow REGISTER leaked onto new flow: %s", strings.SplitN(got, "\r\n", 2)[0])
	case <-time.After(3 * time.Second):
	}
}
