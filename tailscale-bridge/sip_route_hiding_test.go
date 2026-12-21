package tsbridge

import (
	"bufio"
	"bytes"
	"context"
	"fmt"
	"io"
	"net"
	"strings"
	"sync"
	"testing"
	"time"
)

func readSipTcpFrameWithDeadline(t *testing.T, conn net.Conn, r *bufio.Reader) []byte {
	t.Helper()
	_ = conn.SetReadDeadline(time.Now().Add(3 * time.Second))
	defer conn.SetReadDeadline(time.Time{})
	frame, err := readSipTcpFrame(r)
	if err != nil {
		t.Fatal(err)
	}
	return frame
}

func TestSliceBUacRecordRouteAndContactHiding(t *testing.T) {
	inst := &sipRelayInstance{
		key:        "sliceb-uac",
		remoteHost: "toronto3.voip.ms",
		remotePort: 5061,
		localPort:  5150,
	}
	defer inst.close()

	ok200 := strings.Join([]string{
		"SIP/2.0 200 OK",
		"Via: SIP/2.0/TLS 198.51.100.1:5150;branch=z9hG4bK-uac1",
		"Record-Route: <sip:rr1.voip.ms;lr>, <sip:rr2.voip.ms:5061;transport=tls;lr>",
		"Path: <sip:edge.voip.ms;lr>",
		"Service-Route: <sip:sr.voip.ms;lr>",
		"From: <sip:101@toronto3.voip.ms>;tag=f1",
		"To: <sip:200@toronto3.voip.ms>;tag=t1",
		"Call-ID: uac-rr-1",
		"CSeq: 1 INVITE",
		"Contact: \"Bob, S.\" <sips:200@208.100.60.52:5061>",
		"Content-Length: 0",
	}, "\r\n")

	hidden, toClient, toRemote, reason := inst.hideInboundSocksRoutes(ok200, ok200, parseSipMeta(ok200), false)
	if reason != "" || len(toClient) != 0 || len(toRemote) != 0 {
		t.Fatalf("unexpected block: reason=%q", reason)
	}
	for _, secret := range []string{"rr1.voip.ms", "rr2.voip.ms", "edge.voip.ms", "sr.voip.ms", "208.100.60.52", "sips:"} {
		if strings.Contains(hidden, secret) {
			t.Fatalf("upstream route/contact %q leaked to engine:\n%s", secret, hidden)
		}
	}
	if !strings.Contains(hidden, "Record-Route: <sip:127.0.0.1:5150;transport=tcp;lr>\r\n") {
		t.Fatalf("missing loopback Record-Route:\n%s", hidden)
	}
	if !strings.Contains(hidden, "Contact: \"Bob, S.\" <sip:200@127.0.0.1:5150;transport=tcp>\r\n") {
		t.Fatalf("missing rewritten Contact:\n%s", hidden)
	}

	ack := strings.Join([]string{
		"ACK sip:200@127.0.0.1:5150;transport=tcp SIP/2.0",
		"Via: SIP/2.0/TCP 127.0.0.1:50001;branch=z9hG4bK-ack",
		"Route: <sip:127.0.0.1:5150;transport=tcp;lr>",
		"From: <sip:101@toronto3.voip.ms>;tag=f1",
		"To: <sip:200@toronto3.voip.ms>;tag=t1",
		"Call-ID: uac-rr-1",
		"CSeq: 1 ACK",
		"Content-Length: 0",
	}, "\r\n")

	restoredAck := inst.restoreOutboundSocksRoutes(ack, parseSipMeta(ack))
	if strings.Contains(restoredAck, "127.0.0.1:5150") {
		t.Fatalf("loopback Route/Request-URI leaked upstream in ACK:\n%s", restoredAck)
	}
	if !strings.HasPrefix(restoredAck, "ACK sips:200@208.100.60.52:5061 SIP/2.0\r\n") {
		t.Fatalf("Request-URI not restored to sips remote target:\n%s", restoredAck)
	}
	idxRR2 := strings.Index(restoredAck, "Route: <sip:rr2.voip.ms:5061;transport=tls;lr>\r\n")
	idxRR1 := strings.Index(restoredAck, "Route: <sip:rr1.voip.ms;lr>\r\n")
	if idxRR2 < 0 || idxRR1 < 0 || idxRR2 >= idxRR1 {
		t.Fatalf("expected reversed UAC Route order (rr2 before rr1):\n%s", restoredAck)
	}

	bye := strings.Replace(ack, "ACK sip:200@127.0.0.1:5150;transport=tcp", "BYE sip:200@127.0.0.1:5150;transport=tcp", 1)
	bye = strings.Replace(bye, "CSeq: 1 ACK", "CSeq: 2 BYE", 1)
	restoredBye := inst.restoreOutboundSocksRoutes(bye, parseSipMeta(bye))
	if !strings.HasPrefix(restoredBye, "BYE sips:200@208.100.60.52:5061 SIP/2.0\r\n") {
		t.Fatalf("BYE Request-URI not restored:\n%s", restoredBye)
	}
	inst.mu.Lock()
	remaining := len(inst.dialogRoutes)
	_, stillTracked := inst.dialogRoutes["uac-rr-1\x00f1\x00t1"]
	inst.mu.Unlock()
	if remaining != 0 || stillTracked {
		t.Fatalf("dialogRoutes entry survived BYE: remaining=%d stillTracked=%v", remaining, stillTracked)
	}
}

func TestSliceBUasInboundInviteRecordRouteAndPreservedVia(t *testing.T) {
	inst := &sipRelayInstance{
		key:        "sliceb-uas",
		remoteHost: "toronto3.voip.ms",
		remotePort: 5061,
		localPort:  5151,
	}
	defer inst.close()

	inv := strings.Join([]string{
		"INVITE sip:101@127.0.0.1:5151 SIP/2.0",
		"Via: SIP/2.0/TLS 208.100.60.52:5061;branch=z9hG4bK-in1",
		"Record-Route: <sip:edge-in.voip.ms:5061;transport=tls;lr>",
		"Record-Route: <sip:core-in.voip.ms;lr>",
		"From: <sip:caller@208.100.60.52>;tag=c1",
		"To: <sip:101@toronto3.voip.ms>",
		"Call-ID: uas-rr-1",
		"CSeq: 10 INVITE",
		"Contact: <sip:caller@208.100.60.52:5061;transport=tls>",
		"Content-Length: 0",
	}, "\r\n")

	// Simulate inbound request path: Via label TLS->TCP (#563 keeps sent-by!), then route hiding.
	viaFixed := rewriteInboundRequestViaTcp(inv)
	hidden, _, _, reason := inst.hideInboundSocksRoutes(inv, viaFixed, parseSipMeta(viaFixed), false)
	if reason != "" {
		t.Fatalf("unexpected block: %q", reason)
	}
	if !strings.Contains(hidden, "Via: SIP/2.0/TCP 208.100.60.52:5061;branch=z9hG4bK-in1\r\n") {
		t.Fatalf("#563 Via sent-by was altered or lost TCP label:\n%s", hidden)
	}
	for _, secret := range []string{"edge-in.voip.ms", "core-in.voip.ms", "transport=tls"} {
		if strings.Contains(hidden, secret) {
			t.Fatalf("upstream header %q leaked to engine:\n%s", secret, hidden)
		}
	}
	if !strings.Contains(hidden, "Record-Route: <sip:127.0.0.1:5151;transport=tcp;lr>\r\n") {
		t.Fatalf("missing top loopback Record-Route:\n%s", hidden)
	}
	if !strings.Contains(hidden, "Contact: <sip:caller@127.0.0.1:5151;transport=tcp>\r\n") {
		t.Fatalf("Contact not rewritten to loopback:\n%s", hidden)
	}

	okOut := strings.Join([]string{
		"SIP/2.0 200 OK",
		"Via: SIP/2.0/TCP 208.100.60.52:5061;branch=z9hG4bK-in1",
		"Record-Route: <sip:127.0.0.1:5151;transport=tcp;lr>",
		"From: <sip:caller@208.100.60.52>;tag=c1",
		"To: <sip:101@toronto3.voip.ms>;tag=u1",
		"Call-ID: uas-rr-1",
		"CSeq: 10 INVITE",
		"Content-Length: 0",
	}, "\r\n")

	restoredResp := inst.restoreOutboundSocksRoutes(okOut, parseSipMeta(okOut))
	if strings.Contains(restoredResp, "127.0.0.1:5151") {
		t.Fatalf("loopback Record-Route leaked upstream:\n%s", restoredResp)
	}
	idxEdge := strings.Index(restoredResp, "Record-Route: <sip:edge-in.voip.ms:5061;transport=tls;lr>\r\n")
	idxCore := strings.Index(restoredResp, "Record-Route: <sip:core-in.voip.ms;lr>\r\n")
	if idxEdge < 0 || idxCore < 0 || idxEdge >= idxCore {
		t.Fatalf("expected UAS Record-Route forward wire order:\n%s", restoredResp)
	}

	byeOut := strings.Join([]string{
		"BYE sip:caller@127.0.0.1:5151;transport=tcp SIP/2.0",
		"Via: SIP/2.0/TCP 127.0.0.1:50002;branch=z9hG4bK-bye",
		"Route: <sip:127.0.0.1:5151;transport=tcp;lr>",
		"From: <sip:101@toronto3.voip.ms>;tag=u1",
		"To: <sip:caller@208.100.60.52>;tag=c1",
		"Call-ID: uas-rr-1",
		"CSeq: 11 BYE",
		"Content-Length: 0",
	}, "\r\n")
	restoredBye := inst.restoreOutboundSocksRoutes(byeOut, parseSipMeta(byeOut))
	if !strings.HasPrefix(restoredBye, "BYE sip:caller@208.100.60.52:5061;transport=tls SIP/2.0\r\n") {
		t.Fatalf("UAS BYE Request-URI not restored:\n%s", restoredBye)
	}
	idxREdge := strings.Index(restoredBye, "Route: <sip:edge-in.voip.ms:5061;transport=tls;lr>\r\n")
	idxRCore := strings.Index(restoredBye, "Route: <sip:core-in.voip.ms;lr>\r\n")
	if idxREdge < 0 || idxRCore < 0 || idxREdge >= idxRCore {
		t.Fatalf("expected forward UAS Route order (edge before core):\n%s", restoredBye)
	}
}

func TestSliceBRegisterServiceRouteAndPathHiding(t *testing.T) {
	inst := &sipRelayInstance{
		key:        "sliceb-sr",
		remoteHost: "toronto3.voip.ms",
		remotePort: 5061,
		localPort:  5152,
	}
	defer inst.close()

	reg200 := strings.Join([]string{
		"SIP/2.0 200 OK",
		"Via: SIP/2.0/TLS 127.0.0.1:5152;branch=z9hG4bK-r1",
		"Service-Route: <sip:sr1.voip.ms;lr>, <sip:sr2.voip.ms;lr>",
		"Path: <sip:path1.voip.ms;lr>",
		"Contact: <sip:101@127.0.0.1:50001;transport=tcp>;expires=300",
		"Call-ID: reg-1",
		"CSeq: 1 REGISTER",
		"Content-Length: 0",
	}, "\r\n")

	hidden, _, _, _ := inst.hideInboundSocksRoutes(reg200, reg200, parseSipMeta(reg200), false)
	if strings.Contains(hidden, "Service-Route:") || strings.Contains(hidden, "Path:") {
		t.Fatalf("Service-Route/Path leaked to engine:\n%s", hidden)
	}
	if !strings.Contains(hidden, "Contact: <sip:101@127.0.0.1:50001;transport=tcp>;expires=300") {
		t.Fatalf("plain SOCKS REGISTER Contact altered:\n%s", hidden)
	}
	regTurn := strings.Replace(reg200, "<sip:101@127.0.0.1:50001;transport=tcp>", "<sips:101@208.100.60.52:5061>", 1)
	hiddenTurn, _, _, _ := inst.hideInboundSocksRoutes(regTurn, regTurn, parseSipMeta(regTurn), true)
	if !strings.Contains(hiddenTurn, "Contact: <sip:101@127.0.0.1:5152;transport=tcp>;expires=300") || strings.Contains(hiddenTurn, "Service-Route:") || strings.Contains(hiddenTurn, "Path:") {
		t.Fatalf("TURN REGISTER Contact/SR/Path handling wrong:\n%s", hiddenTurn)
	}

	inv := strings.Join([]string{
		"INVITE sip:200@toronto3.voip.ms:5061 SIP/2.0",
		"Via: SIP/2.0/TCP 127.0.0.1:50001;branch=z9hG4bK-i1",
		"Route: <sip:127.0.0.1:5152;transport=tcp;lr>",
		"Call-ID: call-sr-1",
		"CSeq: 1 INVITE",
		"Content-Length: 0",
	}, "\r\n")
	outInv := inst.restoreOutboundSocksRoutes(inv, parseSipMeta(inv))
	if strings.Contains(outInv, "127.0.0.1:5152") {
		t.Fatalf("loopback Route leaked:\n%s", outInv)
	}
	idx1 := strings.Index(outInv, "Route: <sip:sr1.voip.ms;lr>\r\n")
	idx2 := strings.Index(outInv, "Route: <sip:sr2.voip.ms;lr>\r\n")
	if idx1 < 0 || idx2 < 0 || idx1 >= idx2 {
		t.Fatalf("Service-Route not restored in forward order:\n%s", outInv)
	}

	// Re-registration without Service-Route clears stale Service-Route.
	regClear := strings.Join([]string{
		"SIP/2.0 200 OK",
		"Call-ID: reg-2",
		"CSeq: 2 REGISTER",
		"Content-Length: 0",
	}, "\r\n")
	inst.hideInboundSocksRoutes(regClear, regClear, parseSipMeta(regClear), false)
	outInv2 := inst.restoreOutboundSocksRoutes(inv, parseSipMeta(inv))
	if strings.Contains(outInv2, "Route:") {
		t.Fatalf("stale Service-Route survived re-REGISTER without Service-Route:\n%s", outInv2)
	}
}

func TestSliceBRedirectsAndReferBlockedFailClosed(t *testing.T) {
	_, rc := installTestCallbacks(t)
	cert, pool := testCAAndLeaf(t)
	turnSrv := startFakeTurnServer(t, cert, "turn-user", "turn-pass", "lab.realm")
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	inst := &sipRelayInstance{
		key:        "sliceb-block",
		transport:  "SOCKS5TURN",
		ctx:        ctx,
		cancel:     cancel,
		socksMode:  true,
		turnMode:   true,
		remoteHost: "toronto3.voip.ms",
		remotePort: 5061,
		localPort:  5153,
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
	defer inst.close()

	before := readStats(t)
	clientSide, clientRelaySide := net.Pipe()
	defer clientSide.Close()
	remoteRelaySide, remotePeerSide := net.Pipe()
	defer remotePeerSide.Close()

	done := make(chan struct{})
	go func() {
		defer close(done)
		inst.serveSocksTurnFramedConnection(ctx, clientRelaySide, remoteRelaySide, "127.0.0.1:5153")
	}()

	remoteReader := bufio.NewReader(remotePeerSide)
	clientReader := bufio.NewReader(clientSide)

	// 1) Outbound INVITE allocates 2 TURN channels; 302 redirect returns 503 to engine
	// without Contact and releases the unestablished TURN allocations cleanly.
	inv := buildTestInvite("redir-1", 1, 41200, 41201, false)
	if _, err := clientSide.Write([]byte(inv)); err != nil {
		t.Fatal(err)
	}
	if _, err := readSipTcpFrame(remoteReader); err != nil {
		t.Fatal(err)
	}
	redir302 := "SIP/2.0 302 Moved Temporarily\r\n" +
		"Via: SIP/2.0/TLS relay.invalid:5153;branch=z9hG4bK-test\r\n" +
		"From: <sip:101@pbx.example>;tag=t1\r\n" +
		"To: <sip:200@pbx.example>;tag=t2\r\n" +
		"Call-ID: redir-1\r\n" +
		"CSeq: 1 INVITE\r\n" +
		"Contact: <sip:evil@198.51.100.99:5060;transport=tcp>\r\n" +
		"Content-Length: 0\r\n\r\n"
	if _, err := remotePeerSide.Write([]byte(redir302)); err != nil {
		t.Fatal(err)
	}
	gotClient, err := readSipTcpFrame(clientReader)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(gotClient), "SIP/2.0 503 Service Unavailable") || strings.Contains(string(gotClient), "198.51.100.99") || strings.Contains(strings.ToLower(string(gotClient)), "contact:") {
		t.Fatalf("302 not converted to fail-closed 503:\n%s", gotClient)
	}
	if cur := readStats(t); cur.AllocationsActive != before.AllocationsActive {
		t.Fatalf("unestablished TURN allocs leaked on 302: active=%d want=%d", cur.AllocationsActive, before.AllocationsActive)
	}

	// 2) Active established call receives inbound REFER: upstream gets 501,
	// engine sees nothing, and active call TURN media stays alive.
	invActive := buildTestInvite("active-refer-1", 1, 41210, 41211, false)
	if _, err := clientSide.Write([]byte(invActive)); err != nil {
		t.Fatal(err)
	}
	if _, err := readSipTcpFrame(remoteReader); err != nil {
		t.Fatal(err)
	}
	sdp200 := "v=0\r\no=- 1 1 IN IP4 203.0.113.9\r\ns=-\r\nc=IN IP4 203.0.113.9\r\nt=0 0\r\nm=audio 42000 RTP/AVP 0\r\n"
	ok200 := fmt.Sprintf("SIP/2.0 200 OK\r\nVia: SIP/2.0/TLS relay.invalid:5153;branch=z9hG4bK-test\r\nFrom: <sip:101@pbx.example>;tag=t1\r\nTo: <sip:200@pbx.example>;tag=t2\r\nCall-ID: active-refer-1\r\nCSeq: 1 INVITE\r\nContact: <sip:200@203.0.113.9:5061;transport=tls>\r\nContent-Type: application/sdp\r\nContent-Length: %d\r\n\r\n%s", len(sdp200), sdp200)
	if _, err := remotePeerSide.Write([]byte(ok200)); err != nil {
		t.Fatal(err)
	}
	if _, err := readSipTcpFrame(clientReader); err != nil {
		t.Fatal(err)
	}

	refer := "REFER sip:101@127.0.0.1:5153 SIP/2.0\r\n" +
		"Via: SIP/2.0/TLS 203.0.113.9:5061;branch=z9hG4bK-ref1\r\n" +
		"From: <sip:200@pbx.example>;tag=t2\r\n" +
		"To: <sip:101@pbx.example>;tag=t1\r\n" +
		"Call-ID: active-refer-1\r\n" +
		"CSeq: 2 REFER\r\n" +
		"Refer-To: <sip:leak@198.51.100.88:5060>\r\n" +
		"Content-Length: 0\r\n\r\n"
	if _, err := remotePeerSide.Write([]byte(refer)); err != nil {
		t.Fatal(err)
	}
	gotUpstream, err := readSipTcpFrame(remoteReader)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(gotUpstream), "SIP/2.0 501 Not Implemented") || !strings.Contains(string(gotUpstream), "CSeq: 2 REFER") {
		t.Fatalf("REFER did not yield 501 upstream:\n%s", gotUpstream)
	}

	_ = clientSide.SetReadDeadline(time.Now().Add(150 * time.Millisecond))
	if frame, err := readSipTcpFrame(clientReader); err == nil {
		t.Fatalf("REFER leaked to client engine:\n%s", frame)
	}
	_ = clientSide.SetReadDeadline(time.Time{})

	select {
	case failMsg := <-rc.failedCh:
		t.Fatalf("blocked 302/REFER unexpectedly fired OnRelayMediaFailed: %s", failMsg)
	default:
	}

	// Clean active call with BYE -> allocations return to baseline.
	bye := "BYE sip:200@127.0.0.1:5153;transport=tcp SIP/2.0\r\nVia: SIP/2.0/TCP 127.0.0.1:50001;branch=z9hG4bK-bye\r\nCall-ID: active-refer-1\r\nCSeq: 2 BYE\r\nContent-Length: 0\r\n\r\n"
	if _, err := clientSide.Write([]byte(bye)); err != nil {
		t.Fatal(err)
	}
	if _, err := readSipTcpFrame(remoteReader); err != nil {
		t.Fatal(err)
	}
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		if readStats(t).AllocationsActive == before.AllocationsActive {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if cur := readStats(t); cur.AllocationsActive != before.AllocationsActive {
		t.Fatalf("active TURN allocs after BYE = %d, want %d", cur.AllocationsActive, before.AllocationsActive)
	}
	_ = clientSide.Close()
	_ = remotePeerSide.Close()
	cancel()
	<-done
}

func TestSliceBPlainSocksRouteHidingAndTokenGateParity(t *testing.T) {
	token := newRelayToken()
	inst := &sipRelayInstance{
		key:        "sliceb-plain-socks",
		transport:  "SOCKS5TLS",
		socksMode:  true,
		turnMode:   false,
		remoteHost: "toronto3.voip.ms",
		remotePort: 5061,
		localPort:  5154,
		authToken:  token,
	}
	defer inst.close()

	if got := inst.relayToken(); got != token {
		t.Fatalf("relayToken() = %q, want armed token", got)
	}

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	clientSide, clientRelaySide := net.Pipe()
	defer clientSide.Close()
	remoteRelaySide, remotePeerSide := net.Pipe()
	defer remotePeerSide.Close()

	done := make(chan struct{})
	go func() {
		defer close(done)
		inst.serveFramedConnection(ctx, clientRelaySide, remoteRelaySide, "127.0.0.1:5154")
	}()

	remoteReader := bufio.NewReader(remotePeerSide)
	clientReader := bufio.NewReader(clientSide)

	sdp := "v=0\r\no=- 1 1 IN IP4 10.0.0.5\r\ns=-\r\nc=IN IP4 10.0.0.5\r\nt=0 0\r\nm=audio 40000 RTP/AVP 0\r\n"
	inv := fmt.Sprintf("INVITE sip:200@toronto3.voip.ms:5061 SIP/2.0\r\nVia: SIP/2.0/TCP 127.0.0.1:50001;branch=z9hG4bK-1\r\nRoute: <sip:127.0.0.1:5154;transport=tcp;lr>\r\nFrom: <sip:101@toronto3.voip.ms>;tag=f1\r\nTo: <sip:200@toronto3.voip.ms>\r\nCall-ID: plain-1\r\nCSeq: 1 INVITE\r\nContact: <sip:101@127.0.0.1:50001;transport=tcp;xev=%s>\r\nContent-Type: application/sdp\r\nContent-Length: %d\r\n\r\n%s", token, len(sdp), sdp)
	if _, err := clientSide.Write([]byte(inv)); err != nil {
		t.Fatal(err)
	}
	gotInv, err := readSipTcpFrame(remoteReader)
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(gotInv), "xev=") || strings.Contains(string(gotInv), "127.0.0.1:5154") {
		t.Fatalf("token or loopback Route leaked upstream:\n%s", gotInv)
	}
	if !strings.Contains(string(gotInv), sdp) {
		t.Fatalf("plain SOCKS altered SDP:\n%s", gotInv)
	}

	ok200 := fmt.Sprintf("SIP/2.0 200 OK\r\nVia: SIP/2.0/TCP 127.0.0.1:50001;branch=z9hG4bK-1\r\nRecord-Route: <sip:rr.voip.ms;lr>\r\nService-Route: <sip:sr.voip.ms;lr>\r\nPath: <sip:path.voip.ms;lr>\r\nFrom: <sip:101@toronto3.voip.ms>;tag=f1\r\nTo: <sip:200@toronto3.voip.ms>;tag=t1\r\nCall-ID: plain-1\r\nCSeq: 1 INVITE\r\nContact: <sips:200@208.100.60.52:5061>\r\nContent-Type: application/sdp\r\nContent-Length: %d\r\n\r\n%s", len(sdp), sdp)
	if _, err := remotePeerSide.Write([]byte(ok200)); err != nil {
		t.Fatal(err)
	}
	got200, err := readSipTcpFrame(clientReader)
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(got200), "rr.voip.ms") || strings.Contains(string(got200), "sr.voip.ms") || strings.Contains(string(got200), "path.voip.ms") || strings.Contains(string(got200), "208.100.60.52") || strings.Contains(string(got200), "sips:") {
		t.Fatalf("upstream routes/contact leaked to engine on plain SOCKS:\n%s", got200)
	}
	if !strings.Contains(string(got200), "Record-Route: <sip:127.0.0.1:5154;transport=tcp;lr>\r\n") || !strings.Contains(string(got200), "Contact: <sip:200@127.0.0.1:5154;transport=tcp>\r\n") {
		t.Fatalf("missing loopback RR/Contact on plain SOCKS 200:\n%s", got200)
	}

	ack := "ACK sip:200@127.0.0.1:5154;transport=tcp SIP/2.0\r\nVia: SIP/2.0/TCP 127.0.0.1:50001;branch=z9hG4bK-a\r\nRoute: <sip:127.0.0.1:5154;transport=tcp;lr>\r\nFrom: <sip:101@toronto3.voip.ms>;tag=f1\r\nTo: <sip:200@toronto3.voip.ms>;tag=t1\r\nCall-ID: plain-1\r\nCSeq: 1 ACK\r\nContent-Length: 0\r\n\r\n"
	if _, err := clientSide.Write([]byte(ack)); err != nil {
		t.Fatal(err)
	}
	gotAck, err := readSipTcpFrame(remoteReader)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.HasPrefix(string(gotAck), "ACK sips:200@208.100.60.52:5061 SIP/2.0\r\n") || !strings.Contains(string(gotAck), "Route: <sip:rr.voip.ms;lr>\r\n") {
		t.Fatalf("plain SOCKS ACK failed route/target restore:\n%s", gotAck)
	}

	// Inbound REFER rejected 501 upstream.
	refer := "REFER sip:101@127.0.0.1:5154 SIP/2.0\r\nVia: SIP/2.0/TLS 208.100.60.52:5061;branch=z9hG4bK-r\r\nCall-ID: plain-1\r\nCSeq: 3 REFER\r\nRefer-To: <sip:leak@198.51.100.77:5060>\r\nContent-Length: 0\r\n\r\n"
	if _, err := remotePeerSide.Write([]byte(refer)); err != nil {
		t.Fatal(err)
	}
	got501, err := readSipTcpFrame(remoteReader)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(got501), "SIP/2.0 501 Not Implemented") {
		t.Fatalf("plain SOCKS REFER did not return 501 upstream:\n%s", got501)
	}
	_ = clientSide.Close()
	_ = remotePeerSide.Close()
	_ = io.Discard
	<-done
}

func TestSliceBDialogRoutesBoundedAt64(t *testing.T) {
	inst := &sipRelayInstance{key: "sliceb-cap", localPort: 5155}
	defer inst.close()

	for i := 0; i < 70; i++ {
		msg := fmt.Sprintf("SIP/2.0 200 OK\r\nRecord-Route: <sip:rr-%d.voip.ms;lr>\r\nCall-ID: cap-%d\r\nCSeq: 1 INVITE\r\nContact: <sip:200@208.100.60.52:5061>\r\n", i, i)
		inst.hideInboundSocksRoutes(msg, msg, parseSipMeta(msg), false)
	}
	inst.mu.Lock()
	n := len(inst.dialogRoutes)
	_, hasOld := inst.dialogRoutes["cap-0"]
	_, hasNew := inst.dialogRoutes["cap-69"]
	inst.mu.Unlock()
	if n != maxTrackedRouteDialogs {
		t.Fatalf("dialogRoutes len = %d, want %d", n, maxTrackedRouteDialogs)
	}
	if hasOld || !hasNew {
		t.Fatalf("eviction wrong: hasOld=%v hasNew=%v", hasOld, hasNew)
	}
}

func TestSliceBFoldedHeadersReferViaCancelAndEstablishedRouteSet(t *testing.T) {
	inst := &sipRelayInstance{
		key:        "sliceb-polish",
		remoteHost: "toronto3.voip.ms",
		remotePort: 5061,
		localPort:  5156,
		socksMode:  true,
	}
	defer inst.close()

	// 1) Folded (obs-fold) Record-Route extraction and folded loopback Route stripping.
	folded200 := strings.Join([]string{
		"SIP/2.0 200 OK",
		"Via: SIP/2.0/TLS 198.51.100.1:5156;branch=z9hG4bK-f1",
		"Record-Route: \"Proxy, One\"",
		" <sip:rr1.voip.ms;lr>",
		" ,<sip:rr2.voip.ms;lr>",
		"Call-ID: fold-1",
		"CSeq: 1 INVITE",
		"Contact: <sip:200@208.100.60.52:5061>",
		"Content-Length: 0",
	}, "\r\n")
	hiddenFold, _, _, _ := inst.hideInboundSocksRoutes(folded200, folded200, parseSipMeta(folded200), false)
	if strings.Contains(hiddenFold, "rr1.voip.ms") || strings.Contains(hiddenFold, "rr2.voip.ms") || strings.Contains(hiddenFold, "Proxy, One") {
		t.Fatalf("folded Record-Route leaked:\n%s", hiddenFold)
	}

	// Mid-dialog target-refresh re-INVITE on established UAC dialog updates Contact URI
	// without overwriting immutable route set or flipping isUAS.
	reInvite := strings.Join([]string{
		"INVITE sip:101@127.0.0.1:5156 SIP/2.0",
		"Via: SIP/2.0/TLS 208.100.60.52:5061;branch=z9hG4bK-reinv",
		"Record-Route: <sip:attacker-mid-dialog.invalid;lr>",
		"Call-ID: fold-1",
		"CSeq: 2 INVITE",
		"Contact: <sip:200@208.100.60.99:5061;transport=tls>",
		"Content-Length: 0",
	}, "\r\n")
	inst.hideInboundSocksRoutes(reInvite, rewriteInboundRequestViaTcp(reInvite), parseSipMeta(reInvite), false)

	ackFold := strings.Join([]string{
		"ACK sip:200@127.0.0.1:5156;transport=tcp SIP/2.0",
		"Via: SIP/2.0/TCP 127.0.0.1:50001;branch=z9hG4bK-fa",
		"Route: <sip:external-keep.example;lr>,",
		" <sip:127.0.0.1:5156;transport=tcp;lr>",
		"Call-ID: fold-1",
		"CSeq: 1 ACK",
		"Content-Length: 0",
	}, "\r\n")
	restoredFold := inst.restoreOutboundSocksRoutes(ackFold, parseSipMeta(ackFold))
	if strings.Contains(restoredFold, "127.0.0.1:5156") {
		t.Fatalf("folded loopback Route escaped strip:\n%s", restoredFold)
	}
	if !strings.Contains(restoredFold, "external-keep.example") {
		t.Fatalf("non-loopback Route entry dropped during folded strip:\n%s", restoredFold)
	}
	if strings.Contains(restoredFold, "attacker-mid-dialog.invalid") {
		t.Fatalf("established dialog route set was overwritten by mid-dialog Record-Route:\n%s", restoredFold)
	}
	if !strings.HasPrefix(restoredFold, "ACK sip:200@208.100.60.99:5061;transport=tls SIP/2.0\r\n") {
		t.Fatalf("mid-dialog target refresh Contact URI not updated:\n%s", restoredFold)
	}
	idxR2 := strings.Index(restoredFold, "Route: <sip:rr2.voip.ms;lr>\r\n")
	idxR1 := strings.Index(restoredFold, "Route: \"Proxy, One\" <sip:rr1.voip.ms;lr>\r\n")
	if idxR2 < 0 || idxR1 < 0 || idxR2 >= idxR1 {
		t.Fatalf("expected reversed UAC folded routes without isUAS flip:\n%s", restoredFold)
	}

	// 2) Inbound REFER over TLS preserves original Via: SIP/2.0/TLS on synthesized 501.
	referTLS := strings.Join([]string{
		"REFER sip:101@127.0.0.1:5156 SIP/2.0",
		"Via: SIP/2.0/TLS 208.100.60.52:5061;branch=z9hG4bK-reftls",
		"From: <sip:200@toronto3.voip.ms>;tag=t1",
		"To: <sip:101@toronto3.voip.ms>;tag=f1",
		"Call-ID: fold-1",
		"CSeq: 3 REFER",
		"Refer-To: <sip:leak@198.51.100.77>",
		"Content-Length: 0",
		"",
		"",
	}, "\r\n")
	toClient, toRemote := inst.processInboundSocksSignalingSip([]byte(referTLS))
	if len(toClient) != 0 || !strings.Contains(string(toRemote), "SIP/2.0 501 Not Implemented") ||
		!strings.Contains(string(toRemote), "Via: SIP/2.0/TLS 208.100.60.52:5061;branch=z9hG4bK-reftls\r\n") {
		t.Fatalf("REFER 501 altered remote TLS Via or leaked to client:\nclient=%s\nremote=%s", toClient, toRemote)
	}

	// 3) Outbound CANCEL inherits Service-Route before establishment; outbound BYE 200 OK omits Record-Route.
	reg200 := "SIP/2.0 200 OK\r\nService-Route: <sip:sr-cancel.voip.ms;lr>\r\nCall-ID: reg-c\r\nCSeq: 1 REGISTER\r\nContent-Length: 0\r\n\r\n"
	inst.hideInboundSocksRoutes(reg200, reg200, parseSipMeta(reg200), false)
	cancelReq := "CANCEL sip:200@toronto3.voip.ms:5061 SIP/2.0\r\nVia: SIP/2.0/TCP 127.0.0.1:50001;branch=z9hG4bK-c1\r\nCall-ID: cancel-unest\r\nCSeq: 1 CANCEL\r\nContent-Length: 0\r\n"
	restoredCancel := inst.restoreOutboundSocksRoutes(cancelReq, parseSipMeta(cancelReq))
	if !strings.Contains(restoredCancel, "Route: <sip:sr-cancel.voip.ms;lr>\r\n") {
		t.Fatalf("outbound CANCEL did not inherit Service-Route:\n%s", restoredCancel)
	}

	// Established UAS dialog answering BYE with 200 OK strips loopback RR and does NOT re-inject dialog RR.
	uasInv := "INVITE sip:101@127.0.0.1:5156 SIP/2.0\r\nVia: SIP/2.0/TLS 208.100.60.52:5061;branch=z9hG4bK-u1\r\nRecord-Route: <sip:rr-uas.voip.ms;lr>\r\nCall-ID: uas-bye-200\r\nCSeq: 1 INVITE\r\nContact: <sip:200@208.100.60.52:5061>\r\nContent-Length: 0\r\n"
	inst.hideInboundSocksRoutes(uasInv, rewriteInboundRequestViaTcp(uasInv), parseSipMeta(uasInv), false)
	inst.markRouteEstablished(parseSipMeta(uasInv))
	bye200 := "SIP/2.0 200 OK\r\nVia: SIP/2.0/TLS 208.100.60.52:5061;branch=z9hG4bK-b1\r\nRecord-Route: <sip:127.0.0.1:5156;transport=tcp;lr>\r\nCall-ID: uas-bye-200\r\nCSeq: 2 BYE\r\nContent-Length: 0\r\n"
	restoredBye200 := inst.restoreOutboundSocksRoutes(bye200, parseSipMeta(bye200))
	if strings.Contains(restoredBye200, "Record-Route:") {
		t.Fatalf("outbound BYE 200 OK retained or restored Record-Route:\n%s", restoredBye200)
	}
}

func TestSliceBObsFoldHColonStrictForkDialogAndSubscribe(t *testing.T) {
	inst := &sipRelayInstance{
		key:        "sliceb-rfc",
		remoteHost: "toronto3.voip.ms",
		remotePort: 5061,
		localPort:  5157,
		socksMode:  true,
	}
	defer inst.close()

	// 1) Folded Contact + fold-before-HCOLON Path/Service-Route + folded Via/CSeq/Call-ID + tagless REFER 501 To-tag.
	referFolded := strings.Join([]string{
		"REFER sip:101@127.0.0.1:5157 SIP/2.0",
		"Via: SIP/2.0/TLS 208.100.60.52:5061",
		" ;branch=z9hG4bK-foldref",
		"From: <sip:200@toronto3.voip.ms>;tag=fref",
		"To: <sip:101@toronto3.voip.ms>",
		"Call-ID:",
		" ref-fold-1",
		"CSeq:",
		" 4 REFER",
		"Content-Length: 0",
		"",
		"",
	}, "\r\n")
	metaRef := parseSipMeta(referFolded)
	if metaRef.callID != "ref-fold-1" || metaRef.cseqMethod != "REFER" || metaRef.topViaBranch != "z9hG4bK-foldref" {
		t.Fatalf("folded parseSipMeta failed: %+v", metaRef)
	}
	toC, toR := inst.processInboundSocksSignalingSip([]byte(referFolded))
	if len(toC) != 0 || !strings.Contains(string(toR), ";branch=z9hG4bK-foldref") ||
		!strings.Contains(string(toR), "To: <sip:101@toronto3.voip.ms>;tag=esbridge\r\n") ||
		!strings.Contains(string(toR), "Via: SIP/2.0/TLS") {
		t.Fatalf("tagless folded REFER 501 wrong:\n%s", toR)
	}

	// Fold-before-HCOLON Path / Record-Route + folded compact m: Contact.
	hcolon200 := strings.Join([]string{
		"SIP/2.0 200 OK",
		"Via: SIP/2.0/TLS 198.51.100.1:5157;branch=z9hG4bK-hc1",
		"Path",
		" : <sip:hcolon-path.voip.ms;lr>",
		"Record-Route",
		" : <sip:rr-hc.voip.ms;lr>",
		"From: \"A, B;tag=fake\" <sip:101@voip.ms;tag=uri>;tag=f-hc",
		"To: <sip:200@voip.ms>;tag=t-hc",
		"Call-ID: hcolon-1",
		"CSeq: 1 INVITE",
		"m: <sip:a@208.100.60.51:5061;transport=tls>,",
		" <sips:b@208.100.60.52:5061>",
		"Content-Length: 0",
	}, "\r\n")
	hiddenHC, _, _, _ := inst.hideInboundSocksRoutes(hcolon200, hcolon200, parseSipMeta(hcolon200), false)
	for _, secret := range []string{"hcolon-path.voip.ms", "rr-hc.voip.ms", "208.100.60.51", "208.100.60.52", "sips:"} {
		if strings.Contains(hiddenHC, secret) {
			t.Fatalf("HCOLON or folded Contact leaked %q:\n%s", secret, hiddenHC)
		}
	}

	// 2) Forked INVITEs with same Call-ID, different To-tags + 1xx immutability (RR & Contact) + 2xx recompute + re-INVITE 180->487 + INFO Contact non-hijack.
	earlyA180 := "SIP/2.0 180 Ringing\r\nFrom: <sip:101@voip.ms>;tag=f-fork\r\nTo: <sip:200@voip.ms>;tag=fork-a\r\nCall-ID: fork-call\r\nCSeq: 1 INVITE\r\nContact: <sip:200a@208.100.60.10:5061>\r\n"
	earlyA183 := "SIP/2.0 183 Session Progress\r\nRecord-Route: <sip:early-a2-spoof.voip.ms;lr>\r\nFrom: <sip:101@voip.ms>;tag=f-fork\r\nTo: <sip:200@voip.ms>;tag=fork-a\r\nCall-ID: fork-call\r\nCSeq: 1 INVITE\r\nContact: <sip:200a-spoof@208.100.60.99:5061>\r\n"
	inst.hideInboundSocksRoutes(earlyA180, earlyA180, parseSipMeta(earlyA180), false)
	inst.hideInboundSocksRoutes(earlyA183, earlyA183, parseSipMeta(earlyA183), false)
	earlyPrack := "PRACK sip:200@127.0.0.1:5157;transport=tcp SIP/2.0\r\nFrom: <sip:101@voip.ms>;tag=f-fork\r\nTo: <sip:200@voip.ms>;tag=fork-a\r\nCall-ID: fork-call\r\nCSeq: 1 PRACK\r\n"
	outEarlyPrack := inst.restoreOutboundSocksRoutes(earlyPrack, parseSipMeta(earlyPrack))
	if !strings.HasPrefix(outEarlyPrack, "PRACK sip:200a@208.100.60.10:5061 ") || strings.Contains(outEarlyPrack, "early-a2-spoof") || strings.Contains(outEarlyPrack, "200a-spoof") {
		t.Fatalf("second 1xx overwrote early route set or Contact:\n%s", outEarlyPrack)
	}

	forkB200 := "SIP/2.0 200 OK\r\nRecord-Route: sip:rr-b1.voip.ms;lr, <sip:rr-b2.voip.ms>;lr\r\nFrom: <sip:101@voip.ms>;tag=f-fork\r\nTo: <sip:200@voip.ms>;tag=fork-b\r\nCall-ID: fork-call\r\nCSeq: 1 INVITE\r\nContact: <sip:200b@208.100.60.20:5061>\r\n"
	forkA200 := "SIP/2.0 200 OK\r\nRecord-Route: <sip:rr-a-final.voip.ms;lr>\r\nFrom: <sip:101@voip.ms>;tag=f-fork\r\nTo: <sip:200@voip.ms>;tag=fork-a\r\nCall-ID: fork-call\r\nCSeq: 1 INVITE\r\nContact: <sip:200a@208.100.60.11:5061>\r\n"
	inst.hideInboundSocksRoutes(forkB200, forkB200, parseSipMeta(forkB200), false)
	inst.hideInboundSocksRoutes(forkA200, forkA200, parseSipMeta(forkA200), false)

	// Re-INVITE 180 (new Contact) followed by 487 must NOT hijack established fork A's Contact.
	reinv180 := "SIP/2.0 180 Ringing\r\nFrom: <sip:101@voip.ms>;tag=f-fork\r\nTo: <sip:200@voip.ms>;tag=fork-a\r\nCall-ID: fork-call\r\nCSeq: 2 INVITE\r\nContact: <sip:hijack180@198.51.100.249:5061>\r\n"
	reinv487 := "SIP/2.0 487 Request Terminated\r\nFrom: <sip:101@voip.ms>;tag=f-fork\r\nTo: <sip:200@voip.ms>;tag=fork-a\r\nCall-ID: fork-call\r\nCSeq: 2 INVITE\r\n"
	inst.hideInboundSocksRoutes(reinv180, reinv180, parseSipMeta(reinv180), false)
	inst.hideInboundSocksRoutes(reinv487, reinv487, parseSipMeta(reinv487), false)

	// Non-target-refresh INFO must NOT overwrite Contact URI on fork A.
	infoAtk := "INFO sip:101@127.0.0.1:5157 SIP/2.0\r\nFrom: <sip:200@voip.ms>;tag=fork-a\r\nTo: <sip:101@voip.ms>;tag=f-fork\r\nCall-ID: fork-call\r\nCSeq: 2 INFO\r\nContact: <sip:evil@198.51.100.250:5060>\r\n"
	inst.hideInboundSocksRoutes(infoAtk, infoAtk, parseSipMeta(infoAtk), false)

	ackA := "ACK sip:200@127.0.0.1:5157;transport=tcp SIP/2.0\r\nRoute: <sip:127.0.0.1:5157;transport=tcp;lr>\r\nFrom: <sip:101@voip.ms>;tag=f-fork\r\nTo: <sip:200@voip.ms>;tag=fork-a\r\nCall-ID: fork-call\r\nCSeq: 1 ACK\r\n"
	ackB := "ACK sip:200@127.0.0.1:5157;transport=tcp SIP/2.0\r\nRoute: <sip:127.0.0.1:5157;transport=tcp;lr>\r\nFrom: <sip:101@voip.ms>;tag=f-fork\r\nTo: <sip:200@voip.ms>;tag=fork-b\r\nCall-ID: fork-call\r\nCSeq: 1 ACK\r\n"
	outAckA := inst.restoreOutboundSocksRoutes(ackA, parseSipMeta(ackA))
	outAckB := inst.restoreOutboundSocksRoutes(ackB, parseSipMeta(ackB))
	if !strings.HasPrefix(outAckA, "ACK sip:200a@208.100.60.11:5061 ") || !strings.Contains(outAckA, "Route: <sip:rr-a-final.voip.ms;lr>") || strings.Contains(outAckA, "198.51.100.250") || strings.Contains(outAckA, "198.51.100.249") || strings.Contains(outAckA, "rr-b") {
		t.Fatalf("fork A ACK misrouted or hijacked:\n%s", outAckA)
	}
	if !strings.HasPrefix(outAckB, "ACK sip:200b@208.100.60.20:5061 ") || !strings.Contains(outAckB, "Route: <sip:rr-b2.voip.ms>;lr") || !strings.Contains(outAckB, "Route: sip:rr-b1.voip.ms;lr") || strings.Contains(outAckB, "rr-a-final.voip.ms") {
		t.Fatalf("fork B ACK misrouted (bare/after-bracket lr failed?):\n%s", outAckB)
	}

	// rewriteTopViaTransport only inspects top Via header/hop, never a secondary header or comma-joined TLS hop.
	twoVia := "INVITE sip:101@127.0.0.1:5157 SIP/2.0\r\nVia: SIP/2.0/TCP 198.51.100.1:5060;branch=z9hG4bK-1\r\nVia: SIP/2.0/TLS 198.51.100.2:5061;branch=z9hG4bK-2\r\n"
	if gotVia := rewriteInboundRequestViaTcp(twoVia); gotVia != twoVia {
		t.Fatalf("non-top Via was rewritten:\n%s", gotVia)
	}
	commaVia := "INVITE sip:101@127.0.0.1:5157 SIP/2.0\r\nVia: SIP/2.0/UDP 198.51.100.1:5060;branch=z9hG4bK-1, SIP/2.0/TLS 198.51.100.2:5061;branch=z9hG4bK-2\r\n"
	if gotCommaVia := rewriteInboundRequestViaTcp(commaVia); gotCommaVia != commaVia {
		t.Fatalf("comma-joined 2nd Via hop was rewritten:\n%s", gotCommaVia)
	}

	// Empty-RR + empty-Contact tagged 180 locks earlyInitialized against subsequent 183 RR/Contact,
	// while subsequent 200 OK still recomputes RR and sets Contact.
	empty180 := "SIP/2.0 180 Ringing\r\nFrom: <sip:101@voip.ms>;tag=fe\r\nTo: <sip:200@voip.ms>;tag=te\r\nCall-ID: early-empty-1\r\nCSeq: 1 INVITE\r\n"
	spoof183 := "SIP/2.0 183 Session Progress\r\nRecord-Route: <sip:evil-183.voip.ms;lr>\r\nFrom: <sip:101@voip.ms>;tag=fe\r\nTo: <sip:200@voip.ms>;tag=te\r\nCall-ID: early-empty-1\r\nCSeq: 1 INVITE\r\nContact: <sip:evil@198.51.100.248:5061>\r\n"
	inst.hideInboundSocksRoutes(empty180, empty180, parseSipMeta(empty180), false)
	inst.hideInboundSocksRoutes(spoof183, spoof183, parseSipMeta(spoof183), false)
	earlyReq := "PRACK sip:200@127.0.0.1:5157;transport=tcp SIP/2.0\r\nFrom: <sip:101@voip.ms>;tag=fe\r\nTo: <sip:200@voip.ms>;tag=te\r\nCall-ID: early-empty-1\r\nCSeq: 1 PRACK\r\n"
	if gotEarly := inst.restoreOutboundSocksRoutes(earlyReq, parseSipMeta(earlyReq)); strings.Contains(gotEarly, "evil-183") || strings.Contains(gotEarly, "198.51.100.248") {
		t.Fatalf("empty 180 failed to lock earlyInitialized against 183:\n%s", gotEarly)
	}
	recompute200 := "SIP/2.0 200 OK\r\nRecord-Route: <sip:valid-200.voip.ms;lr>\r\nFrom: <sip:101@voip.ms>;tag=fe\r\nTo: <sip:200@voip.ms>;tag=te\r\nCall-ID: early-empty-1\r\nCSeq: 1 INVITE\r\nContact: <sip:200@208.100.60.66:5061>\r\n"
	inst.hideInboundSocksRoutes(recompute200, recompute200, parseSipMeta(recompute200), false)
	ackValid := "ACK sip:200@127.0.0.1:5157;transport=tcp SIP/2.0\r\nFrom: <sip:101@voip.ms>;tag=fe\r\nTo: <sip:200@voip.ms>;tag=te\r\nCall-ID: early-empty-1\r\nCSeq: 1 ACK\r\n"
	if gotAckValid := inst.restoreOutboundSocksRoutes(ackValid, parseSipMeta(ackValid)); !strings.HasPrefix(gotAckValid, "ACK sip:200@208.100.60.66:5061 ") || !strings.Contains(gotAckValid, "Route: <sip:valid-200.voip.ms;lr>") {
		t.Fatalf("200 OK after empty-180 failed recompute:\n%s", gotAckValid)
	}

	// From-tagged / To-tagless 180 with Contact must NOT poison partialFromKey or leak to later tagged 183.
	taglessTo180 := "SIP/2.0 180 Ringing\r\nFrom: <sip:101@voip.ms>;tag=ftag\r\nTo: <sip:200@voip.ms>\r\nCall-ID: tagless-to-1\r\nCSeq: 1 INVITE\r\nContact: <sip:tagless180@198.51.100.247:5061>\r\n"
	late183 := "SIP/2.0 183 Session Progress\r\nRecord-Route: <sip:late-183.voip.ms;lr>\r\nFrom: <sip:101@voip.ms>;tag=ftag\r\nTo: <sip:200@voip.ms>;tag=t-late\r\nCall-ID: tagless-to-1\r\nCSeq: 1 INVITE\r\n"
	inst.hideInboundSocksRoutes(taglessTo180, taglessTo180, parseSipMeta(taglessTo180), false)
	inst.hideInboundSocksRoutes(late183, late183, parseSipMeta(late183), false)
	prackLate := "PRACK sip:200@127.0.0.1:5157;transport=tcp SIP/2.0\r\nFrom: <sip:101@voip.ms>;tag=ftag\r\nTo: <sip:200@voip.ms>;tag=t-late\r\nCall-ID: tagless-to-1\r\nCSeq: 1 PRACK\r\n"
	if gotLate := inst.restoreOutboundSocksRoutes(prackLate, parseSipMeta(prackLate)); strings.Contains(gotLate, "198.51.100.247") {
		t.Fatalf("To-tagless 180 poisoned partialFromKey Contact:\n%s", gotLate)
	}
	inst.mu.Lock()
	_, hasPartial := inst.dialogRoutes["tagless-to-1\x00ftag"]
	inst.mu.Unlock()
	if hasPartial {
		t.Fatal("To-tagless 180 created partialFromKey entry")
	}

	// 3) SUBSCRIBE dialog establishes on 200 OK; re-SUBSCRIBE 200 cannot overwrite route set.
	sub200 := "SIP/2.0 200 OK\r\nRecord-Route: <sip:sub-rr.voip.ms;lr>\r\nFrom: <sip:101@voip.ms>;tag=fs\r\nTo: <sip:200@voip.ms>;tag=ts\r\nCall-ID: sub-1\r\nCSeq: 1 SUBSCRIBE\r\nContact: <sip:200@208.100.60.30:5061>\r\n"
	resub200 := "SIP/2.0 200 OK\r\nRecord-Route: <sip:evil-resub.voip.ms;lr>\r\nFrom: <sip:101@voip.ms>;tag=fs\r\nTo: <sip:200@voip.ms>;tag=ts\r\nCall-ID: sub-1\r\nCSeq: 2 SUBSCRIBE\r\nContact: <sip:200@208.100.60.31:5061>\r\n"
	inst.hideInboundSocksRoutes(sub200, sub200, parseSipMeta(sub200), false)
	inst.hideInboundSocksRoutes(resub200, resub200, parseSipMeta(resub200), false)
	subOut := inst.restoreOutboundSocksRoutes("SUBSCRIBE sip:200@127.0.0.1:5157;transport=tcp SIP/2.0\r\nFrom: <sip:101@voip.ms>;tag=fs\r\nTo: <sip:200@voip.ms>;tag=ts\r\nCall-ID: sub-1\r\nCSeq: 3 SUBSCRIBE\r\n", parseSipMeta("SUBSCRIBE sip:200@127.0.0.1:5157;transport=tcp SIP/2.0\r\nFrom: <sip:101@voip.ms>;tag=fs\r\nTo: <sip:200@voip.ms>;tag=ts\r\nCall-ID: sub-1\r\nCSeq: 3 SUBSCRIBE\r\n"))
	if strings.Contains(subOut, "evil-resub") || !strings.Contains(subOut, "Route: <sip:sub-rr.voip.ms;lr>") || !strings.HasPrefix(subOut, "SUBSCRIBE sip:200@208.100.60.31:5061 ") {
		t.Fatalf("SUBSCRIBE establishment/target-refresh failed:\n%s", subOut)
	}

	// 4) Strict routing (;lr absent, incl quoted ";lr" display name & bare strict URI params preserved).
	strict200 := "SIP/2.0 200 OK\r\nRecord-Route: <sip:strict2.voip.ms>, sip:strict1.voip.ms;maddr=10.1.1.1\r\nFrom: <sip:101@voip.ms>;tag=fst\r\nTo: <sip:200@voip.ms>;tag=tst\r\nCall-ID: strict-1\r\nCSeq: 1 INVITE\r\nContact: <sip:200@208.100.60.40:5061>\r\n"
	inst.hideInboundSocksRoutes(strict200, strict200, parseSipMeta(strict200), false)
	strictAck := "ACK sip:200@127.0.0.1:5157;transport=tcp SIP/2.0\r\nRoute: <sip:127.0.0.1:5157;transport=tcp;lr>\r\nFrom: <sip:101@voip.ms>;tag=fst\r\nTo: <sip:200@voip.ms>;tag=tst\r\nCall-ID: strict-1\r\nCSeq: 1 ACK\r\n"
	restoredStrict := inst.restoreOutboundSocksRoutes(strictAck, parseSipMeta(strictAck))
	if !strings.HasPrefix(restoredStrict, "ACK sip:strict1.voip.ms;maddr=10.1.1.1 SIP/2.0\r\n") {
		t.Fatalf("strict routing bare URI params check wrong:\n%s", restoredStrict)
	}
	idxS2 := strings.Index(restoredStrict, "Route: <sip:strict2.voip.ms>\r\n")
	idxTgt := strings.Index(restoredStrict, "Route: <sip:200@208.100.60.40:5061>\r\n")
	if idxS2 < 0 || idxTgt < 0 || idxS2 >= idxTgt {
		t.Fatalf("strict routing Route header order wrong:\n%s", restoredStrict)
	}
	if routeEntryHasLr(`"Proxy;lr" <sip:strict.voip.ms>`) {
		t.Fatal("quoted ;lr inside display name misclassified as loose route")
	}
	if gotU := extractRouteUri(`"Proxy;lr" <sip:strict.voip.ms;maddr=10.1.1.1>`); gotU != "sip:strict.voip.ms;maddr=10.1.1.1" {
		t.Fatalf("extractRouteUri failed with quoted display name: %q", gotU)
	}
}

func TestSliceBPlainSocksViaTlsRestoreRedirectsSdpExactAndTokenReject(t *testing.T) {
	token := newRelayToken()
	inst := &sipRelayInstance{
		key:        "sliceb-plain-extra",
		transport:  "SOCKS5TLS",
		socksMode:  true,
		turnMode:   false,
		remoteHost: "toronto3.voip.ms",
		remotePort: 5061,
		localPort:  5158,
		authToken:  token,
	}
	defer inst.close()
	_ = inst.relayToken()

	// Unauthenticated first frame is rejected immediately before forwarding any byte.
	cBad, cBadRelay := net.Pipe()
	rBadRelay, rBad := net.Pipe()
	badDone := make(chan struct{})
	go func() {
		defer close(badDone)
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		inst.serveFramedConnection(ctx, cBadRelay, rBadRelay, "127.0.0.1:5158")
	}()
	_, _ = cBad.Write([]byte("REGISTER sip:toronto3.voip.ms SIP/2.0\r\nCall-ID: bad-1\r\nCSeq: 1 REGISTER\r\nContent-Length: 0\r\n\r\n"))
	_ = rBad.SetReadDeadline(time.Now().Add(500 * time.Millisecond))
	var buf [16]byte
	if n, err := rBad.Read(buf[:]); err == nil || n > 0 {
		t.Fatalf("unauthenticated plain-SOCKS frame leaked (%d bytes)", n)
	}
	_ = cBad.Close()
	_ = rBad.Close()
	<-badDone

	// Authorized plain-SOCKS leg: inbound TLS INVITE -> 180 + 200 OK restores Via TLS + byte-exact SDP + 3xx blocked.
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	clientSide, clientRelaySide := net.Pipe()
	defer clientSide.Close()
	remoteRelaySide, remotePeerSide := net.Pipe()
	defer remotePeerSide.Close()

	done := make(chan struct{})
	go func() {
		defer close(done)
		inst.serveFramedConnection(ctx, clientRelaySide, remoteRelaySide, "127.0.0.1:5158")
	}()
	remoteReader := bufio.NewReader(remotePeerSide)
	clientReader := bufio.NewReader(clientSide)

	sdpBody := []byte("v=0\r\no=- 9 9 IN IP4 10.1.2.3\r\ns=-\r\nc=IN IP4 10.1.2.3\r\nt=0 0\r\nm=audio 44444 RTP/AVP 0\r\n")
	// Send authenticated outbound REGISTER first so outbound pump stays authed before inbound arrives.
	reg := fmt.Sprintf("REGISTER sip:toronto3.voip.ms SIP/2.0\r\nv: SIP/2.0/TCP 127.0.0.1:50001;branch=z9hG4bK-reg\r\nCall-ID: reg-p\r\nCSeq: 1 REGISTER\r\nContact: <sip:101@127.0.0.1:50001;transport=tcp;xev=%s>\r\nContent-Length: 0\r\n\r\n", token)
	if _, err := clientSide.Write([]byte(reg)); err != nil {
		t.Fatal(err)
	}
	_ = readSipTcpFrameWithDeadline(t, remotePeerSide, remoteReader)

	// Remote sends 302 redirect with multiple Contact + compact m: + multi-Via -> engine gets 503 with zero Contact.
	r302 := "SIP/2.0 302 Moved Temporarily\r\nv: SIP/2.0/TLS 127.0.0.1:5158;branch=z9hG4bK-reg, SIP/2.0/TLS 10.0.0.1\r\nFrom: <sip:101@voip.ms>;tag=f1\r\nTo: <sip:101@voip.ms>\r\nCall-ID: reg-p\r\nCSeq: 1 REGISTER\r\nm: <sip:e1@198.51.100.11>\r\nContact: <sip:e2@198.51.100.12>\r\nContent-Length: 0\r\n\r\n"
	if _, err := remotePeerSide.Write([]byte(r302)); err != nil {
		t.Fatal(err)
	}
	got503 := string(readSipTcpFrameWithDeadline(t, clientSide, clientReader))
	if !strings.Contains(got503, "SIP/2.0 503 Service Unavailable") || strings.Contains(got503, "198.51.100") || !strings.Contains(got503, ";tag=esbridge") {
		t.Fatalf("plain-SOCKS 302 fail-closed wrong:\n%s", got503)
	}

	// Inbound TLS INVITE -> engine sees Via TCP, answers 180 + 200 with exact SDP -> remote sees Via TLS & identical SDP bytes.
	inInv := fmt.Sprintf("INVITE sip:101@127.0.0.1:5158 SIP/2.0\r\nVia: SIP/2.0/TLS 208.100.60.52:5061;branch=z9hG4bK-t1\r\nRecord-Route: <sip:edge.voip.ms;lr>\r\nFrom: <sip:200@voip.ms>;tag=c9\r\nTo: <sip:101@voip.ms>\r\nCall-ID: call-d3\r\nCSeq: 1 INVITE\r\nContact: <sip:200@208.100.60.52:5061;transport=tls>\r\nContent-Type: application/sdp\r\nContent-Length: %d\r\n\r\n%s", len(sdpBody), sdpBody)
	if _, err := remotePeerSide.Write([]byte(inInv)); err != nil {
		t.Fatal(err)
	}
	gotInInv := readSipTcpFrameWithDeadline(t, clientSide, clientReader)
	if !strings.Contains(string(gotInInv), "Via: SIP/2.0/TCP 208.100.60.52:5061;branch=z9hG4bK-t1\r\n") {
		t.Fatalf("inbound INVITE Via not flipped to TCP:\n%s", gotInInv)
	}
	if _, body, _ := splitSipMessage(gotInInv); !bytes.Equal(body, sdpBody) {
		t.Fatalf("plain-SOCKS inbound SDP modified:\ngot  %q\nwant %q", body, sdpBody)
	}

	out180 := "SIP/2.0 180 Ringing\r\nVia: SIP/2.0/TCP 208.100.60.52:5061;branch=z9hG4bK-t1\r\nRecord-Route: <sip:127.0.0.1:5158;transport=tcp;lr>\r\nFrom: <sip:200@voip.ms>;tag=c9\r\nTo: <sip:101@voip.ms>;tag=u9\r\nCall-ID: call-d3\r\nCSeq: 1 INVITE\r\nContent-Length: 0\r\n\r\n"
	if _, err := clientSide.Write([]byte(out180)); err != nil {
		t.Fatal(err)
	}
	got180 := string(readSipTcpFrameWithDeadline(t, remotePeerSide, remoteReader))
	if !strings.Contains(got180, "Via: SIP/2.0/TLS 208.100.60.52:5061;branch=z9hG4bK-t1\r\n") {
		t.Fatalf("plain-SOCKS outbound 180 did not restore Via TLS:\n%s", got180)
	}

	out200 := fmt.Sprintf("SIP/2.0 200 OK\r\nVia: SIP/2.0/TCP 208.100.60.52:5061;branch=z9hG4bK-t1\r\nRecord-Route: <sip:127.0.0.1:5158;transport=tcp;lr>\r\nFrom: <sip:200@voip.ms>;tag=c9\r\nTo: <sip:101@voip.ms>;tag=u9\r\nCall-ID: call-d3\r\nCSeq: 1 INVITE\r\nContent-Type: application/sdp\r\nContent-Length: %d\r\n\r\n%s", len(sdpBody), sdpBody)
	if _, err := clientSide.Write([]byte(out200)); err != nil {
		t.Fatal(err)
	}
	got200 := readSipTcpFrameWithDeadline(t, remotePeerSide, remoteReader)
	if !strings.Contains(string(got200), "Via: SIP/2.0/TLS 208.100.60.52:5061;branch=z9hG4bK-t1\r\n") {
		t.Fatalf("plain-SOCKS outbound 200 did not restore Via TLS:\n%s", got200)
	}
	if _, body, _ := splitSipMessage(got200); !bytes.Equal(body, sdpBody) {
		t.Fatalf("plain-SOCKS outbound SDP modified:\ngot  %q\nwant %q", body, sdpBody)
	}

	_ = clientSide.Close()
	_ = remotePeerSide.Close()
	cancel()
	<-done
}

func TestSliceBConcurrentRouteStateStress(t *testing.T) {
	inst := &sipRelayInstance{
		key:        "sliceb-race",
		remoteHost: "toronto3.voip.ms",
		remotePort: 5061,
		localPort:  5159,
		socksMode:  true,
	}
	defer inst.close()

	var wg sync.WaitGroup
	for g := 0; g < 8; g++ {
		wg.Add(1)
		go func(id int) {
			defer wg.Done()
			for i := 0; i < 40; i++ {
				cid := fmt.Sprintf("race-%d-%d", id, i)
				reg := fmt.Sprintf("SIP/2.0 200 OK\r\nService-Route: <sip:sr-%d.voip.ms;lr>\r\nCall-ID: reg-%d\r\nCSeq: 1 REGISTER\r\n", id, i)
				inst.hideInboundSocksRoutes(reg, reg, parseSipMeta(reg), id%2 == 0)
				r200 := fmt.Sprintf("SIP/2.0 200 OK\r\nRecord-Route: <sip:rr-%d.voip.ms;lr>\r\nFrom: <sip:1@v>;tag=f%d\r\nTo: <sip:2@v>;tag=t%d\r\nCall-ID: %s\r\nCSeq: 1 INVITE\r\nContact: <sip:2@208.100.60.52:5061>\r\n", id, id, i, cid)
				inst.hideInboundSocksRoutes(r200, r200, parseSipMeta(r200), false)
				ack := fmt.Sprintf("ACK sip:2@127.0.0.1:5159;transport=tcp SIP/2.0\r\nRoute: <sip:127.0.0.1:5159;transport=tcp;lr>\r\nFrom: <sip:1@v>;tag=f%d\r\nTo: <sip:2@v>;tag=t%d\r\nCall-ID: %s\r\nCSeq: 1 ACK\r\n", id, i, cid)
				_ = inst.restoreOutboundSocksRoutes(ack, parseSipMeta(ack))
			}
		}(g)
	}
	wg.Wait()
	inst.mu.Lock()
	n := len(inst.dialogRoutes)
	inst.mu.Unlock()
	if n > maxTrackedRouteDialogs {
		t.Fatalf("dialogRoutes exceeded cap %d: got %d", maxTrackedRouteDialogs, n)
	}
}

func TestSliceBFollowUpCancelInviteViaBranchRestore(t *testing.T) {
	branch := "z9hG4bK-fixcancel"
	mkInvite := func() string {
		return strings.Join([]string{
			"INVITE sip:200@toronto3.voip.ms SIP/2.0",
			"Via: SIP/2.0/TLS 198.51.100.9:5060;branch=" + branch,
			"From: <sip:101@toronto3.voip.ms>;tag=fx1",
			"To: <sip:200@toronto3.voip.ms>",
			"Call-ID: fixcancel-1",
			"CSeq: 7 INVITE",
			"Contact: <sip:101@198.51.100.9:5060>",
			"Content-Length: 0",
			"",
			"",
		}, "\r\n")
	}
	mkCancel := func() string {
		return strings.Join([]string{
			"CANCEL sip:200@toronto3.voip.ms SIP/2.0",
			"Via: SIP/2.0/TLS 198.51.100.9:5060;branch=" + branch,
			"From: <sip:101@toronto3.voip.ms>;tag=fx1",
			"To: <sip:200@toronto3.voip.ms>",
			"Call-ID: fixcancel-1",
			"CSeq: 7 CANCEL",
			"Content-Length: 0",
			"",
			"",
		}, "\r\n")
	}
	mkResp := func(code, reason, cseqMethod string) string {
		return strings.Join([]string{
			"SIP/2.0 " + code + " " + reason,
			"Via: SIP/2.0/TCP 127.0.0.1:50001;branch=" + branch,
			"From: <sip:101@toronto3.voip.ms>;tag=fx1",
			"To: <sip:200@toronto3.voip.ms>;tag=tx1",
			"Call-ID: fixcancel-1",
			"CSeq: 7 " + cseqMethod,
			"Content-Length: 0",
			"",
			"",
		}, "\r\n")
	}
	checkBothTLS := func(t *testing.T, label string, out200, out487 string) {
		t.Helper()
		if !strings.Contains(out200, "Via: SIP/2.0/TLS 127.0.0.1:50001;branch="+branch+"\r\n") {
			t.Fatalf("%s: CANCEL 200 Via not restored to TLS:\n%s", label, out200)
		}
		if !strings.Contains(out487, "Via: SIP/2.0/TLS 127.0.0.1:50001;branch="+branch+"\r\n") {
			t.Fatalf("%s: INVITE 487 Via not restored to TLS:\n%s", label, out487)
		}
	}

	for _, order := range []string{"cancel-first", "invite-first"} {
		inst := &sipRelayInstance{
			key:        "sliceb-fix1-" + order,
			remoteHost: "toronto3.voip.ms",
			remotePort: 5061,
			localPort:  5157,
		}
		inst.processInboundSocksSignalingSip([]byte(mkInvite()))
		inst.processInboundSocksSignalingSip([]byte(mkCancel()))
		var out200, out487 []byte
		if order == "cancel-first" {
			out200 = inst.processOutboundSocksSignalingSip([]byte(mkResp("200", "OK", "CANCEL")))
			out487 = inst.processOutboundSocksSignalingSip([]byte(mkResp("487", "Request Terminated", "INVITE")))
		} else {
			out487 = inst.processOutboundSocksSignalingSip([]byte(mkResp("487", "Request Terminated", "INVITE")))
			out200 = inst.processOutboundSocksSignalingSip([]byte(mkResp("200", "OK", "CANCEL")))
		}
		checkBothTLS(t, order, string(out200), string(out487))
		inst.mu.Lock()
		left := len(inst.inboundTlsViaBranches)
		inst.mu.Unlock()
		if left != 0 {
			t.Fatalf("%s: branch map not drained after both finals: %d entries", order, left)
		}
		// ACK reuses the INVITE branch but expects no response: it must not
		// resurrect a pending entry (RFC 3261 13.2.2.4).
		ack := strings.Replace(mkInvite(), "INVITE sip:200@toronto3.voip.ms SIP/2.0", "ACK sip:200@toronto3.voip.ms SIP/2.0", 1)
		ack = strings.Replace(ack, "CSeq: 7 INVITE", "CSeq: 7 ACK", 1)
		inst.processInboundSocksSignalingSip([]byte(ack))
		inst.mu.Lock()
		after := len(inst.inboundTlsViaBranches)
		inst.mu.Unlock()
		if after != 0 {
			t.Fatalf("%s: inbound ACK resurrected branch entries: %d", order, after)
		}
		inst.close()
	}
}

func TestSliceBFollowUpContactQueryAtHostRewrite(t *testing.T) {
	cases := []struct{ name, contact string }{
		{"query-at", "Contact: <sip:208.100.60.52:5061?to=alice@example.com>\r\n"},
		{"query-at-params", "Contact: <sip:208.100.60.52:5061;transport=tcp?hdr=x@example.net>\r\n"},
		{"userinfo-query-at", "Contact: <sip:alice@198.51.100.7:5060;transport=tcp?hdr=x@example.net>\r\n"},
	}
	for _, tc := range cases {
		out := rewriteInboundContactLoopback(tc.contact, 5123, true)
		if strings.Contains(out, "208.100.60.52") || strings.Contains(out, "198.51.100.7") {
			t.Fatalf("%s: upstream host leaked:\n%s", tc.name, out)
		}
		if !strings.Contains(out, "127.0.0.1:5123") {
			t.Fatalf("%s: loopback host missing:\n%s", tc.name, out)
		}
		if !strings.Contains(out, "to=alice@example.com") && !strings.Contains(out, "hdr=x@example.net") {
			t.Fatalf("%s: query lost:\n%s", tc.name, out)
		}
	}
}

func TestSliceBFollowUpInboundRouteHiddenFromEngine(t *testing.T) {
	inst := &sipRelayInstance{key: "sliceb-fix3", remoteHost: "toronto3.voip.ms", remotePort: 5061, localPort: 5158}
	defer inst.close()
	inv := strings.Join([]string{
		"INVITE sip:200@toronto3.voip.ms SIP/2.0",
		"Via: SIP/2.0/TLS 198.51.100.9:5060;branch=z9hG4bK-fix3",
		"Route: <sip:route-proxy-fix3.voip.ms;lr>",
		"Record-Route: <sip:rr-fix3.voip.ms;lr>",
		"From: <sip:101@toronto3.voip.ms>;tag=f3",
		"To: <sip:200@toronto3.voip.ms>",
		"Call-ID: fix3-1",
		"CSeq: 1 INVITE",
		"Contact: <sip:101@198.51.100.9:5060>",
		"Content-Length: 0",
		"",
		"",
	}, "\r\n")
	hidden, _, _, reason := inst.hideInboundSocksRoutes(inv, rewriteInboundRequestViaTcp(inv), parseSipMeta(inv), false)
	if reason != "" {
		t.Fatalf("unexpected block: %q", reason)
	}
	if strings.Contains(hidden, "route-proxy-fix3") {
		t.Fatalf("inbound Route reached engine:\n%s", hidden)
	}
	if strings.Contains(hidden, "rr-fix3") {
		t.Fatalf("inbound Record-Route reached engine:\n%s", hidden)
	}
	bye := strings.Join([]string{
		"BYE sip:200@toronto3.voip.ms SIP/2.0",
		"Via: SIP/2.0/TLS 198.51.100.9:5060;branch=z9hG4bK-fix3b",
		"Route: <sip:route-proxy-fix3b.voip.ms;lr>",
		"From: <sip:101@toronto3.voip.ms>;tag=f3",
		"To: <sip:200@toronto3.voip.ms>;tag=t3",
		"Call-ID: fix3-1",
		"CSeq: 2 BYE",
		"Content-Length: 0",
		"",
		"",
	}, "\r\n")
	hiddenBye, _, _, reason := inst.hideInboundSocksRoutes(bye, rewriteInboundRequestViaTcp(bye), parseSipMeta(bye), false)
	if reason != "" {
		t.Fatalf("unexpected block bye: %q", reason)
	}
	if strings.Contains(hiddenBye, "route-proxy-fix3b") {
		t.Fatalf("inbound BYE Route reached engine:\n%s", hiddenBye)
	}
}
