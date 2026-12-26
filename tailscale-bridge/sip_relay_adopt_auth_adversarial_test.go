package tsbridge

// Adversarial tests for the inbound-adoption token relaxation
// (serveAdoptedOutbound / detachClient, EvenSteven #755 family).
//
// Threat model for every test below, unless stated otherwise: a local
// process dials the relay's loopback listener and passes the
// peerIsLoopback + relayPeerUIDRefused gates exactly as the harness's
// own engine connections do (i.e. it is same-process, same-UID, or
// "unverifiable" in the #491 peer-inode sense, where the design
// accepts on the token gate only). It does NOT know the ;xev= relay
// token unless a test says so. Knowledge of a Via branch or a
// Call-ID is varied per test, because the fix makes those values the
// adoption capability.
//
// Tests named *Exposure* / asserting that an attack frame IS
// forwarded are deliberate pins of current (post-fix) behaviour: they
// pass today to document the capability downgrade. If hardening
// lands (e.g. branch+Call-ID+CSeq binding, single-use adoption
// entries, or token-or-verified-peer on the adopted path) they
// should fail loudly and be redesigned, not deleted silently.

import (
	"bufio"
	"bytes"
	"fmt"
	"net"
	"strings"
	"testing"
	"time"
)

// --- helpers ------------------------------------------------------------

func advReadFrame(t *testing.T, conn net.Conn, timeout time.Duration, what string) []byte {
	t.Helper()
	_ = conn.SetReadDeadline(time.Now().Add(timeout))
	frame, err := readSipTcpFrame(bufio.NewReader(conn))
	_ = conn.SetReadDeadline(time.Time{})
	if err != nil {
		t.Fatalf("%s: reading frame: %v", what, err)
	}
	return frame
}

func advExpectNoFrame(t *testing.T, conn net.Conn, dur time.Duration, what string) {
	t.Helper()
	_ = conn.SetReadDeadline(time.Now().Add(dur))
	frame, err := readSipTcpFrame(bufio.NewReader(conn))
	_ = conn.SetReadDeadline(time.Time{})
	if err == nil {
		t.Fatalf("%s: unexpected frame delivered:\n%s", what, frame)
	}
}

// advSession returns the inbound session registered for callID.
func advSession(t *testing.T, h *adoptAuthHarness, callID string) *inboundFramedSession {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for {
		h.inst.adoptMu.Lock()
		sess, _ := h.inst.adoptByCallID[callID].(*inboundFramedSession)
		h.inst.adoptMu.Unlock()
		if sess != nil {
			return sess
		}
		if time.Now().After(deadline) {
			t.Fatalf("no inbound session registered for Call-ID %q", callID)
		}
		time.Sleep(5 * time.Millisecond)
	}
}

// advWaitAdopted polls until activeClient has switched away from the
// session's initial (registration) connection and returns the
// server-side adopted connection now receiving inbound delivery.
// (Client-side conns from net.Dial are the other end of the TCP pair,
// so identity must be compared on the server side stored in sess.)
func advWaitAdopted(t *testing.T, sess *inboundFramedSession) net.Conn {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for {
		if active := sess.activeClientConn(); active != nil && active != sess.initialClient {
			return active
		}
		if time.Now().After(deadline) {
			t.Fatal("session never adopted a new client connection")
		}
		time.Sleep(5 * time.Millisecond)
	}
}

func advWaitActiveIs(t *testing.T, sess *inboundFramedSession, want net.Conn, what string) {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for {
		if sess.activeClientConn() == want {
			return
		}
		if time.Now().After(deadline) {
			t.Fatalf("activeClient never became %s (%v)", what, sess.activeClientConn())
		}
		time.Sleep(5 * time.Millisecond)
	}
}

func advDialWrite(t *testing.T, addr, frame string) net.Conn {
	t.Helper()
	conn, err := net.Dial("tcp", addr)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = conn.Close() })
	go func() { _, _ = conn.Write([]byte(frame)) }()
	return conn
}

func advResponse(branch, callID, status string) string {
	return "SIP/2.0 " + status + "\r\n" +
		"Via: SIP/2.0/TLS 10.0.0.1:5061;branch=" + branch + "\r\n" +
		"From: <sip:200@10.0.0.1>;tag=p1\r\n" +
		"To: <sip:100@127.0.0.1>;tag=e1\r\n" +
		"Call-ID: " + callID + "\r\n" +
		"CSeq: 1 INVITE\r\nContent-Length: 0\r\n\r\n"
}

// advOutRequest is a request the local engine side would originate.
func advOutRequest(method, branch, callID string, cseq int) string {
	return fmt.Sprintf("%s sip:200@10.0.0.1:5061 SIP/2.0\r\n", method) +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=" + branch + "\r\n" +
		"From: <sip:100@127.0.0.1>;tag=e0\r\n" +
		"To: <sip:200@10.0.0.1>;tag=p1\r\n" +
		"Call-ID: " + callID + "\r\n" +
		fmt.Sprintf("CSeq: %d %s\r\n", cseq, method) +
		"Content-Length: 0\r\n\r\n"
}

// advRemoteRequest is a request arriving from the remote leg.
func advRemoteRequest(method, branch, callID string, cseq int) string {
	return fmt.Sprintf("%s sip:100@127.0.0.1 SIP/2.0\r\n", method) +
		"Via: SIP/2.0/TLS 10.0.0.1:5061;branch=" + branch + "\r\n" +
		"From: <sip:200@10.0.0.1>;tag=p1\r\n" +
		"To: <sip:100@127.0.0.1>;tag=e1\r\n" +
		"Call-ID: " + callID + "\r\n" +
		fmt.Sprintf("CSeq: %d %s\r\n", cseq, method) +
		"Content-Length: 0\r\n\r\n"
}

// advAssertTokenlessNotAdopted sends one tokenless first frame that
// must NOT be adopted: it dials its own (second) remote leg, the
// #491 fresh-peer gate refuses it there, nothing reaches either
// remote leg, delivery stays on the initial connection, and the
// original session survives the refusal.
func advAssertTokenlessNotAdopted(t *testing.T, h *adoptAuthHarness, sess *inboundFramedSession, frame string, wantDials int32) {
	t.Helper()
	attacker := advDialWrite(t, h.relayAddr, frame)

	var second net.Conn
	select {
	case second = <-h.nextReg:
	case <-time.After(5 * time.Second):
		t.Fatal("non-adopted connection never dialed its own remote leg")
	}
	t.Cleanup(func() { _ = second.Close() })
	if n := h.dials.Load(); n != wantDials {
		t.Fatalf("dials = %d, want %d (frame must not be adopted onto the first leg)", n, wantDials)
	}

	// Nothing forwarded on the fresh leg (gate refuses before write).
	advExpectNoFrame(t, second, 500*time.Millisecond, "fresh remote leg")
	// Nothing forwarded on the original registration leg either.
	if got, err := h.readRegistrar(400 * time.Millisecond); err == nil {
		t.Fatalf("non-adopted tokenless frame reached the original remote leg:\n%s", got)
	}
	// Delivery target untouched; relay closes the refused connection.
	if active := sess.activeClientConn(); active != sess.initialClient {
		t.Fatalf("activeClient switched to %v on a non-adopted frame, want initial client", active)
	}
	advExpectNoFrame(t, attacker, 2*time.Second, "refused attacker connection")

	if sess.isClosed() {
		t.Fatal("original session was closed by a non-adopted tokenless connection")
	}
	// Original session still serves the engine's initial connection.
	go func() {
		_, _ = h.engineA.Write([]byte(advOutRequest("INFO", "z9hG4bK-adv-after-reject-info", "adopt-1", 30)))
	}()
	got, err := h.readRegistrar(5 * time.Second)
	if err != nil {
		t.Fatalf("original session dead after non-adopted refusal: %v", err)
	}
	if !strings.Contains(string(got), "INFO") {
		t.Fatalf("registrar got:\n%s", got)
	}
}

// --- Attack 1: fake loopback injector, unknown branch / Call-ID -------

func TestAdversarialUnknownBranchUnknownCallIDNotAdopted(t *testing.T) {
	h := newAdoptAuthHarness(t)
	sess := advSession(t, h, "adopt-1")

	advAssertTokenlessNotAdopted(t, h, sess,
		advResponse("z9hG4bK-adv-unknown", "adv-unknown-call", "100 Trying"), 2)
}

func TestAdversarialKnownCallIDResponseUnknownBranchNotAdopted(t *testing.T) {
	h := newAdoptAuthHarness(t)
	sess := advSession(t, h, "adopt-1")

	// A response must not adopt via Call-ID even when the Call-ID is
	// the registered one: responses bind by branch only.
	advAssertTokenlessNotAdopted(t, h, sess,
		advResponse("z9hG4bK-adv-unknown2", "adopt-1", "100 Trying"), 2)

	// The failed attempt must not poison the pending transaction:
	// the legitimate tokenless answer still adopts afterwards.
	legit := h.answer(adoptAuthProvisional)
	got, err := h.readRegistrar(5 * time.Second)
	if err != nil {
		t.Fatalf("legitimate answer after injector attempt never reached registrar: %v", err)
	}
	if !strings.Contains(string(got), "100 Trying") {
		t.Fatalf("registrar got:\n%s", got)
	}
	if n := h.dials.Load(); n != 2 {
		t.Fatalf("dials = %d, want 2 (legit answer adopted, no third leg)", n)
	}
	advWaitAdopted(t, sess)
	_ = legit
}

func TestAdversarialKnownCallIDNewInviteUnknownBranchNotAdopted(t *testing.T) {
	h := newAdoptAuthHarness(t)
	sess := advSession(t, h, "adopt-1")

	// INVITE is a new-dialog method: knowing the registered Call-ID
	// alone must not adopt it (the pre-existing #574 exclusion),
	// and the fix must not change that.
	advAssertTokenlessNotAdopted(t, h, sess,
		advOutRequest("INVITE", "z9hG4bK-adv-new-invite", "adopt-1", 9), 2)
}

// --- Attack 2: guessed/known branch takes over the session -----------
//
// EXPOSURE PIN: post-fix, the Via branch alone is the capability.
// The lookup binds on branch only (no Call-ID, CSeq, From/To or
// dialog check), adoptClient switches inbound delivery to the new
// connection, and every later frame on that connection is forwarded
// without any per-frame check. Pre-fix the same guessed branch also
// needed the 128-bit ;xev= token on the adopted path.

func TestAdversarialGuessedBranchTokenlessAdoptsAndHijacks(t *testing.T) {
	h := newAdoptAuthHarness(t)
	sess := advSession(t, h, "adopt-1")

	// Attacker knows the branch (z9hG4bK-inv1, as delivered to engine A
	// in the harness INVITE) AND the dialog Call-ID (adopt-1). CSeq and
	// From are deliberately wrong: the relay binds by branch+Call-ID,
	// not by the full transaction tuple (documented residual).
	wrong := "SIP/2.0 100 Trying\r\n" +
		"Via: SIP/2.0/TLS 10.0.0.1:5061;branch=z9hG4bK-inv1\r\n" +
		"From: <sip:evil@127.0.0.1>;tag=x\r\n" +
		"To: <sip:100@127.0.0.1>\r\n" +
		"Call-ID: adopt-1\r\nCSeq: 99 INVITE\r\nContent-Length: 0\r\n\r\n"
	attacker := advDialWrite(t, h.relayAddr, wrong)

	got, err := h.readRegistrar(5 * time.Second)
	if err != nil {
		t.Fatalf("branch+Call-ID tokenless frame was NOT forwarded (exposure pin changed): %v", err)
	}
	if !strings.Contains(string(got), "100 Trying") || !strings.Contains(string(got), "adopt-1") {
		t.Fatalf("registrar got:\n%s", got)
	}
	if n := h.dials.Load(); n != 1 {
		t.Fatalf("dials = %d, want 1 (adopted onto registration leg)", n)
	}
	attackerServerSide := advWaitAdopted(t, sess)

	// Inbound delivery now goes to the attacker, not the engine.
	go func() {
		_, _ = h.registrar.Write([]byte(advRemoteRequest("INFO", "z9hG4bK-adv-hijack1", "adopt-1", 3)))
	}()
	if frame := advReadFrame(t, attacker, 5*time.Second, "hijacked inbound delivery"); !strings.Contains(string(frame), "INFO") {
		t.Fatalf("attacker received:\n%s", frame)
	}
	advExpectNoFrame(t, h.engineA, 300*time.Millisecond, "engine A after hijack")

	// The adopted connection is trusted for its whole lifetime, not
	// just the adopted transaction: a brand-new INVITE with a fresh
	// branch/Call-ID on it is forwarded onto the registration leg.
	go func() {
		_, _ = attacker.Write([]byte(advOutRequest("INVITE", "z9hG4bK-attacker-new", "attacker-new-call", 1)))
	}()
	got, err = h.readRegistrar(5 * time.Second)
	if err != nil {
		t.Fatalf("second frame on adopted connection not forwarded: %v", err)
	}
	if !strings.Contains(string(got), "INVITE") || !strings.Contains(string(got), "attacker-new-call") {
		t.Fatalf("registrar got:\n%s", got)
	}
	if n := h.dials.Load(); n != 1 {
		t.Fatalf("dials = %d, want 1", n)
	}
	_ = attackerServerSide

	// Attacker EOF: delivery falls back to the initial connection
	// and the session survives.
	_ = attacker.Close()
	advWaitActiveIs(t, sess, sess.initialClient, "initial client after attacker EOF")
	if sess.isClosed() {
		t.Fatal("session closed on adopted (attacker) EOF")
	}

	// Branch entries are never consumed or expired while the
	// session lives: the same old branch adopts a second, unrelated
	// connection long after the original transaction.
	replay := advDialWrite(t, h.relayAddr, advResponse("z9hG4bK-inv1", "adopt-1", "200 OK"))
	got, err = h.readRegistrar(5 * time.Second)
	if err != nil {
		t.Fatalf("replayed-branch frame not forwarded (exposure pin changed): %v", err)
	}
	if !strings.Contains(string(got), "200 OK") {
		t.Fatalf("registrar got:\n%s", got)
	}
	if n := h.dials.Load(); n != 1 {
		t.Fatalf("dials = %d, want 1 (branch replay adopted)", n)
	}
	advWaitAdopted(t, sess)
	_ = replay
}

// --- Attack 2c: registered branch + wrong Call-ID is not adopted -----

// TestAdversarialBranchWithoutMatchingCallIDNotAdopted pins the
// branch+Call-ID agreement added after this review: a frame carrying a
// real pending branch but a Call-ID that maps to no session must not be
// spliced onto the registration leg.
func TestAdversarialBranchWithoutMatchingCallIDNotAdopted(t *testing.T) {
	h := newAdoptAuthHarness(t)
	sess := advSession(t, h, "adopt-1")
	advAssertTokenlessNotAdopted(t, h, sess, advResponse("z9hG4bK-inv1", "attacker-guess", "100 Trying"), 2)
}

// --- Attack 3: adopted EOF racing re-registration --------------------

func TestAdversarialAdoptedEOFDuringReregisterNewConnSurvives(t *testing.T) {
	h := newAdoptAuthHarness(t)
	sess := advSession(t, h, "adopt-1")

	adopted := h.answer(adoptAuthProvisional)
	if _, err := h.readRegistrar(5 * time.Second); err != nil {
		t.Fatalf("adopted answer never reached registrar: %v", err)
	}
	advWaitAdopted(t, sess)

	// Adopted connection ends; immediately afterwards the engine
	// opens a NEW connection for re-registration. (Exact simultaneity
	// is nondeterministic to test; close-then-open with the detach
	// observed is the deterministic approximation, and the two
	// handlers involved -- detachClient and the fresh-connection
	// peek/dial -- share no state the race could corrupt.)
	_ = adopted.Close()
	advWaitActiveIs(t, sess, sess.initialClient, "initial client after adopted EOF")

	register := "REGISTER sip:127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-adv-reg2\r\n" +
		"From: <sip:100@127.0.0.1>;tag=e0\r\n" +
		"To: <sip:100@127.0.0.1>\r\n" +
		"Call-ID: reg-1\r\nCSeq: 2 REGISTER\r\n" +
		"Contact: <sip:100@127.0.0.1:5060;transport=tcp;xev=" + adoptAuthTestToken + ">\r\n" +
		"Content-Length: 0\r\n\r\n"
	connC := advDialWrite(t, h.relayAddr, register)

	var second net.Conn
	select {
	case second = <-h.nextReg:
	case <-time.After(5 * time.Second):
		t.Fatal("re-registration connection never dialed its remote leg")
	}
	t.Cleanup(func() { _ = second.Close() })
	if n := h.dials.Load(); n != 2 {
		t.Fatalf("dials = %d, want 2", n)
	}
	got2 := advReadFrame(t, second, 5*time.Second, "re-REGISTER on new leg")
	if !strings.Contains(string(got2), "REGISTER") {
		t.Fatalf("second leg got:\n%s", got2)
	}
	if strings.Contains(string(got2), adoptAuthTestToken) || strings.Contains(string(got2), "xev=") {
		t.Fatalf("relay token leaked on re-REGISTER:\n%s", got2)
	}

	// The original registration session is unharmed: outbound via
	// engine A still forwards on leg 1, and inbound on leg 1 is
	// delivered back to A (fallback), not to the dead adopted conn.
	go func() {
		_, _ = h.engineA.Write([]byte(advOutRequest("INFO", "z9hG4bK-adv-regrace-info", "adopt-1", 31)))
	}()
	got, err := h.readRegistrar(5 * time.Second)
	if err != nil {
		t.Fatalf("registration leg died around adopted EOF / re-register: %v", err)
	}
	if !strings.Contains(string(got), "INFO") {
		t.Fatalf("registrar got:\n%s", got)
	}
	go func() {
		_, _ = h.registrar.Write([]byte(advRemoteRequest("INFO", "z9hG4bK-adv-regrace-in", "adopt-1", 32)))
	}()
	if frame := advReadFrame(t, h.engineA, 5*time.Second, "fallback delivery to engine A"); !strings.Contains(string(frame), "z9hG4bK-adv-regrace-in") {
		t.Fatalf("engine A got:\n%s", frame)
	}
	if sess.isClosed() {
		t.Fatal("original session closed during adopted-EOF/re-register race")
	}

	// And the new registration connection serves inbound normally.
	reg200 := "SIP/2.0 200 OK\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-adv-reg2\r\n" +
		"From: <sip:100@127.0.0.1>;tag=e0\r\nTo: <sip:100@127.0.0.1>\r\n" +
		"Call-ID: reg-1\r\nCSeq: 2 REGISTER\r\nContent-Length: 0\r\n\r\n"
	go func() { _, _ = second.Write([]byte(reg200)) }()
	if frame := advReadFrame(t, connC, 5*time.Second, "REGISTER 200 on new leg"); !strings.Contains(string(frame), "200 OK") {
		t.Fatalf("new registration conn got:\n%s", frame)
	}
}

func TestAdversarialAdoptedSurvivesInitialCloseAndReadopts(t *testing.T) {
	h := newAdoptAuthHarness(t)
	sess := advSession(t, h, "adopt-1")

	adopted := h.answer(adoptAuthProvisional)
	if _, err := h.readRegistrar(5 * time.Second); err != nil {
		t.Fatalf("adopted answer never reached registrar: %v", err)
	}
	advWaitAdopted(t, sess)

	// Initial connection goes away while the adopted one is active:
	// its outbound pump must not close the session (active != initial).
	_ = h.engineA.Close()
	time.Sleep(200 * time.Millisecond)
	if sess.isClosed() {
		t.Fatal("session closed when initial client EOF'd under an adopted client")
	}

	// Adopted connection still forwards outbound.
	go func() { _, _ = adopted.Write([]byte(advResponse("z9hG4bK-inv1", "adopt-1", "180 Ringing"))) }()
	got, err := h.readRegistrar(5 * time.Second)
	if err != nil {
		t.Fatalf("adopted conn stopped forwarding after initial EOF: %v", err)
	}
	if !strings.Contains(string(got), "180 Ringing") {
		t.Fatalf("registrar got:\n%s", got)
	}

	// Adopted EOF now falls back to the (dead) initial connection;
	// with no inbound frame in that window the session stays alive
	// and a fresh answer can re-adopt it via the still-registered
	// branch. (An inbound frame arriving in exactly that window is
	// delivered to the dead initial conn instead -- see FINDINGS.)
	_ = adopted.Close()
	advWaitActiveIs(t, sess, sess.initialClient, "dead initial client after adopted EOF")
	if sess.isClosed() {
		t.Fatal("session closed on adopted EOF after initial EOF")
	}

	readopted := h.answer(advResponse("z9hG4bK-inv1", "adopt-1", "200 OK"))
	got, err = h.readRegistrar(5 * time.Second)
	if err != nil {
		t.Fatalf("re-adopting answer never reached registrar: %v", err)
	}
	if !strings.Contains(string(got), "200 OK") {
		t.Fatalf("registrar got:\n%s", got)
	}
	if n := h.dials.Load(); n != 1 {
		t.Fatalf("dials = %d, want 1 (re-adoption on same leg)", n)
	}
	advWaitAdopted(t, sess)

	go func() {
		_, _ = h.registrar.Write([]byte(advRemoteRequest("INFO", "z9hG4bK-adv-readopt-in", "adopt-1", 33)))
	}()
	if frame := advReadFrame(t, readopted, 5*time.Second, "inbound delivery after re-adoption"); !strings.Contains(string(frame), "z9hG4bK-adv-readopt-in") {
		t.Fatalf("re-adopted conn got:\n%s", frame)
	}
}

// --- Attack 4: second INVITE during adoption --------------------------

func TestAdversarialSecondInviteInterleavedAnswersAndDetachIdentity(t *testing.T) {
	h := newAdoptAuthHarness(t)
	sess := advSession(t, h, "adopt-1")

	// Second inbound INVITE on the same transport/session.
	go func() { _, _ = h.registrar.Write([]byte(advRemoteRequest("INVITE", "z9hG4bK-adv-inv2", "adopt-2", 1))) }()
	if frame := advReadFrame(t, h.engineA, 5*time.Second, "second INVITE delivery"); !strings.Contains(string(frame), "z9hG4bK-adv-inv2") {
		t.Fatalf("engine A got:\n%s", frame)
	}
	if sess2 := advSession(t, h, "adopt-2"); sess2 != sess {
		t.Fatal("second INVITE Call-ID registered against a different session, want same transport session")
	}

	// Answers interleaved across two adopted connections, both
	// tokenless, both on the single remote leg.
	connB := h.answer(advResponse("z9hG4bK-inv1", "adopt-1", "100 Trying"))
	got, err := h.readRegistrar(5 * time.Second)
	if err != nil {
		t.Fatalf("first answer never reached registrar: %v", err)
	}
	if !strings.Contains(string(got), "z9hG4bK-inv1") || !strings.Contains(string(got), "adopt-1") {
		t.Fatalf("first answer misrouted:\n%s", got)
	}
	bServerSide := advWaitAdopted(t, sess)

	connC := h.answer(advResponse("z9hG4bK-adv-inv2", "adopt-2", "180 Ringing"))
	got, err = h.readRegistrar(5 * time.Second)
	if err != nil {
		t.Fatalf("second answer never reached registrar: %v", err)
	}
	if !strings.Contains(string(got), "z9hG4bK-adv-inv2") || !strings.Contains(string(got), "adopt-2") {
		t.Fatalf("second answer misrouted:\n%s", got)
	}
	if n := h.dials.Load(); n != 1 {
		t.Fatalf("dials = %d, want 1 (both answers on the request's leg)", n)
	}
	cServerSide := advWaitAdopted(t, sess)
	if cServerSide == bServerSide {
		t.Fatal("second adoption did not switch the delivery target")
	}

	// The earlier adopted connection still forwards outbound even
	// though it is no longer the delivery target.
	go func() { _, _ = connB.Write([]byte(advResponse("z9hG4bK-inv1", "adopt-1", "200 OK"))) }()
	got, err = h.readRegistrar(5 * time.Second)
	if err != nil {
		t.Fatalf("earlier adopted conn stopped forwarding after being superseded: %v", err)
	}
	if !strings.Contains(string(got), "200 OK") {
		t.Fatalf("registrar got:\n%s", got)
	}

	// EOF of the non-active adopted connection must not detach the
	// active one (detachClient identity check) nor close the session.
	_ = connB.Close()
	time.Sleep(250 * time.Millisecond)
	if active := sess.activeClientConn(); active != cServerSide {
		t.Fatalf("activeClient = %v after non-active adopted EOF, want the second adopted conn", active)
	}
	if sess.isClosed() {
		t.Fatal("session closed on non-active adopted EOF")
	}
	go func() {
		_, _ = h.registrar.Write([]byte(advRemoteRequest("INFO", "z9hG4bK-adv-after-b-eof", "adopt-2", 3)))
	}()
	if frame := advReadFrame(t, connC, 5*time.Second, "delivery after non-active EOF"); !strings.Contains(string(frame), "z9hG4bK-adv-after-b-eof") {
		t.Fatalf("active adopted conn got:\n%s", frame)
	}
	advExpectNoFrame(t, h.engineA, 300*time.Millisecond, "engine A while second adopted conn active")

	// EOF of the active adopted connection falls back to the
	// initial connection -- not to the earlier (closed) adopted one.
	_ = connC.Close()
	advWaitActiveIs(t, sess, sess.initialClient, "initial client after active adopted EOF")
	go func() {
		_, _ = h.registrar.Write([]byte(advRemoteRequest("INFO", "z9hG4bK-adv-after-c-eof", "adopt-1", 4)))
	}()
	if frame := advReadFrame(t, h.engineA, 5*time.Second, "fallback delivery after active EOF"); !strings.Contains(string(frame), "z9hG4bK-adv-after-c-eof") {
		t.Fatalf("engine A got:\n%s", frame)
	}
}

// --- Attack 5: in-dialog Call-ID adoption without branch/token -------
//
// EXPOSURE PIN: post-fix a tokenless BYE (unknown branch, known
// Call-ID) adopts via the Call-ID map and is forwarded. Pre-fix the
// adopted path required the ;xev= token, so Call-ID knowledge alone
// was not enough (and the attempt closed the session instead).

func TestAdversarialTokenlessByeAdoptsByCallIDOnlyExposure(t *testing.T) {
	h := newAdoptAuthHarness(t)
	sess := advSession(t, h, "adopt-1")

	bye := advOutRequest("BYE", "z9hG4bK-adv-attacker-bye", "adopt-1", 5)
	attacker := advDialWrite(t, h.relayAddr, bye)

	got, err := h.readRegistrar(5 * time.Second)
	if err != nil {
		t.Fatalf("Call-ID-only tokenless BYE was NOT forwarded (exposure pin changed): %v", err)
	}
	if !strings.Contains(string(got), "BYE") || !strings.Contains(string(got), "adopt-1") {
		t.Fatalf("registrar got:\n%s", got)
	}
	if n := h.dials.Load(); n != 1 {
		t.Fatalf("dials = %d, want 1 (adopted by Call-ID)", n)
	}
	advWaitAdopted(t, sess)

	// Delivery hijack follows from the adoption.
	go func() {
		_, _ = h.registrar.Write([]byte(advRemoteRequest("INFO", "z9hG4bK-adv-bye-hijack", "adopt-1", 6)))
	}()
	if frame := advReadFrame(t, attacker, 5*time.Second, "inbound delivery to BYE adopter"); !strings.Contains(string(frame), "INFO") {
		t.Fatalf("attacker received:\n%s", frame)
	}
	advExpectNoFrame(t, h.engineA, 300*time.Millisecond, "engine A after BYE adoption")

	// Session survives the attacker's disconnect (the availability
	// half of the fix), even though its BYE was injected.
	_ = attacker.Close()
	advWaitActiveIs(t, sess, sess.initialClient, "initial client after BYE-adopter EOF")
	go func() {
		_, _ = h.engineA.Write([]byte(advOutRequest("INFO", "z9hG4bK-adv-after-bye-info", "adopt-1", 34)))
	}()
	got, err = h.readRegistrar(5 * time.Second)
	if err != nil {
		t.Fatalf("session dead after BYE-adopter EOF: %v", err)
	}
	if !strings.Contains(string(got), "INFO") {
		t.Fatalf("registrar got:\n%s", got)
	}
}

// --- Attack 6: inbound processing must be untouched by the fix -------

func TestAdversarialProcessInboundSipUnchangedByAdoption(t *testing.T) {
	h := newAdoptAuthHarness(t)
	sess := advSession(t, h, "adopt-1")

	// A representative inbound request with no SDP body, so no media
	// relay creation is involved: processInboundSip is a pure
	// header transform whose output must not depend on adoption
	// state (the fix touches only the outbound adopted pump and
	// detachClient; the #377 hop2 RX-spoof pumps and this transform
	// have no adoption/token conditional).
	frame := advRemoteRequest("INVITE", "z9hG4bK-adv-inbound-same", "adv-inbound-99", 1)
	before := h.inst.processInboundSip([]byte(frame))

	adopted := h.answer(adoptAuthProvisional)
	if _, err := h.readRegistrar(5 * time.Second); err != nil {
		t.Fatalf("adopted answer never reached registrar: %v", err)
	}
	advWaitAdopted(t, sess)
	_ = adopted.Close()
	advWaitActiveIs(t, sess, sess.initialClient, "initial client after adopted EOF")

	after := h.inst.processInboundSip([]byte(frame))
	if !bytes.Equal(before, after) {
		t.Fatalf("processInboundSip output changed around adoption:\nbefore:\n%s\nafter:\n%s", before, after)
	}
}

// --- Attack 7: token-strip smuggling ---------------------------------

func TestAdversarialStripRelayTokenReconstructionAndEncodings(t *testing.T) {
	tok := adoptAuthTestToken

	// Exact duplicates: bytes.ReplaceAll removes every occurrence.
	dup := []byte("Contact: <sip:a@127.0.0.1;xev=" + tok + ">\r\nX-Dup: ;xev=" + tok + "\r\n")
	if out := stripRelayToken(dup, tok); strings.Contains(string(out), tok) || strings.Contains(string(out), ";xev=") {
		t.Fatalf("exact duplicate token not fully stripped: %s", out)
	}

	// Reconstruction smuggle (single-pass ReplaceAll): embedding
	// the genuine ";xev=TOKEN" pattern in the middle of the very
	// string it would form causes the strip to splice the two
	// halves back together into a fresh ";xev=TOKEN" in the output.
	// EXPOSURE PIN for the stripper itself (pre-existing helper,
	// also used on the fresh-peer path): the output still contains
	// the full token parameter.
	cut := 10
	reconstructed := ";xev=" + tok[:cut] + ";xev=" + tok + tok[cut:]
	smuggled := []byte("X-Adv: <sip:a@127.0.0.1" + reconstructed + ">\r\n")
	if out := stripRelayToken(smuggled, tok); !strings.Contains(string(out), ";xev="+tok) {
		t.Fatalf("reconstruction smuggle no longer survives stripRelayToken (pin changed), got: %s", out)
	}

	// Encoded / variant forms are neither recognised by the gate
	// (fail-closed for the fresh-peer path) nor stripped (they leak
	// verbatim on the adopted path, where no gate requires them to
	// be recognised).
	variants := []struct {
		name string
		in   string
		// remain is token material that must still be present after
		// stripping, i.e. the variant evades the stripper.
		remain string
	}{
		{"uppercase param name", "X: ;XEV=" + tok + "\r\n", tok},
		{"spaced param", "X: ;xev =" + tok + "\r\n", tok},
		{"uppercase token hex", "X: ;xev=" + strings.ToUpper(tok) + "\r\n", strings.ToUpper(tok)},
		{"percent-encoded first char", "X: ;xev=%30" + tok[1:] + "\r\n", "%30" + tok[1:]},
	}
	for _, v := range variants {
		if out := stripRelayToken([]byte(v.in), tok); !strings.Contains(string(out), v.remain) {
			t.Errorf("%s: variant was stripped (%q), want it to survive the byte stripper", v.name, out)
		}
		if frameHasRelayToken([]byte(v.in), tok) {
			t.Errorf("%s: variant unexpectedly recognised by frameHasRelayToken", v.name)
		}
	}

	// Sanity: the exact form is still detected.
	if !frameHasRelayToken([]byte("X: ;xev="+tok+"\r\n"), tok) {
		t.Fatal("exact token form not detected")
	}
}

func TestAdversarialAdoptedTokenStripExactVsReconstructed(t *testing.T) {
	h := newAdoptAuthHarness(t)

	// Exact token on an adopted connection: stripped if present
	// (the documented post-fix behaviour).
	exact := "SIP/2.0 100 Trying\r\n" +
		"Via: SIP/2.0/TLS 10.0.0.1:5061;branch=z9hG4bK-inv1\r\n" +
		"From: <sip:200@10.0.0.1>;tag=p1\r\nTo: <sip:100@127.0.0.1>;tag=e1\r\n" +
		"Call-ID: adopt-1\r\nCSeq: 1 INVITE\r\n" +
		"X-Exact: <sip:a@127.0.0.1;xev=" + adoptAuthTestToken + ">\r\n" +
		"Content-Length: 0\r\n\r\n"
	adopted := h.answer(exact)
	got, err := h.readRegistrar(5 * time.Second)
	if err != nil {
		t.Fatalf("adopted exact-token frame never reached registrar: %v", err)
	}
	if strings.Contains(string(got), adoptAuthTestToken) || strings.Contains(string(got), "xev=") {
		t.Fatalf("exact relay token leaked on adopted path:\n%s", got)
	}

	// Reconstruction smuggle on the same adopted connection: the
	// single-pass strip splices a fresh ";xev=TOKEN" together and
	// it is forwarded to the remote leg. EXPOSURE PIN: the sender
	// must already know the token, so this leaks a known token to
	// the remote; it is not an authentication bypass.
	cut := 10
	reconstructed := ";xev=" + adoptAuthTestToken[:cut] + ";xev=" + adoptAuthTestToken + adoptAuthTestToken[cut:]
	frame := "SIP/2.0 180 Ringing\r\n" +
		"Via: SIP/2.0/TLS 10.0.0.1:5061;branch=z9hG4bK-inv1\r\n" +
		"From: <sip:200@10.0.0.1>;tag=p1\r\nTo: <sip:100@127.0.0.1>;tag=e1\r\n" +
		"Call-ID: adopt-1\r\nCSeq: 1 INVITE\r\n" +
		"X-Adv: <sip:a@127.0.0.1" + reconstructed + ">\r\n" +
		"Content-Length: 0\r\n\r\n"
	go func() { _, _ = adopted.Write([]byte(frame)) }()
	got, err = h.readRegistrar(5 * time.Second)
	if err != nil {
		t.Fatalf("adopted reconstructed-token frame never reached registrar: %v", err)
	}
	if !strings.Contains(string(got), ";xev="+adoptAuthTestToken) {
		t.Fatalf("reconstructed token did not leak to remote (exposure pin changed):\n%s", got)
	}
}
