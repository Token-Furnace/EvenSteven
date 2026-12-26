package tsbridge

import (
	"bufio"
	"context"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

// TestSocksOverTlsAuthRefusalRegistrarZeroFramesPinnedTarget strengthens the
// #52 SOCKS5 failure-case coverage (audit job 607-lightning, case 1).
//
// It mirrors TestSocksOverTlsHandshakeAndAuthRefusalFailClosed: the relay
// dials a SOCKS5-over-TLS proxy that refuses RFC1929 username/password auth.
// The original test asserted the engine leg closes and that the fake SIP
// server never accepted a connection, but it did NOT explicitly count the
// signaling frames reaching the registrar. This test adds a live counting
// registrar and explicit assertions for:
//
//	(a) the client/engine leg closes fail-closed (the read returns an error
//	    and the handleSocksConnection goroutine exits);
//	(b) the remote registrar accepted 0 connections and received exactly
//	    0 INVITE and 0 REGISTER frames for the attempted Call-ID (no
//	    duplicate call, no direct or relayed signaling leaked past the
//	    refused proxy leg);
//	(c) no configured secret sentinel is emitted through the test log sink;
//	(d) no SOCKS CONNECT target is recorded: auth is refused before the
//	    client sends a CONNECT (socks5Connect returns "socks authentication
//	    refused" first; see sip_relay.go), and the only intended registrar
//	    target is pinned to the real TLS registrar address.
//
// No production code and no existing test is modified; this only adds a new
// test function in a new file.
func TestSocksOverTlsAuthRefusalRegistrarZeroFramesPinnedTarget(t *testing.T) {
	sc, _ := installTestCallbacks(t)
	cert, pool := testCAAndLeaf(t)

	// Real TLS registrar. In the fail-closed path it must never see a
	// connection; the accept/frame counters make that explicit and would
	// record any leaked direct or relayed signaling.
	sipAddr, acceptSip, closeSip := startTestTlsServer(t, cert)
	defer closeSip()

	const attemptedCallID = "gap52-auth-refuse-1"
	var mu sync.Mutex
	invites := map[string]int{}
	registers := map[string]int{}
	var acceptCount atomic.Int32
	var frameCount atomic.Int64

	go func() {
		for {
			conn, err := acceptSip()
			if err != nil {
				return // listener closed at test cleanup
			}
			acceptCount.Add(1)
			go func(c net.Conn) {
				defer func() { _ = c.Close() }()
				br := bufio.NewReader(c)
				for {
					f, err := readSipTcpFrame(br)
					if err != nil {
						return
					}
					s := string(f)
					frameCount.Add(1)
					cid := callIDOf(s)
					mu.Lock()
					switch {
					case strings.Contains(s, "REGISTER"):
						registers[cid]++
					case strings.Contains(s, "INVITE"):
						invites[cid]++
					}
					mu.Unlock()
					// Keep any unexpected leaked leg moving so a regression
					// is reported as a frame-count failure rather than a hang.
					if resp := echo200OK(s); resp != "" {
						_, _ = c.Write([]byte(resp))
					}
				}
			}(conn)
		}
	}()

	turnSrv := startFakeTurnServer(t, cert, "turn-user", "TURN_SECRET_SENTINEL", "lab.realm")

	// Fake SOCKS5-over-TLS proxy that refuses auth at the RFC1929
	// sub-negotiation. Its only permitted upstream is the pinned registrar;
	// in deny-auth mode it returns before reading CONNECT or recording a
	// target (see the deny-auth branch of serveFakeSocksListener).
	socks, socksTlsAddr := startFakeSocksTlsServer(t, cert, sipAddr, "deny-auth")
	socksHost, _, splitErr := net.SplitHostPort(socksTlsAddr)
	if splitErr != nil {
		t.Fatalf("split socks address: %v", splitErr)
	}
	sipHost, sipPortStr, splitErr := net.SplitHostPort(sipAddr)
	if splitErr != nil {
		t.Fatalf("split registrar address: %v", splitErr)
	}
	sipPort := atoiStrict(t, sipPortStr)

	inst := &sipRelayInstance{
		key:            "gap52-auth-refuse-registrar-zero",
		transport:      "SOCKS5TURN",
		remoteHost:     sipHost,
		remotePort:     sipPort,
		localPort:      5060,
		tlsRootCAs:     pool,
		socksMode:      true,
		socksProxyTls:  true,
		socksProxyHost: socksHost,
		socksProxy:     socksTlsAddr,
		socksUser:      "socks-user",
		socksPassword:  "SOCKS_SECRET_SENTINEL",
		turnMode:       true,
		turnCfg: &turnConfig{
			host:      turnSrv.host,
			port:      turnSrv.port,
			user:      "turn-user",
			pass:      "TURN_SECRET_SENTINEL",
			realm:     "lab.realm",
			transport: "TLS",
			rootCAs:   pool,
		},
	}

	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	clientSide, relaySide := net.Pipe()
	defer func() { _ = clientSide.Close() }()

	handlerDone := make(chan struct{})
	go func() {
		defer close(handlerDone)
		inst.handleSocksConnection(ctx, relaySide, "127.0.0.1:5060")
	}()

	// Offer a real INVITE for a known Call-ID on the engine leg so the
	// zero-count assertions below are bound to an actual attempted call,
	// not an empty harness. The relay only peeks/buffers it while dialling
	// the SOCKS leg; auth refusal aborts before it is forwarded anywhere.
	invite := buildTestInvite(attemptedCallID, 1, 41000, 41001, false)
	go func() { _, _ = clientSide.Write([]byte(invite)) }()

	// (a) The engine/client leg must close fail-closed on auth refusal.
	_ = clientSide.SetReadDeadline(time.Now().Add(8 * time.Second))
	if _, err := clientSide.Read(make([]byte, 16)); err == nil {
		t.Fatal("expected the engine leg to close after SOCKS5-over-TLS auth refusal, but read succeeded")
	}

	select {
	case <-handlerDone:
	case <-time.After(10 * time.Second):
		t.Fatal("handleSocksConnection did not exit after the fail-closed close")
	}

	// Small bounded settle so the registrar accept loop can observe any
	// (unexpected) connection that raced the close; the fail-closed path
	// dials only the proxy and never the registrar, so this stays zero.
	time.Sleep(100 * time.Millisecond)

	// (b) The remote registrar received no signaling for the attempted call.
	if n := acceptCount.Load(); n != 0 {
		t.Fatalf("registrar accepted %d connection(s) despite auth refusal; want 0 (no direct/relayed signaling)", n)
	}
	if n := frameCount.Load(); n != 0 {
		t.Fatalf("registrar received %d frame(s) despite auth refusal; want exactly 0", n)
	}
	mu.Lock()
	inv := invites[attemptedCallID]
	reg := registers[attemptedCallID]
	totalInv, totalReg := 0, 0
	for _, n := range invites {
		totalInv += n
	}
	for _, n := range registers {
		totalReg += n
	}
	mu.Unlock()
	if inv != 0 {
		t.Fatalf("registrar received %d INVITE(s) for Call-ID %q; want exactly 0 (no duplicate/leaked call)", inv, attemptedCallID)
	}
	if reg != 0 {
		t.Fatalf("registrar received %d REGISTER(s) for Call-ID %q; want exactly 0", reg, attemptedCallID)
	}
	if totalInv != 0 || totalReg != 0 {
		t.Fatalf("registrar counted %d INVITE / %d REGISTER across all Call-IDs; want 0/0", totalInv, totalReg)
	}

	// (d) No SOCKS CONNECT was recorded. In deny-auth mode the fake proxy
	// refuses RFC1929 auth and returns before reading CONNECT or sending to
	// gotTarget, so an empty target set is the fail-closed result and proves
	// no CONNECT left the relay. The only pinned/intended target is the
	// registrar itself: remoteHost:remotePort and the proxy upstream are
	// both sipAddr.
	select {
	case target := <-socks.gotTarget:
		t.Fatalf("SOCKS CONNECT target %q recorded after auth refusal; want none (auth must fail before CONNECT); only permitted target is the pinned registrar %s", target, sipAddr)
	default:
	}
	if inst.remoteHost != sipHost || inst.remotePort != sipPort {
		t.Fatalf("intended CONNECT target not pinned to registrar: got %s:%d, want %s", inst.remoteHost, inst.remotePort, sipAddr)
	}

	// (c) No secret sentinel leaked through the log sink.
	logs := sc.allLogs()
	if strings.Contains(logs, "SOCKS_SECRET_SENTINEL") || strings.Contains(logs, "TURN_SECRET_SENTINEL") {
		t.Fatalf("secret leaked in emitLog: %s", logs)
	}
}
