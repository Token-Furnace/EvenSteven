package tsbridge

import (
	"bufio"
	"context"
	"net"
	"testing"
	"time"
)

// #1619: the remote leg dies under an open ringing INVITE (no 2xx yet). The
// relay must keep the setup-dialog session's engine conns open under the open
// INVITE transaction — closing them DISCONNECTs the SDK's SIP channel and arms
// belle-sip's ist call-repair timer (32*T1 = 16 s) that ends the unanswered
// ringing call by itself. A plain registration leg keeps today's fail-closed
// teardown.

func TestRemoteDeathKeepsRingingSetupDialogEngineConn(t *testing.T) {
	inst := &sipRelayInstance{transport: "TLS"}
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	oldClient, oldPeer := net.Pipe()
	defer oldClient.Close()
	oldRemote, remotePeer := net.Pipe()
	defer oldRemote.Close()
	oldSess := newInboundFramedSession(oldClient, oldRemote)
	oldSess.owner = inst
	inst.stampFlowSeq(oldSess)
	inst.mu.Lock()
	inst.audioRelays = append(inst.audioRelays, &mediaRelayPair{callID: "ring1619"})
	inst.inboundSessions = append(inst.inboundSessions, oldSess)
	inst.mu.Unlock()
	inst.adoptMu.Lock()
	if inst.setupInviteSess == nil {
		inst.setupInviteSess = make(map[string]*inboundFramedSession)
	}
	inst.setupInviteSess["ring1619"] = oldSess
	inst.adoptMu.Unlock()
	if !inst.sessHasSetupCallDialog(oldSess) {
		t.Fatalf("test setup: old flow must carry the ringing setup dialog")
	}

	go inst.serveFramedSession(ctx, oldSess, oldClient, bufio.NewReader(oldClient), nil, "127.0.0.1:5060")

	// remote leg dies under the open ringing INVITE
	_ = remotePeer.Close()
	time.Sleep(200 * time.Millisecond)
	if oldSess.isClosed() {
		t.Fatalf("setup-call session closed on remote death (RED on base)")
	}
	if _, werr := oldPeer.Write([]byte("PING\r\n\r\n")); werr != nil {
		t.Fatalf("engine conn not writable: %v", werr)
	}
}
