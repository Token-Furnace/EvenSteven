package tsbridge

import (
	"net"
	"sync/atomic"
	"testing"
)

// countingNetConn counts Write calls so a test can see how many held frames
// were flushed to the authed engine conn.
type countingNetConn struct {
	net.Conn
	writes int32
}

func (c *countingNetConn) Write(b []byte) (int, error) {
	atomic.AddInt32(&c.writes, 1)
	return len(b), nil
}

func (c *countingNetConn) writeCount() int32 { return atomic.LoadInt32(&c.writes) }

const d9Request = "INVITE sip:101@relay.invalid SIP/2.0\r\n" +
	"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-d9\r\n" +
	"From: <sip:100@relay.invalid>;tag=a\r\n" +
	"To: <sip:101@relay.invalid>\r\n" +
	"Call-ID: d9-call\r\nCSeq: 1 INVITE\r\nContent-Length: 0\r\n\r\n"

// TestOrphanHoldRingOnce pins #1241 D9: a request held in the orphan window
// must be noted ring-once at hold time, so a far-end retransmission of the
// same request while held is suppressed (single hold entry) and the splice
// flushes exactly one copy.
func TestOrphanHoldRingOnce(t *testing.T) {
	s := &sipRelayInstance{}
	ca, cb := net.Pipe()
	_ = cb
	sess := newInboundFramedSession(ca, nil)
	s.mu.Lock()
	s.orphanSessions = append(s.orphanSessions, sess)
	s.mu.Unlock()
	t.Cleanup(func() { _ = ca.Close() })

	raw := []byte(d9Request)
	if !s.orphanDeliverOrHold(sess, raw, raw) {
		t.Fatalf("FAIL D9: first hold refused")
	}
	sess.mu.Lock()
	held := len(sess.orphanHold)
	sess.mu.Unlock()
	if held != 1 {
		t.Fatalf("FAIL D9: first hold stored %d frames", held)
	}
	// Retransmission of the same request while held: must be suppressed by
	// the ring-once note taken at hold time (dupSuppress true is the pin; the
	// retransmission is never re-delivered through orphanDeliverOrHold here).
	if !s.dupSuppress(raw) {
		t.Fatalf("FAIL D9: retransmission while held not suppressed (dupNoteRequest missing in hold branch)")
	}
	// Splice: flush delivers each held frame exactly once.
	authed := &countingNetConn{}
	s.setCurrentAuthed(authed)
	if authed.writeCount() != 1 {
		t.Fatalf("FAIL D9: splice flushed %d copies, want 1", authed.writeCount())
	}
}
