package tsbridge

import (
	"fmt"
	"net"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// failAfterConn succeeds for n writes then fails.
type failAfterConn struct {
	net.Conn
	remaining int32
}

func (c *failAfterConn) Write(b []byte) (int, error) {
	if atomic.AddInt32(&c.remaining, -1) < 0 {
		return 0, fmt.Errorf("injected write failure")
	}
	return len(b), nil
}

const holdInvite = "INVITE sip:101@relay.invalid SIP/2.0\r\n" +
	"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-hold1\r\n" +
	"From: <sip:100@relay.invalid>;tag=a\r\n" +
	"To: <sip:101@relay.invalid>\r\n" +
	"Call-ID: hold-call-1\r\nCSeq: 1 INVITE\r\nContent-Length: 0\r\n\r\n"

const holdReinvite = "INVITE sip:101@relay.invalid SIP/2.0\r\n" +
	"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-hold2\r\n" +
	"From: <sip:100@relay.invalid>;tag=a\r\n" +
	"To: <sip:101@relay.invalid>\r\n" +
	"Call-ID: hold-call-1\r\nCSeq: 2 INVITE\r\nContent-Length: 0\r\n\r\n"

const holdBye = "BYE sip:101@relay.invalid SIP/2.0\r\n" +
	"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-hold3\r\n" +
	"From: <sip:100@relay.invalid>;tag=a\r\n" +
	"To: <sip:101@relay.invalid>\r\n" +
	"Call-ID: hold-call-1\r\nCSeq: 3 BYE\r\nContent-Length: 0\r\n\r\n"

// #1282 (4) ON-HOLD hold preserved + resume path: held frames survive a
// mid-batch flush write failure (suffix re-held, retried on the next authed
// conn, exactly once, received order kept) and an overflow/close of the
// orphan announces held frames lost honestly instead of silently stranding
// them.
func TestOrphanHoldResumeMidBatchFailureReholdsSuffix(t *testing.T) {
	sc, _ := installTestCallbacks(t)
	s := &sipRelayInstance{}
	ca, cb := net.Pipe()
	_ = cb
	sess := newInboundFramedSession(ca, nil)
	sess.owner = s
	s.mu.Lock()
	s.orphanSessions = append(s.orphanSessions, sess)
	s.mu.Unlock()
	t.Cleanup(func() { _ = ca.Close() })

	for _, raw := range [][]byte{[]byte(holdInvite), []byte(holdReinvite), []byte(holdBye)} {
		if !s.orphanDeliverOrHold(sess, raw, raw) {
			t.Fatalf("FAIL ONHOLD: hold refused for %s", string(raw[:40]))
		}
	}
	sess.mu.Lock()
	held := len(sess.orphanHold)
	sess.mu.Unlock()
	if held != 3 {
		t.Fatalf("FAIL ONHOLD: window held %d frames, want 3", held)
	}

	// First authed conn fails after two successful writes: the suffix must be
	// re-held, not silently dropped, and the failure logged.
	failing := &failAfterConn{remaining: 2}
	s.setCurrentAuthed(failing)
	all := sc.allLogs()
	if !strings.Contains(all, "orphan-held flush failed") {
		t.Fatalf("FAIL ONHOLD: mid-batch flush failure not logged: %s", all)
	}
	sess.mu.Lock()
	reheld := len(sess.orphanHold)
	sess.mu.Unlock()
	if reheld != 1 {
		t.Fatalf("FAIL ONHOLD: suffix not re-held (queue=%d), want 1", reheld)
	}

	// Resume on the next authed conn: the re-held suffix delivers exactly once.
	good := &countingNetConn{Conn: ca}
	s.setCurrentAuthed(good)
	time.Sleep(100 * time.Millisecond)
	sess.mu.Lock()
	left := len(sess.orphanHold)
	sess.mu.Unlock()
	if left != 0 {
		t.Fatalf("FAIL ONHOLD: resume left %d frames held", left)
	}
	if got := good.writeCount(); got != 1 {
		t.Fatalf("FAIL ONHOLD: resume flushed %d copies of suffix, want 1", got)
	}
}

// Overflow close announces held frames lost (honest terminal for the resume
// path) instead of stranding them silently.
func TestOrphanHoldOverflowCloseAnnouncesHeldLost(t *testing.T) {
	sc, _ := installTestCallbacks(t)
	s := &sipRelayInstance{}
	ca, cb := net.Pipe()
	_ = cb
	sess := newInboundFramedSession(ca, nil)
	sess.owner = s
	sess.mu.Lock()
	sess.orphaned = true
	sess.mu.Unlock()
	s.mu.Lock()
	s.orphanSessions = append(s.orphanSessions, sess)
	s.mu.Unlock()
	t.Cleanup(func() { _ = ca.Close() })

	for i := 0; i < orphanHoldMaxFrames+2; i++ {
		frame := fmt.Sprintf("INVITE sip:101@relay.invalid SIP/2.0\r\nVia: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-ovf%d\r\nFrom: <sip:100@relay.invalid>;tag=a\r\nTo: <sip:101@relay.invalid>\r\nCall-ID: ovf-%d\r\nCSeq: 1 INVITE\r\nContent-Length: 0\r\n\r\n", i, i)
		s.orphanDeliverOrHold(sess, []byte(frame), []byte(frame))
	}
	sess.mu.Lock()
	orphaned := sess.orphaned
	sess.mu.Unlock()
	_ = orphaned
	all := sc.allLogs()
	if !strings.Contains(all, "reason=overflow") {
		t.Fatalf("FAIL ONHOLD-ovf: overflow close log missing: %s", all)
	}
	if !strings.Contains(all, "held-frames-lost") {
		t.Fatalf("FAIL ONHOLD-ovf: held frames stranded silently, no held-frames-lost log: %s", all)
	}
}
