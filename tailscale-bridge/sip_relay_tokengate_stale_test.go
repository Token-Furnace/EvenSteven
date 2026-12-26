package tsbridge

import (
	"fmt"
	"net"
	"strings"
	"testing"
	"time"
)

// #1282 token-gate stale-token re-dial check (trace (b)): after the relay
// token rotates (instance recreation during an outage), a re-dialed loopback
// conn presenting the stale pre-outage token must be refused with the
// `SIP relay rejected unauthenticated peer` log (the capture discriminator the
// trace asks the netlab leg to grep) while a conn presenting the current token
// authenticates. The refusal is the gate's by-design integrity line; the
// ringing-call contract is pinned separately (setup legs are check-only, so
// the refused re-dial conn is never the call's own signaling session).
func TestTokenGateStaleTokenRedialRefusedFreshAccepted(t *testing.T) {
	sc, _ := installTestCallbacks(t)
	inst, _ := fcheckHarness(t)

	// Simulate relay recreation rotating the token while the gate stays armed.
	inst.mu.Lock()
	inst.authToken = "rotated0000000000000000000000000000"
	inst.mu.Unlock()

	relayAddr := fmt.Sprintf("127.0.0.1:%d", inst.localPort)

	stale := "REGISTER sip:u1@127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-stale1\r\n" +
		"From: <sip:u1@127.0.0.1>;tag=u1\r\nTo: <sip:u1@127.0.0.1>\r\n" +
		"Call-ID: stale-reg-1\r\nCSeq: 1 REGISTER\r\n" +
		"Contact: <sip:u1@127.0.0.1>;xev=" + orphanTestToken + "\r\n" +
		"Content-Length: 0\r\n\r\n"
	conn, err := net.Dial("tcp", relayAddr)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	_, _ = conn.Write([]byte(stale))
	_ = conn.SetReadDeadline(time.Now().Add(2 * time.Second))
	buf := make([]byte, 64)
	if _, rerr := conn.Read(buf); rerr == nil {
		t.Fatalf("FAIL tokengate-stale: stale-token conn was not closed")
	}
	all := sc.allLogs()
	if !strings.Contains(all, "SIP relay rejected unauthenticated peer") {
		t.Fatalf("FAIL tokengate-stale: stale-token refusal log missing, logs:\n%s", all)
	}

	sc2, _ := installTestCallbacks(t)
	fresh := "REGISTER sip:u1@127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-fresh1\r\n" +
		"From: <sip:u1@127.0.0.1>;tag=u1\r\nTo: <sip:u1@127.0.0.1>\r\n" +
		"Call-ID: fresh-reg-1\r\nCSeq: 1 REGISTER\r\n" +
		"Contact: <sip:u1@127.0.0.1>;xev=rotated0000000000000000000000000000\r\n" +
		"Content-Length: 0\r\n\r\n"
	conn2, err := net.Dial("tcp", relayAddr)
	if err != nil {
		t.Fatal(err)
	}
	defer conn2.Close()
	_, _ = conn2.Write([]byte(fresh))
	time.Sleep(300 * time.Millisecond)
	if strings.Contains(sc2.allLogs(), "SIP relay rejected unauthenticated peer") {
		t.Fatalf("FAIL tokengate-stale: fresh-token re-dial refused: %s", sc2.allLogs())
	}
}
