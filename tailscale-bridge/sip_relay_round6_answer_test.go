package tsbridge

import (
	"bufio"
	"context"
	"net"
	"strings"
	"testing"
	"time"
)

// #1241 round 6 (S20 29 Dec): the old Wi-Fi remote leg dies at the same moment
// the engine's answer is adopted onto the request's session. close() must not
// tear the just-adopted answering connection within milliseconds of the
// adoption log (the inbound pump's remote-read-error branch closes every
// adopted conn), and serveAdoptedOutbound's writeRemote failure must not reset
// the answering conn immediately either: the engine's INVITE server
// transaction keeps its answer connection instead of ending the call Error
// within 10 ms.

func TestRound6AdoptedAnswerConnSurvivesOldLegDeath(t *testing.T) {
	inst := &sipRelayInstance{transport: "TLS"}
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	oldClient, _ := net.Pipe()
	defer oldClient.Close()
	oldRemote, oldPeer := net.Pipe()
	defer oldRemote.Close()
	oldSess := newInboundFramedSession(oldClient, oldRemote)
	oldSess.owner = inst
	inst.stampFlowSeq(oldSess)

	invite := "INVITE sip:u@127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TLS 10.9.9.9:5061;branch=z9hG4bK-r6inv1\r\n" +
		"From: <sip:pbx@10.9.9.9>;tag=p1\r\nTo: <sip:u@127.0.0.1>\r\n" +
		"Call-ID: r6-call-1\r\nCSeq: 1 INVITE\r\n" +
		"Contact: <sip:pbx@10.9.9.9:5061;transport=tls>\r\nContent-Length: 0\r\n\r\n"
	inst.registerInboundAdoption(oldSess, []byte(invite))

	ans := "SIP/2.0 200 OK\r\n" +
		"Via: SIP/2.0/TLS 10.9.9.9:5061;branch=z9hG4bK-r6inv1\r\n" +
		"From: <sip:pbx@10.9.9.9>;tag=p1\r\nTo: <sip:u@127.0.0.1>;tag=e1\r\n" +
		"Call-ID: r6-call-1\r\nCSeq: 1 INVITE\r\nContent-Length: 0\r\n\r\n"

	ansClient, ansRelay := net.Pipe()
	defer ansClient.Close()
	oldSess.holdServedAnswer(ansRelay)
	if !oldSess.adoptClient(ansRelay) {
		t.Fatalf("adoptClient refused the answering conn")
	}
	done := make(chan struct{})
	go func() {
		defer close(done)
		inst.serveAdoptedOutbound(ctx, oldSess, ansRelay, bufio.NewReader(ansRelay), []byte(ans), "127.0.0.1:5060")
	}()
	// the answer reaches the request's remote leg
	oldPeer.SetReadDeadline(time.Now().Add(3 * time.Second))
	rb := make([]byte, 4096)
	n, err := oldPeer.Read(rb)
	if err != nil || !strings.Contains(string(rb[:n]), "200 OK") {
		t.Fatalf("adopted answer never reached the request's remote leg: %v %q", err, string(rb[:n]))
	}
	// old Wi-Fi leg death racing the adoption: the inbound pump's remote-error
	// branch closes the session exactly now
	oldSess.close()
	if !oldSess.isClosed() {
		t.Fatalf("session not closed by the simulated leg death")
	}
	ansRelay.SetReadDeadline(time.Now().Add(300 * time.Millisecond))
	buf := make([]byte, 64)
	_, rerr := ansRelay.Read(buf)
	if rerr == nil {
		t.Fatalf("answering conn unexpectedly readable-closed data")
	}
	if ne, ok := rerr.(net.Error); !ok || !ne.Timeout() {
		t.Fatalf("close() tore the just-adopted answering conn (RED on base): %v", rerr)
	}
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatalf("serveAdoptedOutbound did not end")
	}
}
