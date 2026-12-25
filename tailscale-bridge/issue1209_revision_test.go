package tsbridge

import (
	"context"
	"errors"
	"fmt"
	"net"
	"strconv"
	"sync"
	"testing"
	"time"
)

// hangFirstDialer hangs (no answer, exactly like the settling peer path)
// for the first dialTCP calls until their attempt window expires, then
// dials for real; counts every call. The hang is the #1209 cause: fail-first
// dialers that return at once do NOT show the hang-until-window case.
type hangFirstDialer struct {
	dialMu sync.Mutex
	calls  int
	hang   int
	real   func(ctx context.Context, target string) (net.Conn, error)
}

func (h *hangFirstDialer) dial(ctx context.Context, target string) (net.Conn, error) {
	h.dialMu.Lock()
	h.calls++
	n := h.calls
	h.dialMu.Unlock()
	if n <= h.hang {
		<-ctx.Done() // the first dial hangs until its window expires
		return nil, ctx.Err()
	}
	return h.real(ctx, target)
}

func (h *hangFirstDialer) count() int {
	h.dialMu.Lock()
	defer h.dialMu.Unlock()
	return h.calls
}

// TestRevisionHangFirstDialTlsConnectedUnder2_5s covers the hang-until-
// window case (#1319 window revision): the FIRST dial hangs until its
// attempt window expires before the retry; a full per-connection window
// (12s) burns 12s+ of slow start before the 300ms retry even with ride-out
// retries. The growing first window is short (1.5s), so the hung first
// attempt costs only 1.5s + 300ms gap: the second attempt works and the
// line is connected under 2.5s — inside the 6.0s cold-start pass mark
// (a hung fixed 3s attempt + gap = 3.3s overhead landed at 6.3-6.9s).
func TestRevisionHangFirstDialTlsConnectedUnder2_5s(t *testing.T) {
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
	hd := &hangFirstDialer{
		hang: 1,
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
		dialTCP:    hd.dial,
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
	case <-time.After(2500 * time.Millisecond):
		t.Fatalf("first dial hung its window and the ride-out never connected the line")
	}
	elapsed := time.Since(start)
	if elapsed >= 2500*time.Millisecond {
		t.Fatalf("line connected in %v, want under 2.5s: the first dial hung its full window before the retry", elapsed)
	}
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if hd.count() >= 2 {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if hd.count() < 2 {
		t.Fatalf("hang failure did not retry: %d dial calls", hd.count())
	}
}

// TestRevisionHangFirstDialTcpConnectedUnder2_5s is the TCP handler twin.
func TestRevisionHangFirstDialTcpConnectedUnder2_5s(t *testing.T) {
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
	hd := &hangFirstDialer{
		hang: 1,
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
		dialTCP:    hd.dial,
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
	case <-time.After(2500 * time.Millisecond):
		t.Fatalf("first dial hung its window and the ride-out never connected the line")
	}
	elapsed := time.Since(start)
	if elapsed >= 2500*time.Millisecond {
		t.Fatalf("line connected in %v, want under 2.5s: the first dial hung its full window before the retry", elapsed)
	}
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if hd.count() >= 2 {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if hd.count() < 2 {
		t.Fatalf("hang failure did not retry: %d dial calls", hd.count())
	}
}

// goneTriggerDialer hangs the first dialTCP calls until the test closes
// trigger (after the engine connection went away), then fails transiently:
// the handler must stop retrying as soon as clientConn closed, before any
// further dial goes upstream.
type goneTriggerDialer struct {
	dialMu  sync.Mutex
	calls   int
	trigger chan struct{}
	real    func(ctx context.Context, target string) (net.Conn, error)
}

func (g *goneTriggerDialer) dial(ctx context.Context, target string) (net.Conn, error) {
	g.dialMu.Lock()
	g.calls++
	n := g.calls
	g.dialMu.Unlock()
	if n == 1 {
		<-g.trigger
		return nil, errors.New("peer path settling (transient)")
	}
	return g.real(ctx, target)
}

func (g *goneTriggerDialer) count() int {
	g.dialMu.Lock()
	defer g.dialMu.Unlock()
	return g.calls
}

// TestRevisionClientGoneDuringRetryTcpNothingUpstream is the TCP handler twin.
func TestRevisionClientGoneDuringRetryTcpNothingUpstream(t *testing.T) {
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
	trigger := make(chan struct{})
	gd := &goneTriggerDialer{
		trigger: trigger,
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
		dialTCP:    gd.dial,
	}
	if err := inst.startTcp(ctx); err != nil {
		t.Fatal(err)
	}
	defer inst.close()
	clientConn, derr := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", inst.localPort), 3*time.Second)
	if derr != nil {
		t.Fatal(derr)
	}
	if _, werr := clientConn.Write([]byte("INVITE sip:x SIP/2.0\r\nContent-Length: 0\r\n\r\n")); werr != nil {
		t.Fatal(werr)
	}
	time.Sleep(400 * time.Millisecond)
	_ = clientConn.Close()
	time.Sleep(200 * time.Millisecond)
	close(trigger)
	time.Sleep(1200 * time.Millisecond)
	if n := gd.count(); n != 1 {
		t.Fatalf("retry continued after the engine hung up: %d dial calls, want 1 (nothing upstream)", n)
	}
	select {
	case c := <-accepted:
		_ = c.Close()
		t.Fatal("something was sent upstream after the engine hung up during the retry")
	default:
	}
}

// TestRevisionClientGoneDuringRetryTlsNothingUpstream pins the #1319
// revision client-gone stop: the engine closes its loopback connection
// while the remote leg still retries; the relay must stop retrying as
// soon as clientConn closed and send nothing upstream — not ride out the
// budget and deliver the stale first frame (possibly the INVITE the caller
// already cancelled) after the user gave up.
func TestRevisionClientGoneDuringRetryTlsNothingUpstream(t *testing.T) {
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
	trigger := make(chan struct{})
	gd := &goneTriggerDialer{
		trigger: trigger,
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
		dialTCP:    gd.dial,
	}
	if err := inst.startTlsTunnel(ctx); err != nil {
		t.Fatal(err)
	}
	defer inst.close()
	clientConn, derr := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", inst.localPort), 3*time.Second)
	if derr != nil {
		t.Fatal(derr)
	}
	if _, werr := clientConn.Write([]byte("INVITE sip:x SIP/2.0\r\nContent-Length: 0\r\n\r\n")); werr != nil {
		t.Fatal(werr)
	}
	time.Sleep(400 * time.Millisecond) // inside the first attempt's dial, then the caller gives up
	_ = clientConn.Close()
	time.Sleep(200 * time.Millisecond) // let the engine-gone watcher fire first
	close(trigger)
	time.Sleep(1200 * time.Millisecond) // retry gap is 300ms; a retry would have fired
	if n := gd.count(); n != 1 {
		t.Fatalf("retry continued after the engine hung up: %d dial calls, want 1 (nothing upstream)", n)
	}
	select {
	case c := <-accepted:
		_ = c.Close()
		t.Fatal("something was sent upstream after the engine hung up during the retry")
	default:
	}
}

// TestRevisionClientGoneDuringRetryGapNothingUpstream closes the engine
// during the retry gap between attempts: the stop must fire in the gap
// select too, before the next dial goes upstream.
func TestRevisionClientGoneDuringRetryGapNothingUpstream(t *testing.T) {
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
	var dialMu sync.Mutex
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
			dialMu.Lock()
			dials++
			n := dials
			dialMu.Unlock()
			if n == 1 {
				time.Sleep(250 * time.Millisecond) // widen the window before the transient failure
				return nil, errors.New("peer path settling (transient)")
			}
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
	if _, werr := clientConn.Write([]byte("REGISTER sip:x SIP/2.0\r\nContent-Length: 0\r\n\r\n")); werr != nil {
		t.Fatal(werr)
	}
	time.Sleep(120 * time.Millisecond) // inside the first attempt's failure window
	_ = clientConn.Close()
	time.Sleep(2 * time.Second) // retry gap is 300ms; a retry would have fired
	dialMu.Lock()
	d := dials
	dialMu.Unlock()
	if d != 1 {
		t.Fatalf("retry fired after the engine hung up in the gap: %d dial calls, want 1", d)
	}
	select {
	case c := <-accepted:
		_ = c.Close()
		t.Fatal("something was sent upstream after the engine hung up during the retry gap")
	default:
	}
}
