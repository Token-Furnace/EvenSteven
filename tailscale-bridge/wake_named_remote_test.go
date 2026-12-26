package tsbridge

import (
	"net"
	"sync/atomic"
	"testing"
	"time"
)

// fakeWakeTail counts WriteTo calls so a test can see whether the C-rule wake
// packet actually left through the tailnet UDP socket.
type fakeWakeTail struct {
	net.PacketConn
	writes int32
}

func (f *fakeWakeTail) WriteTo(b []byte, addr net.Addr) (int, error) {
	atomic.AddInt32(&f.writes, 1)
	return len(b), nil
}

func (f *fakeWakeTail) writeCount() int32 { return atomic.LoadInt32(&f.writes) }

// TestKickUdpWakeNamedRemoteGetsWakePacket pins #1241 D8: kickUdpWake must not
// skip named tailnet remotes silently (system resolver cannot see MagicDNS /
// peer DNSNames). A named remote with a fresh cached tailnet IP gets the wake
// packet through the cached path; a never-resolved named remote logs the skip
// and sends nothing.
func TestKickUdpWakeNamedRemoteGetsWakePacket(t *testing.T) {
	mu.Lock()
	inst := &sipRelayInstance{
		transport:  "UDP",
		remoteHost: "peer.tailnet.example",
		remotePort: 5060,
	}
	tail := &fakeWakeTail{}
	inst.udpTail = tail
	inst.cachedRemoteIP = net.IPv4(100, 100, 100, 7).To4()
	inst.cachedResolveAt = time.Now()
	relays["wake-named-udp:5060:UDP"] = inst
	mu.Unlock()
	t.Cleanup(func() {
		mu.Lock()
		delete(relays, "wake-named-udp:5060:UDP")
		mu.Unlock()
	})

	kickUdpWake()
	if tail.writeCount() == 0 {
		t.Fatalf("FAIL D8: named tailnet remote got no wake packet (silent system-resolver skip)")
	}

	mu.Lock()
	inst2 := &sipRelayInstance{
		transport:  "UDP",
		remoteHost: "never-resolved.invalid",
		remotePort: 5061,
	}
	tail2 := &fakeWakeTail{}
	inst2.udpTail = tail2
	relays["wake-unresolvable-udp:5061:UDP"] = inst2
	mu.Unlock()
	t.Cleanup(func() {
		mu.Lock()
		delete(relays, "wake-unresolvable-udp:5061:UDP")
		mu.Unlock()
	})

	kickUdpWake()
	if tail2.writeCount() != 0 {
		t.Fatalf("FAIL D8: unresolvable named remote still sent a wake packet")
	}
}
