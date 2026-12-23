package tsbridge

import (
	"bufio"
	"context"
	"fmt"
	"net"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

const adoptAuthTestToken = "0123456789abcdef0123456789abcdef"

// adoptAuthHarness is a TCP relay with an armed #491 token gate and a fake
// remote dial. Engine connection A registers first (carrying the token in its
// Contact, like the real engine's registration), then the registrar sends an
// inbound INVITE back on that same leg.
type adoptAuthHarness struct {
	t         *testing.T
	inst      *sipRelayInstance
	relayAddr string
	engineA   net.Conn
	registrar net.Conn
	dials     *atomic.Int32
	nextReg   chan net.Conn
}

func newAdoptAuthHarness(t *testing.T) *adoptAuthHarness {
	t.Helper()
	dials := &atomic.Int32{}
	nextReg := make(chan net.Conn, 4)
	inst := &sipRelayInstance{
		transport:  "TCP",
		remoteHost: "127.0.0.1",
		remotePort: 5061,
		authToken:  adoptAuthTestToken,
		dialTCP: func(ctx context.Context, _ string) (net.Conn, error) {
			dials.Add(1)
			a, b := net.Pipe()
			nextReg <- b
			return a, nil
		},
	}
	_ = inst.relayToken() // arm the first-frame gate, as SipRelayToken does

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
	})

	engineA, err := net.Dial("tcp", fmt.Sprintf("127.0.0.1:%d", inst.localPort))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = engineA.Close() })

	// REGISTER carries the relay token exactly like the real engine's
	// registration Contact, so the normal-path gate accepts it.
	register := "REGISTER sip:127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-reg1\r\n" +
		"From: <sip:100@127.0.0.1>;tag=e0\r\n" +
		"To: <sip:100@127.0.0.1>\r\n" +
		"Call-ID: reg-1\r\nCSeq: 1 REGISTER\r\n" +
		"Contact: <sip:100@127.0.0.1:5060;transport=tcp;xev=" + adoptAuthTestToken + ">\r\n" +
		"Content-Length: 0\r\n\r\n"
	go func() { _, _ = engineA.Write([]byte(register)) }()

	var registrar net.Conn
	select {
	case registrar = <-nextReg:
	case <-time.After(5 * time.Second):
		t.Fatal("relay never dialed the remote leg")
	}
	t.Cleanup(func() { _ = registrar.Close() })
	_ = registrar.SetReadDeadline(time.Now().Add(5 * time.Second))
	if _, err := readSipTcpFrame(bufio.NewReader(registrar)); err != nil {
		t.Fatalf("registrar never received REGISTER: %v", err)
	}

	reg200 := "SIP/2.0 200 OK\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-reg1\r\n" +
		"From: <sip:100@127.0.0.1>;tag=e0\r\n" +
		"To: <sip:100@127.0.0.1>\r\n" +
		"Call-ID: reg-1\r\nCSeq: 1 REGISTER\r\nContent-Length: 0\r\n\r\n"
	go func() { _, _ = registrar.Write([]byte(reg200)) }()
	_ = engineA.SetReadDeadline(time.Now().Add(5 * time.Second))
	if _, err := readSipTcpFrame(bufio.NewReader(engineA)); err != nil {
		t.Fatalf("engine A never received REGISTER 200: %v", err)
	}

	invite := "INVITE sip:100@127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TLS 10.0.0.1:5061;branch=z9hG4bK-inv1\r\n" +
		"From: <sip:200@10.0.0.1>;tag=p1\r\n" +
		"To: <sip:100@127.0.0.1>\r\n" +
		"Call-ID: adopt-1\r\nCSeq: 1 INVITE\r\n" +
		"Contact: <sip:200@10.0.0.1:5061;transport=tls>\r\nContent-Length: 0\r\n\r\n"
	go func() { _, _ = registrar.Write([]byte(invite)) }()
	_ = engineA.SetReadDeadline(time.Now().Add(5 * time.Second))
	if _, err := readSipTcpFrame(bufio.NewReader(engineA)); err != nil {
		t.Fatalf("engine A never received INVITE: %v", err)
	}

	return &adoptAuthHarness{
		t:         t,
		inst:      inst,
		relayAddr: fmt.Sprintf("127.0.0.1:%d", inst.localPort),
		engineA:   engineA,
		registrar: registrar,
		dials:     dials,
		nextReg:   nextReg,
	}
}

// answer opens a NEW loopback connection (the #377 bug shape) and sends one
// tokenless SIP frame carrying the INVITE's Via branch.
func (h *adoptAuthHarness) answer(frame string) net.Conn {
	h.t.Helper()
	conn, err := net.Dial("tcp", h.relayAddr)
	if err != nil {
		h.t.Fatal(err)
	}
	h.t.Cleanup(func() { _ = conn.Close() })
	go func() { _, _ = conn.Write([]byte(frame)) }()
	return conn
}

func (h *adoptAuthHarness) readRegistrar(timeout time.Duration) ([]byte, error) {
	h.t.Helper()
	_ = h.registrar.SetReadDeadline(time.Now().Add(timeout))
	return readSipTcpFrame(bufio.NewReader(h.registrar))
}

const adoptAuthProvisional = "SIP/2.0 100 Trying\r\n" +
	"Via: SIP/2.0/TLS 10.0.0.1:5061;branch=z9hG4bK-inv1\r\n" +
	"From: <sip:200@10.0.0.1>;tag=p1\r\n" +
	"To: <sip:100@127.0.0.1>\r\n" +
	"Call-ID: adopt-1\r\nCSeq: 1 INVITE\r\nContent-Length: 0\r\n\r\n"

const adoptAuthOK = "SIP/2.0 200 OK\r\n" +
	"Via: SIP/2.0/TLS 10.0.0.1:5061;branch=z9hG4bK-inv1\r\n" +
	"From: <sip:200@10.0.0.1>;tag=p1\r\n" +
	"To: <sip:100@127.0.0.1>;tag=e1\r\n" +
	"Call-ID: adopt-1\r\nCSeq: 1 INVITE\r\n" +
	"Contact: <sip:100@127.0.0.1:5060;transport=tcp>\r\nContent-Length: 0\r\n\r\n"

// TestAdoptedInboundAnswerWithoutTokenForwarded is the #755-defect RED test:
// the engine's own tokenless answer, arriving on a new loopback connection
// bound to the pending inbound INVITE, must be spliced onto the request's
// remote leg instead of being rejected and tearing the session (registration
// transport) down. The token can never be on these frames: the app stamps
// ;xev= only on outbound request Contacts, and a SIP response to an inbound
// INVITE carries a liblinphone-built Contact.
func TestAdoptedInboundAnswerWithoutTokenForwarded(t *testing.T) {
	for _, tc := range []struct {
		name  string
		frame string
	}{
		{name: "100 Trying", frame: adoptAuthProvisional},
		{name: "200 OK", frame: adoptAuthOK},
	} {
		t.Run(tc.name, func(t *testing.T) {
			h := newAdoptAuthHarness(t)
			h.answer(tc.frame)

			got, err := h.readRegistrar(5 * time.Second)
			if err != nil {
				t.Fatalf("adopted answer never reached the registrar: %v", err)
			}
			if !strings.Contains(string(got), strings.SplitN(tc.frame, "\r\n", 2)[0]) {
				t.Fatalf("registrar got:\n%s", got)
			}
			if n := h.dials.Load(); n != 1 {
				t.Fatalf("relay dialed remote %d times, want exactly 1 (adoption)", n)
			}
		})
	}
}

// TestAdoptedClientEOFDoesNotCloseRegistration pins the second half of the
// defect: when the adopted loopback connection ends, the inbound session (and
// with it the registration transport) must stay alive; delivery falls back to
// the request's original engine connection.
func TestAdoptedClientEOFDoesNotCloseRegistration(t *testing.T) {
	h := newAdoptAuthHarness(t)
	adopted := h.answer(adoptAuthProvisional)
	if _, err := h.readRegistrar(5 * time.Second); err != nil {
		t.Fatalf("adopted provisional answer never reached the registrar: %v", err)
	}
	_ = adopted.Close()

	// The registration connection A must still be served.
	info := "INFO sip:200@10.0.0.1:5061 SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-info1\r\n" +
		"From: <sip:100@127.0.0.1>;tag=e0\r\n" +
		"To: <sip:200@10.0.0.1>\r\n" +
		"Call-ID: adopt-1\r\nCSeq: 3 INFO\r\nContent-Length: 0\r\n\r\n"
	go func() { _, _ = h.engineA.Write([]byte(info)) }()
	got, err := h.readRegistrar(5 * time.Second)
	if err != nil {
		t.Fatalf("registration connection was closed after adopted EOF: %v", err)
	}
	if !strings.Contains(string(got), "INFO") {
		t.Fatalf("registrar got:\n%s", got)
	}
}

// TestNonAdoptedTokenlessLoopbackRejected keeps the #491/#509 intent: a fresh
// loopback connection whose first frame matches no pending inbound request is
// not adopted and its tokenless frame is refused before reaching the remote.
func TestNonAdoptedTokenlessLoopbackRejected(t *testing.T) {
	h := newAdoptAuthHarness(t)

	foreign, err := net.Dial("tcp", h.relayAddr)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = foreign.Close() }()
	unknown := "SIP/2.0 100 Trying\r\n" +
		"Via: SIP/2.0/TLS 10.0.0.1:5061;branch=z9hG4bK-unknown\r\n" +
		"From: <sip:200@10.0.0.1>;tag=p1\r\n" +
		"To: <sip:100@127.0.0.1>\r\n" +
		"Call-ID: adopt-1\r\nCSeq: 1 INVITE\r\nContent-Length: 0\r\n\r\n"
	go func() { _, _ = foreign.Write([]byte(unknown)) }()

	// It is not adopted, so it dials a second remote leg ...
	var second net.Conn
	select {
	case second = <-h.nextReg:
	case <-time.After(5 * time.Second):
		t.Fatal("non-adopted connection never dialed its own remote leg")
	}
	defer func() { _ = second.Close() }()
	if n := h.dials.Load(); n != 2 {
		t.Fatalf("dials = %d, want 2 (no adoption, fresh leg)", n)
	}
	// ... and the token gate refuses the frame: nothing is forwarded.
	_ = second.SetReadDeadline(time.Now().Add(500 * time.Millisecond))
	if got, err := readSipTcpFrame(bufio.NewReader(second)); err == nil {
		t.Fatalf("tokenless non-adopted frame forwarded to remote:\n%s", got)
	}
}
