package tsbridge

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

// Issue #491 v2 peer-gate tests.
//
// SO_PEERCRED on TCP always returns the sentinel on Linux/Android
// (see peer_cred.go), so the decision is exercised through the
// two seams (peerCredUID, peerOwnProcessCheck) for handler/decision
// logic, while the production inode check itself is pinned
// against real loopback TCP sockets (same-process dialer and a
// foreign child-process dialer) and against fake /proc tables
// (peer_inode.go parser/orientation). v1's "sentinel falls back to
// allow" cases are replaced by inode-decides cases.

// TestMain installs a test-only shim for the inode seam: a
// net.Pipe conn can only be created by in-process code, so for
// the many pre-existing handler tests that drive handlers with
// net.Pipe fakes it stands in for "same process" when (and only
// when) the conn has no TCP addresses. Real TCP conns — every
// production conn, and every real-loopback test conn — go through
// the production check unchanged. Tests that need the strict
// production behaviour for a fake conn call
// productionPeerIsOwnProcess directly. This shim exists only in
// the test binary; productionPeerIsOwnProcess remains fail-closed
// for non-TCP conns.
func TestMain(m *testing.M) {
	// Keep the process-global relay stats ticker out of tests: it
	// would drain/assert-race the very windows the stats tests
	// drive manually (ccpump flake on #666). Set before the first
	// trackRelayLive starts the ticker; manual flushRelayStats
	// calls still exercise the production flush path.
	relayStatsInterval = time.Hour
	prod := peerOwnProcessCheck
	peerOwnProcessCheck = func(conn net.Conn) bool {
		if _, _, ok := tcpConnAddrs(conn); !ok {
			return true
		}
		return prod(conn)
	}
	os.Exit(m.Run())
}

func stubPeerCredUID(t *testing.T, uid int, err error) {
	t.Helper()
	old := peerCredUID
	peerCredUID = func(net.Conn) (int, error) { return uid, err }
	t.Cleanup(func() { peerCredUID = old })
}

func stubPeerOwnProcess(t *testing.T, own bool) {
	t.Helper()
	old := peerOwnProcessCheck
	peerOwnProcessCheck = func(net.Conn) bool { return own }
	t.Cleanup(func() { peerOwnProcessCheck = old })
}

func foreignTestUID() int {
	if os.Getuid() == 2000 { // adb shell
		return 2001
	}
	return 2000
}

const peerCredRegisterFrame = "REGISTER sip:127.0.0.1 SIP/2.0\r\n" +
	"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-peeruid\r\n" +
	"From: <sip:101@127.0.0.1>;tag=1\r\n" +
	"To: <sip:101@127.0.0.1>\r\n" +
	"Call-ID: peeruid1\r\n" +
	"CSeq: 1 REGISTER\r\n" +
	"Contact: <sip:101@127.0.0.1:5060;transport=tcp>\r\n" +
	"Content-Length: 0\r\n\r\n"

func TestRelayPeerGateDecision(t *testing.T) {
	clientSide, relaySide := net.Pipe()
	defer func() { _ = clientSide.Close() }()
	defer func() { _ = relaySide.Close() }()
	own := os.Getuid()
	cases := []struct {
		name    string
		uid     int
		err     error
		ownProc bool
		refused bool
	}{
		// Primary (inode) check decides when the cred is the
		// normal TCP sentinel; v1 allowed these, v2 refuses the
		// not-own ones.
		{"sentinel + own process accepted", 0, errPeerCredUnavailable, true, false},
		{"sentinel + foreign process refused", 0, errPeerCredUnavailable, false, true},
		{"wrapped sentinel + foreign process refused", 0, fmt.Errorf("peer creds: %w", errPeerCredUnavailable), false, true},
		// Real creds are an additional signal only: same-UID
		// does not bypass the inode check, foreign UID refuses
		// even when the inode check would pass.
		{"same UID + own process accepted", own, nil, true, false},
		{"same UID + foreign process refused", own, nil, false, true},
		{"foreign UID + own process refused (defense in depth)", foreignTestUID(), nil, true, true},
		{"foreign UID + foreign process refused", foreignTestUID(), nil, false, true},
		{"cred error refused fail-closed even if own", 0, errors.New("getsockopt boom"), true, true},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			stubPeerCredUID(t, tc.uid, tc.err)
			stubPeerOwnProcess(t, tc.ownProc)
			if got := relayPeerUIDRefused(relaySide); got != tc.refused {
				t.Fatalf("relayPeerUIDRefused(uid=%d, err=%v, own=%v) = %v, want %v", tc.uid, tc.err, tc.ownProc, got, tc.refused)
			}
		})
	}
}

// TestPeerGateRefusesHandlersBeforeDial pins the security
// property for every TCP-family handler: foreign creds, cred
// errors, and sentinel-with-foreign-inode all return promptly
// with zero upstream dials.
func TestPeerGateRefusesHandlersBeforeDial(t *testing.T) {
	modes := []struct {
		name    string
		uid     int
		err     error
		ownProc bool
	}{
		{"foreign UID", foreignTestUID(), nil, true},
		{"cred error", 0, errors.New("getsockopt boom"), true},
		{"sentinel not-own-process", 0, errPeerCredUnavailable, false},
	}
	for _, mode := range modes {
		for _, handlerName := range []string{"tcp", "tls", "socks"} {
			t.Run(handlerName+"/"+mode.name, func(t *testing.T) {
				stubPeerCredUID(t, mode.uid, mode.err)
				stubPeerOwnProcess(t, mode.ownProc)
				var dials atomic.Int32
				inst := &sipRelayInstance{
					transport: "TCP", remoteHost: "127.0.0.1", remotePort: 5061,
					socksMode: true, turnMode: handlerName == "socks",
					dialTCP: func(context.Context, string) (net.Conn, error) {
						dials.Add(1)
						a, b := net.Pipe()
						_ = b
						return a, nil
					},
					dialSocksRemoteFn: func(context.Context) (net.Conn, error) {
						dials.Add(1)
						a, b := net.Pipe()
						_ = b
						return a, nil
					},
				}
				ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
				defer cancel()
				clientSide, relaySide := net.Pipe()
				defer func() { _ = clientSide.Close() }()
				done := make(chan struct{})
				go func() {
					defer close(done)
					switch handlerName {
					case "tcp":
						inst.handleTcpConnection(ctx, relaySide, "127.0.0.1:5060")
					case "tls":
						inst.handleTlsConnection(ctx, relaySide, "127.0.0.1:5060")
					case "socks":
						inst.handleSocksConnection(ctx, relaySide, "127.0.0.1:5060")
					}
				}()
				select {
				case <-done:
				case <-time.After(3 * time.Second):
					t.Fatal("handler did not refuse promptly")
				}
				if n := dials.Load(); n != 0 {
					t.Fatalf("upstream dialed %d times, want 0 (refuse before dial)", n)
				}
				_ = clientSide.SetReadDeadline(time.Now().Add(2 * time.Second))
				if _, err := clientSide.Read(make([]byte, 16)); err == nil {
					t.Fatal("client read succeeded, want closed connection")
				}
			})
		}
	}
}

func TestPeerGateAcceptsOwnProcessTcpHandler(t *testing.T) {
	stubPeerCredUID(t, os.Getuid(), nil)
	stubPeerOwnProcess(t, true)
	registrarConns := make(chan net.Conn, 1)
	inst := &sipRelayInstance{
		transport: "TCP", remoteHost: "127.0.0.1", remotePort: 5061,
		dialTCP: func(context.Context, string) (net.Conn, error) {
			a, b := net.Pipe()
			registrarConns <- b
			return a, nil
		},
	}
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	clientSide, relaySide := net.Pipe()
	done := make(chan struct{})
	go func() {
		defer close(done)
		inst.handleTcpConnection(ctx, relaySide, "127.0.0.1:5060")
	}()
	go func() { _, _ = clientSide.Write([]byte(peerCredRegisterFrame)) }()
	var registrar net.Conn
	select {
	case registrar = <-registrarConns:
	case <-time.After(5 * time.Second):
		t.Fatal("own-process connection never dialed upstream")
	}
	_ = registrar.SetReadDeadline(time.Now().Add(5 * time.Second))
	got, err := readSipTcpFrame(bufio.NewReader(registrar))
	if err != nil {
		t.Fatalf("registrar never received frame: %v", err)
	}
	if !strings.Contains(string(got), "REGISTER") {
		t.Fatalf("registrar got:\n%s", got)
	}
	_ = clientSide.Close()
	_ = registrar.Close()
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatal("handler did not exit after close")
	}
}

func TestPeerGateAcceptsOwnProcessTlsHandler(t *testing.T) {
	stubPeerCredUID(t, os.Getuid(), nil)
	stubPeerOwnProcess(t, true)
	cert, pool := testCAAndLeaf(t)
	addr, accept, closeFn := startTestTlsServer(t, cert)
	defer closeFn()
	received := make(chan string, 1)
	go func() {
		conn, err := accept()
		if err != nil {
			return
		}
		defer func() { _ = conn.Close() }()
		frame, err := readSipTcpFrame(bufio.NewReader(conn))
		if err == nil {
			received <- string(frame)
		}
	}()
	inst := &sipRelayInstance{
		transport: "TLS", remoteHost: "127.0.0.1", remotePort: 5061, tlsRootCAs: pool,
		dialTCP: func(ctx context.Context, _ string) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, "tcp", addr)
		},
	}
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	clientSide, relaySide := net.Pipe()
	done := make(chan struct{})
	go func() {
		defer close(done)
		inst.handleTlsConnection(ctx, relaySide, "127.0.0.1:5060")
	}()
	go func() { _, _ = clientSide.Write([]byte(peerCredRegisterFrame)) }()
	select {
	case got := <-received:
		if !strings.Contains(got, "REGISTER") {
			t.Fatalf("TLS server did not receive REGISTER:\n%s", got)
		}
	case <-time.After(6 * time.Second):
		t.Fatal("own-process TLS connection never forwarded (gate over-refused?)")
	}
	_ = clientSide.Close()
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatal("handler did not exit after close")
	}
}

func TestPeerGateAcceptsOwnProcessSocksHandlerDial(t *testing.T) {
	stubPeerCredUID(t, os.Getuid(), nil)
	stubPeerOwnProcess(t, true)
	var dials atomic.Int32
	inst := &sipRelayInstance{
		transport: "SOCKS5TURN", remoteHost: "127.0.0.1", remotePort: 5061,
		socksMode: true, turnMode: true, turnCfg: &turnConfig{},
		dialSocksRemoteFn: func(context.Context) (net.Conn, error) {
			dials.Add(1)
			a, b := net.Pipe()
			go func() { _ = b.Close() }()
			return a, nil
		},
	}
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	clientSide, relaySide := net.Pipe()
	done := make(chan struct{})
	go func() {
		defer close(done)
		inst.handleSocksConnection(ctx, relaySide, "127.0.0.1:5060")
	}()
	bye := "BYE sip:101@127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-peeruid-bye\r\n" +
		"From: <sip:101@127.0.0.1>;tag=1\r\nTo: <sip:127.0.0.1>;tag=2\r\n" +
		"Call-ID: peeruid-bye\r\nCSeq: 2 BYE\r\nContent-Length: 0\r\n\r\n"
	go func() { _, _ = clientSide.Write([]byte(bye)) }()
	deadline := time.Now().Add(5 * time.Second)
	for dials.Load() == 0 && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}
	if n := dials.Load(); n == 0 {
		t.Fatal("own-process SOCKS connection never dialed upstream (gate over-refused?)")
	}
	_ = clientSide.Close()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("SOCKS handler did not exit after close")
	}
}

// TestPeerGateAcceptLoopRefusesForeignCred pins the accept-loop
// placement for the cred signal: a real-TCP dial from this same
// test process (inode check would pass) is still refused when a
// hypothetical kernel reports a foreign UID.
func TestPeerGateAcceptLoopRefusesForeignCred(t *testing.T) {
	stubPeerCredUID(t, foreignTestUID(), nil)
	for _, tc := range []struct {
		name  string
		start func(*sipRelayInstance, context.Context) error
	}{
		{"tcp", func(s *sipRelayInstance, ctx context.Context) error { return s.startTcp(ctx) }},
		{"tls", func(s *sipRelayInstance, ctx context.Context) error { return s.startTlsTunnel(ctx) }},
		{"socks", func(s *sipRelayInstance, ctx context.Context) error { return s.startSocksTunnel(ctx) }},
	} {
		t.Run(tc.name, func(t *testing.T) {
			var dials atomic.Int32
			inst := &sipRelayInstance{
				transport: "TCP", remoteHost: "127.0.0.1", remotePort: 5061,
				socksMode: true, turnMode: true,
				dialTCP: func(context.Context, string) (net.Conn, error) {
					dials.Add(1)
					a, b := net.Pipe()
					_ = b
					return a, nil
				},
				dialSocksRemoteFn: func(context.Context) (net.Conn, error) {
					dials.Add(1)
					a, b := net.Pipe()
					_ = b
					return a, nil
				},
			}
			ctx, cancel := context.WithCancel(context.Background())
			defer cancel()
			inst.ctx = ctx
			inst.cancel = cancel
			if err := tc.start(inst, ctx); err != nil {
				t.Fatal(err)
			}
			defer inst.close()
			conn, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", inst.localPort), 3*time.Second)
			if err != nil {
				t.Fatal(err)
			}
			defer func() { _ = conn.Close() }()
			_ = conn.SetReadDeadline(time.Now().Add(3 * time.Second))
			if _, err := conn.Read(make([]byte, 16)); err == nil {
				t.Fatal("foreign-cred connection not closed by accept loop")
			}
			if n := dials.Load(); n != 0 {
				t.Fatalf("upstream dialed %d times, want 0", n)
			}
		})
	}
}

// --- Production inode check against real sockets ---

func requireLinuxProcTCP(t *testing.T) {
	t.Helper()
	if runtime.GOOS != "linux" && runtime.GOOS != "android" {
		t.Skipf("production /proc inode check needs linux/android, GOOS=%s", runtime.GOOS)
	}
	for _, p := range []string{"/proc/net/tcp", "/proc/self/net/tcp"} {
		if _, err := os.ReadFile(p); err == nil {
			return
		}
	}
	t.Skip("no readable /proc/net/tcp table on this host; own/foreign inode tests would be vacuous")
}

// realTCPPair returns (acceptedServerSide, clientSide) for one
// loopback TCP connection dialed and accepted by this process.
func realTCPPair(t *testing.T, network, addr string) (net.Conn, net.Conn) {
	t.Helper()
	ln, err := net.Listen(network, addr)
	if err != nil {
		t.Skipf("listen %s %s: %v", network, addr, err)
	}
	t.Cleanup(func() { _ = ln.Close() })
	accepted := make(chan net.Conn, 1)
	go func() {
		c, err := ln.Accept()
		if err == nil {
			accepted <- c
		}
	}()
	client, err := net.Dial(network, ln.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = client.Close() })
	select {
	case server := <-accepted:
		t.Cleanup(func() { _ = server.Close() })
		return server, client
	case <-time.After(3 * time.Second):
		t.Fatal("accept timed out")
		return nil, nil
	}
}

func TestPeerIsOwnProcessSameProcessRealTCP(t *testing.T) {
	requireLinuxProcTCP(t)
	server, _ := realTCPPair(t, "tcp4", "127.0.0.1:0")
	if !productionPeerIsOwnProcess(server) {
		t.Fatalf("productionPeerIsOwnProcess(same-process accepted conn) = false; local=%v remote=%v", server.LocalAddr(), server.RemoteAddr())
	}
	if !peerIsOwnProcess(server) {
		t.Fatal("peerIsOwnProcess(same-process accepted conn) = false, want true")
	}
	if relayPeerUIDRefused(server) {
		t.Fatal("relayPeerUIDRefused refused a real same-process TCP conn with production seams")
	}
}

func TestPeerIsOwnProcessSameProcessRealTCP6(t *testing.T) {
	requireLinuxProcTCP(t)
	server, _ := realTCPPair(t, "tcp6", "[::1]:0")
	if !productionPeerIsOwnProcess(server) {
		t.Fatalf("productionPeerIsOwnProcess(same-process v6 accepted conn) = false; local=%v remote=%v", server.LocalAddr(), server.RemoteAddr())
	}
}

// TestProductionPeerCredUIDRealTCP pins the empirical kernel
// behavior: on Linux/Android TCP sockets SO_PEERCRED yields no
// real UID (sentinel), classified unavailable; on a hypothetical
// kernel returning a real UID it must be our own (same-process
// dialer). A net.Pipe conn has no fd and must report unavailable
// creds and — in production code, unlike the TestMain test shim —
// must not be treated as own-process. A real foreign cred must
// refuse even though the inode check passes for this conn.
func TestProductionPeerCredUIDRealTCP(t *testing.T) {
	pipeClient, pipeRelay := net.Pipe()
	defer func() { _ = pipeClient.Close() }()
	defer func() { _ = pipeRelay.Close() }()
	if _, err := productionPeerCredUID(pipeRelay); !errors.Is(err, errPeerCredUnavailable) {
		t.Fatalf("net.Pipe cred err = %v, want errPeerCredUnavailable", err)
	}
	requireLinuxProcTCP(t)
	if productionPeerIsOwnProcess(pipeRelay) {
		t.Fatal("productionPeerIsOwnProcess(net.Pipe) = true, want false (fail-closed; TestMain shim is test-only)")
	}

	server, _ := realTCPPair(t, "tcp4", "127.0.0.1:0")
	uid, err := productionPeerCredUID(server)
	if err != nil {
		if !errors.Is(err, errPeerCredUnavailable) {
			t.Fatalf("productionPeerCredUID(real TCP) err = %v, want nil (own UID) or errPeerCredUnavailable sentinel", err)
		}
		t.Logf("real TCP SO_PEERCRED: unavailable sentinel (expected on Linux/Android): %v", err)
	} else if uid != os.Getuid() {
		t.Fatalf("productionPeerCredUID(real TCP) uid = %d, want own UID %d", uid, os.Getuid())
	}
	if relayPeerUIDRefused(server) {
		t.Fatal("relayPeerUIDRefused refused a real same-process TCP conn with production seams")
	}
	// Defense in depth: a real foreign cred refuses even though
	// this conn's client-socket inode is genuinely ours.
	stubPeerCredUID(t, foreignTestUID(), nil)
	if !relayPeerUIDRefused(server) {
		t.Fatal("relayPeerUIDRefused accepted real TCP conn with foreign cred despite own inode; want refused")
	}
}

// --- Foreign child-process dialer (TestHelperProcess pattern) ---

const peerHelperDialEnv = "TSBRIDGE_PEER_TEST_HELPER_DIAL"

// TestHelperProcessPeerDial is the child-process entry point: when
// re-executed by TestPeerIsOwnProcessForeignChildProcess with
// TSBRIDGE_PEER_TEST_HELPER_DIAL=<addr> it dials addr, signals
// readiness on stdout, and blocks until the peer closes or the
// parent kills it. In a normal test run (env unset) it returns
// immediately.
func TestHelperProcessPeerDial(t *testing.T) {
	addr := os.Getenv(peerHelperDialEnv)
	if addr == "" {
		return
	}
	conn, err := net.DialTimeout("tcp", addr, 5*time.Second)
	if err != nil {
		fmt.Fprintf(os.Stderr, "helper dial %s: %v\n", addr, err)
		os.Exit(2)
	}
	defer func() { _ = conn.Close() }()
	fmt.Fprintln(os.Stdout, "ready")
	_, _ = conn.Read(make([]byte, 16))
}

// peerDialHelper wraps the helper subprocess so Wait is called
// exactly once however the test ends (cleanup vs. explicit wait).
type peerDialHelper struct {
	cmd      *exec.Cmd
	waitOnce sync.Once
	waitErr  error
}

func (h *peerDialHelper) Wait() error {
	h.waitOnce.Do(func() { h.waitErr = h.cmd.Wait() })
	return h.waitErr
}

func (h *peerDialHelper) killAndWait() {
	if h.cmd.Process != nil {
		_ = h.cmd.Process.Kill()
	}
	_ = h.Wait()
}

// spawnPeerDialHelper starts the helper subprocess dialing addr
// and waits for its ready line. The helper is killed by test
// cleanup if the test does not consume it first.
func spawnPeerDialHelper(t *testing.T, addr string) *peerDialHelper {
	t.Helper()
	exe, err := os.Executable()
	if err != nil {
		t.Skipf("os.Executable: %v", err)
	}
	cmd := exec.Command(exe, "-test.run=^TestHelperProcessPeerDial$")
	cmd.Env = append(os.Environ(), peerHelperDialEnv+"="+addr)
	// Helper diagnostics go to the test binary's stderr directly
	// (no shared buffer to race with exec's copying goroutine).
	cmd.Stderr = os.Stderr
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		t.Fatal(err)
	}
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	h := &peerDialHelper{cmd: cmd}
	t.Cleanup(h.killAndWait)
	ready := make(chan error, 1)
	go func() {
		line, err := bufio.NewReader(stdout).ReadString('\n')
		if err == nil && strings.TrimSpace(line) != "ready" {
			err = fmt.Errorf("helper first stdout line = %q, want ready", line)
		}
		ready <- err
	}()
	select {
	case err := <-ready:
		if err != nil {
			t.Fatalf("helper did not signal ready: %v", err)
		}
	case <-time.After(10 * time.Second):
		t.Fatal("helper ready timed out")
	}
	return h
}

func acceptWithTimeout(t *testing.T, ln net.Listener) net.Conn {
	t.Helper()
	ch := make(chan net.Conn, 1)
	go func() {
		c, err := ln.Accept()
		if err == nil {
			ch <- c
		}
	}()
	select {
	case c := <-ch:
		return c
	case <-time.After(5 * time.Second):
		t.Fatal("accept timed out")
		return nil
	}
}

func TestPeerIsOwnProcessForeignChildProcess(t *testing.T) {
	requireLinuxProcTCP(t)
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = ln.Close() }()
	_ = spawnPeerDialHelper(t, ln.Addr().String())
	server := acceptWithTimeout(t, ln)
	defer func() { _ = server.Close() }()
	if productionPeerIsOwnProcess(server) {
		t.Fatalf("productionPeerIsOwnProcess(foreign child dialer) = true, want false; local=%v remote=%v", server.LocalAddr(), server.RemoteAddr())
	}
	if peerIsOwnProcess(server) {
		t.Fatal("peerIsOwnProcess(foreign child dialer) = true, want false")
	}
	if !relayPeerUIDRefused(server) {
		t.Fatal("relayPeerUIDRefused accepted foreign child dialer with production seams, want refused (sentinel cred must not allow)")
	}
}

// TestPeerInodeGateAcceptLoopRefusesForeignChild is the
// integration form: a foreign child dialing a real relay TCP
// listener is closed by the accept loop with zero upstream dials.
// The helper child exits when its connection is closed, which is
// the pass signal (a wrongly-allowed connection keeps it blocked
// in Read and dials upstream).
func TestPeerInodeGateAcceptLoopRefusesForeignChild(t *testing.T) {
	requireLinuxProcTCP(t)
	var dials atomic.Int32
	inst := &sipRelayInstance{
		transport: "TCP", remoteHost: "127.0.0.1", remotePort: 5061,
		dialTCP: func(context.Context, string) (net.Conn, error) {
			dials.Add(1)
			a, b := net.Pipe()
			_ = b
			return a, nil
		},
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	inst.ctx = ctx
	inst.cancel = cancel
	if err := inst.startTcp(ctx); err != nil {
		t.Fatal(err)
	}
	defer inst.close()
	helper := spawnPeerDialHelper(t, fmt.Sprintf("127.0.0.1:%d", inst.localPort))
	done := make(chan error, 1)
	go func() { done <- helper.Wait() }()
	select {
	case err := <-done:
		if err != nil {
			t.Fatalf("foreign helper exited with err after refuse-close: %v", err)
		}
	case <-time.After(6 * time.Second):
		t.Fatal("foreign helper connection was not closed by accept loop within 6s (gate allowed it?)")
	}
	if n := dials.Load(); n != 0 {
		t.Fatalf("upstream dialed %d times, want 0", n)
	}
}

// --- Fake /proc tables: parser, orientation trap, fd set ---

func encodeProcIPHex(ip net.IP) string {
	b := ip.To4()
	if b == nil {
		b = ip.To16()
	}
	var sb strings.Builder
	for i := 0; i+4 <= len(b); i += 4 {
		for j := 3; j >= 0; j-- {
			fmt.Fprintf(&sb, "%02X", b[i+j])
		}
	}
	return sb.String()
}

func procTCPLine(n int, localIP net.IP, localPort int, remIP net.IP, remPort int, st, inode string) string {
	return fmt.Sprintf("   %d: %s:%04X %s:%04X %s 00000000:00000000 00:00000000 00000000     0        0 %s 1 00000000ed0fa83d 100 0 0 10 0",
		n, encodeProcIPHex(localIP), localPort, encodeProcIPHex(remIP), remPort, st, inode)
}

const procTCPHeader = "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode\n"

func TestParseProcNetTCPClientOrientation(t *testing.T) {
	loopback := net.IPv4(127, 0, 0, 1)
	const listenerPort = 5060
	const clientPort = 51000
	clientEntry := procTCPLine(1, loopback, clientPort, loopback, listenerPort, "01", "424242")
	serverEntry := procTCPLine(2, loopback, listenerPort, loopback, clientPort, "01", "434343")
	data := []byte(procTCPHeader + clientEntry + "\n" + serverEntry + "\n")

	// Client orientation (local=client, rem=listener) yields the
	// client inode — the discriminator.
	if inode, found := parseProcNetTCP(data, loopback, clientPort, loopback, listenerPort); !found || inode != "424242" {
		t.Fatalf("client-orientation lookup = (%q,%v), want (424242,true)", inode, found)
	}
	// Server orientation yields the accepted-socket inode; the
	// gate must never use this (it is always ours after accept).
	if inode, found := parseProcNetTCP(data, loopback, listenerPort, loopback, clientPort); !found || inode != "434343" {
		t.Fatalf("server-orientation lookup = (%q,%v), want (434343,true) (parser sanity; gate does not use it)", inode, found)
	}
	// Non-ESTABLISHed client entry does not count.
	stale := []byte(procTCPHeader + procTCPLine(1, loopback, clientPort, loopback, listenerPort, "06", "424242") + "\n")
	if _, found := parseProcNetTCP(stale, loopback, clientPort, loopback, listenerPort); found {
		t.Fatal("TIME_WAIT (st=06) client entry matched, want not found")
	}
	// Server-entry-only table must not satisfy a client query:
	// this is the v1-spec orientation trap, pinned as a test.
	serverOnly := []byte(procTCPHeader + serverEntry + "\n")
	if _, found := parseProcNetTCP(serverOnly, loopback, clientPort, loopback, listenerPort); found {
		t.Fatal("server-only table satisfied client lookup, want not found (orientation trap)")
	}
}

func TestParseProcNetTCP6(t *testing.T) {
	// Captured shape from a live ::1 pair on Linux (see FINDINGS):
	// ports DB19=56089 (listener), BF5E=48990 (client); client
	// inode 186460455, server inode 186460456.
	data := []byte(procTCPHeader +
		"   2: 00000000000000000000000001000000:DB19 00000000000000000000000001000000:BF5E 01 00000000:00000000 00:00000000 00000000     0        0 186460456 1 00000000ed0fa83d 100 0 0 10 0\n" +
		"   3: 00000000000000000000000001000000:BF5E 00000000000000000000000001000000:DB19 01 00000000:00000000 00:00000000 00000000     0        0 186460455 1 00000000ed0fa83d 100 0 0 10 0\n")
	loopback := net.ParseIP("::1")
	if inode, found := parseProcNetTCP(data, loopback, 48990, loopback, 56089); !found || inode != "186460455" {
		t.Fatalf("v6 client-orientation lookup = (%q,%v), want (186460455,true)", inode, found)
	}
	if got := encodeProcIPHex(loopback); got != "00000000000000000000000001000000" {
		t.Fatalf("encodeProcIPHex(::1) = %s, want kernel tcp6 spelling", got)
	}
}

func TestPeerIsOwnProcessFromProcFakeTables(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("fake fd symlinks need unix")
	}
	server, _ := realTCPPair(t, "tcp4", "127.0.0.1:0")
	localAddr := server.LocalAddr().(*net.TCPAddr)
	remoteAddr := server.RemoteAddr().(*net.TCPAddr)
	loopback := localAddr.IP

	dir := t.TempDir()
	// One owned socket fd (424242) plus noise entries that must
	// be ignored per-entry.
	if err := os.Symlink("socket:[424242]", filepath.Join(dir, "3")); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink("pipe:[777]", filepath.Join(dir, "4")); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "5"), []byte("x"), 0o600); err != nil {
		t.Fatal(err)
	}

	writeTable := func(name, content string) string {
		p := filepath.Join(dir, name)
		if err := os.WriteFile(p, []byte(content), 0o600); err != nil {
			t.Fatal(err)
		}
		return p
	}
	clientLine := procTCPLine(1, loopback, remoteAddr.Port, loopback, localAddr.Port, "01", "424242")
	serverLine := procTCPLine(2, loopback, localAddr.Port, loopback, remoteAddr.Port, "01", "434343")
	foreignLine := procTCPLine(1, loopback, remoteAddr.Port, loopback, localAddr.Port, "01", "999999")

	cases := []struct {
		name  string
		table string
		want  bool
	}{
		{"client inode owned", procTCPHeader + clientLine + "\n", true},
		{"both entries, client inode owned", procTCPHeader + clientLine + "\n" + serverLine + "\n", true},
		{"server entry only (orientation trap)", procTCPHeader + serverLine + "\n", false},
		{"client inode not in fd set", procTCPHeader + foreignLine + "\n", false},
		{"empty table", procTCPHeader, false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			table := writeTable("tcp", tc.table)
			got := peerIsOwnProcessFromProc(server, []string{table}, []string{table}, dir)
			if got != tc.want {
				t.Fatalf("peerIsOwnProcessFromProc = %v, want %v", got, tc.want)
			}
		})
	}
	// Unreadable tables fail closed.
	missing := filepath.Join(dir, "does-not-exist")
	if peerIsOwnProcessFromProc(server, []string{missing}, []string{missing}, dir) {
		t.Fatal("unreadable table accepted, want fail-closed false")
	}
	// Unreadable fd dir fails closed.
	table := writeTable("tcp2", procTCPHeader+clientLine+"\n")
	if peerIsOwnProcessFromProc(server, []string{table}, []string{table}, missing) {
		t.Fatal("unreadable fd dir accepted, want fail-closed false")
	}
}

func TestOwnSocketInodesFromFakeDir(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("fake fd symlinks need unix")
	}
	dir := t.TempDir()
	for name, target := range map[string]string{
		"3": "socket:[111]",
		"4": "socket:[222]",
		"5": "pipe:[333]",
		"6": "/dev/null",
		"7": "socket:[abc]",
		"8": "socket:[]",
	} {
		if err := os.Symlink(target, filepath.Join(dir, name)); err != nil {
			t.Fatal(err)
		}
	}
	got := ownSocketInodesFrom(dir)
	if len(got) != 2 || !got["111"] || !got["222"] {
		t.Fatalf("ownSocketInodesFrom = %v, want {111,222}", got)
	}
	if got := ownSocketInodesFrom(filepath.Join(dir, "missing")); len(got) != 0 {
		t.Fatalf("ownSocketInodesFrom(missing) = %v, want empty", got)
	}
}

// TestUdpUnverifiedSourceLogOnce pins the UDP note (#491): a
// loopback-but-unbound first packet is still learned+forwarded
// (behavior unchanged) and logs exactly once per relay.
func TestUdpUnverifiedSourceLogOnce(t *testing.T) {
	sc, _ := installTestCallbacks(t)
	localConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = localConn.Close() }()
	tailConn, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = tailConn.Close() }()
	otherEnd, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = otherEnd.Close() }()

	relay := &rtpRelay{
		localConn:  localConn,
		tailConn:   tailConn,
		localPort:  localConn.LocalAddr().(*net.UDPAddr).Port,
		lastActive: time.Now(),
		kind:       "audio-rtp",
	}
	relay.setRemoteTarget("127.0.0.1", otherEnd.LocalAddr().(*net.UDPAddr).Port)
	go relay.pumpLocalToTailnet()

	phone, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = phone.Close() }()
	relayAddr := localConn.LocalAddr().(*net.UDPAddr)
	for i := 0; i < 2; i++ {
		if _, err := phone.WriteToUDP([]byte("rtp"), relayAddr); err != nil {
			t.Fatal(err)
		}
		_ = otherEnd.SetReadDeadline(time.Now().Add(3 * time.Second))
		buf := make([]byte, 64)
		if _, _, err := otherEnd.ReadFrom(buf); err != nil {
			t.Fatalf("packet %d not forwarded (behavior change?): %v", i, err)
		}
	}
	if n := strings.Count(sc.allLogs(), "unverified-loopback-source"); n != 1 {
		t.Fatalf("unverified-source log fired %d times, want exactly 1; logs:\n%s", n, sc.allLogs())
	}
}
