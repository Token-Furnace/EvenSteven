package tsbridge

import (
	"fmt"
	"strings"
	"testing"
	"time"
)

func TestInboundInviteWithSdpKeepsTcpVia(t *testing.T) {
	sdp := "v=0\r\no=- 1 1 IN IP4 10.0.0.1\r\ns=-\r\nc=IN IP4 10.0.0.1\r\nt=0 0\r\nm=audio 20042 RTP/SAVP 0\r\n"
	msg := fmt.Sprintf("INVITE sip:100@10.0.0.2:5061;transport=TLS SIP/2.0\r\n"+
		"Via: SIP/2.0/TLS 10.0.0.1:5061;rport;branch=z9hG4bKx;alias\r\n"+
		"Call-ID: a\r\nCSeq: 1 INVITE\r\nContact: <sip:pbx@10.0.0.1:5061;transport=TLS>\r\n"+
		"Content-Type: application/sdp\r\nContent-Length: %d\r\n\r\n%s", len(sdp), sdp)
	inst := &sipRelayInstance{transport: "TLS", localPort: 5070}
	audio := &mediaRelayPair{callID: "a", rtp: &rtpRelay{localPort: 40000, lastActive: time.Now()}, rtcp: &rtpRelay{localPort: 40001, lastActive: time.Now()}}
	inst.audioRelays = []*mediaRelayPair{audio}

	out := string(inst.processInboundSip([]byte(msg)))
	if !strings.Contains(out, "m=audio 40000 ") {
		t.Fatalf("SDP was not rewritten:\n%s", out)
	}
	if !strings.Contains(out, "Via: SIP/2.0/TCP 10.0.0.1:5061;rport;branch=z9hG4bKx;alias\r\n") {
		t.Fatalf("top Via must carry the loopback leg's TCP transport:\n%s", out)
	}
}
