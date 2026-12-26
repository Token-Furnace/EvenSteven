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

	"tailscale.com/tsnet"
)

// failFirstDialer fails the first dialTCP calls with a transient
// (non-final) error, then dials for real; counts every call.
type failFirstDialer struct {
	dialMu sync.Mutex
	calls  int
	fails  int
	real   func(ctx context.Context, target string) (net.Conn, error)
	failFn func() error
}

func (f *failFirstDialer) dial(ctx context.Context, target string) (net.Conn, error) {
	f.dialMu.Lock()
	f.calls++
	n := f.fails
	f.dialMu.Unlock()
	if f.calls <= n {
		if f.failFn != nil {
			return nil, f.failFn()
		}
		return nil, errors.New("peer path settling (transient)")
	}
	return f.real(ctx, target)
}

func (f *failFirstDialer) count() int {
	f.dialMu.Lock()
	defer f.dialMu.Unlock()
	return f.calls
}

// TestHandleTlsConnectionRetriesTransientFirstDial pins the #1209 first-dial
// retry: a fresh relay's first TLS dial failing transiently (peer path still
// settling right after tsnet reports connected) retries bounded instead of
// dropping the engine's connection; the second attempt rides out the settle
// and the connection is served.
func TestHandleTlsConnectionRetriesTransientFirstDial(t *testing.T) {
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
	fd := &failFirstDialer{
		fails: 1,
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
		dialTCP:    fd.dial,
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
	if _, werr := clientConn.Write([]byte("REGISTER sip:x SIP/2.0\r\nContent-Length: 0\r\n\r\n")); werr != nil {
		t.Fatal(werr)
	}
	select {
	case <-accepted:
	case <-time.After(5 * time.Second):
		t.Fatal("remote leg never dialed after transient first failure")
	}
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if fd.count() >= 2 {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if fd.count() < 2 {
		t.Fatalf("transient failure did not retry: %d dial calls", fd.count())
	}
}

// TestHandleTlsConnectionNoRetryOnRefused pins the final-verdict break: a
// fast refusal (path up, peer refusing) never retries, exactly as before.
func TestHandleTlsConnectionNoRetryOnRefused(t *testing.T) {
	installTestCallbacks(t)
	cert, pool := testCAAndLeaf(t)
	tlsAddr, _, closeFn := startTestTlsServer(t, cert)
	defer closeFn()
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
			dialMu.Unlock()
			return nil, errors.New("connection refused")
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
	if _, werr := clientConn.Write([]byte("REGISTER sip:x SIP/2.0\r\nContent-Length: 0\r\n\r\n")); werr != nil {
		t.Fatal(werr)
	}
	time.Sleep(800 * time.Millisecond) // retry gap is 300ms; a retry would have fired
	dialMu.Lock()
	d := dials
	dialMu.Unlock()
	if d != 1 {
		t.Fatalf("fast refusal retried: %d dial calls, want 1", d)
	}
}

// TestHandleTlsConnectionNoRetryOnCertDate pins the fail-closed break: a
// certificate-date handshake failure never retries.
func TestHandleTlsConnectionNoRetryOnCertDate(t *testing.T) {
	installTestCallbacks(t)
	notYet := time.Now().Add(-2 * time.Hour)
	expired := notYet.Add(-time.Hour)
	cert, pool := testCAAndLeafWindow(t, expired, notYet)
	tlsAddr, _, closeFn := startTestTlsServer(t, cert)
	defer closeFn()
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
			dialMu.Unlock()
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
	if _, werr := clientConn.Write([]byte("REGISTER sip:x SIP/2.0\r\nContent-Length: 0\r\n\r\n")); werr != nil {
		t.Fatal(werr)
	}
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		dialMu.Lock()
		d := dials
		dialMu.Unlock()
		if d >= 1 {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	time.Sleep(800 * time.Millisecond)
	dialMu.Lock()
	d := dials
	dialMu.Unlock()
	if d != 1 {
		t.Fatalf("certificate-date failure retried: %d dial calls, want 1", d)
	}
}

// TestProbeRetriesTransientFirstDial pins the async test connection's bounded
// retry: fail-first-then-succeed still yields the healthy cached verdict with
// exactly two dial attempts inside the one coalesced test connection.
func TestProbeRetriesTransientFirstDial(t *testing.T) {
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
	fd := &failFirstDialer{
		fails: 1,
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
		dialTCP:    fd.dial,
	}
	dc := installDateFailureTestCallback(t)
	mu.Lock()
	oldServer := server
	oldState := curState
	server = &tsnet.Server{}
	curState = "RUNNING"
	runGenAt, stopGenAt := runGen, relayStopGen
	relays[inst.key] = inst
	mu.Unlock()
	defer func() {
		mu.Lock()
		server = oldServer
		curState = oldState
		delete(relays, inst.key)
		mu.Unlock()
	}()
	kickAsyncDateProbe(inst, runGenAt, stopGenAt)
	waitDateProbeDone(t, inst)
	inst.dateMu.Lock()
	got := inst.dateCode
	inst.dateMu.Unlock()
	if got != -1 {
		t.Fatalf("healthy registrar async test code = %d, want -1 after retry", got)
	}
	select {
	case <-dc.firedCh:
		t.Fatal("healthy registrar must not fire the date failure callback")
	default:
	}
	if fd.count() != 2 {
		t.Fatalf("transient probe failure did not retry exactly once: %d dial calls", fd.count())
	}
}

// TestProbeNoRetryOnRefused pins the final-verdict break on the async test
// connection: fast refusal never retries.
func TestProbeNoRetryOnRefused(t *testing.T) {
	installTestCallbacks(t)
	cert, pool := testCAAndLeaf(t)
	tlsAddr, _, closeFn := startTestTlsServer(t, cert)
	defer closeFn()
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
			dialMu.Unlock()
			return nil, errors.New("connection refused")
		},
	}
	dc := installDateFailureTestCallback(t)
	mu.Lock()
	oldServer := server
	oldState := curState
	server = &tsnet.Server{}
	curState = "RUNNING"
	runGenAt, stopGenAt := runGen, relayStopGen
	relays[inst.key] = inst
	mu.Unlock()
	defer func() {
		mu.Lock()
		server = oldServer
		curState = oldState
		delete(relays, inst.key)
		mu.Unlock()
	}()
	kickAsyncDateProbe(inst, runGenAt, stopGenAt)
	waitDateProbeDone(t, inst)
	dialMu.Lock()
	d := dials
	dialMu.Unlock()
	if d != 1 {
		t.Fatalf("fast refusal retried on the probe: %d dial calls, want 1", d)
	}
	select {
	case <-dc.firedCh:
		t.Fatal("refused probe must not fire the date failure callback")
	default:
	}
}

// TestPassMarkFirstDialRidesOutRouteNotUp is the purposeful #1209 pass-mark
// repro: the engine dials the relay loopback BEFORE the tailnet route to the
// remote is there (dial before route there), exactly like the app start whose
// first REGISTER burned the 503 ladder while the peer path settled. The fake
// route refuses the first dials while it is not up; the fix must ride the
// first dial out until the route answers instead of dropping the engine's
// connection after a bounded couple of attempts.
func TestPassMarkFirstDialRidesOutRouteNotUp(t *testing.T) {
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
	// Route not up: the first four dials fail while the tailnet route to
	// the remote is still settling; from the fifth the route answers.
	fd := &failFirstDialer{
		fails: 4,
		real: func(ctx context.Context, target string) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, "tcp", target)
		},
		failFn: func() error {
			return errors.New("tailnet route not up yet (peer path settling)")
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
		dialTCP:    fd.dial,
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
	// Dial before route there: the REGISTER goes out at once, before the
	// fake route answers.
	if _, werr := clientConn.Write([]byte("REGISTER sip:x SIP/2.0\r\nContent-Length: 0\r\n\r\n")); werr != nil {
		t.Fatal(werr)
	}
	select {
	case <-accepted:
	case <-time.After(15 * time.Second):
		t.Fatal("first dial dropped while the route was still settling: repro not handled")
	}
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		if fd.count() >= 5 {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if fd.count() < 5 {
		t.Fatalf("ride-out stopped early: %d dial calls, want the route-up attempt reached", fd.count())
	}
}

// TestPassMarkProbeRidesOutRouteNotUp is the purposeful repro for the async
// test connection: kicked before the route is there, its first dials fail
// while it settles; the fix rides the test connection out until the route
// answers so the failed-first-test-connection verdict disappears inside the
// settle window instead of caching a lazy failure after two attempts.
func TestPassMarkProbeRidesOutRouteNotUp(t *testing.T) {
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
	fd := &failFirstDialer{
		fails: 4,
		real: func(ctx context.Context, target string) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, "tcp", target)
		},
		failFn: func() error {
			return errors.New("tailnet route not up yet (peer path settling)")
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
		dialTCP:    fd.dial,
	}
	dc := installDateFailureTestCallback(t)
	mu.Lock()
	oldServer := server
	oldState := curState
	server = &tsnet.Server{}
	curState = "RUNNING"
	runGenAt, stopGenAt := runGen, relayStopGen
	relays[inst.key] = inst
	mu.Unlock()
	defer func() {
		mu.Lock()
		server = oldServer
		curState = oldState
		delete(relays, inst.key)
		mu.Unlock()
	}()
	kickAsyncDateProbe(inst, runGenAt, stopGenAt)
	waitDateProbeDone(t, inst)
	inst.dateMu.Lock()
	got := inst.dateCode
	inst.dateMu.Unlock()
	if got != -1 {
		t.Fatalf("healthy registrar async test code = %d after route settle, want -1", got)
	}
	select {
	case <-dc.firedCh:
		t.Fatal("healthy registrar must not fire the date failure callback")
	default:
	}
	if fd.count() != 5 {
		t.Fatalf("probe ride-out stopped early: %d dial calls, want the route-up attempt reached (5)", fd.count())
	}
}
