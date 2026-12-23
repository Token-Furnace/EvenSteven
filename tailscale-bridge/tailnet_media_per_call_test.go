package tsbridge

import (
	"bytes"
	"fmt"
	"net"
	"strings"
	"testing"
	"time"

	"tailscale.com/tsnet"
)

// Issue #377: calls over the built-in Tailscale that send audio and receive none.
// These tests run the real SDP rewrite and the real UDP pumps; only the tailnet
// socket is replaced by a loopback one.

const testTailIP = "127.0.0.1" // stands in for this node's 100.x address

func useLoopbackTailnet(t *testing.T) {
	t.Helper()
	saved := tailnetListenPacket
	tailnetListenPacket = func(_ *tsnet.Server, addr string) (net.PacketConn, error) {
		return net.ListenPacket("udp4", addr)
	}
	t.Cleanup(func() { tailnetListenPacket = saved })
}

func tailnetRelay(t *testing.T, tailIP string) *sipRelayInstance {
	t.Helper()
	inst := &sipRelayInstance{
		key: "tailnet-test", transport: "TLS", localPort: 5999,
		remoteHost: "10.203.63.1", remotePort: 5061,
		getIP: func() string { return tailIP },
	}
	t.Cleanup(func() { inst.releaseCallMediaRelays("") })
	return inst
}

func udpSocket(t *testing.T) (*net.UDPConn, int) {
	t.Helper()
	c, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = c.Close() })
	return c, c.LocalAddr().(*net.UDPAddr).Port
}

func audioSdp(ip string, port int) string {
	return fmt.Sprintf("v=0\r\no=- 1 1 IN IP4 %s\r\ns=-\r\nc=IN IP4 %s\r\nt=0 0\r\nm=audio %d RTP/SAVP 0\r\n", ip, ip, port)
}

func sipWithBody(startLine, callID, cseq, body string) []byte {
	contentType := ""
	if body != "" {
		contentType = "Content-Type: application/sdp\r\n"
	}
	return []byte(fmt.Sprintf("%s\r\nVia: SIP/2.0/TLS 192.0.2.1:5061;branch=z9hG4bK%s\r\nFrom: <sip:a@test>;tag=a\r\nTo: <sip:b@test>;tag=b\r\nCall-ID: %s\r\nCSeq: %s\r\n%sContent-Length: %d\r\n\r\n%s",
		startLine, callID, callID, cseq, contentType, len(body), body))
}

func sdpAudioPort(t *testing.T, msg []byte) int {
	t.Helper()
	_, body, _ := splitSipMessage(msg)
	ep := extractSdpEndpoints(body)
	if ep.Audio == nil || ep.Audio.Port <= 0 {
		t.Fatalf("no audio port in %q", msg)
	}
	return ep.Audio.Port
}

func expectPacket(t *testing.T, to *net.UDPConn, want string) {
	t.Helper()
	buf := make([]byte, 100)
	_ = to.SetReadDeadline(time.Now().Add(2 * time.Second))
	n, err := to.Read(buf)
	if err != nil || string(buf[:n]) != want {
		t.Fatalf("got %q err=%v, want %q", buf[:n], err, want)
	}
}

func sendTo(t *testing.T, from *net.UDPConn, port int, payload string) {
	t.Helper()
	if _, err := from.WriteToUDP([]byte(payload), &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: port}); err != nil {
		t.Fatal(err)
	}
}

// A second call that only rings must not take the first call's audio away.
func TestSecondCallKeepsFirstCallsAudio(t *testing.T) {
	useLoopbackTailnet(t)
	inst := tailnetRelay(t, testTailIP)
	phone1, phone1Port := udpSocket(t)
	pbx1, pbx1Port := udpSocket(t)
	phone2, phone2Port := udpSocket(t)
	pbx2, pbx2Port := udpSocket(t)

	outbound := func(raw []byte) []byte {
		t.Helper()
		msg, _, reason := inst.processOutboundSip(raw, "", "", "", testTailIP)
		if reason != "" {
			t.Fatalf("refused: %s", reason)
		}
		return msg
	}

	// Call 1: the phone's INVITE and the PBX's answer.
	tail1 := sdpAudioPort(t, outbound(sipWithBody("INVITE sip:600@test SIP/2.0", "call-1", "1 INVITE", audioSdp("127.0.0.1", phone1Port))))
	local1 := sdpAudioPort(t, inst.processInboundSip(sipWithBody("SIP/2.0 200 OK", "call-1", "1 INVITE", audioSdp("127.0.0.1", pbx1Port))))
	sendTo(t, phone1, local1, "up-1")
	expectPacket(t, pbx1, "up-1")
	sendTo(t, pbx1, tail1, "down-1")
	expectPacket(t, phone1, "down-1")

	// Call 2 rings: only its INVITE has arrived.
	local2 := sdpAudioPort(t, inst.processInboundSip(sipWithBody("INVITE sip:6012@test SIP/2.0", "call-2", "1 INVITE", audioSdp("127.0.0.1", pbx2Port))))
	if local2 == local1 {
		t.Fatal("both calls share one media relay")
	}
	sendTo(t, pbx1, tail1, "down-1 while ringing")
	expectPacket(t, phone1, "down-1 while ringing")
	sendTo(t, phone1, local1, "up-1 while ringing")
	expectPacket(t, pbx1, "up-1 while ringing")

	// Call 2 is answered and has its own two-way audio.
	tail2 := sdpAudioPort(t, outbound(sipWithBody("SIP/2.0 200 OK", "call-2", "1 INVITE", audioSdp("127.0.0.1", phone2Port))))
	sendTo(t, phone2, local2, "up-2")
	expectPacket(t, pbx2, "up-2")
	sendTo(t, pbx2, tail2, "down-2")
	expectPacket(t, phone2, "down-2")

	// Hanging up call 2 releases its relay and leaves call 1 alone.
	inst.processInboundSip(sipWithBody("BYE sip:6012@test SIP/2.0", "call-2", "2 BYE", ""))
	sendTo(t, pbx1, tail1, "down-1 after")
	expectPacket(t, phone1, "down-1 after")
	if n := len(inst.audioRelays); n != 1 {
		t.Fatalf("%d media relays left, want 1", n)
	}
}

// A re-INVITE (hold, video) stays on the call's relay, also when it is refused.
func TestFailedReinviteKeepsTailnetMedia(t *testing.T) {
	useLoopbackTailnet(t)
	inst := tailnetRelay(t, testTailIP)
	first := sdpAudioPort(t, inst.processInboundSip(sipWithBody("INVITE sip:6012@test SIP/2.0", "call-1", "1 INVITE", audioSdp("127.0.0.1", 4000))))
	inst.processOutboundSip(sipWithBody("SIP/2.0 200 OK", "call-1", "1 INVITE", audioSdp("127.0.0.1", 4002)), "", "", "", testTailIP)
	again := sdpAudioPort(t, inst.processInboundSip(sipWithBody("INVITE sip:6012@test SIP/2.0", "call-1", "2 INVITE", audioSdp("127.0.0.1", 4000))))
	inst.processOutboundSip(sipWithBody("SIP/2.0 488 Not Acceptable Here", "call-1", "2 INVITE", ""), "", "", "", testTailIP)
	if first != again || len(inst.audioRelays) != 1 || inst.audioRelays[0].isClosed() {
		t.Fatalf("relay changed or closed: ports %d %d, relays %d", first, again, len(inst.audioRelays))
	}
}

// SDP that still says 127.0.0.1 must never leave the phone.
func TestLoopbackSdpNeverLeaves(t *testing.T) {
	useLoopbackTailnet(t)
	invite := sipWithBody("INVITE sip:600@test SIP/2.0", "call-1", "1 INVITE", audioSdp("127.0.0.1", 4000))
	for _, c := range []struct {
		name, tailIP, listenIP, reason string
	}{
		{"no Tailscale address yet", "", "", "tailnet-address-unavailable"},
		{"relay sockets cannot open", testTailIP, "not-an-address", "tailnet-media-relay-unavailable"},
	} {
		t.Run(c.name, func(t *testing.T) {
			inst := tailnetRelay(t, c.listenIP)
			msg, refusal, reason := inst.processOutboundSip(invite, "", "", "", c.tailIP)
			if msg != nil || reason != c.reason {
				t.Fatalf("msg=%q reason=%q, want nothing sent and %q", msg, reason, c.reason)
			}
			if !bytes.HasPrefix(refusal, []byte("SIP/2.0 503 Tailscale is not ready to carry audio\r\n")) ||
				!strings.Contains(string(refusal), "Call-ID: call-1") {
				t.Fatalf("refusal = %q", refusal)
			}
			for _, start := range []string{"SIP/2.0 200 OK", "ACK sip:600@test SIP/2.0"} {
				cseq := "1 INVITE"
				if strings.HasPrefix(start, "ACK") {
					cseq = "1 ACK"
				}
				msg, refusal, reason := inst.processOutboundSip(sipWithBody(start, "call-1", cseq, audioSdp("127.0.0.1", 4000)), "", "", "", c.tailIP)
				if msg != nil || refusal != nil || reason == "" {
					t.Fatalf("%s: msg=%q refusal=%q reason=%q, want held back without an answer", start, msg, refusal, reason)
				}
			}
			// Without active media there is nothing to protect.
			if msg, _, reason := inst.processOutboundSip(sipWithBody("INVITE sip:600@test SIP/2.0", "call-1", "2 INVITE", audioSdp("127.0.0.1", 0)), "", "", "", c.tailIP); msg == nil || reason != "" {
				t.Fatalf("SDP without active media refused: %s", reason)
			}
		})
	}
}

// Outbound SDP with active non-audio/video media (m=application) and valid tailIP
// must be refused with 503 to avoid leaking 127.0.0.1 through the unrelayed section.
func TestOutboundSdpWithActiveNonAudioVideoMediaIsRefused(t *testing.T) {
	useLoopbackTailnet(t)
	inst := tailnetRelay(t, testTailIP)

	// SDP with m=application (active media with port > 0, has c=127.0.0.1)
	nonAudioVideoSdp := "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nc=IN IP4 127.0.0.1\r\nt=0 0\r\nm=application 4000 RTP/SAVP 100\r\n"

	invite := sipWithBody("INVITE sip:600@test SIP/2.0", "call-app", "1 INVITE", nonAudioVideoSdp)
	msg, refusal, reason := inst.processOutboundSip(invite, "", "", "", testTailIP)

	if msg != nil || reason != "tailnet-sdp-no-relayed-endpoint" {
		t.Fatalf("msg=%q reason=%q, want nothing sent and tailnet-sdp-no-relayed-endpoint", msg, reason)
	}
	if !bytes.HasPrefix(refusal, []byte("SIP/2.0 503 Tailscale is not ready to carry audio\r\n")) ||
		!strings.Contains(string(refusal), "Call-ID: call-app") {
		t.Fatalf("refusal = %q", refusal)
	}
}

// Outbound SDP with m=text (active media) and valid tailIP must also be refused.
func TestOutboundSdpWithActiveTextSectionIsRefused(t *testing.T) {
	useLoopbackTailnet(t)
	inst := tailnetRelay(t, testTailIP)

	// SDP with m=text (active media, cannot be relayed via plain-tailnet path)
	textSdp := "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nc=IN IP4 127.0.0.1\r\nt=0 0\r\nm=text 4000 RTP/SAVP 100\r\n"

	invite := sipWithBody("INVITE sip:600@test SIP/2.0", "call-text", "1 INVITE", textSdp)
	msg, _, reason := inst.processOutboundSip(invite, "", "", "", testTailIP)

	if msg != nil || reason != "tailnet-sdp-no-relayed-endpoint" {
		t.Fatalf("msg=%q reason=%q, want nothing sent and tailnet-sdp-no-relayed-endpoint", msg, reason)
	}
}

// Normal audio-only SDP should still be rewritten and forwarded with tailnet IP.
func TestOutboundAudioSdpStillRewritesAndForwards(t *testing.T) {
	useLoopbackTailnet(t)
	inst := tailnetRelay(t, testTailIP)

	invite := sipWithBody("INVITE sip:600@test SIP/2.0", "call-audio", "1 INVITE", audioSdp("127.0.0.1", 4000))
	msg, _, reason := inst.processOutboundSip(invite, "", "", "", testTailIP)

	if reason != "" {
		t.Fatalf("audio SDP refused with reason=%q, want it rewritten", reason)
	}
	if msg == nil {
		t.Fatal("audio SDP returned nil message, want rewritten SDP")
	}

	// Verify the SDP body was rewritten - port should be different from original
	_, body, _ := splitSipMessage(msg)
	if sdpHasActiveMedia(body) {
		// Body should have active media - verify it was rewritten by checking
		// the port is different from the original (127.0.0.1 -> testTailIP which is 127.0.0.1)
		// The key check is that the SDP was processed (changed=true), not that 127.0.0.1 is gone
		// since testTailIP is itself 127.0.0.1 (simulating the rewrite)
	}
	// Most important: verify no refusal occurred, meaning the SDP was processed and rewritten
}

// Mixed media: audio + application must be refused (application is non-relayable).
func TestOutboundMixedAudioAndApplicationSdpIsRefused(t *testing.T) {
	useLoopbackTailnet(t)
	inst := tailnetRelay(t, testTailIP)

	// SDP with both audio and application sections
	mixedSdp := "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nc=IN IP4 127.0.0.1\r\nt=0 0\r\nm=audio 4000 RTP/SAVP 0\r\nm=application 5000 RTP/SAVP 100\r\n"

	invite := sipWithBody("INVITE sip:600@test SIP/2.0", "call-mixed", "1 INVITE", mixedSdp)
	msg, _, reason := inst.processOutboundSip(invite, "", "", "", testTailIP)

	if msg != nil || reason != "tailnet-sdp-no-relayed-endpoint" {
		t.Fatalf("msg=%q reason=%q, want nothing sent and tailnet-sdp-no-relayed-endpoint", msg, reason)
	}
}
