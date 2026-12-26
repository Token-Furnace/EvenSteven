package tsbridge

import (
	"bufio"
	"context"
	"net"
	"testing"
	"time"
)

// countingRemote counts writes so a test can see whether the fresh leg's
// remote ever received a blind write.
type countingRemote struct {
	net.Conn
	writes int
}

func (c *countingRemote) Write(b []byte) (int, error) {
	c.writes++
	return c.Conn.Write(b)
}

const d4OrphanReq = "INVITE sip:101@relay.invalid SIP/2.0\r\n" +
	"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-d4orph\r\n" +
	"From: <sip:100@relay.invalid>;tag=a\r\n" +
	"To: <sip:101@relay.invalid>\r\n" +
	"Call-ID: d4-orphan\r\nCSeq: 1 INVITE\r\nContent-Length: 0\r\n\r\n"

const d4Answer = "SIP/2.0 200 OK\r\n" +
	"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-d4orph\r\n" +
	"From: <sip:101@relay.invalid>;tag=b\r\n" +
	"To: <sip:100@relay.invalid>;tag=a\r\n" +
	"Call-ID: d4-orphan\r\nCSeq: 1 INVITE\r\nContent-Length: 0\r\n\r\n"

const d4PlainReq = "REGISTER sip:relay.invalid SIP/2.0\r\n" +
	"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-d4plain\r\n" +
	"From: <sip:100@relay.invalid>;tag=p\r\n" +
	"To: <sip:100@relay.invalid>\r\n" +
	"Call-ID: d4-plain\r\nCSeq: 1 REGISTER\r\nContent-Length: 0\r\n\r\n"

const d4PlainAnswer = "SIP/2.0 200 OK\r\n" +
	"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-d4plain\r\n" +
	"From: <sip:100@relay.invalid>;tag=p\r\n" +
	"To: <sip:100@relay.invalid>\r\n" +
	"Call-ID: d4-plain\r\nCSeq: 1 REGISTER\r\nContent-Length: 0\r\n\r\n"

func d4Inst(t *testing.T) (*sipRelayInstance, context.CancelFunc) {
	t.Helper()
	s := &sipRelayInstance{transport: "TCP", remoteHost: "127.0.0.1", remotePort: 5061}
	ctx, cancel := context.WithCancel(context.Background())
	s.ctx = ctx
	s.cancel = cancel
	t.Cleanup(cancel)
	return s, cancel
}

// TestAdoptedLegWriteFailureKeepsFreshSession pins #1241 D4 part 1: when the
// orphaned leg's remote died mid-write on adopted routing, only the failed
// leg (ifs) closes; the fresh registration conn's session survives and its
// remote never sees the frame.
func TestAdoptedLegWriteFailureKeepsFreshSession(t *testing.T) {
	s, cancel := d4Inst(t)
	_ = cancel
	ifsClient, ifsRemote := net.Pipe()
	ifs := newInboundFramedSession(ifsClient, ifsRemote)
	s.registerInboundAdoption(ifs, []byte(d4OrphanReq))
	_ = ifsRemote.Close() // dead remote: adopted-leg write fails

	freshClient, freshRemoteRaw := net.Pipe()
	freshRemote := &countingRemote{Conn: freshRemoteRaw}
	sess := newInboundFramedSession(freshClient, freshRemote)
	go func() {
		buf := make([]byte, 4096)
		for {
			if _, err := freshRemoteRaw.Read(buf); err != nil {
				return
			}
		}
	}()
	go s.serveFramedSession(context.Background(), sess, freshClient, bufio.NewReader(freshClient), []byte(d4Answer), "127.0.0.1:5060")
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		time.Sleep(50 * time.Millisecond)
		sess.mu.Lock()
		sessClosed := sess.closed
		sess.mu.Unlock()
		ifs.mu.Lock()
		ifsClosed := ifs.closed
		ifs.mu.Unlock()
		if sessClosed {
			t.Fatalf("FAIL D4: fresh session closed on adopted-leg write failure")
		}
		if ifsClosed {
			break
		}
	}
	ifs.mu.Lock()
	ifsClosed := ifs.closed
	ifs.mu.Unlock()
	if !ifsClosed {
		t.Fatalf("FAIL D4: failed orphan leg ifs not closed on write error")
	}
	if freshRemote.writes > 0 {
		t.Fatalf("FAIL D4: blind write to fresh remote (%d writes)", freshRemote.writes)
	}
}

// TestAdoptedLegNonFramedNeverBlindWrite pins #1241 D4 part 2: an adoption
// registered by a non-inboundFramedSession must never fall through to the
// blind sess.writeRemote on the fresh conn's remote.
func TestAdoptedLegNonFramedNeverBlindWrite(t *testing.T) {
	s, cancel := d4Inst(t)
	_ = cancel
	fs := &framedSession{}
	s.adoptMu.Lock()
	if s.adoptByCallID == nil {
		s.adoptByCallID = make(map[string]adoptableSession)
	}
	if s.adoptByBranch == nil {
		s.adoptByBranch = make(map[string]adoptableSession)
	}
	s.adoptByCallID["d4-plain"] = adoptableSession(fs)
	s.adoptByBranch["z9hG4bK-d4plain"] = adoptableSession(fs)
	s.adoptMu.Unlock()

	freshClient, freshRemoteRaw := net.Pipe()
	freshRemote := &countingRemote{Conn: freshRemoteRaw}
	sess := newInboundFramedSession(freshClient, freshRemote)
	go func() {
		buf := make([]byte, 4096)
		for {
			if _, err := freshRemoteRaw.Read(buf); err != nil {
				return
			}
		}
	}()
	go s.serveFramedSession(context.Background(), sess, freshClient, bufio.NewReader(freshClient), []byte(d4PlainAnswer), "127.0.0.1:5060")
	time.Sleep(500 * time.Millisecond)
	if freshRemote.writes > 0 {
		t.Fatalf("FAIL D4: non-framed adoption blind-wrote fresh remote (%d writes)", freshRemote.writes)
	}
	sess.mu.Lock()
	sessClosed := sess.closed
	sess.mu.Unlock()
	if sessClosed {
		t.Fatalf("FAIL D4: fresh session closed on non-framed adoption drop")
	}
}
