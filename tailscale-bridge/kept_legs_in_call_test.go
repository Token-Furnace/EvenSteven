package tsbridge

import (
	"io"
	"net"
	"testing"
	"time"
)

// TestKeptLegsHealthyEvaluatesRegistrationLegsDuringCall pins #1241 D2: the
// kept-leg verdict must be per session. An instance-level in-call guard
// (hasEstablishedPair) skips EVERY session of the relay while any call is up —
// including the registration kept legs sharing the instance — silencing their
// verdict for the whole call. The call's own signaling session stays
// check-only (skipped, never failOrphanListen); a separate registration
// session with an unanswered kick must return false and take the failure
// branch even while the call is up.
func TestKeptLegsHealthyEvaluatesRegistrationLegsDuringCall(t *testing.T) {
	old := crlfPingWindow
	crlfPingWindow = 300 * time.Millisecond
	defer func() { crlfPingWindow = old }()

	inst, _ := fcheckHarness(t)
	inst.mu.Lock()
	regSess := inst.inboundSessions[0]
	inst.mu.Unlock()

	// The call's own signaling session: answered-call dialog registered by
	// adoption on this session, with an established media pair for its
	// Call-ID.
	ca, cb := net.Pipe()
	go func() { _, _ = io.Copy(io.Discard, cb) }()
	callSess := newInboundFramedSession(ca, cb)
	inst.mu.Lock()
	inst.inboundSessions = append(inst.inboundSessions, callSess)
	inst.mu.Unlock()
	inst.adoptMu.Lock()
	if inst.adoptByCallID == nil {
		inst.adoptByCallID = make(map[string]adoptableSession)
	}
	inst.adoptByCallID["call-during-reg"] = adoptableSession(callSess)
	inst.adoptMu.Unlock()
	pair := &mediaRelayPair{callID: "call-during-reg"}
	pair.markEstablished()
	inst.mu.Lock()
	inst.audioRelays = append(inst.audioRelays, pair)
	inst.mu.Unlock()

	kickKeptLegPings()
	// regSess ping unanswered -> verdict false; callSess ping check-only.
	time.Sleep(400 * time.Millisecond)
	if KeptLegsHealthy() {
		t.Fatalf("FAIL D2: registration kept leg of an in-call relay skipped verdict (instance pair guard)")
	}
	inst.mu.Lock()
	orphaned := false
	for _, s := range inst.orphanSessions {
		if s == regSess {
			orphaned = true
		}
	}
	callOrphaned := false
	for _, s := range inst.orphanSessions {
		if s == callSess {
			callOrphaned = true
		}
	}
	inst.mu.Unlock()
	if !orphaned {
		t.Fatalf("FAIL D2: unanswered registration leg not orphaned during call")
	}
	if callOrphaned {
		t.Fatalf("FAIL D2: the call's own session was failOrphanListen'ed")
	}
}
