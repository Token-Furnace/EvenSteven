package tsbridge

import (
	"strings"
	"testing"
	"time"
)

// RED-first seam probe: line A orphan holds an INVITE for u1; line B (different
// line, same relay instance) re-registers first. Question: does the held u1 INVITE
// flush to line B's engine conn (cross-line misdelivery) instead of staying held
// for line A's own next authed conn?
func TestSeamCrossLineHeldInviteNotDeliveredToOtherLineConn(t *testing.T) {
	h := newOrphanHarness(t)

	engineA := h.engineConn()
	go func() { _, _ = engineA.Write([]byte(orphRegFrame("u1", "seam-x-a", true))) }()
	oldRegA := h.regConn(5 * time.Second)
	if _, err := orphRead(oldRegA, 5*time.Second); err != nil {
		t.Fatalf("registrar A never received REGISTER: %v", err)
	}
	_ = engineA.Close()
	time.Sleep(700 * time.Millisecond)

	// PBX sends INVITE for u1 on line A old leg while no authed conn exists -> held
	_, _ = oldRegA.Write([]byte(orphInvite("u1", "seam-x-inv", "z9hG4bK-seamx")))
	time.Sleep(300 * time.Millisecond)

	// line B re-registers: fresh remote leg + tokened REGISTER on its engine conn
	engineB := h.engineConn()
	go func() { _, _ = engineB.Write([]byte(orphRegFrame("u2", "seam-x-b", true))) }()
	_ = h.regConn(5 * time.Second)
	time.Sleep(500 * time.Millisecond)

	// wrong-line delivery check: read engineB with short window; INVITE-u1 must NOT arrive on line B conn
	fB, errB := orphRead(engineB, 1200*time.Millisecond)
	if errB == nil && fB != nil && strings.Contains(string(fB), "INVITE") && strings.Contains(string(fB), "seam-x-inv") {
		t.Fatalf("FAIL cross-line: held u1 INVITE delivered to line B engine conn (cross-line misdelivery)")
	}
	// second INVITE for u1 arrives while line B conn is current: must hold, never touch line B
	_, _ = oldRegA.Write([]byte(orphInvite("u1", "seam-x-inv2", "z9hG4bK-seamx2")))
	time.Sleep(400 * time.Millisecond)
	fB2, errB2 := orphRead(engineB, 800*time.Millisecond)
	if errB2 == nil && fB2 != nil && strings.Contains(string(fB2), "INVITE") && strings.Contains(string(fB2), "seam-x-inv2") {
		t.Fatalf("FAIL cross-line arrival: second u1 INVITE delivered to line B conn while B current")
	}
	// line A re-registers afterwards: its own conn must receive the held INVITE
	engineA2 := h.engineConn()
	go func() { _, _ = engineA2.Write([]byte(orphRegFrame("u1", "seam-x-a2", true))) }()
	_ = h.regConn(5 * time.Second)
	fA, errA := orphRead(engineA2, 5*time.Second)
	if errA != nil || fA == nil || !strings.Contains(string(fA), "INVITE") || !strings.Contains(string(fA), "seam-x-inv") {
		t.Fatalf("FAIL cross-line: held u1 INVITE not delivered to line A own conn (err=%v)", errA)
	}
	fA2b, errA2b := orphRead(engineA2, 5*time.Second)
	if errA2b != nil || fA2b == nil || !strings.Contains(string(fA2b), "seam-x-inv2") {
		t.Fatalf("FAIL cross-line: second held u1 INVITE not delivered in order to line A own conn (err=%v)", errA2b)
	}
}
