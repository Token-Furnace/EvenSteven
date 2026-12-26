package tsbridge

import (
	"bufio"
	"context"
	"net"
	"strings"
	"testing"
	"time"
)

// #1241 F: bare double-CRLF keepalives must traverse the relay transparently
// end-to-end (the far end answers; the relay never answers CRLF itself).
func TestCrlfKeepaliveTransparentEndToEnd(t *testing.T) {
	inst := &sipRelayInstance{transport: "TCP", remoteHost: "127.0.0.1", remotePort: 5061}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	clientSide, relaySide := net.Pipe()
	defer func() { _ = clientSide.Close() }()
	remoteBridge, remoteFake := net.Pipe()
	defer func() { _ = remoteFake.Close() }()
	go inst.serveFramedConnection(ctx, relaySide, remoteBridge, "127.0.0.1:5060")

	// engine sends a bare CRLF ping
	if _, err := clientSide.Write([]byte("\r\n")); err != nil {
		t.Fatal(err)
	}
	remoteFake.SetReadDeadline(time.Now().Add(5 * time.Second))
	buf := make([]byte, 8)
	n, err := remoteFake.Read(buf)
	if err != nil || n != 2 || string(buf[:n]) != "\r\n" {
		t.Fatalf("FAIL CRLFTransparent: remote did not receive verbatim CRLF (n=%d err=%v)", n, err)
	}
	// far end answers with CRLF; relay must pass it back verbatim
	remoteFake.SetReadDeadline(time.Time{})
	if _, err := remoteFake.Write([]byte("\r\n")); err != nil {
		t.Fatal(err)
	}
	clientSide.SetReadDeadline(time.Now().Add(5 * time.Second))
	n2, err2 := clientSide.Read(buf)
	if err2 != nil || n2 != 2 || string(buf[:n2]) != "\r\n" {
		t.Fatalf("FAIL CRLFTransparent: engine did not receive verbatim CRLF back (n=%d err=%v)", n2, err2)
	}
	clientSide.SetReadDeadline(time.Time{})
	// a SIP frame after the keepalive still parses; no framing error/close
	reg := "REGISTER sip:127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bKcrlf\r\n" +
		"From: <sip:u1@127.0.0.1>;tag=1\r\n" +
		"To: <sip:u1@127.0.0.1>\r\n" +
		"Call-ID: crlf-after\r\n" +
		"CSeq: 1 REGISTER\r\n" +
		"Contact: <sip:u1@127.0.0.1:5060;transport=tcp>\r\n" +
		"Content-Length: 0\r\n\r\n"
	if _, err := clientSide.Write([]byte(reg)); err != nil {
		t.Fatal(err)
	}
	remoteFake.SetReadDeadline(time.Now().Add(5 * time.Second))
	f, err := readSipTcpFrame(bufio.NewReader(remoteFake))
	if err != nil || f == nil || !strings.Contains(string(f), "REGISTER") {
		t.Fatalf("FAIL CRLFTransparent: SIP frame after keepalive lost (err=%v)", err)
	}
	remoteFake.SetReadDeadline(time.Now().Add(300 * time.Millisecond))
	if _, rerr := remoteFake.Read(make([]byte, 1)); rerr != nil {
		if ne, ok := rerr.(net.Error); !ok || !ne.Timeout() {
			t.Fatalf("FAIL CRLFTransparent: conn closed after keepalive: %v", rerr)
		}
	}
	remoteFake.SetReadDeadline(time.Time{})
}
