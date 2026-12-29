package tsbridge

import (
	"bufio"
	"context"
	"net"
	"strings"
	"testing"
	"time"
)

// #1618 servedAnswer hangup loss: the old Wi-Fi leg dies mid-dialog while the
// answered call's signaling travels on the adopted answering connection
// (servedAnswer path). The hang-up BYE on that adopted leg must still reach the
// peer through the live leg; the live-leg control (remote still up) must stay
// green.

const saInvite = "INVITE sip:lineA@pbx.example SIP/2.0\r\n" +
	"Via: SIP/2.0/TLS 10.9.9.9:5061;branch=z9hG4bK-sainv\r\n" +
	"From: <sip:pbx@10.9.9.9>;tag=p1\r\nTo: <sip:lineA@pbx.example>\r\n" +
	"Call-ID: sa-call-1\r\nCSeq: 1 INVITE\r\n" +
	"Contact: <sip:pbx@10.9.9.9:5061;transport=tls>\r\nContent-Length: 0\r\n\r\n"

const saAnswer = "SIP/2.0 200 OK\r\n" +
	"Via: SIP/2.0/TLS 10.9.9.9:5061;branch=z9hG4bK-sainv\r\n" +
	"From: <sip:pbx@10.9.9.9>;tag=p1\r\nTo: <sip:lineA@pbx.example>;tag=e1\r\n" +
	"Call-ID: sa-call-1\r\nCSeq: 1 INVITE\r\nContent-Length: 0\r\n\r\n"

const saBye = "BYE sip:pbx@10.9.9.9:5061 SIP/2.0\r\n" +
	"Via: SIP/2.0/TLS 127.0.0.1:5061;branch=z9hG4bK-sabye\r\n" +
	"From: <sip:lineA@pbx.example>;tag=e1\r\nTo: <sip:pbx@10.9.9.9>;tag=p1\r\n" +
	"Call-ID: sa-call-1\r\nCSeq: 2 BYE\r\nContent-Length: 0\r\n\r\n"

// readPeerFrame waits for a frame containing want on conn (fake peer side).
func readPeerFrame(t *testing.T, conn net.Conn, want string) string {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	reader := bufio.NewReader(conn)
	for time.Now().Before(deadline) {
		_ = conn.SetReadDeadline(time.Now().Add(500 * time.Millisecond))
		frame, err := readSipTcpFrame(reader)
		if err != nil {
			continue
		}
		if strings.Contains(string(frame), want) {
			return string(frame)
		}
	}
	return ""
}

func saInst() *sipRelayInstance {
	return &sipRelayInstance{transport: "TLS"}
}

// Defect: fake remote adopted leg transport dead mid-dialog; the servedAnswer
// path (adopted answering conn pump) must still get the hang-up BYE to the peer
// via the live leg.
func TestServedAnswerDeadRemoteHangupByeReachesPeerViaLiveLeg(t *testing.T) {
	inst := saInst()
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	oldClient, _ := net.Pipe()
	defer oldClient.Close()
	oldRemote, oldPeer := net.Pipe()
	defer oldRemote.Close()
	oldSess := newInboundFramedSession(oldClient, oldRemote)
	oldSess.owner = inst
	inst.stampFlowSeq(oldSess)
	inst.registerInboundAdoption(oldSess, []byte(saInvite))

	ansClient, ansRelay := net.Pipe()
	defer ansClient.Close()
	oldSess.holdServedAnswer(ansRelay)
	if !oldSess.adoptClient(ansRelay) {
		t.Fatalf("adoptClient refused the answering conn")
	}
	done := make(chan struct{})
	go func() {
		defer close(done)
		inst.serveAdoptedOutbound(ctx, oldSess, ansRelay, bufio.NewReader(ansRelay), []byte(saAnswer), "127.0.0.1:5060")
	}()
	if got := readPeerFrame(t, oldPeer, "200 OK"); got == "" {
		t.Fatalf("adopted answer never reached the request's remote leg")
	}

	// live leg: the newer registration flow, remote still up
	keepClient, _ := net.Pipe()
	defer keepClient.Close()
	keepRemote, keepPeer := net.Pipe()
	defer keepRemote.Close()
	keepSess := newInboundFramedSession(keepClient, keepRemote)
	keepSess.owner = inst
	inst.stampFlowSeq(keepSess)
	inst.trackInboundSession(keepSess)
	inst.mu.Lock()
	if inst.regFlows == nil {
		inst.regFlows = make(map[string]*regFlowState)
	}
	inst.regFlows["lineA@pbx.example"] = &regFlowState{sess: keepSess}
	inst.mu.Unlock()

	// mid-dialog: the fake remote adopted leg transport dies at the switch
	_ = oldRemote.Close()
	oldSess.close()
	if !oldSess.isClosed() {
		t.Fatalf("session not closed by the simulated leg death")
	}

	// engine hangs up: BYE on the adopted answering conn (servedAnswer path)
	if _, err := ansClient.Write([]byte(saBye)); err != nil {
		t.Fatalf("BYE write on adopted leg: %v", err)
	}
	_ = ansClient.Close()

	// the hang-up must reach the peer via the live leg
	got := readPeerFrame(t, keepPeer, "BYE")
	if got == "" {
		t.Fatalf("RED #1618: hang-up BYE never reached the peer via the live leg (lost on the dead adopted leg)")
	}
	if !strings.Contains(got, "CSeq: 2 BYE") {
		t.Fatalf("peer BYE lost its transaction: %s", got)
	}
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatalf("serveAdoptedOutbound did not end")
	}
}

// Control: same hang-up with the remote leg still live reaches the peer over
// the call's own leg; must stay green.
func TestServedAnswerLiveRemoteHangupByeControl(t *testing.T) {
	inst := saInst()
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	oldClient, _ := net.Pipe()
	defer oldClient.Close()
	oldRemote, oldPeer := net.Pipe()
	defer oldRemote.Close()
	oldSess := newInboundFramedSession(oldClient, oldRemote)
	oldSess.owner = inst
	inst.stampFlowSeq(oldSess)
	inst.registerInboundAdoption(oldSess, []byte(saInvite))

	ansClient, ansRelay := net.Pipe()
	defer ansClient.Close()
	oldSess.holdServedAnswer(ansRelay)
	if !oldSess.adoptClient(ansRelay) {
		t.Fatalf("adoptClient refused the answering conn")
	}
	done := make(chan struct{})
	go func() {
		defer close(done)
		inst.serveAdoptedOutbound(ctx, oldSess, ansRelay, bufio.NewReader(ansRelay), []byte(saAnswer), "127.0.0.1:5060")
	}()
	if got := readPeerFrame(t, oldPeer, "200 OK"); got == "" {
		t.Fatalf("adopted answer never reached the request's remote leg")
	}
	if _, err := ansClient.Write([]byte(saBye)); err != nil {
		t.Fatalf("BYE write on adopted leg: %v", err)
	}
	got := readPeerFrame(t, oldPeer, "BYE")
	if got == "" || !strings.Contains(got, "CSeq: 2 BYE") {
		t.Fatalf("control: hang-up BYE lost on the live leg")
	}
	_ = ansClient.Close()
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatalf("serveAdoptedOutbound did not end")
	}
}
