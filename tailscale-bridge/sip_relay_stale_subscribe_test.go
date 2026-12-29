package tsbridge

import (
	"net"
	"testing"
	"time"
)

// #1241 second cause review F1: a live non-INVITE dialog (MWI/SUBSCRIBE)
// adoption on the old flow must keep its leg when a newer flow confirms the
// line's registration — supersede must not reset it mid-switch.

func TestSupersedeKeepsLiveSubscribeLeg(t *testing.T) {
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
	inst.mu.Unlock()

	subscribe := "SUBSCRIBE sip:127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bKsub1\r\n" +
		"From: <sip:lineA@pbx.example>;tag=1\r\n" +
		"To: <sip:lineA@pbx.example>\r\n" +
		"Call-ID: sub-dialog-1\r\n" +
		"CSeq: 1 SUBSCRIBE\r\n" +
		"Contact: <sip:lineA@127.0.0.1:5060;transport=tcp>\r\n" +
		"Content-Length: 0\r\n\r\n"
	inst.registerInboundAdoption(oldSess, []byte(subscribe))

	inst.mu.Lock()
	inst.inboundSessions = append(inst.inboundSessions, oldSess, keepSess)
	inst.mu.Unlock()

	inst.supersedeOldFlows("lineA@pbx.example", keepSess)

	if oldSess.isClosed() {
		t.Fatalf("supersede closed the old flow despite the live SUBSCRIBE adoption")
	}
	// the kept leg stays usable
	_ = oldPeer.SetReadDeadline(time.Now().Add(50 * time.Millisecond))
	buf := make([]byte, 16)
	_, _ = oldPeer.Read(buf)
}
