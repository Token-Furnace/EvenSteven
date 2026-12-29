package tsbridge

import (
	"bufio"
	"context"
	"net"
	"strings"
	"testing"
	"time"
)

// #1618 reviewer finding (head dad8f63bf): rerouteCallEndViaLiveLeg must never
// send a call-ending BYE/CANCEL across accounts or servers, and must never
// report success it did not earn. Delivery is bound to the original line AND
// server: only the confirmed registration flow of the frame's own From-URI AOR
// (line@server) may take the frame. Unknown line, dead flow or failed write
// fails closed: nothing is sent, the call returns false.

const rbInvite = "INVITE sip:lineA@pbx.example SIP/2.0\r\n" +
	"Via: SIP/2.0/TLS 10.9.9.9:5061;branch=z9hG4bK-rbinv\r\n" +
	"From: <sip:carol@elsewhere.example>;tag=c1\r\nTo: <sip:lineA@pbx.example>\r\n" +
	"Call-ID: rb-call-1\r\nCSeq: 1 INVITE\r\n" +
	"Contact: <sip:carol@elsewhere.example:5061;transport=tls>\r\nContent-Length: 0\r\n\r\n"

// hang-up BYE whose To is a remote party on another server: the original line
// is the From URI lineA@pbx.example.
const rbByeRemoteTo = "BYE sip:carol@elsewhere.example SIP/2.0\r\n" +
	"Via: SIP/2.0/TLS 127.0.0.1:5061;branch=z9hG4bK-rbxbye\r\n" +
	"From: <sip:lineA@pbx.example>;tag=e1\r\nTo: <sip:carol@elsewhere.example>;tag=c1\r\n" +
	"Call-ID: rb-call-1\r\nCSeq: 2 BYE\r\nContent-Length: 0\r\n\r\n"

const rbCancel = "CANCEL sip:carol@elsewhere.example SIP/2.0\r\n" +
	"Via: SIP/2.0/TLS 127.0.0.1:5061;branch=z9hG4bK-rbxcancel\r\n" +
	"From: <sip:lineA@pbx.example>;tag=e1\r\nTo: <sip:carol@elsewhere.example>;tag=c1\r\n" +
	"Call-ID: rb-call-2\r\nCSeq: 1 CANCEL\r\nContent-Length: 0\r\n\r\n"

const rbInvite2 = "INVITE sip:lineA@pbx.example SIP/2.0\r\n" +
	"Via: SIP/2.0/TLS 10.9.9.9:5061;branch=z9hG4bK-rbinv2\r\n" +
	"From: <sip:carol@elsewhere.example>;tag=c1\r\nTo: <sip:lineA@pbx.example>\r\n" +
	"Call-ID: rb-call-2\r\nCSeq: 1 INVITE\r\n" +
	"Contact: <sip:carol@elsewhere.example:5061;transport=tls>\r\nContent-Length: 0\r\n\r\n"

const saCancel = "CANCEL sip:pbx@10.9.9.9:5061 SIP/2.0\r\n" +
	"Via: SIP/2.0/TLS 127.0.0.1:5061;branch=z9hG4bK-sacancel\r\n" +
	"From: <sip:lineA@pbx.example>;tag=e1\r\nTo: <sip:pbx@10.9.9.9>;tag=p1\r\n" +
	"Call-ID: sa-call-1\r\nCSeq: 1 CANCEL\r\nContent-Length: 0\r\n\r\n"

// readPeerFrameAbsent fails the test when any frame arrives on conn within ms.
func readPeerFrameAbsent(t *testing.T, conn net.Conn, ms int) {
	t.Helper()
	_ = conn.SetReadDeadline(time.Now().Add(time.Duration(ms) * time.Millisecond))
	reader := bufio.NewReader(conn)
	frame, err := readSipTcpFrame(reader)
	if err == nil && len(frame) > 0 {
		t.Fatalf("cross-delivery: unexpected frame reached an unrelated peer: %s", truncateFrame(frame))
	}
}

// rerouteAsync runs the reroute off the test goroutine: net.Pipe remotes are
// synchronous, the write only completes once the peer reads, so the caller reads
// the peers while the reroute blocks in its write.
func rerouteAsync(inst *sipRelayInstance, sess *inboundFramedSession, frame []byte) <-chan bool {
	ch := make(chan bool, 1)
	go func() {
		ch <- inst.rerouteCallEndViaLiveLeg(sess, frame)
	}()
	return ch
}

func truncateFrame(b []byte) string {
	s := string(b)
	if len(s) > 120 {
		return s[:120] + "..."
	}
	return s
}

// fakeFlowSession builds a session registered as the confirmed flow of aor with
// a live remote leg; its peer side is returned.
func fakeFlowSession(inst *sipRelayInstance, aor string) (*inboundFramedSession, net.Conn) {
	client, _ := net.Pipe()
	remote, peer := net.Pipe()
	sess := newInboundFramedSession(client, remote)
	sess.owner = inst
	inst.stampFlowSeq(sess)
	inst.trackInboundSession(sess)
	inst.mu.Lock()
	if inst.regFlows == nil {
		inst.regFlows = make(map[string]*regFlowState)
	}
	inst.regFlows[aor] = &regFlowState{sess: sess}
	inst.mu.Unlock()
	return sess, peer
}

// callSessionWithAdoption binds callSess as the dialog owner of callID like the
// inbound INVITE path does.
func callSessionWithAdoption(inst *sipRelayInstance, callID string, invite []byte) *inboundFramedSession {
	client, _ := net.Pipe()
	remote, _ := net.Pipe()
	sess := newInboundFramedSession(client, remote)
	sess.owner = inst
	inst.stampFlowSeq(sess)
	inst.registerInboundAdoption(sess, invite)
	return sess
}

func rbInst() *sipRelayInstance {
	return &sipRelayInstance{transport: "TLS"}
}

// Two-server negative: lineA@pbx.example hangs up its call with a BYE whose To
// is a remote party on another server. Another line registered on a different
// server is live on the instance; it must never receive the hang-up, and the
// reroute must not claim success through it.
func TestRerouteCallEndByeTwoServerNegative(t *testing.T) {
	inst := rbInst()
	// the other server's flow is tracked first: a defective arbitrary fallback
	// would grab it before the line's own flow and misdeliver across servers.
	flowOther, peerOther := fakeFlowSession(inst, "lineB@other.example")
	defer peerOther.Close()
	flowA, peerA := fakeFlowSession(inst, "lineA@pbx.example")
	defer peerA.Close()
	defer flowA.close()
	defer flowOther.close()

	callSess := callSessionWithAdoption(inst, "rb-call-1", []byte(rbInvite))

	ch := rerouteAsync(inst, callSess, []byte(rbByeRemoteTo))
	if f := readPeerFrame(t, peerA, "BYE"); f == "" || !strings.Contains(f, "CSeq: 2 BYE") {
		t.Fatalf("bound flow never received the hang-up BYE")
	}
	readPeerFrameAbsent(t, peerOther, 400)
	select {
	case got := <-ch:
		if !got {
			t.Fatalf("same-line hang-up reroute failed closed although the line's live flow exists")
		}
	case <-time.After(5 * time.Second):
		t.Fatalf("reroute never returned")
	}
}

// Two-account negative, same server: lineA's flow is dead, lineB (another
// account on pbx.example) is live. The hang-up must fail closed: no cross-account
// send to lineB's flow, no false success.
func TestRerouteCallEndByeTwoAccountNegativeFailClosed(t *testing.T) {
	inst := rbInst()
	flowA, peerA := fakeFlowSession(inst, "lineA@pbx.example")
	defer peerA.Close()
	flowB, peerB := fakeFlowSession(inst, "lineB@pbx.example")
	defer peerB.Close()
	flowA.close() // the line's own flow died with the leg
	defer flowB.close()

	callSess := callSessionWithAdoption(inst, "rb-call-1", []byte(rbInvite))

	ch := rerouteAsync(inst, callSess, []byte(rbByeRemoteTo))
	readPeerFrameAbsent(t, peerA, 300)
	readPeerFrameAbsent(t, peerB, 400)
	select {
	case got := <-ch:
		if got {
			t.Fatalf("false success: reroute claimed delivery with the line's flow dead")
		}
	case <-time.After(5 * time.Second):
		t.Fatalf("reroute never returned")
	}
}

// Unknown line: the From AOR has no registration flow on this relay at all.
// Fail closed even though other accounts' flows are live.
func TestRerouteCallEndByeUnknownLineFailClosed(t *testing.T) {
	inst := rbInst()
	flowB, peerB := fakeFlowSession(inst, "lineB@pbx.example")
	defer peerB.Close()
	defer flowB.close()

	callSess := callSessionWithAdoption(inst, "rb-call-1", []byte(rbInvite))
	unknownBye := strings.Replace(rbByeRemoteTo, "sip:lineA@pbx.example>;tag=e1", "sip:ghost@pbx.example>;tag=e1", 1)

	ch := rerouteAsync(inst, callSess, []byte(unknownBye))
	readPeerFrameAbsent(t, peerB, 400)
	select {
	case got := <-ch:
		if got {
			t.Fatalf("false success: reroute claimed delivery for an unregistered line")
		}
	case <-time.After(5 * time.Second):
		t.Fatalf("reroute never returned")
	}
}

// Same-line success for CANCEL through the live leg of the line's flow, with a
// live other-server flow that must stay untouched.
func TestRerouteCallEndCancelSameLineSuccessBound(t *testing.T) {
	inst := rbInst()
	flowA, peerA := fakeFlowSession(inst, "lineA@pbx.example")
	defer peerA.Close()
	flowOther, peerOther := fakeFlowSession(inst, "lineB@other.example")
	defer peerOther.Close()
	defer flowA.close()
	defer flowOther.close()

	callSess := callSessionWithAdoption(inst, "rb-call-2", []byte(rbInvite2))

	ch := rerouteAsync(inst, callSess, []byte(rbCancel))
	if f := readPeerFrame(t, peerA, "CANCEL"); f == "" || !strings.Contains(f, "CSeq: 1 CANCEL") {
		t.Fatalf("bound flow never received the CANCEL")
	}
	readPeerFrameAbsent(t, peerOther, 400)
	select {
	case got := <-ch:
		if !got {
			t.Fatalf("same-line CANCEL reroute failed closed although the line's live flow exists")
		}
	case <-time.After(5 * time.Second):
		t.Fatalf("reroute never returned")
	}
}

// Live-leg control for CANCEL: the own remote leg is still up, the CANCEL must
// reach the peer over the call's own leg exactly like the BYE control; the
// reroute must not fire (the write succeeds on the own leg).
func TestServedAnswerLiveRemoteHangupCancelControl(t *testing.T) {
	inst := saInst()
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
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	done := make(chan struct{})
	go func() {
		defer close(done)
		inst.serveAdoptedOutbound(ctx, oldSess, ansRelay, bufio.NewReader(ansRelay), []byte(saAnswer), "127.0.0.1:5060")
	}()
	if got := readPeerFrame(t, oldPeer, "200 OK"); got == "" {
		t.Fatalf("adopted answer never reached the request's remote leg")
	}
	if _, err := ansClient.Write([]byte(saCancel)); err != nil {
		t.Fatalf("CANCEL write on adopted leg: %v", err)
	}
	got := readPeerFrame(t, oldPeer, "CANCEL")
	if got == "" || !strings.Contains(got, "CSeq: 1 CANCEL") {
		t.Fatalf("control: hang-up CANCEL lost on the live leg")
	}
	_ = ansClient.Close()
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatalf("serveAdoptedOutbound did not end")
	}
}

// Cross-dialog guard: a BYE whose Call-ID belongs to another session's dialog
// must never borrow this session's hang-up delivery.
func TestRerouteCallEndByeCrossDialogRefused(t *testing.T) {
	inst := rbInst()
	flowA, peerA := fakeFlowSession(inst, "lineA@pbx.example")
	defer peerA.Close()
	defer flowA.close()

	callSessionWithAdoption(inst, "rb-call-1", []byte(rbInvite))
	callSess := callSessionWithAdoption(inst, "rb-call-9", []byte(strings.Replace(rbInvite, "rb-call-1", "rb-call-9", 1)))

	ch := rerouteAsync(inst, callSess, []byte(rbByeRemoteTo))
	readPeerFrameAbsent(t, peerA, 400)
	select {
	case got := <-ch:
		if got {
			t.Fatalf("cross-dialog reroute must fail closed")
		}
	case <-time.After(5 * time.Second):
		t.Fatalf("reroute never returned")
	}
}
