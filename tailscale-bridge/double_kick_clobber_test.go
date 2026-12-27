package tsbridge

import (
	"testing"
	"time"
)

// TestDoubleKickClobber pins E1: kick #2 published mid-flight must keep its
// CRLF-answer registration when kick #1 exits (generation-tagged clear), so a
// healthy leg's answer still reaches kick #2's verdict instead of a spurious
// FAIL/orphan.
func TestDoubleKickClobber(t *testing.T) {
	old := crlfPingWindow
	crlfPingWindow = 400 * time.Millisecond
	defer func() { crlfPingWindow = old }()

	inst, remote := fcheckHarness(t)
	inst.mu.Lock()
	sess := inst.inboundSessions[0]
	inst.mu.Unlock()

	kickKeptLegPings() // kick #1
	time.Sleep(100 * time.Millisecond)
	kickKeptLegPings() // kick #2 published mid-flight
	// let kick #1 exit while kick #2 is still in flight
	time.Sleep(350 * time.Millisecond)
	// far-end answers the CRLF ping inside kick #2's window
	if remote != nil {
		_, _ = remote.Write([]byte("\r\n"))
	}
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		sess.mu.Lock()
		pending := sess.crlfPending
		sess.mu.Unlock()
		if !pending {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if got := inst.crlfEvaluate(sess); !got {
		t.Fatalf("FAIL E1: kick #2 verdict false despite answered leg (registration clobbered by kick #1 exit)")
	}
}
