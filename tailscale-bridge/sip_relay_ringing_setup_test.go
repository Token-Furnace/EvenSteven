package tsbridge

import (
	"io"
	"net"
	"testing"
	"time"
)

// #1241/#1282 RINGING contract: a call still in setup (INVITE delivered, no
// 2xx yet) must never be failOrphanListen'ed by the F kept-leg failure branch.
// Its signaling session is check-only exactly like an established call leg: an
// unanswered CRLF ping on the ringing call's own session must not close the
// engine conn under the open INVITE (the observed S20 Error [in] register+2.5s
// shape). The registration kept legs sharing the relay keep their verdict.
func TestRingingSetupCallLegCheckOnlyNeverOrphaned(t *testing.T) {
	old := crlfPingWindow
	crlfPingWindow = 300 * time.Millisecond
	defer func() { crlfPingWindow = old }()

	inst, remote := fcheckHarness(t)
	inst.mu.Lock()
	regSess := inst.inboundSessions[0]
	inst.mu.Unlock()

	// A ringing incoming call on its own signaling session: INVITE registered
	// inbound by adoption on this session, media pair for its Call-ID present
	// but NOT established (no 2xx yet).
	ca, cb := net.Pipe()
	go func() { _, _ = io.Copy(io.Discard, cb) }()
	callSess := newInboundFramedSession(ca, cb)
	inst.mu.Lock()
	inst.inboundSessions = append(inst.inboundSessions, callSess)
	inst.mu.Unlock()

	invite := "INVITE sip:u1@127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-ring1\r\n" +
		"From: <sip:pbx@127.0.0.1>;tag=p1\r\n" +
		"To: <sip:u1@127.0.0.1>\r\n" +
		"Call-ID: ring-call-1\r\n" +
		"CSeq: 1 INVITE\r\n" +
		"Contact: <sip:u1@127.0.0.1>;xev=" + orphanTestToken + "\r\n" +
		"Content-Length: 0\r\n\r\n"
	inst.registerInboundAdoption(callSess, []byte(invite))

	pair := &mediaRelayPair{callID: "ring-call-1"}
	inst.mu.Lock()
	inst.audioRelays = append(inst.audioRelays, pair)
	inst.mu.Unlock()

	kickKeptLegPings()
	// Answer the registration leg's ping from the far side so only the
	// ringing call's own session stays unanswered.
	time.Sleep(150 * time.Millisecond)
	if remote != nil {
		_, _ = remote.Write([]byte("\r\n"))
	}
	time.Sleep(400 * time.Millisecond)
	if !KeptLegsHealthy() {
		t.Fatalf("FAIL RINGING: answered registration leg reported unhealthy beside ringing call")
	}
	inst.mu.Lock()
	callOrphaned := false
	regOrphaned := false
	for _, s := range inst.orphanSessions {
		if s == callSess {
			callOrphaned = true
		}
		if s == regSess {
			regOrphaned = true
		}
	}
	inst.mu.Unlock()
	if regOrphaned {
		t.Fatalf("FAIL RINGING: answered registration leg was orphaned beside ringing call")
	}
	if callOrphaned {
		t.Fatalf("FAIL RINGING: ringing setup call leg was failOrphanListen'ed under open INVITE")
	}
	callSess.mu.Lock()
	clientClosed := callSess.closed
	callSess.mu.Unlock()
	if clientClosed {
		t.Fatalf("FAIL RINGING: ringing call session closed under open INVITE")
	}
}

// failOrphanListen itself must refuse to orphan a setup call leg even when
// called directly (failure-branch path guard).
func TestRingingSetupCallLegFailOrphanListenRefuses(t *testing.T) {
	inst, _ := fcheckHarness(t)
	ca, cb := net.Pipe()
	go func() { _, _ = io.Copy(io.Discard, cb) }()
	callSess := newInboundFramedSession(ca, cb)
	inst.mu.Lock()
	inst.inboundSessions = append(inst.inboundSessions, callSess)
	inst.mu.Unlock()
	invite := "INVITE sip:u1@127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-ring2\r\n" +
		"From: <sip:pbx@127.0.0.1>;tag=p1\r\n" +
		"To: <sip:u1@127.0.0.1>\r\n" +
		"Call-ID: ring-call-2\r\n" +
		"CSeq: 1 INVITE\r\n" +
		"Contact: <sip:u1@127.0.0.1>;xev=" + orphanTestToken + "\r\n" +
		"Content-Length: 0\r\n\r\n"
	inst.registerInboundAdoption(callSess, []byte(invite))
	pair := &mediaRelayPair{callID: "ring-call-2"}
	inst.mu.Lock()
	inst.audioRelays = append(inst.audioRelays, pair)
	inst.mu.Unlock()

	inst.failOrphanListen(callSess)
	inst.mu.Lock()
	callOrphaned := false
	for _, s := range inst.orphanSessions {
		if s == callSess {
			callOrphaned = true
		}
	}
	inst.mu.Unlock()
	if callOrphaned {
		t.Fatalf("FAIL RINGING-direct: failOrphanListen orphaned ringing setup call leg")
	}
}
