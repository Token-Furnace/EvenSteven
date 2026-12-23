package tsbridge

import (
	"bufio"
	"context"
	"crypto/tls"
	"fmt"
	"net"
	"strings"
	"testing"
	"time"
)

const (
	inboundAnswerToken = "0123456789abcdef0123456789abcdef"
	pbxVia             = "SIP/2.0/TLS 203.0.113.9:5061;rport;branch=z9hG4bK-in-1;alias"
	// What the engine makes of pbxVia: TCP return path plus its view of the sender.
	engineVia = "SIP/2.0/TCP 203.0.113.9:5061;received=127.0.0.1;branch=z9hG4bK-in-1;alias;rport=5060"
)

// engineRegister is the engine's first message on its own connection. The relay
// reads it before it dials the PBX.
const engineRegister = "REGISTER sip:pbx.example SIP/2.0\r\n" +
	"Via: SIP/2.0/TCP 127.0.0.1:40000;branch=z9hG4bK-reg-1\r\n" +
	"From: <sip:101@pbx.example>;tag=e1\r\nTo: <sip:101@pbx.example>\r\n" +
	"Call-ID: reg-1\r\nCSeq: 1 REGISTER\r\n" +
	"Contact: <sip:101@127.0.0.1:40000;transport=tcp;xev=" + inboundAnswerToken + ">\r\n" +
	"Content-Length: 0\r\n\r\n"

// inboundCallFixture is one relay with a registered engine connection and the
// PBX end of the TLS leg behind the SOCKS5 proxy.
type inboundCallFixture struct {
	inst   *sipRelayInstance
	engine net.Conn // connection the engine registered on
	pbx    net.Conn
	pbxIn  *bufio.Reader
	dialed chan net.Conn
}

func newInboundCallFixture(t *testing.T, turn bool) *inboundCallFixture {
	t.Helper()
	installTestCallbacks(t)
	cert, pool := testCAAndLeaf(t)
	sipAddr, acceptSip, closeSip := startTestTlsServer(t, cert)
	t.Cleanup(closeSip)
	_, socksAddr := startFakeSocksTlsServer(t, cert, sipAddr, "accept")
	f := &inboundCallFixture{dialed: make(chan net.Conn, 4)}
	go func() {
		for {
			c, err := acceptSip()
			if err != nil {
				return
			}
			// Finish TLS here, so the relay's dial does not wait for a read.
			if tc, ok := c.(*tls.Conn); ok && tc.Handshake() != nil {
				continue
			}
			f.dialed <- c
		}
	}()
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(cancel)
	f.inst = &sipRelayInstance{
		key: "socks-inbound-answer", transport: "SOCKS5TLS",
		remoteHost: "127.0.0.1", remotePort: 5061, localPort: 5060,
		ctx: ctx, cancel: cancel, tlsRootCAs: pool,
		socksMode: true, socksProxyTls: true, socksProxyHost: "127.0.0.1",
		socksProxy: socksAddr, socksUser: "socks-user", socksPassword: "socks-pass",
		authToken: inboundAnswerToken, authTokenArmed: true,
	}
	if turn {
		srv := startFakeTurnServer(t, cert, "turn-user", "turn-pass", "lab.realm")
		srv.advertisedIPSequence = []string{"198.51.100.10", "198.51.100.10"}
		f.inst.transport = "SOCKS5TURN"
		f.inst.turnMode = true
		f.inst.turnCfg = &turnConfig{host: srv.host, port: srv.port, user: "turn-user",
			pass: "turn-pass", realm: "lab.realm", transport: "TLS", rootCAs: pool}
	}
	mu.Lock()
	relays[f.inst.key] = f.inst
	mu.Unlock()
	t.Cleanup(StopAllRelays)
	f.engine = f.connect(t)
	sendSip(t, f.engine, engineRegister)
	f.pbx = f.nextDial(t)
	f.pbxIn = bufio.NewReader(f.pbx)
	readSip(t, f.pbx, f.pbxIn, "REGISTER ")
	return f
}

// connect opens a further loopback connection from the engine to the relay.
func (f *inboundCallFixture) connect(t *testing.T) net.Conn {
	t.Helper()
	engine, relay := net.Pipe()
	t.Cleanup(func() { _ = engine.Close() })
	go f.inst.handleSocksConnection(f.inst.ctx, relay, "127.0.0.1:5060")
	return engine
}

func (f *inboundCallFixture) nextDial(t *testing.T) net.Conn {
	t.Helper()
	select {
	case c := <-f.dialed:
		return c
	case <-time.After(5 * time.Second):
		t.Fatal("relay did not dial the PBX")
		return nil
	}
}

func sendSip(t *testing.T, c net.Conn, msg string) {
	t.Helper()
	_ = c.SetWriteDeadline(time.Now().Add(5 * time.Second))
	if _, err := c.Write([]byte(msg)); err != nil {
		t.Fatalf("send %q: %v", strings.SplitN(msg, "\r\n", 2)[0], err)
	}
}

func readSip(t *testing.T, c net.Conn, r *bufio.Reader, want string) string {
	t.Helper()
	_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
	got, err := readSipTcpFrame(r)
	if err != nil {
		t.Fatalf("%q never arrived: %v", want, err)
	}
	if !strings.HasPrefix(string(got), want) {
		t.Fatalf("want %q, got:\n%s", want, got)
	}
	return string(got)
}

func inboundMsg(start, via, method, body string) string {
	msg := start + "\r\nVia: " + via + "\r\n" +
		"From: <sip:635@pbx.example>;tag=p1\r\nTo: <sip:101@pbx.example>\r\n" +
		"Call-ID: in-1\r\nCSeq: 7 " + method + "\r\n"
	if body != "" {
		msg += "Content-Type: application/sdp\r\n"
	}
	return updateContentLength(msg+"Content-Length: 0", len(body)) + "\r\n\r\n" + body
}

func (f *inboundCallFixture) mediaRelays() int {
	f.inst.mu.Lock()
	defer f.inst.mu.Unlock()
	return len(f.inst.audioRelays)
}

// TestInboundCallRingsAndCancels (#1020): the engine answers an INVITE on a new
// loopback connection, and its 100, 180 and 487 carry no Contact, so no relay
// token. They must still reach the PBX, on the connection of the INVITE
// (RFC 3261 section 18.2.2). Otherwise the caller hears no ringing and may not
// send CANCEL (section 9.1), and the TURN allocations stay.
func TestInboundCallRingsAndCancels(t *testing.T) {
	for name, turn := range map[string]bool{"SOCKS5": false, "SOCKS5+TURN": true} {
		t.Run(name, func(t *testing.T) {
			f := newInboundCallFixture(t, turn)
			engineIn := bufio.NewReader(f.engine)
			sdp := "v=0\r\no=- 1 1 IN IP4 198.51.100.77\r\ns=-\r\nc=IN IP4 198.51.100.77\r\n" +
				"t=0 0\r\nm=audio 20000 RTP/AVP 0\r\n"
			sendSip(t, f.pbx, inboundMsg("INVITE sip:101@relay.invalid SIP/2.0", pbxVia, "INVITE", sdp))
			readSip(t, f.engine, engineIn, "INVITE ")
			if turn && f.mediaRelays() != 1 {
				t.Fatalf("media relays while ringing = %d, want 1", f.mediaRelays())
			}

			answers := f.connect(t)
			// The app's main loop is busy with the incoming call screen: measured
			// 611 ms between its connect and its first byte.
			time.Sleep(700 * time.Millisecond)
			for _, status := range []string{"SIP/2.0 100 Trying", "SIP/2.0 180 Ringing"} {
				sendSip(t, answers, inboundMsg(status, engineVia, "INVITE", ""))
				got := readSip(t, f.pbx, f.pbxIn, status)
				// Same parameters as pbxVia; the engine moved rport to the end.
				if turn && !strings.Contains(got, "Via: SIP/2.0/TLS 203.0.113.9:5061;branch=z9hG4bK-in-1;alias;rport\r\n") {
					t.Fatalf("PBX must get its own Via back (RFC 3261 8.2.6.2):\n%s", got)
				}
			}

			// CANCEL has the branch of the INVITE (RFC 3261 section 9.1).
			sendSip(t, f.pbx, inboundMsg("CANCEL sip:101@relay.invalid SIP/2.0", pbxVia, "CANCEL", ""))
			if turn {
				readSip(t, f.engine, engineIn, "CANCEL ")
			} else { // SOCKS5 alone delivers on the answering connection
				readSip(t, answers, bufio.NewReader(answers), "CANCEL ")
			}
			sendSip(t, answers, inboundMsg("SIP/2.0 200 OK", engineVia, "CANCEL", ""))
			readSip(t, f.pbx, f.pbxIn, "SIP/2.0 200")
			sendSip(t, answers, inboundMsg("SIP/2.0 487 Request Terminated", engineVia, "INVITE", ""))
			readSip(t, f.pbx, f.pbxIn, "SIP/2.0 487")
			if n := f.mediaRelays(); n != 0 {
				t.Fatalf("cancelled call keeps %d media relays", n)
			}
			select {
			case <-f.dialed:
				t.Fatal("the answer opened a second connection to the PBX")
			default:
			}
		})
	}
}

// TestForeignAnswerStillRefused: a tokenless response to a request the relay
// never delivered does not reach the PBX (#491).
func TestForeignAnswerStillRefused(t *testing.T) {
	for name, turn := range map[string]bool{"SOCKS5": false, "SOCKS5+TURN": true} {
		t.Run(name, func(t *testing.T) {
			f := newInboundCallFixture(t, turn)
			foreign := f.connect(t)
			sendSip(t, foreign, inboundMsg("SIP/2.0 180 Ringing", engineVia, "INVITE", ""))
			second := f.nextDial(t)
			_ = second.SetReadDeadline(time.Now().Add(time.Second))
			if got, err := readSipTcpFrame(bufio.NewReader(second)); err == nil {
				t.Fatalf("foreign response reached the PBX:\n%s", got)
			}
		})
	}
}

// TestAdoptionNeedsBranchAndCallID: one identifier of a delivered request is not
// enough to get past the token gate, and a new request never is.
func TestAdoptionNeedsBranchAndCallID(t *testing.T) {
	inst := &sipRelayInstance{}
	sess := newFramedSession(nil, nil)
	inst.registerInboundAdoption(sess, []byte(inboundMsg("INVITE sip:101@relay.invalid SIP/2.0", pbxVia, "INVITE", "")))
	ringing := inboundMsg("SIP/2.0 180 Ringing", engineVia, "INVITE", "")
	for name, c := range map[string]struct {
		msg  string
		want bool
	}{
		"both":             {ringing, true},
		"no Call-ID":       {strings.Replace(ringing, "Call-ID: in-1\r\n", "", 1), false},
		"other Call-ID":    {strings.Replace(ringing, "Call-ID: in-1", "Call-ID: x", 1), false},
		"INVITE, branch":   {inboundMsg("INVITE sip:9@pbx.example SIP/2.0", engineVia, "INVITE", ""), false},
		"REGISTER, branch": {inboundMsg("REGISTER sip:pbx.example SIP/2.0", engineVia, "REGISTER", ""), false},
		"BYE, Call-ID":     {inboundMsg("BYE sip:635@pbx.example SIP/2.0", "SIP/2.0/TCP 127.0.0.1:1;branch=z9hG4bK-own", "BYE", ""), true},
	} {
		if got := inst.lookupAdoptedSession([]byte(c.msg)) != nil; got != c.want {
			t.Errorf("%s: adopted = %v, want %v", name, got, c.want)
		}
	}
}

// TestAdoptionEntriesAreBounded: OPTIONS on a long registration do not pile up,
// and they never push out a call.
func TestAdoptionEntriesAreBounded(t *testing.T) {
	inst := &sipRelayInstance{}
	sess := newFramedSession(nil, nil)
	inst.registerInboundAdoption(sess, []byte(inboundMsg("INVITE sip:101@relay.invalid SIP/2.0", pbxVia, "INVITE", "")))
	for i := 0; i < 2*maxAdoptEntries; i++ {
		msg := inboundMsg("OPTIONS sip:101@relay.invalid SIP/2.0", fmt.Sprintf("SIP/2.0/TLS 203.0.113.9:5061;branch=z9hG4bK-o-%d", i), "OPTIONS", "")
		inst.registerInboundAdoption(sess, []byte(strings.Replace(msg, "Call-ID: in-1", fmt.Sprintf("Call-ID: o-%d", i), 1)))
	}
	if a, b, c := len(inst.adoptByBranch), len(inst.adoptByCallID), len(inst.adoptOrder); a > maxAdoptEntries || b > maxAdoptEntries || c > maxAdoptEntries {
		t.Fatalf("entries: %d branches, %d Call-IDs, %d in order; limit %d", a, b, c, maxAdoptEntries)
	}
	bye := inboundMsg("BYE sip:635@pbx.example SIP/2.0", "SIP/2.0/TCP 127.0.0.1:1;branch=z9hG4bK-own", "BYE", "")
	if inst.lookupAdoptedSession([]byte(bye)) == nil {
		t.Fatal("OPTIONS pushed out the call")
	}
	inst.unregisterInboundAdoption(sess)
	if a, b, c := len(inst.adoptByBranch), len(inst.adoptByCallID), len(inst.adoptOrder); a+b+c != 0 {
		t.Fatalf("left after the session ended: %d, %d, %d", a, b, c)
	}
}

// TestEndedSessionLeavesTheOtherAdoptable: the server sent one request again on a
// second connection, and that connection ended.
func TestEndedSessionLeavesTheOtherAdoptable(t *testing.T) {
	inst := &sipRelayInstance{}
	first, second := newFramedSession(nil, nil), newFramedSession(nil, nil)
	invite := []byte(inboundMsg("INVITE sip:101@relay.invalid SIP/2.0", pbxVia, "INVITE", ""))
	inst.registerInboundAdoption(first, invite)
	inst.registerInboundAdoption(second, invite)
	inst.unregisterInboundAdoption(second)
	if got := inst.lookupAdoptedSession([]byte(inboundMsg("SIP/2.0 180 Ringing", engineVia, "INVITE", ""))); got != adoptableSession(first) {
		t.Fatalf("adopted by %v, want the first session", got)
	}
}

// TestEverySessionAnswerConnectionCloses: a second answer connection takes over
// delivery, and the end of the session still closes the first one.
func TestEverySessionAnswerConnectionCloses(t *testing.T) {
	_, initial := net.Pipe()
	_, remote := net.Pipe()
	sess := newInboundFramedSession(initial, remote)
	firstEngine, first := net.Pipe()
	_, second := net.Pipe()
	if !sess.adoptClient(first) || !sess.adoptClient(second) {
		t.Fatal("not adopted")
	}
	sess.close()
	_ = firstEngine.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, err := firstEngine.Read(make([]byte, 1)); err == nil || strings.Contains(err.Error(), "timeout") {
		t.Fatalf("first answer connection is still open: %v", err)
	}
}

// TestStoppingRelayEndsSilentConnection: a connection that sent nothing does not
// outlive the relay by the whole adoptPeekGrace.
func TestStoppingRelayEndsSilentConnection(t *testing.T) {
	_, relay := net.Pipe()
	ctx, cancel := context.WithCancel(context.Background())
	time.AfterFunc(50*time.Millisecond, cancel)
	start := time.Now()
	if _, _, err := peekFirstFrame(ctx, relay); err == nil {
		t.Fatal("no error after the relay stopped")
	}
	if d := time.Since(start); d > adoptPeekGrace/2 {
		t.Fatalf("waited %v", d)
	}
}

// TestOnlyTopViaLosesReceived: the Vias below the top one belong to earlier hops
// and go back unchanged (RFC 3261 section 8.2.6.2).
func TestOnlyTopViaLosesReceived(t *testing.T) {
	below := "SIP/2.0/TCP 192.0.2.7:5060;received=127.0.0.1;rport=5061;branch=z9hG4bK-below"
	for name, sep := range map[string]string{"own line": "\r\nVia: ", "same line": ", "} {
		got := rewriteSocksTurnOutboundHeaders("SIP/2.0 180 Ringing\r\nVia: "+engineVia+sep+below,
			"127.0.0.1:40000", "127.0.0.1:5060", "198.51.100.10:5061")
		if !strings.HasSuffix(got, sep+below) || strings.Contains(strings.Replace(got, below, "", 1), "received=") {
			t.Errorf("%s:\n%s", name, got)
		}
	}
}

// TestNewRequestIsKeptWhenFull: the answer to a BYE is adopted although the list
// is full of earlier calls.
func TestNewRequestIsKeptWhenFull(t *testing.T) {
	inst := &sipRelayInstance{}
	sess := newFramedSession(nil, nil)
	add := func(method, id string) {
		msg := inboundMsg(method+" sip:101@relay.invalid SIP/2.0", "SIP/2.0/TLS 203.0.113.9:5061;branch=z9hG4bK-"+id, method, "")
		inst.registerInboundAdoption(sess, []byte(strings.Replace(msg, "Call-ID: in-1", "Call-ID: "+id, 1)))
	}
	for i := 0; i < maxAdoptEntries; i++ {
		add("INVITE", fmt.Sprintf("c-%d", i))
	}
	add("BYE", "live")
	ok := inboundMsg("SIP/2.0 200 OK", "SIP/2.0/TCP 127.0.0.1:1;branch=z9hG4bK-live", "BYE", "")
	if inst.lookupAdoptedSession([]byte(strings.Replace(ok, "Call-ID: in-1", "Call-ID: live", 1))) == nil {
		t.Fatal("the new request was dropped")
	}
	if n := len(inst.adoptOrder); n != maxAdoptEntries {
		t.Fatalf("%d entries, want %d", n, maxAdoptEntries)
	}
}

// TestQuotedCommaStaysInTopVia: a quoted comma does not end the top Via
// (RFC 3261 section 25.1).
func TestQuotedCommaStaysInTopVia(t *testing.T) {
	below := ", SIP/2.0/TCP 192.0.2.7:5060;branch=z9hG4bK-below"
	got := rewriteSocksTurnOutboundHeaders(`Via: SIP/2.0/TCP 203.0.113.9:5061;x="a,b";received=127.0.0.1;rport=5060;branch=z9hG4bK-in-1`+below,
		"127.0.0.1:40000", "127.0.0.1:5060", "198.51.100.10:5061")
	want := `Via: SIP/2.0/TLS 203.0.113.9:5061;x="a,b";rport;branch=z9hG4bK-in-1` + below
	if got != want {
		t.Fatalf("got  %s\nwant %s", got, want)
	}
}
