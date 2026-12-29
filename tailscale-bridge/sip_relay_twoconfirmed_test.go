package tsbridge

import (
	"net"
	"testing"
	"time"
)

// #1241 twoconfirmed fault 2 (comment 8174004592): while ringing, the old
// connection replaced the new registration again — an ordinary refresh started
// less than 0.5 s before the Wi-Fi change, the guard wrote nothing (the
// preserved setup-dialog leg was skipped silently by the safe filter), the
// line stayed unreachable 56 s, two new calls lost, no missed call shown,
// green dot next to SIP throughout. The preserved ringing leg with an
// unanswered REGISTER in flight must be quarantined exactly like the
// callish/busy skips.

func TestSupersedeQuarantinesRingingSetupDialogOldFlowWithPendingRegister(t *testing.T) {
	inst := &sipRelayInstance{transport: "TLS"}

	oldClient, _ := net.Pipe()
	defer oldClient.Close()
	oldRemote, oldPeer := net.Pipe()
	defer oldRemote.Close()
	oldSess := newInboundFramedSession(oldClient, oldRemote)
	oldSess.owner = inst
	inst.stampFlowSeq(oldSess)

	keepClient, _ := net.Pipe()
	defer keepClient.Close()
	keepRemote, _ := net.Pipe()
	defer keepRemote.Close()
	keepSess := newInboundFramedSession(keepClient, keepRemote)
	keepSess.owner = inst
	inst.stampFlowSeq(keepSess)
	if oldSess.flowSeq.Load() >= keepSess.flowSeq.Load() {
		t.Fatalf("test setup: old flow must be older")
	}

	inst.mu.Lock()
	if inst.sessRegs == nil {
		inst.sessRegs = make(map[*inboundFramedSession]map[string]bool)
	}
	inst.sessRegs[oldSess] = map[string]bool{"lineA@pbx.example": true}
	if inst.regFlows == nil {
		inst.regFlows = make(map[string]*regFlowState)
	}
	inst.regFlows["lineA@pbx.example"] = &regFlowState{sess: keepSess}
	inst.audioRelays = append(inst.audioRelays, &mediaRelayPair{callID: "ring-call-1"})
	inst.inboundSessions = append(inst.inboundSessions, oldSess, keepSess)
	inst.mu.Unlock()
	inst.adoptMu.Lock()
	if inst.setupInviteSess == nil {
		inst.setupInviteSess = make(map[string]*inboundFramedSession)
	}
	inst.setupInviteSess["ring-call-1"] = oldSess
	inst.adoptMu.Unlock()

	if !inst.sessHasSetupCallDialog(oldSess) {
		t.Fatalf("test setup: old flow must carry the ringing setup dialog")
	}
	oldSess.mu.Lock()
	oldSess.regPending = map[string]string{"lineA@pbx.example": "refresh-1"}
	oldSess.mu.Unlock()

	inst.supersedeOldFlows("lineA@pbx.example", keepSess)

	if oldSess.isClosed() {
		t.Fatalf("supersede closed the ringing old flow: the setup leg must be preserved")
	}
	oldSess.mu.Lock()
	quarantined := oldSess.regDead
	oldSess.mu.Unlock()
	if !quarantined {
		t.Fatalf("ringing old flow with pending REGISTER not quarantined (regDead false) (RED on base)")
	}
	_ = oldPeer.SetReadDeadline(time.Now().Add(50 * time.Millisecond))
	buf := make([]byte, 16)
	_, _ = oldPeer.Read(buf)
}
