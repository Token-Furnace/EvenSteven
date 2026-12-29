package tsbridge

import (
	"bufio"
	"context"
	"fmt"
	"net"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

const orphanTestToken = "0123456789abcdef0123456789abcdef"

type orphanHarness struct {
	t         *testing.T
	inst      *sipRelayInstance
	relayAddr string
	regLn     net.Listener
	regConns  chan net.Conn
	accepted  *atomic.Int32
	dials     *atomic.Int32
	ctx       context.Context
	cancel    context.CancelFunc
}

func newOrphanHarness(t *testing.T) *orphanHarness {
	t.Helper()
	dials := &atomic.Int32{}
	accepted := &atomic.Int32{}
	regLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	regConns := make(chan net.Conn, 64)
	go func() {
		for {
			c, err := regLn.Accept()
			if err != nil {
				return
			}
			accepted.Add(1)
			regConns <- c
		}
	}()
	inst := &sipRelayInstance{
		transport:  "TCP",
		remoteHost: "127.0.0.1",
		remotePort: 5061,
		authToken:  orphanTestToken,
		dialTCP: func(ctx context.Context, _ string) (net.Conn, error) {
			dials.Add(1)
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
	t.Cleanup(func() {
		cancel()
		inst.close()
		_ = regLn.Close()
	})
	return &orphanHarness{
		t:         t,
		inst:      inst,
		relayAddr: fmt.Sprintf("127.0.0.1:%d", inst.localPort),
		regLn:     regLn,
		regConns:  regConns,
		accepted:  accepted,
		dials:     dials,
		ctx:       ctx,
		cancel:    cancel,
	}
}

func (h *orphanHarness) regConn(timeout time.Duration) net.Conn {
	h.t.Helper()
	select {
	case c := <-h.regConns:
		return c
	case <-time.After(timeout):
		h.t.Fatalf("no remote leg dialed within %v", timeout)
		return nil
	}
}

func (h *orphanHarness) engineConn() net.Conn {
	h.t.Helper()
	c, err := net.Dial("tcp", h.relayAddr)
	if err != nil {
		h.t.Fatal(err)
	}
	h.t.Cleanup(func() { _ = c.Close() })
	return c
}

func orphRegFrame(line, callID string, tokened bool) string {
	contact := "<sip:" + line + "@127.0.0.1:5060;transport=tcp>"
	if tokened {
		contact = "<sip:" + line + "@127.0.0.1:5060;transport=tcp;xev=" + orphanTestToken + ">"
	}
	return "REGISTER sip:127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-" + callID + "\r\n" +
		"From: <sip:" + line + "@127.0.0.1>;tag=e0\r\n" +
		"To: <sip:" + line + "@127.0.0.1>\r\n" +
		"Call-ID: " + callID + "\r\n" +
		"CSeq: 1 REGISTER\r\n" +
		"Contact: " + contact + "\r\n" +
		"Content-Length: 0\r\n\r\n"
}

func orphInvite(line, callID, branch string) string {
	return "INVITE sip:" + line + "@127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=" + branch + "\r\n" +
		"From: <sip:pbx@127.0.0.1>;tag=p1\r\n" +
		"To: <sip:" + line + "@127.0.0.1>\r\n" +
		"Call-ID: " + callID + "\r\n" +
		"CSeq: 1 INVITE\r\n" +
		"Contact: <sip:pbx@127.0.0.1:5060>\r\n" +
		"Content-Length: 0\r\n\r\n"
}

func orphCancel(line, callID, branch string) string {
	return "CANCEL sip:" + line + "@127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=" + branch + "\r\n" +
		"From: <sip:pbx@127.0.0.1>;tag=p1\r\n" +
		"To: <sip:" + line + "@127.0.0.1>\r\n" +
		"Call-ID: " + callID + "\r\n" +
		"CSeq: 1 CANCEL\r\n" +
		"Content-Length: 0\r\n\r\n"
}

func orphResp200(branch, callID, cseqMethod string) string {
	return "SIP/2.0 200 OK\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=" + branch + "\r\n" +
		"From: <sip:pbx@127.0.0.1>;tag=p1\r\n" +
		"To: <sip:u1@127.0.0.1>\r\n" +
		"Call-ID: " + callID + "\r\n" +
		"CSeq: 1 " + cseqMethod + "\r\n" +
		"Content-Length: 0\r\n\r\n"
}

var orphReaders sync.Map

func orphRead(c net.Conn, wait time.Duration) ([]byte, error) {
	v, _ := orphReaders.LoadOrStore(c, bufio.NewReader(c))
	r := v.(*bufio.Reader)
	_ = c.SetReadDeadline(time.Now().Add(wait))
	defer func() { _ = c.SetReadDeadline(time.Time{}) }()
	return readSipTcpFrame(r)
}

func orphConnOpen(c net.Conn, wait time.Duration) bool {
	_ = c.SetReadDeadline(time.Now().Add(wait))
	one := make([]byte, 1)
	_, err := c.Read(one)
	_ = c.SetReadDeadline(time.Time{})
	if err == nil {
		return true
	}
	if ne, ok := err.(net.Error); ok && ne.Timeout() {
		return true
	}
	return false
}

// A: orphan keeps the remote leg on client EOF; inbound pump still reads.
func TestOrphanKeepsRemoteOnClientEOF(t *testing.T) {
	h := newOrphanHarness(t)
	engine := h.engineConn()
	go func() { _, _ = engine.Write([]byte(orphRegFrame("u1", "reg-orph-a", true))) }()
	reg := h.regConn(5 * time.Second)
	if _, err := orphRead(reg, 5*time.Second); err != nil {
		t.Fatalf("registrar never received REGISTER: %v", err)
	}
	_ = engine.Close()
	time.Sleep(700 * time.Millisecond)
	if !orphConnOpen(reg, 500*time.Millisecond) {
		t.Fatalf("FAIL A OrphanKeepsRemoteOnClientEOF: remote leg closed on client EOF")
	}
	_, _ = reg.Write([]byte(orphInvite("u1", "held-a", "z9hG4bK-inv-a")))
	time.Sleep(300 * time.Millisecond)
	if !orphConnOpen(reg, 500*time.Millisecond) {
		t.Fatalf("FAIL A OrphanKeepsRemoteOnClientEOF: orphan closed while reading")
	}
}

// B: orphan-held INVITE delivered to new conn; engine's 180/200 on new conn
// go out on the OLD remote (adoption), fresh remote gets none.
func TestOrphanInviteDeliveredToNewConnAnsweredOnOldLeg(t *testing.T) {
	h := newOrphanHarness(t)
	engine := h.engineConn()
	go func() { _, _ = engine.Write([]byte(orphRegFrame("u1", "reg-orph-b", true))) }()
	oldReg := h.regConn(5 * time.Second)
	if _, err := orphRead(oldReg, 5*time.Second); err != nil {
		t.Fatalf("registrar never received REGISTER: %v", err)
	}
	_ = engine.Close()
	time.Sleep(700 * time.Millisecond)
	_, _ = oldReg.Write([]byte(orphInvite("u1", "held-b", "z9hG4bK-inv-b")))
	time.Sleep(300 * time.Millisecond)

	engine2 := h.engineConn()
	go func() { _, _ = engine2.Write([]byte(orphRegFrame("u1", "reg-orph-b2", true))) }()
	freshReg := h.regConn(5 * time.Second)
	if _, err := orphRead(freshReg, 5*time.Second); err != nil {
		t.Fatalf("fresh leg missing REGISTER: %v", err)
	}
	if got := h.dials.Load(); got != 2 {
		t.Fatalf("FAIL B: dials=%d, want 2 (fresh registration dial)", got)
	}
	f, err := orphRead(engine2, 5*time.Second)
	if err != nil || f == nil || !strings.Contains(string(f), "INVITE") || !strings.Contains(string(f), "held-b") {
		t.Fatalf("FAIL B OrphanInviteDeliveredToNewConnAnsweredOnOldLeg: held INVITE not delivered to new conn (err=%v)", err)
	}
	// engine answers 180 then 200 on the new conn
	provisional := "SIP/2.0 180 Ringing\r\nVia: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-inv-b\r\nFrom: <sip:pbx@127.0.0.1>;tag=p1\r\nTo: <sip:u1@127.0.0.1>\r\nCall-ID: held-b\r\nCSeq: 1 INVITE\r\nContent-Length: 0\r\n\r\n"
	ok200 := orphResp200("z9hG4bK-inv-b", "held-b", "INVITE")
	go func() { _, _ = engine2.Write([]byte(provisional)) }()
	time.Sleep(200 * time.Millisecond)
	go func() { _, _ = engine2.Write([]byte(ok200)) }()
	fOld, errOld := orphRead(oldReg, 5*time.Second)
	if errOld != nil || fOld == nil || !strings.Contains(string(fOld), "180") {
		t.Fatalf("FAIL B: 180 did not reach OLD remote (err=%v)", errOld)
	}
	fOld2, errOld2 := orphRead(oldReg, 5*time.Second)
	if errOld2 != nil || fOld2 == nil || !strings.Contains(string(fOld2), "200") {
		t.Fatalf("FAIL B: 200 did not reach OLD remote (err=%v)", errOld2)
	}
	time.Sleep(300 * time.Millisecond)
	if fFr, errFr := orphRead(freshReg, 400*time.Millisecond); errFr == nil && fFr != nil {
		t.Fatalf("FAIL B: fresh remote received engine response: %s", fFr)
	}
}

// C: INVITE then CANCEL held while orphaned; delivered in order, exactly once
// each, no branch de-duplication (method part of dedupe key).
func TestCancelWhileOrphanedOrder(t *testing.T) {
	h := newOrphanHarness(t)
	engine := h.engineConn()
	go func() { _, _ = engine.Write([]byte(orphRegFrame("u1", "reg-orph-c", true))) }()
	reg := h.regConn(5 * time.Second)
	if _, err := orphRead(reg, 5*time.Second); err != nil {
		t.Fatalf("registrar never received REGISTER: %v", err)
	}
	_ = engine.Close()
	time.Sleep(700 * time.Millisecond)
	_, _ = reg.Write([]byte(orphInvite("u1", "held-c", "z9hG4bK-inv-c")))
	_, _ = reg.Write([]byte(orphCancel("u1", "held-c", "z9hG4bK-inv-c")))
	time.Sleep(300 * time.Millisecond)

	engine2 := h.engineConn()
	go func() { _, _ = engine2.Write([]byte(orphRegFrame("u1", "reg-orph-c2", true))) }()
	_ = h.regConn(5 * time.Second)
	f1, err1 := orphRead(engine2, 5*time.Second)
	if err1 != nil || f1 == nil || !strings.Contains(string(f1), "INVITE") {
		t.Fatalf("FAIL C CancelWhileOrphanedOrder: first delivered frame not INVITE (err=%v)", err1)
	}
	f2, err2 := orphRead(engine2, 5*time.Second)
	if err2 != nil || f2 == nil || !strings.Contains(string(f2), "CANCEL") {
		t.Fatalf("FAIL C CancelWhileOrphanedOrder: CANCEL not delivered second in order (err=%v)", err2)
	}
	if strings.Contains(string(f1), "CANCEL") || strings.Contains(string(f2), "INVITE") {
		t.Fatalf("FAIL C: held frames out of order")
	}
	f3, err3 := orphRead(engine2, 700*time.Millisecond)
	if err3 == nil && f3 != nil {
		t.Fatalf("FAIL C: extra frame delivered: %s", f3)
	}
}

func TestCrossLegRingOnce(t *testing.T) {
	h := newOrphanHarness(t)
	engine := h.engineConn()
	go func() { _, _ = engine.Write([]byte(orphRegFrame("u1", "reg-ring", true))) }()
	oldReg := h.regConn(5 * time.Second)
	if _, err := orphRead(oldReg, 5*time.Second); err != nil {
		t.Fatalf("registrar never received REGISTER: %v", err)
	}
	_ = engine.Close()
	time.Sleep(700 * time.Millisecond)
	_, _ = oldReg.Write([]byte(orphInvite("u1", "ring-call", "z9hG4bK-ring")))
	time.Sleep(300 * time.Millisecond)

	engine2 := h.engineConn()
	go func() { _, _ = engine2.Write([]byte(orphRegFrame("u1", "reg-ring2", true))) }()
	freshReg := h.regConn(5 * time.Second)
	if _, err := orphRead(freshReg, 5*time.Second); err != nil {
		t.Fatalf("fresh leg missing REGISTER: %v", err)
	}
	f1, err1 := orphRead(engine2, 5*time.Second)
	if err1 != nil || f1 == nil || !strings.Contains(string(f1), "INVITE") || !strings.Contains(string(f1), "ring-call") {
		t.Fatalf("FAIL CrossLegRingOnce: held INVITE not delivered once (err=%v)", err1)
	}
	// same INVITE retransmitted on the FRESH leg: ring-once must suppress it
	_, _ = freshReg.Write([]byte(orphInvite("u1", "ring-call", "z9hG4bK-ring")))
	time.Sleep(400 * time.Millisecond)
	// CANCEL with the same branch is a different request (method in key): still delivered, in order
	_, _ = freshReg.Write([]byte(orphCancel("u1", "ring-call", "z9hG4bK-ring")))
	f2, err2 := orphRead(engine2, 5*time.Second)
	if err2 != nil || f2 == nil || !strings.Contains(string(f2), "CANCEL") {
		t.Fatalf("FAIL CrossLegRingOnce: CANCEL same branch lost (err=%v)", err2)
	}
	f3, err3 := orphRead(engine2, 700*time.Millisecond)
	if err3 == nil && f3 != nil && strings.Contains(string(f3), "INVITE") {
		t.Fatalf("FAIL CrossLegRingOnce: duplicate INVITE delivered")
	}
}

// D: orphan TTL expires -> remote closed, adoption unregistered, session gone,
// goroutine stable.
func TestOrphanExpiryClosesLeg(t *testing.T) {
	old := orphanHoldTTL
	orphanHoldTTL = 400 * time.Millisecond
	defer func() { orphanHoldTTL = old }()
	h := newOrphanHarness(t)
	base := runtime.NumGoroutine()
	engine := h.engineConn()
	go func() { _, _ = engine.Write([]byte(orphRegFrame("u1", "reg-orph-d", true))) }()
	reg := h.regConn(5 * time.Second)
	if _, err := orphRead(reg, 5*time.Second); err != nil {
		t.Fatalf("registrar never received REGISTER: %v", err)
	}
	_ = engine.Close()
	// close-before-hold (#1385 family): the held INVITE must arrive after the
	// orphan mark so its engine write cannot race the mark on the dying conn.
	marked := false
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		h.inst.mu.Lock()
		var cur *inboundFramedSession
		if len(h.inst.orphanSessions) > 0 {
			cur = h.inst.orphanSessions[0]
		}
		h.inst.mu.Unlock()
		if cur != nil && cur.orphanedFlag() {
			marked = true
			break
		}
		time.Sleep(5 * time.Millisecond)
	}
	if !marked {
		t.Fatalf("FAIL D: orphan mark never landed before held INVITE")
	}
	_, _ = reg.Write([]byte(orphInvite("u1", "held-d", "z9hG4bK-inv-d")))
	time.Sleep(150 * time.Millisecond)
	if !orphConnOpen(reg, 150*time.Millisecond) {
		t.Fatalf("FAIL D: orphan closed before TTL expiry")
	}
	time.Sleep(1200 * time.Millisecond)
	if orphConnOpen(reg, 300*time.Millisecond) {
		t.Fatalf("FAIL D OrphanExpiryClosesLeg: orphan remote still open after expiry")
	}
	time.Sleep(300 * time.Millisecond)
	h.inst.adoptMu.Lock()
	_, still := h.inst.adoptByBranch["z9hG4bK-inv-d"]
	h.inst.adoptMu.Unlock()
	if still {
		t.Fatalf("FAIL D: adoption registration survived orphan expiry")
	}
	h.inst.mu.Lock()
	orphans := len(h.inst.orphanSessions)
	ins := len(h.inst.inboundSessions)
	h.inst.mu.Unlock()
	if orphans != 0 || ins != 0 {
		t.Fatalf("FAIL D: orphan cleanup incomplete orphans=%d inbound=%d", orphans, ins)
	}
	after := runtime.NumGoroutine()
	if after-base > 8 {
		t.Fatalf("FAIL D: goroutine growth %d -> %d", base, after)
	}
}

// E: the old conn's REGISTER 200 on the orphan leg is dropped; the new conn's
// own REGISTER answer on the fresh leg delivers normally.
func TestNoStaleRegisterAnswer(t *testing.T) {
	h := newOrphanHarness(t)
	engine := h.engineConn()
	go func() { _, _ = engine.Write([]byte(orphRegFrame("u1", "reg-orph-e", true))) }()
	oldReg := h.regConn(5 * time.Second)
	if _, err := orphRead(oldReg, 5*time.Second); err != nil {
		t.Fatalf("registrar never received REGISTER: %v", err)
	}
	_ = engine.Close()
	time.Sleep(700 * time.Millisecond)
	stale := orphResp200("z9hG4bK-reg-orph-e", "reg-orph-e", "REGISTER")
	_, _ = oldReg.Write([]byte(stale))
	time.Sleep(300 * time.Millisecond)

	engine2 := h.engineConn()
	go func() { _, _ = engine2.Write([]byte(orphRegFrame("u1", "reg-orph-e2", true))) }()
	freshReg := h.regConn(5 * time.Second)
	if _, err := orphRead(freshReg, 5*time.Second); err != nil {
		t.Fatalf("fresh leg missing REGISTER: %v", err)
	}
	_, _ = freshReg.Write([]byte(orphResp200("z9hG4bK-reg-orph-e2", "reg-orph-e2", "REGISTER")))
	f, err := orphRead(engine2, 5*time.Second)
	if err != nil || f == nil || !strings.Contains(string(f), "200") {
		t.Fatalf("FAIL E NoStaleRegisterAnswer: fresh-leg REGISTER answer not delivered normally (err=%v)", err)
	}
	f2, err2 := orphRead(engine2, 700*time.Millisecond)
	if err2 == nil && f2 != nil && strings.Contains(string(f2), "200") {
		t.Fatalf("FAIL E: stale old-conn REGISTER answer leaked to new conn")
	}
}

// F: fresh-leg REGISTER forwarded/answered without waiting on the orphan.
func TestRegistrationNotDelayed(t *testing.T) {
	h := newOrphanHarness(t)
	engine := h.engineConn()
	go func() { _, _ = engine.Write([]byte(orphRegFrame("u1", "reg-orph-f", true))) }()
	reg := h.regConn(5 * time.Second)
	if _, err := orphRead(reg, 5*time.Second); err != nil {
		t.Fatalf("registrar never received REGISTER: %v", err)
	}
	_ = engine.Close()
	time.Sleep(700 * time.Millisecond)
	start := time.Now()
	engine2 := h.engineConn()
	go func() { _, _ = engine2.Write([]byte(orphRegFrame("u1", "reg-orph-f2", true))) }()
	freshReg := h.regConn(5 * time.Second)
	if _, err := orphRead(freshReg, 5*time.Second); err != nil {
		t.Fatalf("fresh leg missing REGISTER: %v", err)
	}
	_, _ = freshReg.Write([]byte(orphResp200("z9hG4bK-reg-orph-f2", "reg-orph-f2", "REGISTER")))
	if _, err := orphRead(engine2, 5*time.Second); err != nil {
		t.Fatalf("FAIL F RegistrationNotDelayed: fresh REGISTER answer missing")
	}
	if elapsed := time.Since(start); elapsed > 1200*time.Millisecond {
		t.Fatalf("FAIL F: registration waited on orphan (%v)", elapsed)
	}
}

// G: token gate unchanged; held frames never delivered to unauthenticated conn;
// no xev leak to either remote.
func TestTokenGateOnFreshConnUnchanged(t *testing.T) {
	h := newOrphanHarness(t)
	engine := h.engineConn()
	go func() { _, _ = engine.Write([]byte(orphRegFrame("u1", "reg-orph-g", true))) }()
	reg := h.regConn(5 * time.Second)
	if _, err := orphRead(reg, 5*time.Second); err != nil {
		t.Fatalf("registrar never received REGISTER: %v", err)
	}
	_ = engine.Close()
	time.Sleep(700 * time.Millisecond)
	_, _ = reg.Write([]byte(orphInvite("u1", "held-g", "z9hG4bK-inv-g")))
	time.Sleep(300 * time.Millisecond)

	engineBad := h.engineConn()
	go func() { _, _ = engineBad.Write([]byte(orphRegFrame("u1", "reg-orph-gbad", false))) }()
	time.Sleep(500 * time.Millisecond)
	_ = engineBad.SetReadDeadline(time.Now().Add(2 * time.Second))
	buf := make([]byte, 16)
	if _, err := engineBad.Read(buf); err == nil {
		t.Fatalf("FAIL G: tokenless conn not refused")
	}
	_ = engineBad.SetReadDeadline(time.Time{})
	// discard the tokenless conn's (closed) remote leg from the accept queue
	_ = h.regConn(2 * time.Second)
	// Token gate unchanged: the refusal today dials the remote leg first and
	// closes both legs; held frames never reach the unauthenticated conn.
	engine2 := h.engineConn()
	go func() { _, _ = engine2.Write([]byte(orphRegFrame("u1", "reg-orph-g2", true))) }()
	freshReg := h.regConn(5 * time.Second)
	fFr, ferr := orphRead(freshReg, 5*time.Second)
	if ferr != nil {
		t.Fatalf("fresh leg missing REGISTER: %v", ferr)
	}
	if fFr != nil && strings.Contains(string(fFr), orphanTestToken) {
		t.Fatalf("FAIL G: token leaked toward fresh remote")
	}
	leakDeadline := time.Now().Add(400 * time.Millisecond)
	for time.Now().Before(leakDeadline) {
		lf, lerr := orphRead(freshReg, 100*time.Millisecond)
		if lerr != nil {
			break
		}
		if lf != nil && strings.Contains(string(lf), orphanTestToken) {
			t.Fatalf("FAIL G: token leaked toward fresh remote")
		}
	}
	f, err := orphRead(engine2, 5*time.Second)
	if err != nil || f == nil || !strings.Contains(string(f), "INVITE") {
		t.Fatalf("FAIL G TokenGateOnFreshConnUnchanged: held INVITE lost on tokened reconnect (err=%v)", err)
	}
	_ = reg.SetReadDeadline(time.Now().Add(400 * time.Millisecond))
	leak := make([]byte, 4096)
	n, rerr := reg.Read(leak)
	_ = reg.SetReadDeadline(time.Time{})
	if rerr == nil && n > 0 && strings.Contains(string(leak[:n]), orphanTestToken) {
		t.Fatalf("FAIL G: token leaked toward remote")
	}
}

// H: held-queue overflow closes the orphan fail-closed.
func TestOverflowClosesOrphan(t *testing.T) {
	sc := &captureStatusCallback{}
	mu.Lock()
	oldCb := callback
	callback = sc
	mu.Unlock()
	t.Cleanup(func() {
		mu.Lock()
		callback = oldCb
		mu.Unlock()
	})
	h := newOrphanHarness(t)
	engine := h.engineConn()
	go func() { _, _ = engine.Write([]byte(orphRegFrame("u1", "reg-orph-h", true))) }()
	reg := h.regConn(5 * time.Second)
	if _, err := orphRead(reg, 5*time.Second); err != nil {
		t.Fatalf("registrar never received REGISTER: %v", err)
	}
	_ = engine.Close()
	time.Sleep(700 * time.Millisecond)
	if !orphConnOpen(reg, 400*time.Millisecond) {
		t.Fatalf("FAIL H: precondition orphan open before flood")
	}
	for i := 0; i < 200; i++ {
		msg := fmt.Sprintf("MESSAGE sip:u1@127.0.0.1 SIP/2.0\r\nCall-ID: flood-%d\r\nContent-Length: 0\r\n\r\n", i)
		if _, err := reg.Write([]byte(msg)); err != nil {
			// The fail-closed overflow close races the flood: once the orphan
			// closed the remote leg mid-flood the peer resets in-flight writes.
			// Only acceptable once the hold bound is already reached; earlier
			// is a real transport failure or a premature close.
			if i < orphanHoldMaxFrames {
				t.Fatalf("registrar write failed before overflow bound: %v", err)
			}
			break
		}
	}
	closed := false
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		if !orphConnOpen(reg, 200*time.Millisecond) {
			closed = true
			break
		}
		time.Sleep(50 * time.Millisecond)
	}
	if !closed {
		t.Fatalf("FAIL H OverflowClosesOrphan: overflow did not close orphan fail-closed")
	}
	time.Sleep(300 * time.Millisecond)
	h.inst.mu.Lock()
	orphans := len(h.inst.orphanSessions)
	ins := len(h.inst.inboundSessions)
	h.inst.mu.Unlock()
	if orphans != 0 || ins != 0 {
		t.Fatalf("FAIL H: orphan cleanup incomplete orphans=%d inbound=%d", orphans, ins)
	}
	// Cause proof: the close must be the held-queue overflow, not an unrelated
	// transport error or premature close; the held queue reaches the frame bound
	// exactly (held-frames-lost count) before the overflow close fires.
	logs := sc.allLogs()
	if !strings.Contains(logs, "reason=overflow") {
		t.Fatalf("FAIL H: orphan closed without overflow cause, logs:\n%s", logs)
	}
	wantHeld := "held-frames-lost count=" + fmt.Sprintf("%d", orphanHoldMaxFrames)
	if !strings.Contains(logs, wantHeld) {
		t.Fatalf("FAIL H: overflow close without held queue at frame bound, logs:\n%s", logs)
	}
}

// I: Stop/instance replacement closes orphaned remotes promptly.
func TestStopClosesOrphans(t *testing.T) {
	h := newOrphanHarness(t)
	engine := h.engineConn()
	go func() { _, _ = engine.Write([]byte(orphRegFrame("u1", "reg-orph-i", true))) }()
	reg := h.regConn(5 * time.Second)
	if _, err := orphRead(reg, 5*time.Second); err != nil {
		t.Fatalf("registrar never received REGISTER: %v", err)
	}
	_ = engine.Close()
	time.Sleep(700 * time.Millisecond)
	if !orphConnOpen(reg, 400*time.Millisecond) {
		t.Fatalf("FAIL I: precondition orphan open before stop")
	}
	mu.Lock()
	relays["orphan-stop-test:5061:TCP"] = h.inst
	mu.Unlock()
	StopAllRelays()
	closed := false
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if !orphConnOpen(reg, 200*time.Millisecond) {
			closed = true
			break
		}
		time.Sleep(50 * time.Millisecond)
	}
	if !closed {
		t.Fatalf("FAIL I StopClosesOrphans: orphan remote survived StopAllRelays")
	}
}
