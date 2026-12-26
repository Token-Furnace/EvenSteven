package tsbridge

import (
	"context"
	"fmt"
	"io"
	"net"
	"strings"
	"testing"
	"time"
)

// #1282 adopted-answer round: a ringing call's session sits ORPHANED (engine
// loopback conn ended at the re-register window, leg kept listening) when the
// engine re-dials an answering loopback connection for the INVITE dialog. The
// relay adopts that answer onto the request's session (emitLog "SIP relay
// inbound answer adopted onto the request's connection"); the dialog's inbound
// frames must then follow the answering connection (RFC 3261 section 18.2.2),
// not stay hijacked onto the instance's current authed registration conn.
// Starving the answering connection leaves the INVITE server transaction
// without its dialog frames: the SDK ends the call Error [in] (Early,
// code<200, SalReasonIOError 503 I/O error -> call_failure) and the wire 503
// for that INVITE follows (belle-sip IST repair timer, phrase "Service
// unavailable"; not the relay's fail-closed 'Audio relay unavailable' family,
// not RFC 3261 14.2 glare 500/491).
func TestAdoptedAnswerRevivesOrphanedDialogDelivery(t *testing.T) {
	regLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	regConns := make(chan net.Conn, 16)
	go func() {
		for {
			c, err := regLn.Accept()
			if err != nil {
				return
			}
			regConns <- c
		}
	}()
	inst := &sipRelayInstance{
		transport:  "TCP",
		remoteHost: "127.0.0.1",
		remotePort: 5061,
		authToken:  orphanTestToken,
		dialTCP: func(ctx context.Context, _ string) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, "tcp", regLn.Addr().String())
		},
	}
	_ = inst.relayToken()
	ctx, cancel := context.WithCancel(context.Background())
	inst.ctx = ctx
	inst.cancel = cancel
	if err := inst.startTcp(ctx); err != nil {
		cancel()
		t.Fatal(err)
	}
	t.Cleanup(func() { cancel(); inst.close(); _ = regLn.Close() })

	dial := func() net.Conn {
		c, err := net.Dial("tcp", fmt.Sprintf("127.0.0.1:%d", inst.localPort))
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = c.Close() })
		return c
	}
	readFrame := func(c net.Conn, timeout time.Duration) ([]byte, error) {
		_ = c.SetReadDeadline(time.Now().Add(timeout))
		buf := make([]byte, 4096)
		n, err := c.Read(buf)
		if err != nil {
			return nil, err
		}
		return buf[:n], nil
	}

	engine := dial()
	regFrame := "REGISTER sip:127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-revreg1\r\n" +
		"From: <sip:u1@127.0.0.1>;tag=e0\r\nTo: <sip:u1@127.0.0.1>\r\n" +
		"Call-ID: rev-reg-1\r\nCSeq: 1 REGISTER\r\n" +
		"Contact: <sip:u1@127.0.0.1:5060;transport=tcp;xev=" + orphanTestToken + ">\r\n" +
		"Content-Length: 0\r\n\r\n"
	go func() { _, _ = engine.Write([]byte(regFrame)) }()
	var r1 net.Conn
	select {
	case r1 = <-regConns:
	case <-time.After(5 * time.Second):
		t.Fatal("no remote dial")
	}
	if _, err := readFrame(r1, 2*time.Second); err != nil {
		t.Fatalf("remote read reg: %v", err)
	}
	reg200 := "SIP/2.0 200 OK\r\nVia: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-revreg1\r\nFrom: <sip:u1@127.0.0.1>;tag=e0\r\nTo: <sip:u1@127.0.0.1>\r\nCall-ID: rev-reg-1\r\nCSeq: 1 REGISTER\r\nContent-Length: 0\r\n\r\n"
	go func() { _, _ = r1.Write([]byte(reg200)) }()
	if _, err := readFrame(engine, 2*time.Second); err != nil {
		t.Fatalf("engine read 200: %v", err)
	}

	invite := "INVITE sip:u1@127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TLS 10.9.9.9:5061;branch=z9hG4bK-revinv1\r\n" +
		"From: <sip:pbx@10.9.9.9>;tag=p1\r\nTo: <sip:u1@127.0.0.1>\r\n" +
		"Call-ID: rev-call-1\r\nCSeq: 1 INVITE\r\n" +
		"Contact: <sip:pbx@10.9.9.9:5061;transport=tls>\r\nContent-Length: 0\r\n\r\n"
	go func() { _, _ = r1.Write([]byte(invite)) }()
	if _, err := readFrame(engine, 2*time.Second); err != nil {
		t.Fatalf("engine read invite: %v", err)
	}

	// Outage: engine closes its loopback conn (SDK re-dial) -> the call session
	// orphans, leg keeps listening.
	_ = engine.Close()
	time.Sleep(300 * time.Millisecond)

	engine2 := dial()
	regFrame2 := strings.Replace(regFrame, "revreg1", "revreg2", 1)
	regFrame2 = strings.Replace(regFrame2, "rev-reg-1", "rev-reg-2", 1)
	go func() { _, _ = engine2.Write([]byte(regFrame2)) }()
	select {
	case <-regConns:
	case <-time.After(5 * time.Second):
		t.Fatal("no second dial")
	}

	// Engine answers the ringing INVITE on a NEW loopback connection: adopted
	// onto the orphaned request's session.
	ans := "SIP/2.0 180 Ringing\r\n" +
		"Via: SIP/2.0/TLS 10.9.9.9:5061;branch=z9hG4bK-revinv1\r\n" +
		"From: <sip:pbx@10.9.9.9>;tag=p1\r\nTo: <sip:u1@127.0.0.1>;tag=e1\r\n" +
		"Call-ID: rev-call-1\r\nCSeq: 1 INVITE\r\nContent-Length: 0\r\n\r\n"
	engAns := dial()
	go func() { _, _ = engAns.Write([]byte(ans)) }()
	if got, err := readFrame(r1, 3*time.Second); err != nil || !strings.Contains(string(got), "180 Ringing") {
		t.Fatalf("adopted answer never reached the request's remote leg: %v %q", err, got)
	}
	time.Sleep(300 * time.Millisecond)

	// Far-end dialog frame (the INVITE's 200 OK answer) arrives on the kept leg.
	ok := "SIP/2.0 200 OK\r\nVia: SIP/2.0/TLS 10.9.9.9:5061;branch=z9hG4bK-revinv1\r\nFrom: <sip:pbx@10.9.9.9>;tag=p1\r\nTo: <sip:u1@127.0.0.1>;tag=e1\r\nCall-ID: rev-call-1\r\nCSeq: 1 INVITE\r\nContact: <sip:pbx@10.9.9.9:5061;transport=tls>\r\nContent-Length: 0\r\n\r\n"
	go func() { _, _ = r1.Write([]byte(ok)) }()
	got, err := readFrame(engAns, 3*time.Second)
	if err != nil || !strings.Contains(string(got), "200 OK") {
		t.Fatalf("FAIL adopted-answer: dialog answer did not reach the adopted answering connection (hijacked to the registration conn): %v %q", err, got)
	}

	// The registration conn must not receive the dialog's frames post-adoption.
	engine2.SetReadDeadline(time.Now().Add(400 * time.Millisecond))
	buf := make([]byte, 4096)
	if n, rerr := engine2.Read(buf); rerr == nil && strings.Contains(string(buf[:n]), "200 OK") {
		t.Fatalf("FAIL adopted-answer: dialog answer hijacked to registration conn")
	}

	// The session and its kept remote leg survive under the open INVITE dialog.
	inst.mu.Lock()
	var sess *inboundFramedSession
	for _, s := range inst.inboundSessions {
		s.mu.Lock()
		if s.orphaned == false && s.activeClient != nil && s.activeClient != s.initialClient {
			sess = s
		}
		s.mu.Unlock()
	}
	inst.mu.Unlock()
	if sess == nil {
		t.Fatalf("FAIL adopted-answer: no revived session delivering on the answering conn")
	}
	sess.mu.Lock()
	closed := sess.closed
	remoteNil := sess.remoteConn == nil
	sess.mu.Unlock()
	if closed || remoteNil {
		t.Fatalf("FAIL adopted-answer: session closed under open INVITE dialog (closed=%v remoteNil=%v)", closed, remoteNil)
	}
	_ = io.Discard
}
