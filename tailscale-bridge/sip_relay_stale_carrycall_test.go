package tsbridge

import (
	"bufio"
	"context"
	"net"
	"strings"
	"testing"
	"time"
)

// #1241 stale-contact carry-call race (S20 round 2, 29 Dec): the old
// connection carries a live call, so supersedeOldFlows leaves its leg alone,
// while it still holds an unanswered REGISTER for the line in its connection
// buffer. Once a newer flow confirms the registration, the old flow must be
// retired for registration (quarantine) so no further REGISTER travels on it,
// its leg must stay up for the call, and when the PBX answers the late
// REGISTER with success on the old flow the relay must refuse that success to
// the engine so it re-registers promptly instead of leaving the line
// unreachable until the ordinary refresh (45 s on the S20).

func TestSupersedeQuarantinesCarryCallOldFlowWithPendingRegister(t *testing.T) {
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
	inst.inboundSessions = append(inst.inboundSessions, oldSess, keepSess)
	inst.mu.Unlock()

	// live call state on the old flow: an adopted answering connection, plus
	// an unanswered REGISTER in flight
	oldSess.mu.Lock()
	if oldSess.adopted == nil {
		oldSess.adopted = make(map[net.Conn]struct{})
	}
	oldSess.adopted[oldClient] = struct{}{}
	oldSess.regPending = map[string]string{"lineA@pbx.example": "c2"}
	oldSess.mu.Unlock()

	inst.supersedeOldFlows("lineA@pbx.example", keepSess)

	if oldSess.isClosed() {
		t.Fatalf("supersede closed the call-carrying old flow: mid-call switch must keep its leg")
	}
	oldSess.mu.Lock()
	quarantined := oldSess.regDead
	oldSess.mu.Unlock()
	if !quarantined {
		t.Fatalf("carry-call old flow with pending REGISTER not quarantined (regDead false)")
	}
	_ = oldPeer.SetReadDeadline(time.Now().Add(50 * time.Millisecond))
	buf := make([]byte, 16)
	_, _ = oldPeer.Read(buf)
}

func TestNoteRegisterResponseRefusesSupersededLateRegisterSuccess(t *testing.T) {
	inst := &sipRelayInstance{transport: "TLS"}

	oldClient, _ := net.Pipe()
	defer oldClient.Close()
	oldRemote, _ := net.Pipe()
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
	if inst.regFlows == nil {
		inst.regFlows = make(map[string]*regFlowState)
	}
	inst.regFlows["lineA@pbx.example"] = &regFlowState{sess: keepSess}
	inst.mu.Unlock()

	// the PBX accepted the late REGISTER on the old flow with success while
	// the newer flow owns the line
	repl := inst.noteRegisterResponse(oldSess, []byte(staleRegOk("9", "lineA@pbx.example")))
	if repl == nil {
		t.Fatalf("superseded late REGISTER success not refused (RED on base)")
	}
	if !strings.Contains(string(repl), "SIP/2.0 500") {
		t.Fatalf("refusal is not a 500: %s", strings.SplitN(string(repl), "\r\n", 2)[0])
	}
	if !strings.Contains(string(repl), "CSeq: 9 REGISTER") {
		t.Fatalf("refusal lost the transaction: %s", string(repl))
	}
}

// End-to-end wiring: the late success on the old flow must reach the engine as
// the refusal, never as the PBX success.
func TestLateRegisterSuccessRefusedToEngineOnCarryCallOldFlow(t *testing.T) {
	cert, pool := testCAAndLeaf(t)
	addr, accept, closeFn := startTestTlsServer(t, cert)
	defer closeFn()

	inst := staleRegInst(t, addr, pool)
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	oldClient, oldRelay := net.Pipe()
	defer oldClient.Close()
	go inst.handleTlsConnection(ctx, oldRelay, "127.0.0.1:5060")

	r1conn, err := accept()
	if err != nil {
		t.Fatalf("accept r1: %v", err)
	}
	r1 := watchStaleFlow(r1conn)

	go func() { _, _ = oldClient.Write([]byte(staleRegMsg("1", "lineA@pbx.example"))) }()
	select {
	case got := <-r1.frames:
		if !strings.Contains(got, "REGISTER") {
			t.Fatalf("old flow did not carry REGISTER: %s", got)
		}
	case <-time.After(6 * time.Second):
		t.Fatal("timeout waiting old flow REGISTER")
	}
	_, _ = r1conn.Write([]byte(staleRegOk("1", "lineA@pbx.example")))

	// the old flow carries an answered call: an adopted answering connection
	inst.mu.Lock()
	var oldSess *inboundFramedSession
	if n := len(inst.inboundSessions); n > 0 {
		oldSess = inst.inboundSessions[0]
	}
	inst.mu.Unlock()
	if oldSess == nil {
		t.Fatal("no old session")
	}
	oldSess.mu.Lock()
	if oldSess.adopted == nil {
		oldSess.adopted = make(map[net.Conn]struct{})
	}
	oldSess.adopted[oldClient] = struct{}{}
	oldSess.mu.Unlock()

	// an ordinary refresh REGISTER in flight on the old flow, unanswered
	go func() { _, _ = oldClient.Write([]byte(staleRegMsg("2", "lineA@pbx.example"))) }()
	select {
	case got := <-r1.frames:
		if !strings.Contains(got, "CSeq: 2 REGISTER") {
			t.Fatalf("old flow refresh not carried: %s", got)
		}
	case <-time.After(6 * time.Second):
		t.Fatal("timeout waiting old flow refresh REGISTER")
	}

	// network switch: the engine re-registers on a new flow
	newClient, newRelay := net.Pipe()
	defer newClient.Close()
	go inst.handleTlsConnection(ctx, newRelay, "127.0.0.1:5060")
	r2conn, err := accept()
	if err != nil {
		t.Fatalf("accept r2: %v", err)
	}
	r2 := watchStaleFlow(r2conn)
	go func() { _, _ = newClient.Write([]byte(staleRegMsg("3", "lineA@pbx.example"))) }()
	select {
	case got := <-r2.frames:
		if !strings.Contains(got, "REGISTER") {
			t.Fatalf("new flow did not carry REGISTER: %s", got)
		}
	case <-time.After(6 * time.Second):
		t.Fatal("timeout waiting new flow REGISTER")
	}
	_, _ = r2conn.Write([]byte(staleRegOk("3", "lineA@pbx.example")))

	// wait until the newer flow's confirmation has been processed before the
	// late old-flow success arrives, so the supersede has happened
	deadlineWait := time.Now().Add(5 * time.Second)
	readerWait := bufio.NewReader(newClient)
	for time.Now().Before(deadlineWait) {
		_ = newClient.SetReadDeadline(time.Now().Add(300 * time.Millisecond))
		frame, rerr := readSipTcpFrame(readerWait)
		if rerr == nil && strings.Contains(string(frame), "CSeq: 3 REGISTER") && strings.Contains(string(frame), "200 OK") {
			break
		}
	}
	inst.mu.Lock()
	rsWait := inst.regFlows["lineA@pbx.example"]
	inst.mu.Unlock()
	if rsWait == nil || rsWait.sess == nil || rsWait.sess == oldSess {
		t.Fatalf("new flow confirmation not processed before late success")
	}

	// the PBX answers the late refresh on the old flow with success
	_, _ = r1conn.Write([]byte(staleRegOk("2", "lineA@pbx.example")))

	deadline := time.Now().Add(5 * time.Second)
	var got500 bool
	var got200 bool
	reader := bufio.NewReader(oldClient)
	for time.Now().Before(deadline) {
		_ = oldClient.SetReadDeadline(time.Now().Add(500 * time.Millisecond))
		frame, err := readSipTcpFrame(reader)
		if err != nil {
			continue
		}
		s := string(frame)
		if strings.Contains(s, "CSeq: 2 REGISTER") {
			if strings.Contains(s, "SIP/2.0 500") {
				got500 = true
			} else if strings.Contains(s, "SIP/2.0 200") {
				got200 = true
			}
		}
		if got500 {
			break
		}
	}
	if got200 {
		t.Fatalf("late REGISTER success forwarded to the engine as success (RED on base)")
	}
	if !got500 {
		t.Fatalf("late REGISTER success not refused to the engine")
	}
	// the owed registration must be sent at once on the newer flow
	select {
	case got := <-r2.frames:
		if !strings.Contains(got, "REGISTER") || !strings.Contains(got, "owed1") {
			t.Fatalf("owed registration not sent on the newer flow: %s", strings.SplitN(got, "\r\n", 2)[0])
		}
	case <-time.After(3 * time.Second):
		t.Fatalf("owed registration never reached the newer flow (RED on base)")
	}
}
