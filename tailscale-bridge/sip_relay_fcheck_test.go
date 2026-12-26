package tsbridge

import (
	"context"
	"fmt"
	"net"
	"runtime"
	"testing"
	"time"

	"tailscale.com/tsnet"
)

func fcheckHarness(t *testing.T) (*sipRelayInstance, net.Conn) {
	t.Helper()
	regLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	regConns := make(chan net.Conn, 8)
	go func() {
		for {
			c, err := regLn.Accept()
			if err != nil {
				return
			}
			regConns <- c
		}
	}()
	inst := &sipRelayInstance{
		transport:  "TCP",
		remoteHost: "127.0.0.1",
		remotePort: 5061,
		authToken:  orphanTestToken,
		dialTCP: func(ctx context.Context, _ string) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, "tcp", regLn.Addr().String())
		},
	}
	_ = inst.relayToken()
	ctx, cancel := context.WithCancel(context.Background())
	inst.ctx = ctx
	inst.cancel = cancel
	if err := inst.startTcp(ctx); err != nil {
		cancel()
		t.Fatal(err)
	}
	t.Cleanup(func() {
		cancel()
		inst.close()
		_ = regLn.Close()
	})
	engine, err := net.Dial("tcp", fmt.Sprintf("127.0.0.1:%d", inst.localPort))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = engine.Close() })
	go func() { _, _ = engine.Write([]byte(orphRegFrame("u1", "reg-fcheck", true))) }()
	var remote net.Conn
	select {
	case remote = <-regConns:
	case <-time.After(5 * time.Second):
		t.Fatal("no remote leg dialed")
	}
	time.Sleep(300 * time.Millisecond)
	mu.Lock()
	relays["fcheck-test:5061:TCP"] = inst
	mu.Unlock()
	t.Cleanup(func() {
		mu.Lock()
		delete(relays, "fcheck-test:5061:TCP")
		mu.Unlock()
	})
	return inst, remote
}

func TestKeptLegCheckUnansweredFails(t *testing.T) {
	old := crlfPingWindow
	crlfPingWindow = 300 * time.Millisecond
	defer func() { crlfPingWindow = old }()
	inst, _ := fcheckHarness(t)
	kickKeptLegPings()
	time.Sleep(150 * time.Millisecond)
	sess := inst.inboundSessions[0]
	if got := inst.crlfEvaluate(sess); got {
		t.Fatalf("FAIL UnansweredFails: early evaluate healthy-open on dead leg")
	}
	time.Sleep(400 * time.Millisecond)
	inst.mu.Lock()
	target := inst.inboundSessions[0]
	inst.mu.Unlock()
	inst.failOrphanListen(target)
	inst.mu.Lock()
	n := len(inst.orphanSessions)
	inst.mu.Unlock()
	if n == 0 {
		t.Fatalf("FAIL UnansweredFails: orphan branch unreachable")
	}
}

func TestKeptLegsHealthyFailOrphansWiring(t *testing.T) {
	old := crlfPingWindow
	crlfPingWindow = 300 * time.Millisecond
	defer func() { crlfPingWindow = old }()
	inst, _ := fcheckHarness(t)
	kickKeptLegPings()
	time.Sleep(150 * time.Millisecond)
	if KeptLegsHealthy() {
		t.Fatalf("FAIL Wiring: production entry healthy on dead leg")
	}
	time.Sleep(400 * time.Millisecond)
	inst.mu.Lock()
	n := len(inst.orphanSessions)
	inst.mu.Unlock()
	if n == 0 {
		t.Fatalf("FAIL Wiring: production entry did not orphan")
	}
}

func TestKeptLegCheckAnsweredHealthy(t *testing.T) {
	old := crlfPingWindow
	crlfPingWindow = 2 * time.Second
	defer func() { crlfPingWindow = old }()
	inst, remote := fcheckHarness(t)
	inst.mu.Lock()
	sess := inst.inboundSessions[0]
	inst.mu.Unlock()
	kickKeptLegPings()
	// synchronize the far-end answer with crlfPending being set (no fixed sleep)
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		sess.mu.Lock()
		pending := sess.crlfPending && sess.crlfAnswered != nil
		sess.mu.Unlock()
		if pending {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	// fake remote answers the CRLF ping through its accepted conn
	if remote == nil {
		t.Fatal("no remote conn for answer")
	}
	_, _ = remote.Write([]byte("\r\n"))
	if got := inst.crlfEvaluate(sess); !got {
		t.Fatalf("FAIL AnsweredHealthy: answered leg unhealthy")
	}
	time.Sleep(300 * time.Millisecond)
	inst.mu.Lock()
	n := len(inst.orphanSessions)
	inst.mu.Unlock()
	if n != 0 {
		t.Fatalf("FAIL AnsweredHealthy: healthy kick orphaned")
	}
}

func TestKeptLegSecondKickNoStaleVerdict(t *testing.T) {
	old := crlfPingWindow
	crlfPingWindow = 300 * time.Millisecond
	defer func() { crlfPingWindow = old }()
	inst, remote := fcheckHarness(t)
	base := runtime.NumGoroutine()
	kickKeptLegPings()
	time.Sleep(400 * time.Millisecond) // kick1 unanswered; verdict consumed or not
	inst.mu.Lock()
	sess := inst.inboundSessions[0]
	inst.mu.Unlock()
	_ = inst.crlfEvaluate(sess)
	// kick2 answered -> verdict true despite kick1 false
	crlfPingWindow = 2 * time.Second
	kickKeptLegPings()
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		sess.mu.Lock()
		pending := sess.crlfPending && sess.crlfAnswered != nil
		sess.mu.Unlock()
		if pending {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	if remote != nil {
		_, _ = remote.Write([]byte("\r\n"))
	}
	time.Sleep(100 * time.Millisecond)
	if got := inst.crlfEvaluate(sess); !got {
		t.Fatalf("FAIL SecondKickNoStale: stale false verdict reused")
	}
	time.Sleep(500 * time.Millisecond)
	after := runtime.NumGoroutine()
	if after-base > 8 {
		t.Fatalf("FAIL SecondKickNoStale: goroutine growth %d -> %d", base, after)
	}
}

func TestKeptLegEvaluateAfterKickNoStale(t *testing.T) {
	old := crlfPingWindow
	crlfPingWindow = 300 * time.Millisecond
	defer func() { crlfPingWindow = old }()
	inst, remote := fcheckHarness(t)
	inst.mu.Lock()
	sess := inst.inboundSessions[0]
	inst.mu.Unlock()
	kickKeptLegPings()
	// synchronize the far-end answer with crlfPending being set
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		sess.mu.Lock()
		pending := sess.crlfPending && sess.crlfAnswered != nil
		sess.mu.Unlock()
		if pending {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	if remote != nil {
		_, _ = remote.Write([]byte("\r\n"))
	}
	time.Sleep(400 * time.Millisecond)
	if got := inst.crlfEvaluate(sess); !got {
		t.Fatalf("FAIL EvaluateAfterKickNoStale: kick1 verdict not true")
	}
	if got := inst.crlfEvaluate(sess); !got {
		t.Fatalf("RED EvaluateAfterKickNoStale: stale false after consumed true kick")
	}
	// kick2 unanswered, verdict consumed false
	crlfPingWindow = 300 * time.Millisecond
	kickKeptLegPings()
	time.Sleep(400 * time.Millisecond)
	if got := inst.crlfEvaluate(sess); got {
		t.Fatalf("FAIL EvaluateAfterKickNoStale: kick2 verdict not false")
	}
	if got := inst.crlfEvaluate(sess); !got {
		t.Fatalf("RED EvaluateAfterKickNoStale: stale false reused after consumed false kick")
	}
}

func TestTunnelRebuiltRestartArms(t *testing.T) {
	mu.Lock()
	gen := runGen
	lossSeenSinceRunning = false
	mu.Unlock()
	tunnelRebuilt.Store(false)
	setStateIfGen(gen, "STARTING", "", "", "")
	setStateIfGen(gen, "RUNNING", "10.0.0.1", "", "")
	setStateIfGen(gen, "STOPPED", "", "", "")
	setStateIfGen(gen, "STARTING", "", "", "")
	setStateIfGen(gen, "RUNNING", "10.0.0.1", "", "")
	if !tunnelRebuilt.Load() {
		t.Fatalf("RED RestartArms: STOPPED->STARTING->RUNNING did not arm")
	}
	tunnelRebuilt.Store(false)
	setStateIfGen(gen, "ERROR", "", "", "")
	setStateIfGen(gen, "RUNNING", "10.0.0.1", "", "")
	if !tunnelRebuilt.Load() {
		t.Fatalf("RED RestartArms: ERROR->RUNNING did not arm")
	}
	tunnelRebuilt.Store(false)
}

func TestTunnelRebuiltFailServerArms(t *testing.T) {
	mu.Lock()
	gen := runGen
	lossSeenSinceRunning = false
	mu.Unlock()
	tunnelRebuilt.Store(false)
	setStateIfGen(gen, "STARTING", "", "", "")
	setStateIfGen(gen, "RUNNING", "10.0.0.1", "", "")
	failServer(&tsnet.Server{}, gen, "test failure")
	setStateIfGen(gen, "STARTING", "", "", "")
	setStateIfGen(gen, "RUNNING", "10.0.0.1", "", "")
	if !tunnelRebuilt.Load() {
		t.Fatalf("RED FailServerArms: failServer ERROR did not arm rebuild")
	}
	tunnelRebuilt.Store(false)
}

func TestTunnelRebuiltStopArms(t *testing.T) {
	mu.Lock()
	gen := runGen
	lossSeenSinceRunning = false
	mu.Unlock()
	tunnelRebuilt.Store(false)
	setStateIfGen(gen, "STARTING", "", "", "")
	setStateIfGen(gen, "RUNNING", "10.0.0.1", "", "")
	Stop()
	mu.Lock()
	gen = runGen
	mu.Unlock()
	setStateIfGen(gen, "STARTING", "", "", "")
	setStateIfGen(gen, "RUNNING", "10.0.0.1", "", "")
	if !tunnelRebuilt.Load() {
		t.Fatalf("RED StopArms: Stop STOPPED did not arm rebuild")
	}
	tunnelRebuilt.Store(false)
}

func TestTunnelRebuiltNotSetAtStartup(t *testing.T) {
	tunnelRebuilt.Store(false)
	mu.Lock()
	gen := runGen
	mu.Unlock()
	setStateIfGen(gen, "STARTING", "", "", "")
	setStateIfGen(gen, "RUNNING", "10.0.0.1", "", "")
	if tunnelRebuilt.Load() {
		t.Fatalf("FAIL RebuiltNotStartup: fresh STARTING->RUNNING set flag")
	}
	setStateIfGen(gen, "ERROR", "", "", "")
	setStateIfGen(gen, "RUNNING", "10.0.0.1", "", "")
	if !tunnelRebuilt.Load() {
		t.Fatalf("FAIL RebuiltNotStartup: loss->RUNNING did not set flag")
	}
	tunnelRebuilt.Store(false)
}
