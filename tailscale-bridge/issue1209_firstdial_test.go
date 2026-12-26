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

// TestFirstConnectionBaselineNoWarmGate pins the #1242 repair revert: the
// warm-start gate is gone, so the first loopback connection's lazy dial
// starts immediately (pre-#1242 baseline) instead of waiting for a warm
// readiness signal that S25 showed wrong-layer (8/20 late with it vs 6/20
// before). The async test connection (#1226) is untouched.
func TestFirstConnectionBaselineNoWarmGate(t *testing.T) {
	installTestCallbacks(t)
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
	var mu sync.Mutex
	dials := 0
	inst := &sipRelayInstance{
		transport:  "TLS",
		remoteHost: "127.0.0.1",
		remotePort: port,
		tlsRootCAs: pool,
		ctx:        ctx,
		cancel:     cancel,
		key:        fmt.Sprintf("127.0.0.1:%d:TLS", port),
		dialTCP: func(ctx context.Context, target string) (net.Conn, error) {
			mu.Lock()
			dials++
			mu.Unlock()
			var d net.Dialer
			return d.DialContext(ctx, "tcp", target)
		},
	}
	if err := inst.startTlsTunnel(ctx); err != nil {
		t.Fatal(err)
	}
	defer inst.close()
	clientConn, derr := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", inst.localPort), 3*time.Second)
	if derr != nil {
		t.Fatal(derr)
	}
	defer clientConn.Close()
	_, werr := clientConn.Write([]byte("REGISTER sip:x SIP/2.0\r\nContent-Length: 0\r\n\r\n"))
	if werr != nil {
		t.Fatal(werr)
	}
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		mu.Lock()
		d := dials
		mu.Unlock()
		if d >= 1 {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	mu.Lock()
	d := dials
	mu.Unlock()
	if d < 1 {
		t.Fatalf("lazy dial never started immediately after revert, got %d dials", d)
	}
}
