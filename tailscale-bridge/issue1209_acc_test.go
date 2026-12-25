package tsbridge

import (
	"context"
	"net"
	"sync"
	"testing"
	"time"

	"tailscale.com/tsnet"
)

// TestEnsureSipRelayReturnsWithoutWaitingSlowTestConn pins acceptance #1209-1:
// the EnsureSipRelay existing-hit branch (retest of an existing relay) returns
// the port WITHOUT waiting for the test connection, even when that connection
// hangs until released. Registration proceeds before the test completes.
func TestEnsureSipRelayReturnsWithoutWaitingSlowTestConn(t *testing.T) {
	installTestCallbacks(t)
	releaseCh := make(chan struct{})
	releaseWarm := make(chan struct{})
	dials := 0
	warmDials := 0
	var dialMu sync.Mutex
	seededPort := 18801
	inst := &sipRelayInstance{
		transport:  "TLS",
		remoteHost: "127.0.0.1",
		remotePort: 15060,
		localPort:  seededPort,
		dialTCP: func(ctx context.Context, target string) (net.Conn, error) {
			dialMu.Lock()
			dials++
			dialMu.Unlock()
			<-releaseCh
			return nil, context.Canceled
		},
		warmDialTCP: func(ctx context.Context, target string) (net.Conn, error) {
			dialMu.Lock()
			warmDials++
			dialMu.Unlock()
			<-releaseWarm
			return nil, context.Canceled
		},
		key: "127.0.0.1:15060:TLS",
	}
	key := inst.key
	mu.Lock()
	relays[key] = inst
	mu.Unlock()
	defer func() {
		mu.Lock()
		delete(relays, key)
		mu.Unlock()
	}()
	mu.Lock()
	oldServer := server
	oldState := curState
	server = &tsnet.Server{Dir: "/var/tmp/fix1209-tsnet-stub"}
	curState = "RUNNING"
	mu.Unlock()
	defer func() {
		mu.Lock()
		server = oldServer
		curState = oldState
		mu.Unlock()
	}()

	start := time.Now()
	got := EnsureSipRelay("127.0.0.1", 15060, "TLS", "")
	elapsed := time.Since(start)
	if got != seededPort {
		t.Fatalf("EnsureSipRelay reuse = %d, want port %d", got, seededPort)
	}
	if elapsed > 2*time.Second {
		t.Fatalf("EnsureSipRelay blocked %v waiting for the test connection, want immediate return", elapsed)
	}
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		inst.dateMu.Lock()
		running := inst.dateProbeRun
		inst.dateMu.Unlock()
		if running {
			break
		}
		time.Sleep(5 * time.Millisecond)
	}
	inst.dateMu.Lock()
	running := inst.dateProbeRun
	inst.dateMu.Unlock()
	if !running {
		t.Fatal("async test connection should be in flight after the non-blocking Ensure")
	}
	got2 := EnsureSipRelay("127.0.0.1", 15060, "TLS", "")
	if got2 != seededPort {
		t.Fatalf("second EnsureSipRelay reuse = %d, want port %d", got2, seededPort)
	}
	pollDeadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(pollDeadline) {
		dialMu.Lock()
		d := dials
		dialMu.Unlock()
		if d >= 1 {
			break
		}
		time.Sleep(5 * time.Millisecond)
	}
	dialMu.Lock()
	d := dials
	dialMu.Unlock()
	if d != 1 {
		t.Fatalf("double-call started %d test connections, want exactly 1 (coalesced)", d)
	}
	close(releaseCh)
	waitDateProbeDone(t, inst)
	// Retest-on-each-call preserved asynchronously: the next Ensure kicks a
	// fresh test connection off the caller's thread without waiting.
	releaseCh2 := make(chan struct{})
	inst.dialTCP = func(ctx context.Context, target string) (net.Conn, error) {
		<-releaseCh2
		return nil, context.Canceled
	}
	got3 := EnsureSipRelay("127.0.0.1", 15060, "TLS", "")
	if got3 != seededPort {
		t.Fatalf("retest EnsureSipRelay reuse = %d, want port %d", got3, seededPort)
	}
	retestDeadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(retestDeadline) {
		inst.dateMu.Lock()
		running := inst.dateProbeRun
		inst.dateMu.Unlock()
		if running {
			break
		}
		time.Sleep(5 * time.Millisecond)
	}
	inst.dateMu.Lock()
	running2 := inst.dateProbeRun
	inst.dateMu.Unlock()
	if !running2 {
		t.Fatal("retest of the existing relay must be kicked off-thread by the next Ensure")
	}
	close(releaseCh2)
	close(releaseWarm)
}
