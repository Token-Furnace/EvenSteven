package tsbridge

import (
	"context"
	"net"
	"sync"
	"testing"
	"time"

	"tailscale.com/tsnet"
)

// TestEnsureSipRelayStopMidTestNoStrayRelay pins acceptance #1209-4 stop/start
// mid-test: StopAllRelays during the pending test discards the stale
// completion — no stray relay, no resurrected verdict, no date event for a
// relay that no longer exists.
func TestEnsureSipRelayStopMidTestNoStrayRelay(t *testing.T) {
	installTestCallbacks(t)
	dc := installDateFailureTestCallback(t)
	releaseCh := make(chan struct{})
	seededPort := 18802
	inst := &sipRelayInstance{
		transport:  "TLS",
		remoteHost: "127.0.0.1",
		remotePort: 15061,
		localPort:  seededPort,
		dialTCP: func(ctx context.Context, target string) (net.Conn, error) {
			<-releaseCh
			return nil, context.Canceled
		},
		key: "127.0.0.1:15061:TLS",
	}
	key := inst.key
	mu.Lock()
	relays[key] = inst
	mu.Unlock()
	mu.Lock()
	runGenAt, stopGenAt := runGen, relayStopGen
	mu.Unlock()
	kickAsyncDateProbe(inst, runGenAt, stopGenAt)
	inst.dateMu.Lock()
	running := inst.dateProbeRun
	inst.dateMu.Unlock()
	if !running {
		t.Fatal("test connection should be in flight")
	}
	StopAllRelays()
	mu.Lock()
	_, still := relays[key]
	mu.Unlock()
	if still {
		t.Fatal("StopAllRelays must close and delete the relay")
	}
	close(releaseCh)
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		inst.dateMu.Lock()
		done := inst.dateProbeDone
		inst.dateMu.Unlock()
		if done {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	select {
	case ev := <-dc.firedCh:
		t.Fatalf("stale completion must not fire the date event for a removed relay, got %+v", ev)
	default:
	}
}

// TestEnsureSipRelayDoubleCallOneRelay pins acceptance #1209-4: two quick
// ensureSipRelay calls produce exactly one relay per account (same port, one
// map entry; the loser of the creation race closes its duplicate).
func TestEnsureSipRelayDoubleCallOneRelay(t *testing.T) {
	installTestCallbacks(t)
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

	port1 := EnsureSipRelay("127.0.0.1", 15062, "TLS", "")
	if port1 <= 0 {
		t.Fatalf("first EnsureSipRelay = %d, want > 0", port1)
	}
	port2 := EnsureSipRelay("127.0.0.1", 15062, "TLS", "")
	if port2 != port1 {
		t.Fatalf("quick double-call ports differ: %d vs %d, want exactly one relay", port1, port2)
	}
	mu.Lock()
	n := 0
	for k := range relays {
		if k == "127.0.0.1:15062:TLS" {
			n++
		}
	}
	mu.Unlock()
	if n != 1 {
		t.Fatalf("relay map holds %d entries for the account, want exactly 1", n)
	}
	mu.Lock()
	if cur, ok := relays["127.0.0.1:15062:TLS"]; ok {
		cur.close()
		delete(relays, "127.0.0.1:15062:TLS")
	}
	mu.Unlock()
}

// TestEnsureSipRelayRunGenMidTestDiscardsStale pins the runGen arm of the
// stale-completion guard: a tsnet stop/start (runGen bump) during the pending
// test discards the completion exactly like StopAllRelays does.
func TestEnsureSipRelayRunGenMidTestDiscardsStale(t *testing.T) {
	installTestCallbacks(t)
	dc := installDateFailureTestCallback(t)
	releaseCh := make(chan struct{})
	inst := &sipRelayInstance{
		transport:  "TLS",
		remoteHost: "127.0.0.1",
		remotePort: 15065,
		localPort:  18803,
		dialTCP: func(ctx context.Context, target string) (net.Conn, error) {
			<-releaseCh
			return nil, context.Canceled
		},
		key: "127.0.0.1:15065:TLS",
	}
	key := inst.key
	mu.Lock()
	relays[key] = inst
	mu.Unlock()
	mu.Lock()
	runGenAt, stopGenAt := runGen, relayStopGen
	mu.Unlock()
	kickAsyncDateProbe(inst, runGenAt, stopGenAt)
	mu.Lock()
	runGen++ // simulate Stop() bumping the run generation mid-test
	mu.Unlock()
	close(releaseCh)
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		inst.dateMu.Lock()
		done := inst.dateProbeDone
		inst.dateMu.Unlock()
		if done {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	select {
	case ev := <-dc.firedCh:
		t.Fatalf("runGen-bumped completion must be discarded, got %+v", ev)
	default:
	}
	mu.Lock()
	delete(relays, key)
	mu.Unlock()
}

// TestEnsureSipRelayConcurrentDoubleCallOneRelay races several quick
// ensureSipRelay calls at creation: exactly one relay survives, every caller
// gets the winner's port.
func TestEnsureSipRelayConcurrentDoubleCallOneRelay(t *testing.T) {
	installTestCallbacks(t)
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
	const callers = 5
	ports := make(chan int, callers)
	var wg sync.WaitGroup
	for i := 0; i < callers; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			ports <- EnsureSipRelay("127.0.0.1", 15064, "TLS", "")
		}()
	}
	wg.Wait()
	close(ports)
	first := -1
	n := 0
	for p := range ports {
		if p <= 0 {
			t.Fatalf("concurrent EnsureSipRelay = %d, want > 0", p)
		}
		if first < 0 {
			first = p
		} else if p != first {
			t.Fatalf("concurrent callers disagree: %d vs %d, want exactly one relay", p, first)
		}
		n++
	}
	if n != callers {
		t.Fatalf("got %d results, want %d", n, callers)
	}
	mu.Lock()
	count := 0
	for k := range relays {
		if k == "127.0.0.1:15064:TLS" {
			count++
		}
	}
	mu.Unlock()
	if count != 1 {
		t.Fatalf("concurrent creation left %d relays for the account, want exactly 1", count)
	}
	mu.Lock()
	if cur, ok := relays["127.0.0.1:15064:TLS"]; ok {
		cur.close()
		delete(relays, "127.0.0.1:15064:TLS")
	}
	mu.Unlock()
}

// TestEnsureSipRelayCreationNoWaitSlowTestConn pins acceptance #1209-1 for the
// creation branch: relay creation returns the port before the (slow) test
// connection completes, and the async test is in flight off the caller.
func TestEnsureSipRelayCreationNoWaitSlowTestConn(t *testing.T) {
	installTestCallbacks(t)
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
	port := EnsureSipRelay("127.0.0.1", 15063, "TLS", "")
	if port <= 0 {
		t.Fatalf("EnsureSipRelay creation = %d, want > 0 without waiting", port)
	}
	mu.Lock()
	inst, ok := relays["127.0.0.1:15063:TLS"]
	mu.Unlock()
	if !ok {
		t.Fatal("created relay missing from map")
	}
	inst.dateMu.Lock()
	running := inst.dateProbeRun
	inst.dateMu.Unlock()
	if !running {
		t.Fatal("creation test connection should be in flight (async, off the caller)")
	}
	mu.Lock()
	inst.close()
	delete(relays, "127.0.0.1:15063:TLS")
	mu.Unlock()
}
