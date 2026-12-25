package tsbridge

import (
	"context"
	"fmt"
	"net"
	"strconv"
	"sync"
	"testing"
	"time"
)

type captureRelayReadyCallback struct {
	firedCh chan string
}

func (c *captureRelayReadyCallback) OnRelayReady(key string) {
	select {
	case c.firedCh <- key:
	default:
	}
}

func installRelayReadyTestCallback(t *testing.T) *captureRelayReadyCallback {
	t.Helper()
	rc := &captureRelayReadyCallback{firedCh: make(chan string, 16)}
	mu.Lock()
	oldRC := relayReadyCb
	relayReadyCb = rc
	mu.Unlock()
	t.Cleanup(func() {
		mu.Lock()
		relayReadyCb = oldRC
		mu.Unlock()
	})
	return rc
}

// TestFirstDialQueuedUntilWarmReady pins the #1209 first-dial follow-up gate:
// the first loopback connection waits (handler goroutine, off main thread)
// until the remote leg warm dial reports ready; the lazy leg dial only starts
// after readiness, so the first REGISTER is not fired into an unready relay.
func TestFirstDialQueuedUntilWarmReady(t *testing.T) {
	installTestCallbacks(t)
	releaseWarm := make(chan struct{})
	var warmPeer net.Conn
	var mu sync.Mutex
	warmDials := 0
	legDials := 0
	cert, pool := testCAAndLeaf(t)
	tlsAddr, accept, closeFn := startTestTlsServer(t, cert)
	defer closeFn()
	go func() {
		for {
			conn, err := accept()
			if err != nil {
				return
			}
			go func(c net.Conn) {
				defer func() { _ = c.Close() }()
				buf := make([]byte, 64)
				_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
				_, _ = c.Read(buf)
			}(conn)
		}
	}()
	_, portStr, err := net.SplitHostPort(tlsAddr)
	if err != nil {
		t.Fatal(err)
	}
	port, err := strconv.Atoi(portStr)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	inst := &sipRelayInstance{
		transport:  "TLS",
		remoteHost: "127.0.0.1",
		remotePort: port,
		tlsRootCAs: pool,
		ctx:        ctx,
		cancel:     cancel,
		key:        fmt.Sprintf("127.0.0.1:%d:TLS", port),
		warmDialTCP: func(ctx context.Context, target string) (net.Conn, error) {
			mu.Lock()
			warmDials++
			mu.Unlock()
			<-releaseWarm
			p1, p2 := net.Pipe()
			warmPeer = p2
			return p1, nil
		},
		dialTCP: func(ctx context.Context, target string) (net.Conn, error) {
			mu.Lock()
			legDials++
			mu.Unlock()
			var d net.Dialer
			return d.DialContext(ctx, "tcp", target)
		},
	}
	if err := inst.startTlsTunnel(ctx); err != nil {
		t.Fatal(err)
	}
	defer inst.close()
	defer func() {
		if warmPeer != nil {
			_ = warmPeer.Close()
		}
	}()
	startWarmDial(inst)
	time.Sleep(100 * time.Millisecond)
	mu.Lock()
	w := warmDials
	mu.Unlock()
	if w < 1 {
		t.Fatal("warm dial not started")
	}
	clientConn, derr := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", inst.localPort), 3*time.Second)
	if derr != nil {
		t.Fatal(derr)
	}
	defer clientConn.Close()
	_, werr := clientConn.Write([]byte("REGISTER sip:x SIP/2.0\r\nContent-Length: 0\r\n\r\n"))
	if werr != nil {
		t.Fatal(werr)
	}
	time.Sleep(300 * time.Millisecond)
	mu.Lock()
	leg := legDials
	mu.Unlock()
	if leg != 0 {
		t.Fatalf("lazy leg dialed %d times before warm ready, want 0 (queued)", leg)
	}
	close(releaseWarm)
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		mu.Lock()
		leg = legDials
		mu.Unlock()
		if leg >= 1 {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	mu.Lock()
	leg = legDials
	mu.Unlock()
	if leg < 1 {
		t.Fatalf("lazy leg never dialed after warm ready, got %d", leg)
	}
}

// TestStartWarmDialExactlyOnce pins idempotent warm dial: repeated Ensure
// calls coalesce into exactly one warm dial per relay.
func TestStartWarmDialExactlyOnce(t *testing.T) {
	var mu sync.Mutex
	warmDials := 0
	inst := &sipRelayInstance{
		transport:  "TLS",
		remoteHost: "127.0.0.1",
		remotePort: 15070,
		ctx:        context.Background(),
		key:        "127.0.0.1:15070:TLS",
		warmDialTCP: func(ctx context.Context, target string) (net.Conn, error) {
			mu.Lock()
			warmDials++
			mu.Unlock()
			p1, p2 := net.Pipe()
			_ = p2
			return p1, nil
		},
	}
	startWarmDial(inst)
	startWarmDial(inst)
	startWarmDial(inst)
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		mu.Lock()
		w := warmDials
		mu.Unlock()
		if w >= 1 {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	mu.Lock()
	w := warmDials
	mu.Unlock()
	if w != 1 {
		t.Fatalf("startWarmDial ran %d warm dials for 3 calls, want exactly 1", w)
	}
}

// TestStopMidWarmNoStrayReady pins stop during warm dial: the goroutine
// exits on instance close and never emits ready for a dead relay.
func TestStopMidWarmNoStrayReady(t *testing.T) {
	dc := installDateFailureTestCallback(t)
	rc := installRelayReadyTestCallback(t)
	releaseWarm := make(chan struct{})
	ctx, cancel := context.WithCancel(context.Background())
	inst := &sipRelayInstance{
		transport:  "TLS",
		remoteHost: "127.0.0.1",
		remotePort: 15071,
		ctx:        ctx,
		cancel:     cancel,
		key:        "127.0.0.1:15071:TLS",
		warmDialTCP: func(ctx context.Context, target string) (net.Conn, error) {
			<-releaseWarm
			p1, p2 := net.Pipe()
			_ = p2
			return p1, nil
		},
	}
	startWarmDial(inst)
	inst.close()
	close(releaseWarm)
	select {
	case ev := <-rc.firedCh:
		t.Fatalf("closed relay must not emit ready, got %+v", ev)
	default:
	}
	_ = dc
}
