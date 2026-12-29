package tsbridge

import (
	"strings"
	"testing"
	"time"
)

// RED-first seam probe: two lines share one relay instance (same PBX host:port:transport
// key). Line A's old leg orphans first (cap orphanMaxPerInstance=1 consumed); line B's old
// leg hits client EOF while healthy. Question: is line B's old remote leg closed at EOF
// (losing old-connection delivery for line B) instead of kept listening?
func TestSeamCapSecondLineOldLegClosedAtEOF(t *testing.T) {
	h := newOrphanHarness(t)

	// line A: REGISTER, then client EOF -> orphan mark (cap 1 consumed)
	engineA := h.engineConn()
	go func() { _, _ = engineA.Write([]byte(orphRegFrame("u1", "seam-cap-a", true))) }()
	oldRegA := h.regConn(5 * time.Second)
	if _, err := orphRead(oldRegA, 5*time.Second); err != nil {
		t.Fatalf("registrar A never received REGISTER: %v", err)
	}
	_ = engineA.Close()
	time.Sleep(700 * time.Millisecond)
	if !orphConnOpen(oldRegA, 300*time.Millisecond) {
		t.Fatalf("FAIL probe: line A old leg closed on client EOF (orphan mark missing)")
	}

	// line B: REGISTER on a fresh remote leg, then client EOF while healthy
	engineB := h.engineConn()
	go func() { _, _ = engineB.Write([]byte(orphRegFrame("u2", "seam-cap-b", true))) }()
	oldRegB := h.regConn(5 * time.Second)
	if _, err := orphRead(oldRegB, 5*time.Second); err != nil {
		t.Fatalf("registrar B never received REGISTER: %v", err)
	}
	_ = engineB.Close()
	time.Sleep(700 * time.Millisecond)

	open := orphConnOpen(oldRegB, 300*time.Millisecond)
	if !open {
		t.Fatalf("FAIL seam cap: line B old remote leg CLOSED at client EOF while healthy (cap held by line A orphan); old-connection delivery lost for line B")
	}
	// INVITE on line B old leg must still be receivable by the kept leg
	_, _ = oldRegB.Write([]byte(orphInvite("u2", "seam-cap-inv", "z9hG4bK-seamcap")))
	time.Sleep(300 * time.Millisecond)
	if !orphConnOpen(oldRegB, 300*time.Millisecond) {
		t.Fatalf("FAIL seam cap: line B old leg closed while reading")
	}
	_ = strings.TrimSpace("")
}
