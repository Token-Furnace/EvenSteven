package tsbridge

import (
	"strings"
	"testing"
	"time"
)

// J: the inbound pump's write-before-mark reroute branch. The engine conn ends
// between the orphaned check and the engine write: writeClient must error
// before the orphan mark lands, the branch must wait for the outbound pump's
// mark and re-route the frame through the orphan window (held, leg kept per
// TTL, flushed to the tokened reconnect) instead of tearing the kept leg down.
//
// The stall is deterministic: the test holds sess.clientWriteMu so the inbound
// pump parks inside writeClient after its orphaned check (engine conn still
// open, not orphaned), then closes the engine conn so the orphan mark lands,
// then releases - writeClient fails against the marked (nil/closed) conn and
// only the reroute branch can keep the leg.
func TestOrphanRerouteWriteBeforeMarkHoldsLeg(t *testing.T) {
	h := newOrphanHarness(t)
	engine := h.engineConn()
	go func() { _, _ = engine.Write([]byte(orphRegFrame("u1", "reg-orph-rj", true))) }()
	reg := h.regConn(5 * time.Second)
	if _, err := orphRead(reg, 5*time.Second); err != nil {
		t.Fatalf("registrar never received REGISTER: %v", err)
	}
	h.inst.mu.Lock()
	sess := h.inst.inboundSessions[0]
	h.inst.mu.Unlock()
	if sess == nil {
		t.Fatal("no inbound session")
	}
	before := h.inst.rerouteHits.Load()

	// Park the inbound pump inside writeClient after its orphaned check.
	sess.clientWriteMu.Lock()
	_, _ = reg.Write([]byte(orphInvite("u1", "held-rj", "z9hG4bK-inv-rj")))
	time.Sleep(150 * time.Millisecond)
	_ = engine.Close()
	marked := false
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if sess.orphanedFlag() {
			marked = true
			break
		}
		time.Sleep(5 * time.Millisecond)
	}
	if !marked {
		sess.clientWriteMu.Unlock()
		t.Fatalf("FAIL J: orphan mark never landed while inbound pump parked")
	}
	sess.clientWriteMu.Unlock()

	hit := false
	hitDeadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(hitDeadline) {
		if h.inst.rerouteHits.Load() > before {
			hit = true
			break
		}
		time.Sleep(5 * time.Millisecond)
	}
	if !hit {
		t.Fatalf("FAIL J: write-before-mark reroute branch never hit")
	}
	time.Sleep(300 * time.Millisecond)
	for {
		if _, err := orphRead(reg, 300*time.Millisecond); err != nil {
			break
		}
	}
	if !orphConnOpen(reg, 500*time.Millisecond) {
		t.Fatalf("FAIL J: kept remote leg closed before TTL expiry after reroute")
	}
	sess.mu.Lock()
	held := len(sess.orphanHold)
	sess.mu.Unlock()
	if held != 1 {
		t.Fatalf("FAIL J: rerouted frame not held exactly once (held=%d)", held)
	}

	// Tokened reconnect: the held INVITE flushes to it, leg untouched.
	engine2 := h.engineConn()
	go func() { _, _ = engine2.Write([]byte(orphRegFrame("u1", "reg-orph-rj2", true))) }()
	freshReg := h.regConn(5 * time.Second)
	if _, err := orphRead(freshReg, 5*time.Second); err != nil {
		t.Fatalf("fresh leg missing REGISTER: %v", err)
	}
	f, err := orphRead(engine2, 5*time.Second)
	if err != nil || f == nil || !strings.Contains(string(f), "INVITE") || !strings.Contains(string(f), "z9hG4bK-inv-rj") {
		t.Fatalf("FAIL J: held INVITE lost on tokened reconnect (err=%v f=%q)", err, f)
	}
	f2, err2 := orphRead(engine2, 700*time.Millisecond)
	if err2 == nil && f2 != nil && strings.Contains(string(f2), "INVITE") {
		t.Fatalf("FAIL J: held INVITE flushed more than once")
	}
	for {
		if _, err := orphRead(reg, 300*time.Millisecond); err != nil {
			break
		}
	}
	if !orphConnOpen(reg, 300*time.Millisecond) {
		t.Fatalf("FAIL J: kept remote leg closed after flush")
	}
}

// K negative control: adopted/revived path still closes fail-closed. The
// answering conn's EOF detaches delivery (no fallback while orphaned-client),
// so an inbound frame's engine write fails with no delivery target and no
// orphan window claim - the leg must close fail-closed exactly as before.
func TestOrphanRerouteAdoptedStillFailClosed(t *testing.T) {
	h := newOrphanHarness(t)
	engine := h.engineConn()
	go func() { _, _ = engine.Write([]byte(orphRegFrame("u1", "reg-orph-nk", true))) }()
	reg := h.regConn(5 * time.Second)
	if _, err := orphRead(reg, 5*time.Second); err != nil {
		t.Fatalf("registrar never received REGISTER: %v", err)
	}
	_, _ = reg.Write([]byte(orphInvite("u1", "held-nk", "z9hG4bK-inv-nk")))
	time.Sleep(200 * time.Millisecond)
	_ = engine.Close()
	time.Sleep(300 * time.Millisecond)

	// Answering conn adopts the orphaned session's dialog (revive).
	ans := orphResp200("z9hG4bK-inv-nk", "held-nk", "INVITE")
	engAns := h.engineConn()
	go func() { _, _ = engAns.Write([]byte(ans)) }()
	time.Sleep(300 * time.Millisecond)
	h.inst.mu.Lock()
	var sess *inboundFramedSession
	for _, s := range h.inst.inboundSessions {
		s.mu.Lock()
		if s.activeClient != nil && s.activeClient != s.initialClient {
			sess = s
		}
		s.mu.Unlock()
	}
	h.inst.mu.Unlock()
	if sess == nil {
		t.Fatalf("FAIL K: revived session not delivering on answering conn")
	}
	// Drain the relayed dialog answer (and anything else) off the remote leg so
	// the closed-poll below cannot be defeated by buffered bytes.
	for {
		if _, err := orphRead(reg, 300*time.Millisecond); err != nil {
			break
		}
	}
	_ = engAns.Close()
	detached := false
	detDeadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(detDeadline) {
		if sess.activeClientConn() == nil {
			detached = true
			break
		}
		time.Sleep(5 * time.Millisecond)
	}
	if !detached {
		t.Fatalf("FAIL K: answering conn EOF did not detach delivery")
	}
	_, _ = reg.Write([]byte(orphInvite("u1", "held-nk2", "z9hG4bK-inv-nk2")))
	time.Sleep(200 * time.Millisecond)
	for {
		if _, err := orphRead(reg, 300*time.Millisecond); err != nil {
			break
		}
	}
	closed := false
	clDeadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(clDeadline) {
		if !orphConnOpen(reg, 200*time.Millisecond) {
			closed = true
			break
		}
		time.Sleep(50 * time.Millisecond)
	}
	if !closed {
		t.Fatalf("FAIL K: adopted-path engine write failure did not close fail-closed")
	}
}
