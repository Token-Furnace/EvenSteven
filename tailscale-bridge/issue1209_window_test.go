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

// TestFirstDialWindowByAttemptTable pins the growing window ladder by
// attempt number (#1319 window revision): 1.5 / 2 / 3 / 5 s, then all the
// rest ~7s — ONE shared function for the TLS handler, the TCP handler and
// the async test connection.
func TestFirstDialWindowByAttemptTable(t *testing.T) {
	cases := []struct {
		attempt int
		want    time.Duration
	}{
		{1, 1500 * time.Millisecond},
		{2, 2 * time.Second},
		{3, 3 * time.Second},
		{4, 5 * time.Second},
		{5, 7 * time.Second},
		{6, 7 * time.Second},
		{7, 7 * time.Second},
		{12, 7 * time.Second},
	}
	for _, tc := range cases {
		if got := firstDialWindowByAttempt(tc.attempt); got != tc.want {
			t.Fatalf("firstDialWindowByAttempt(%d) = %v, want %v", tc.attempt, got, tc.want)
		}
	}
}

// TestFirstDialWindowSequenceTable walks the ride-out arithmetic end to end:
// growing windows capped by the budget left, 300ms gaps, firstDialRideBudget
// 20s TOTAL — exactly five attempts fit (1.5 / 2 / 3 / 5 / 7s) and the budget
// dies at 20s without a sixth.
func TestFirstDialWindowSequenceTable(t *testing.T) {
	want := []time.Duration{
		1500 * time.Millisecond,
		2 * time.Second,
		3 * time.Second,
		5 * time.Second,
		7 * time.Second,
	}
	remaining := firstDialRideBudget
	attempt := 0
	var got []time.Duration
	for {
		attempt++
		if remaining <= 0 {
			break
		}
		window := firstDialWindowByAttempt(attempt)
		if window > remaining {
			window = remaining
		}
		got = append(got, window)
		remaining -= window
		if remaining <= 0 {
			break
		}
		remaining -= firstDialRetryGap // the pause between attempts
	}
	if len(got) != len(want) {
		t.Fatalf("ride-out attempts = %d, want %d (windows %v)", len(got), len(want), got)
	}
	for i := range want {
		if got[i] != want[i] {
			t.Fatalf("attempt %d window = %v, want %v", i+1, got[i], want[i])
		}
	}
	if remaining > 0 {
		t.Fatalf("budget left after the ladder = %v, want it spent", remaining)
	}
}

// slowFarDialer sleeps slowPerDial before connecting for real — a very slow
// far end whose TCP+TLS needs slowPerDial per dial; counts every call. Dials
// cut by their window return the deadline error exactly like the settle hang.
type slowFarDialer struct {
	dialMu      sync.Mutex
	calls       int
	slowPerDial time.Duration
	real        func(ctx context.Context, target string) (net.Conn, error)
}

func (s *slowFarDialer) dial(ctx context.Context, target string) (net.Conn, error) {
	s.dialMu.Lock()
	s.calls++
	s.dialMu.Unlock()
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	case <-time.After(s.slowPerDial):
	}
	return s.real(ctx, target)
}

func (s *slowFarDialer) count() int {
	s.dialMu.Lock()
	defer s.dialMu.Unlock()
	return s.calls
}

// TestWindowSlowFarEndSixSecondsPerDialTls pins the slow-network side of the
// window revision (#1319): a far end needing 6s per dial used to connect
// inside the old 12s window but NEVER did under fixed ~3.3s-max attempts
// (regression). The growing ladder reaches a 7s attempt inside the 20s
// budget, so the slow leg still connects within 20s.
func TestWindowSlowFarEndSixSecondsPerDialTls(t *testing.T) {
	installTestCallbacks(t)
	cert, pool := testCAAndLeaf(t)
	tlsAddr, accept, closeFn := startTestTlsServer(t, cert)
	defer closeFn()
	accepted := make(chan net.Conn, 8)
	go func() {
		for {
			conn, err := accept()
			if err != nil {
				return
			}
			accepted <- conn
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
	sd := &slowFarDialer{
		slowPerDial: 6 * time.Second,
		real: func(ctx context.Context, target string) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, "tcp", target)
		},
	}
	inst := &sipRelayInstance{
		transport:  "TLS",
		remoteHost: "127.0.0.1",
		remotePort: port,
		tlsRootCAs: pool,
		ctx:        ctx,
		cancel:     cancel,
		key:        fmt.Sprintf("127.0.0.1:%d:TLS", port),
		dialTCP:    sd.dial,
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
	start := time.Now()
	if _, werr := clientConn.Write([]byte("REGISTER sip:x SIP/2.0\r\nContent-Length: 0\r\n\r\n")); werr != nil {
		t.Fatal(werr)
	}
	select {
	case <-accepted:
	case <-time.After(20 * time.Second):
		t.Fatalf("slow far end (6s per dial) never connected inside the 20s ride-out budget")
	}
	elapsed := time.Since(start)
	if elapsed >= 20*time.Second {
		t.Fatalf("slow far end connected in %v, want within 20s", elapsed)
	}
	if n := sd.count(); n < 5 {
		t.Fatalf("slow far end dialed %d times, want the growing ladder to reach the 7s attempt (>=5)", n)
	}
}

// TestWindowSlowFarEndSixSecondsPerDialTcp is the TCP handler twin.
func TestWindowSlowFarEndSixSecondsPerDialTcp(t *testing.T) {
	installTestCallbacks(t)
	remoteLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer remoteLn.Close()
	accepted := make(chan net.Conn, 8)
	go func() {
		for {
			conn, err := remoteLn.Accept()
			if err != nil {
				return
			}
			accepted <- conn
		}
	}()
	_, portStr, err := net.SplitHostPort(remoteLn.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	port, err := strconv.Atoi(portStr)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	sd := &slowFarDialer{
		slowPerDial: 6 * time.Second,
		real: func(ctx context.Context, target string) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, "tcp", target)
		},
	}
	inst := &sipRelayInstance{
		transport:  "TCP",
		remoteHost: "127.0.0.1",
		remotePort: port,
		ctx:        ctx,
		cancel:     cancel,
		key:        fmt.Sprintf("127.0.0.1:%d:TCP", port),
		dialTCP:    sd.dial,
	}
	if err := inst.startTcp(ctx); err != nil {
		t.Fatal(err)
	}
	defer inst.close()
	clientConn, derr := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", inst.localPort), 3*time.Second)
	if derr != nil {
		t.Fatal(derr)
	}
	defer clientConn.Close()
	start := time.Now()
	if _, werr := clientConn.Write([]byte("REGISTER sip:x SIP/2.0\r\nContent-Length: 0\r\n\r\n")); werr != nil {
		t.Fatal(werr)
	}
	select {
	case <-accepted:
	case <-time.After(20 * time.Second):
		t.Fatalf("slow far end (6s per dial) never connected inside the 20s ride-out budget")
	}
	elapsed := time.Since(start)
	if elapsed >= 20*time.Second {
		t.Fatalf("slow far end connected in %v, want within 20s", elapsed)
	}
	if n := sd.count(); n < 5 {
		t.Fatalf("slow far end dialed %d times, want the growing ladder to reach the 7s attempt (>=5)", n)
	}
}
