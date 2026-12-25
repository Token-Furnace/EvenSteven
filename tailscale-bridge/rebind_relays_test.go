package tsbridge

import (
	"net"
	"sync/atomic"
	"testing"
)

// countingTailConn counts Close calls so a test can see whether rebindTailUdp
// actually closed the stale tailnet UDP socket (the reopen is driven by the
// inbound pump, which the close triggers).
type countingTailConn struct {
	net.PacketConn
	closed int32
}

func (c *countingTailConn) Close() error {
	atomic.AddInt32(&c.closed, 1)
	return nil
}

func (c *countingTailConn) closeCount() int32 { return atomic.LoadInt32(&c.closed) }

// TestRebindRelaysReboundsEveryUdpRelay pins #1241's tunnel-rebuilt UDP rebind:
// every UDP relay of the pass must reopen together when the tunnel itself was
// rebuilt (the flag is global to one tsnet rebuild, not per relay), and a plain
// pass without the flag must reopen none.
func TestRebindRelaysReboundsEveryUdpRelay(t *testing.T) {
	relay1 := &sipRelayInstance{key: "rebind-every-udp-a:5060:UDP", transport: "UDP"}
	relay2 := &sipRelayInstance{key: "rebind-every-udp-b:5060:UDP", transport: "UDP"}
	tail1 := &countingTailConn{}
	tail2 := &countingTailConn{}
	relay1.udpTail = tail1
	relay2.udpTail = tail2
	relays[relay1.key] = relay1
	relays[relay2.key] = relay2
	defer func() {
		delete(relays, relay1.key)
		delete(relays, relay2.key)
	}()

	tunnelRebuilt.Store(true)
	RebindRelays()
	if tail1.closeCount() == 0 {
		t.Errorf("relay1 udpTail not reopened (closed=0)")
	}
	if tail2.closeCount() == 0 {
		t.Errorf("relay2 udpTail not reopened (closed=0) — second UDP relay skipped after tunnel rebuild")
	}

	tail1b := &countingTailConn{}
	tail2b := &countingTailConn{}
	relay1.udpTail = tail1b
	relay2.udpTail = tail2b
	tunnelRebuilt.Store(false)
	RebindRelays()
	if tail1b.closeCount() != 0 {
		t.Errorf("relay1 udpTail reopened without tunnelRebuilt")
	}
	if tail2b.closeCount() != 0 {
		t.Errorf("relay2 udpTail reopened without tunnelRebuilt")
	}
}
