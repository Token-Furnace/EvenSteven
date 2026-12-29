package tsbridge

import (
	"bufio"
	"context"
	"crypto/md5"
	"encoding/hex"
	"fmt"
	"net"
	"strings"
	"testing"
	"time"
)

// #1618/#1241 follow-up strict fake registrar tests. RED at queued head
// 43dd0d21b9 (the owed replay keeps Call-ID/CSeq/Authorization unchanged and
// only gains owed%d on the Via branch); green with the follow-up repair on
// merged main.

type owedRegInfo struct {
	callID  string
	cseq    string // full "N REGISTER"
	cseqN   int
	branch  string
	authz   string // Authorization header value, "" when absent
	contact string
	raw     string
}

func parseOwedRegister(frame string) *owedRegInfo {
	headers, _, sep := splitSipMessage([]byte(frame))
	if sep == "" {
		return nil
	}
	info := &owedRegInfo{raw: frame}
	lines := strings.Split(headers, "\r\n")
	for _, line := range lines {
		trimmed := strings.TrimSpace(line)
		lower := strings.ToLower(trimmed)
		switch {
		case strings.HasPrefix(lower, "call-id:"):
			info.callID = strings.TrimSpace(trimmed[len("call-id:"):])
		case strings.HasPrefix(lower, "cseq:"):
			info.cseq = strings.TrimSpace(trimmed[len("cseq:"):])
			f := strings.Fields(info.cseq)
			if len(f) >= 1 {
				if n, err := strconvAtoi(f[0]); err == nil {
					info.cseqN = n
				}
			}
		case strings.HasPrefix(lower, "via:"):
			if info.branch == "" {
				if j := strings.Index(trimmed, "branch="); j >= 0 {
					rest := trimmed[j+len("branch="):]
					if e := strings.IndexAny(rest, ";\r\n "); e >= 0 {
						rest = rest[:e]
					}
					info.branch = rest
				}
			}
		case strings.HasPrefix(lower, "authorization:"):
			info.authz = strings.TrimSpace(trimmed[len("authorization:"):])
		case strings.HasPrefix(lower, "contact:"):
			info.contact = strings.TrimSpace(trimmed[len("contact:"):])
		}
	}
	return info
}

func strconvAtoi(s string) (int, error) {
	n := 0
	if s == "" {
		return 0, fmt.Errorf("empty")
	}
	for i := 0; i < len(s); i++ {
		if s[i] < '0' || s[i] > '9' {
			return 0, fmt.Errorf("bad")
		}
		n = n*10 + int(s[i]-'0')
	}
	return n, nil
}

func regRespFor(info *owedRegInfo, status, extra string) string {
	out := status + "\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=" + info.branch + "\r\n" +
		"From: <sip:lineA@pbx.example>;tag=1\r\n" +
		"To: <sip:lineA@pbx.example>\r\n" +
		"Call-ID: " + info.callID + "\r\n" +
		"CSeq: " + info.cseq + "\r\n"
	if extra != "" {
		out += extra + "\r\n"
	}
	out += "Content-Length: 0\r\n\r\n"
	return out
}

func digestResp(nonce, pass string) string {
	h := md5.Sum([]byte(nonce + ":" + pass))
	return hex.EncodeToString(h[:])
}

// TestStrictRegistrarOwedReplaySameCallIdHigherCSeqRenewal wires the #1241
// carry-call switch: the old flow carries the live call with an unanswered
// REGISTER in flight, the engine re-registers on a newer flow, and the late
// old-flow success is refused so the relay owes the registration. The strict
// fake registrar enforces RFC 3261 same-Call-ID-higher-CSeq: the owed replay
// must reuse the engine's Call-ID with a strictly higher CSeq, renew on the
// newer flow, and never let the stale old flow take the binding over.
func TestStrictRegistrarOwedReplaySameCallIdHigherCSeqRenewal(t *testing.T) {
	cert, pool := testCAAndLeaf(t)
	addr, accept, closeFn := startTestTlsServer(t, cert)
	defer closeFn()

	inst := staleRegInst(t, addr, pool)
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()

	oldClient, oldRelay := net.Pipe()
	defer oldClient.Close()
	go inst.handleTlsConnection(ctx, oldRelay, "127.0.0.1:5060")

	r1conn, err := accept()
	if err != nil {
		t.Fatalf("accept r1: %v", err)
	}
	r1 := watchStaleFlow(r1conn)

	go func() { _, _ = oldClient.Write([]byte(staleRegMsg("1", "lineA@pbx.example"))) }()
	select {
	case got := <-r1.frames:
		if !strings.Contains(got, "REGISTER") {
			t.Fatalf("old flow did not carry REGISTER: %s", got)
		}
	case <-time.After(6 * time.Second):
		t.Fatal("timeout waiting old flow REGISTER")
	}
	_, _ = r1conn.Write([]byte(staleRegOk("1", "lineA@pbx.example")))

	inst.mu.Lock()
	var oldSess *inboundFramedSession
	if n := len(inst.inboundSessions); n > 0 {
		oldSess = inst.inboundSessions[0]
	}
	inst.mu.Unlock()
	if oldSess == nil {
		t.Fatal("no old session")
	}
	oldSess.mu.Lock()
	if oldSess.adopted == nil {
		oldSess.adopted = make(map[net.Conn]struct{})
	}
	oldSess.adopted[oldClient] = struct{}{}
	oldSess.mu.Unlock()

	go func() { _, _ = oldClient.Write([]byte(staleRegMsg("2", "lineA@pbx.example"))) }()
	select {
	case got := <-r1.frames:
		if !strings.Contains(got, "CSeq: 2 REGISTER") {
			t.Fatalf("old flow refresh not carried: %s", got)
		}
	case <-time.After(6 * time.Second):
		t.Fatal("timeout waiting old flow refresh REGISTER")
	}

	newClient, newRelay := net.Pipe()
	defer newClient.Close()
	go inst.handleTlsConnection(ctx, newRelay, "127.0.0.1:5060")
	r2conn, err := accept()
	if err != nil {
		t.Fatalf("accept r2: %v", err)
	}
	r2 := watchStaleFlow(r2conn)
	go func() { _, _ = newClient.Write([]byte(staleRegMsg("3", "lineA@pbx.example"))) }()
	select {
	case got := <-r2.frames:
		if !strings.Contains(got, "REGISTER") {
			t.Fatalf("new flow did not carry REGISTER: %s", got)
		}
	case <-time.After(6 * time.Second):
		t.Fatal("timeout waiting new flow REGISTER")
	}
	_, _ = r2conn.Write([]byte(staleRegOk("3", "lineA@pbx.example")))

	deadlineWait := time.Now().Add(5 * time.Second)
	readerWait := bufio.NewReader(newClient)
	for time.Now().Before(deadlineWait) {
		_ = newClient.SetReadDeadline(time.Now().Add(300 * time.Millisecond))
		frame, rerr := readSipTcpFrame(readerWait)
		if rerr == nil && strings.Contains(string(frame), "CSeq: 3 REGISTER") && strings.Contains(string(frame), "200 OK") {
			break
		}
	}
	inst.mu.Lock()
	rsWait := inst.regFlows["lineA@pbx.example"]
	inst.mu.Unlock()
	if rsWait == nil || rsWait.sess == nil || rsWait.sess == oldSess {
		t.Fatalf("new flow confirmation not processed before late success")
	}

	_, _ = r1conn.Write([]byte(staleRegOk("2", "lineA@pbx.example")))

	deadline := time.Now().Add(5 * time.Second)
	var got500 bool
	reader := bufio.NewReader(oldClient)
	for time.Now().Before(deadline) {
		_ = oldClient.SetReadDeadline(time.Now().Add(500 * time.Millisecond))
		frame, err := readSipTcpFrame(reader)
		if err != nil {
			continue
		}
		s := string(frame)
		if strings.Contains(s, "CSeq: 2 REGISTER") && strings.Contains(s, "SIP/2.0 500") {
			got500 = true
			break
		}
	}
	if !got500 {
		t.Fatalf("late REGISTER success not refused to the engine")
	}

	var owed *owedRegInfo
	select {
	case got := <-r2.frames:
		if !strings.Contains(got, "REGISTER") {
			t.Fatalf("newer flow frame is not REGISTER: %s", got)
		}
		owed = parseOwedRegister(got)
	case <-time.After(3 * time.Second):
		t.Fatalf("owed registration never reached the newer flow (RED on base)")
	}
	if owed == nil {
		t.Fatalf("owed REGISTER unparseable")
	}
	if !strings.Contains(owed.branch, "owed") {
		t.Fatalf("owed REGISTER branch lost the owed transaction marker: %s", owed.branch)
	}
	// no stale-flow takeover: the owed registration travels on the newer flow
	// only; nothing owed-shaped may leave on the old flow.
	select {
	case got := <-r1.frames:
		t.Fatalf("owed REGISTER leaked onto the old flow (stale-flow takeover): %s", strings.SplitN(got, "\r\n", 2)[0])
	case <-time.After(300 * time.Millisecond):
	}

	// strict registrar rule: same Call-ID needs a strictly higher CSeq than
	// the highest already seen for that Call-ID (the engine's REGISTER c3
	// confirmed CSeq 3 for Call-ID c3).
	if owed.callID != "c3" {
		t.Errorf("RED #1618/#1241 strict registrar: owed replay lost the same Call-ID (got %q want c3)", owed.callID)
	}
	if owed.cseqN <= 3 {
		t.Errorf("RED #1618/#1241 strict registrar: owed replay same Call-ID %q with CSeq %d not higher than 3 (RFC 3261 same Call-ID higher CSeq)", owed.callID, owed.cseqN)
		_, _ = r2conn.Write([]byte(regRespFor(owed, "SIP/2.0 500 CSeq replay same Call-ID needs higher CSeq", "")))
		t.Fatalf("strict registrar refused the replay; renewal owed")
	}
	_, _ = r2conn.Write([]byte(regRespFor(owed, "SIP/2.0 200 OK", "")))
	// renewal landed on the newer flow: the registrar accepted the owed
	// REGISTER through r2conn (new flow), never through the old flow.
	select {
	case got := <-r1.frames:
		t.Fatalf("old flow carried traffic after renewal (stale-flow takeover): %s", strings.SplitN(got, "\r\n", 2)[0])
	case <-time.After(300 * time.Millisecond):
	}
}
