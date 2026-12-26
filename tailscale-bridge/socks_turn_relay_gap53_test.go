package tsbridge

import (
	"bufio"
	"context"
	"net"
	"strings"
	"testing"
	"time"
)

// Gap 1 (#53 TURN failure cases): repeated TURN-denied calls must each fail
// closed with synthesized 503, must not leak TURN allocations across
// repetitions, must keep registration on the authenticated SOCKS5+TLS proxy
// leg, and must never forward the INVITE outside the proxy.
//
// Setup mirrors TestTurnRefusedWhileRegistrationStaysOn (SOCKS5TLS transport,
// turnMode true, fake TURN server returns allocateErrCode=403) but repeats the
// INVITE sequence N>=3 times with fresh Call-IDs.
func TestTurnRefusedRepeatedInvitesNoLeakAndRegistrationStaysOn(t *testing.T) {
	_, rc := installTestCallbacks(t)
	cert, pool, _ := testCAAndLeafDNS(t, []string{"registrar.example"}, []net.IP{net.ParseIP("127.0.0.1")})
	sipAddr, reg, _, closeSip := startIssue52RegistrarServer(t, cert)
	defer closeSip()
	_, sipPortStr, _ := net.SplitHostPort(sipAddr)
	sipPort := atoiStrict(t, sipPortStr)

	turnSrv := startFakeTurnServer(t, cert, "turn-user", "turn-pass", "lab.realm")
	turnSrv.allocateErrCode = 403
	_, socksTlsAddr := startFakeSocksTlsServer(t, cert, sipAddr, "accept")

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	inst := &sipRelayInstance{
		key:            "turn-refused-repeat-reg-stays",
		transport:      "SOCKS5TURN",
		remoteHost:     "registrar.example",
		remotePort:     sipPort,
		localPort:      5060,
		ctx:            ctx,
		cancel:         cancel,
		tlsRootCAs:     pool,
		socksMode:      true,
		socksProxyTls:  true,
		socksProxyHost: "127.0.0.1",
		socksProxy:     socksTlsAddr,
		socksUser:      "socks-user",
		socksPassword:  "socks-pass",
		turnMode:       true,
		turnCfg: &turnConfig{
			host:      turnSrv.host,
			port:      turnSrv.port,
			user:      "turn-user",
			pass:      "turn-pass",
			realm:     "lab.realm",
			transport: "TLS",
			rootCAs:   pool,
		},
	}

	clientSide, relaySide := net.Pipe()
	defer func() { _ = clientSide.Close() }()
	go inst.handleSocksConnection(ctx, relaySide, "127.0.0.1:5060")

	register := "REGISTER sip:registrar.example SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK53rep-reg;rport\r\n" +
		"From: <sip:alice@registrar.example>;tag=a1\r\n" +
		"To: <sip:alice@registrar.example>\r\n" +
		"Call-ID: reg53-repeat\r\n" +
		"CSeq: 1 REGISTER\r\n" +
		"Contact: <sip:alice@127.0.0.1:5060;transport=tcp>\r\n" +
		"Expires: 600\r\n" +
		"Content-Length: 0\r\n\r\n"
	go func() { _, _ = clientSide.Write([]byte(register)) }()

	_ = clientSide.SetReadDeadline(time.Now().Add(5 * time.Second))
	resp, err := readSipTcpFrame(bufio.NewReader(clientSide))
	if err != nil {
		t.Fatalf("registration 200 OK missing: %v", err)
	}
	if !strings.Contains(string(resp), "200 OK") {
		t.Fatalf("registration did not succeed, got:\n%s", string(resp))
	}
	_ = clientSide.SetReadDeadline(time.Time{})

	if n := reg.count("reg", "reg53-repeat"); n != 1 {
		t.Fatalf("precondition: registrar saw %d REGISTER(s) for reg53-repeat, want 1", n)
	}

	base := readStats(t)
	const reps = 3
	for i := 0; i < reps; i++ {
		callID := "c-refuse53-repeat-" + string(rune('a'+i))
		inv := buildTestInvite(callID, 1+i, 41000+(i*20), 41001+(i*20), false)
		go func(frame string) { _, _ = clientSide.Write([]byte(frame)) }(inv)

		_ = clientSide.SetReadDeadline(time.Now().Add(5 * time.Second))
		invResp, invErr := readSipTcpFrame(bufio.NewReader(clientSide))
		if invErr != nil {
			t.Fatalf("repetition %d: expected synthesized 503 response, got err: %v", i+1, invErr)
		}
		if !strings.HasPrefix(string(invResp), "SIP/2.0 503 Audio relay unavailable or refused") {
			t.Fatalf("repetition %d: expected 503, got:\n%s", i+1, string(invResp))
		}

		select {
		case ev := <-rc.failedCh:
			if !strings.Contains(ev, "turn-allocate-failed") {
				t.Fatalf("repetition %d: OnRelayMediaFailed reason missing turn-allocate-failed, got: %s", i+1, ev)
			}
		case <-time.After(2 * time.Second):
			t.Fatalf("repetition %d: expected OnRelayMediaFailed callback with turn-allocate-failed", i+1)
		}

		// Give the relay a moment to settle any deferred cleanup; the refused
		// allocate path is synchronous on the INVITE handler, but this keeps the
		// assertion robust against scheduling noise.
		deadline := time.Now().Add(500 * time.Millisecond)
		for time.Now().Before(deadline) {
			after := readStats(t)
			if after.AllocationsActive == base.AllocationsActive {
				break
			}
			time.Sleep(25 * time.Millisecond)
		}
		after := readStats(t)
		if after.AllocationsActive != base.AllocationsActive {
			t.Fatalf("repetition %d: AllocationsActive leaked/changed: baseline=%d after=%d", i+1, base.AllocationsActive, after.AllocationsActive)
		}
		if after.AllocationsTotal != base.AllocationsTotal {
			t.Fatalf("repetition %d: AllocationsTotal changed on refused setup (no allocation should be created): baseline=%d after=%d", i+1, base.AllocationsTotal, after.AllocationsTotal)
		}
		if after.WithdrawalsTotal != base.WithdrawalsTotal {
			t.Fatalf("repetition %d: WithdrawalsTotal changed on refused setup (nothing allocated then leaked): baseline=%d after=%d", i+1, base.WithdrawalsTotal, after.WithdrawalsTotal)
		}
		if after.FailuresTotal < base.FailuresTotal+int64(i+1) {
			t.Fatalf("repetition %d: FailuresTotal did not increment as expected: baseline=%d after=%d want >= %d", i+1, base.FailuresTotal, after.FailuresTotal, base.FailuresTotal+int64(i+1))
		}
		if n := reg.count("invite", callID); n != 0 {
			t.Fatalf("repetition %d: registrar saw %d INVITE(s) for %s, want 0 (no signaling outside proxy)", i+1, n, callID)
		}
		if n := reg.count("reg", "reg53-repeat"); n != 1 {
			t.Fatalf("repetition %d: registrar saw %d REGISTER(s) for reg53-repeat, want exactly 1 (registration stays on, no duplicate)", i+1, n)
		}
	}

	final := readStats(t)
	if final.AllocationsTotal-base.AllocationsTotal != 0 {
		t.Fatalf("overall: AllocationsTotal delta=%d, want 0 (no leak across %d refused calls)", final.AllocationsTotal-base.AllocationsTotal, reps)
	}
	if final.WithdrawalsTotal-base.WithdrawalsTotal != 0 {
		t.Fatalf("overall: WithdrawalsTotal delta=%d, want 0 (no leak across %d refused calls)", final.WithdrawalsTotal-base.WithdrawalsTotal, reps)
	}
	if final.AllocationsActive != base.AllocationsActive {
		t.Fatalf("overall: AllocationsActive baseline=%d final=%d, want unchanged", base.AllocationsActive, final.AllocationsActive)
	}
	if final.FailuresTotal-base.FailuresTotal < int64(reps) {
		t.Fatalf("overall: FailuresTotal delta=%d, want >= %d (one per refused call)", final.FailuresTotal-base.FailuresTotal, reps)
	}
	if n := reg.count("reg", "reg53-repeat"); n != 1 {
		t.Fatalf("overall: registrar saw %d REGISTER(s) for reg53-repeat, want exactly 1", n)
	}
	// No INVITE for any repetition reached the registrar.
	for i := 0; i < reps; i++ {
		callID := "c-refuse53-repeat-" + string(rune('a'+i))
		if n := reg.count("invite", callID); n != 0 {
			t.Fatalf("overall: registrar saw %d INVITE(s) for %s, want 0", n, callID)
		}
	}
}

// Gap 2 (#53 TURN failure cases, setup-failure release): refused allocation
// (403) must synthesize 503 fail-closed and must not create/leak TURN
// allocations. This pins the stat invariants around the refused-setup path:
// AllocationsTotal unchanged (no allocation created), WithdrawalsTotal
// unchanged (nothing allocated then leaked), AllocationsActive unchanged.
func TestTurnRefusedAllocationSetupFailureReleasesNoAllocation(t *testing.T) {
	_, rc := installTestCallbacks(t)
	cert, pool := testCAAndLeaf(t)
	sipAddr, acceptSip, closeSip := startTestTlsServer(t, cert)
	defer closeSip()
	sipGotFrame := make(chan string, 1)
	go func() {
		conn, err := acceptSip()
		if err != nil {
			return
		}
		defer func() { _ = conn.Close() }()
		if f, err := readSipTcpFrame(bufio.NewReader(conn)); err == nil {
			sipGotFrame <- string(f)
		}
	}()

	turnSrv := startFakeTurnServer(t, cert, "turn-user", "turn-pass", "lab.realm")
	turnSrv.allocateErrCode = 403
	_, socksTlsAddr := startFakeSocksTlsServer(t, cert, sipAddr, "accept")

	before := readStats(t)

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	inst := &sipRelayInstance{
		key:            "socksturn-403-noalloc",
		transport:      "SOCKS5TURN",
		remoteHost:     "127.0.0.1",
		remotePort:     5061,
		localPort:      5060,
		ctx:            ctx,
		cancel:         cancel,
		tlsRootCAs:     pool,
		socksMode:      true,
		socksProxyTls:  true,
		socksProxyHost: "127.0.0.1",
		socksProxy:     socksTlsAddr,
		socksUser:      "socks-user",
		socksPassword:  "socks-pass",
		turnMode:       true,
		turnCfg: &turnConfig{
			host:      turnSrv.host,
			port:      turnSrv.port,
			user:      "turn-user",
			pass:      "turn-pass",
			realm:     "lab.realm",
			transport: "TLS",
			rootCAs:   pool,
		},
	}

	clientSide, relaySide := net.Pipe()
	defer func() { _ = clientSide.Close() }()
	go inst.handleSocksConnection(ctx, relaySide, "127.0.0.1:5060")

	inv := buildTestInvite("c-refuse53-noalloc", 1, 41000, 41001, false)
	go func() { _, _ = clientSide.Write([]byte(inv)) }()

	_ = clientSide.SetReadDeadline(time.Now().Add(4 * time.Second))
	resp, err := readSipTcpFrame(bufio.NewReader(clientSide))
	if err != nil {
		t.Fatalf("expected synthesized 503 response, got err: %v", err)
	}
	if !strings.HasPrefix(string(resp), "SIP/2.0 503 Audio relay unavailable or refused") {
		t.Fatalf("expected 503, got:\n%s", string(resp))
	}
	select {
	case f := <-sipGotFrame:
		t.Fatalf("unrewritten INVITE leaked to remote SIP server:\n%s", f)
	case <-time.After(250 * time.Millisecond):
	}
	select {
	case ev := <-rc.failedCh:
		if !strings.Contains(ev, "turn-allocate-failed") {
			t.Fatalf("OnRelayMediaFailed reason missing turn-allocate-failed, got: %s", ev)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("expected OnRelayMediaFailed callback with turn-allocate-failed")
	}

	// Refused setup must not create or leak an allocation. Poll briefly to make
	// the "active returned to baseline" assertion robust against scheduling.
	deadline := time.Now().Add(500 * time.Millisecond)
	for time.Now().Before(deadline) {
		after := readStats(t)
		if after.AllocationsActive == before.AllocationsActive {
			// Still verify the no-create/no-withdraw invariants below.
			break
		}
		time.Sleep(25 * time.Millisecond)
	}
	after := readStats(t)
	if after.AllocationsTotal != before.AllocationsTotal {
		t.Fatalf("AllocationsTotal changed on refused setup: before=%d after=%d (want unchanged; no allocation created)", before.AllocationsTotal, after.AllocationsTotal)
	}
	if after.WithdrawalsTotal != before.WithdrawalsTotal {
		t.Fatalf("WithdrawalsTotal changed on refused setup: before=%d after=%d (want unchanged; nothing allocated then leaked)", before.WithdrawalsTotal, after.WithdrawalsTotal)
	}
	if after.AllocationsActive != before.AllocationsActive {
		t.Fatalf("AllocationsActive changed on refused setup: before=%d after=%d (want unchanged/baseline)", before.AllocationsActive, after.AllocationsActive)
	}
	if after.FailuresTotal < before.FailuresTotal+1 {
		t.Fatalf("FailuresTotal did not increment on refused setup: before=%d after=%d", before.FailuresTotal, after.FailuresTotal)
	}
}
