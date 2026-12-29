package tsbridge

import (
	"net"
	"testing"
	"time"
)

// TestInconclusiveTwiceFailsLeg pins E2: consecutive INCONCLUSIVE verdicts on
// one leg (>=2) count as FAIL (false) so a broken socket cannot silence a dead
// leg forever; a definitive verdict resets the counter.
func TestInconclusiveTwiceFailsLeg(t *testing.T) {
	old := crlfPingWindow
	crlfPingWindow = 300 * time.Millisecond
	defer func() { crlfPingWindow = old }()

	inst := &sipRelayInstance{transport: "TCP", remoteHost: "127.0.0.1", remotePort: 5061}
	client, remote := net.Pipe()
	_ = remote
	_ = remote.Close() // broken remote: every send fails
	sess := newInboundFramedSession(client, remote)
	go func() {
		buf := make([]byte, 4096)
		for {
			if _, err := client.Read(buf); err != nil {
				return
			}
		}
	}()

	first := inst.crlfPingLeg(sess, false)
	if !first {
		t.Fatalf("FAIL E2: first inconclusive must stay healthy-once (count 1)")
	}
	second := inst.crlfPingLeg(sess, false)
	if second {
		t.Fatalf("FAIL E2: second consecutive inconclusive must fail the leg")
	}
}
