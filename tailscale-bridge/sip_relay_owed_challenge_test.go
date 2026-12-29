package tsbridge

import (
	"bufio"
	"context"
	"net"
	"strings"
	"testing"
	"time"
)

// #1618/#1241 follow-up: the strict fake registrar challenges the owed
// re-REGISTER with 401; the challenge must reach the engine as its own
// REGISTER transaction's 401 (Via branch z9hG4bK3, CSeq 3 REGISTER, Call-ID
// c3) so the engine retries with a re-calculated Authorization and the
// renewal succeeds on the newer flow. RED at head: the challenge is
// forwarded with the owed branch z9hG4bK3owed1, which no engine transaction
// matches, so nothing re-registers.

func TestStrictRegistrarOwedChallenge401Renewal(t *testing.T) {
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
	reader := bufio.NewReader(oldClient)
	for time.Now().Before(deadline) {
		_ = oldClient.SetReadDeadline(time.Now().Add(500 * time.Millisecond))
		frame, err := readSipTcpFrame(reader)
		if err != nil {
			continue
		}
		s := string(frame)
		if strings.Contains(s, "CSeq: 2 REGISTER") && strings.Contains(s, "SIP/2.0 500") {
			break
		}
	}

	var owedFrame string
	select {
	case got := <-r2.frames:
		if !strings.Contains(got, "REGISTER") {
			t.Fatalf("newer flow frame is not REGISTER: %s", got)
		}
		owedFrame = got
	case <-time.After(3 * time.Second):
		t.Fatalf("owed registration never reached the newer flow (RED on base)")
	}
	owed := parseOwedRegister(owedFrame)
	if owed == nil || !strings.Contains(owed.branch, "owed") {
		t.Fatalf("owed REGISTER transaction not identified")
	}

	// strict registrar: challenge the owed REGISTER 401
	nonce := "N1challenge"
	chal := regRespFor(owed, "SIP/2.0 401 Unauthorized", "WWW-Authenticate: Digest realm=\"pbx.example\", nonce=\""+nonce+"\", qop=\"auth\"")
	_, _ = r2conn.Write([]byte(chal))

	// the engine must receive the challenge as its own REGISTER transaction's
	// 401: branch z9hG4bK3 (the engine's REGISTER c3 branch), CSeq 3 REGISTER,
	// Call-ID c3, with the registrar's nonce.
	var challengeOK bool
	end := time.Now().Add(6 * time.Second)
	rd := bufio.NewReader(newClient)
	for time.Now().Before(end) {
		_ = newClient.SetReadDeadline(time.Now().Add(500 * time.Millisecond))
		frame, err := readSipTcpFrame(rd)
		if err != nil {
			continue
		}
		s := string(frame)
		if strings.Contains(s, "SIP/2.0 401") &&
			strings.Contains(s, "branch=z9hG4bK3\r") &&
			strings.Contains(s, "CSeq: 3 REGISTER") &&
			strings.Contains(s, "Call-ID: c3") &&
			strings.Contains(s, nonce) {
			challengeOK = true
			break
		}
	}
	if !challengeOK {
		t.Fatalf("RED #1618/#1241 challenge/401: owed REGISTER 401 never re-originated to the engine's REGISTER transaction (branch z9hG4bK3, CSeq 3 REGISTER, Call-ID c3)")
	}

	// engine retries with a re-calculated Authorization on the newer flow
	retry := staleRegMsg("5", "lineA@pbx.example")
	retry = strings.Replace(retry, "Call-ID: c5", "Call-ID: c3", 1)
	retry = strings.Replace(retry, "CSeq: 5 REGISTER", "CSeq: 5 REGISTER", 1)
	retry = strings.Replace(retry, "Contact: <sip:lineA@pbx.example@127.0.0.1:5060;transport=tcp>", "Contact: <sip:lineA@pbx.example@127.0.0.1:5060;transport=tcp>", 1)
	authz := "Authorization: Digest username=\"lineA\", realm=\"pbx.example\", nonce=\"" + nonce + "\", uri=\"sip:127.0.0.1\", response=" + digestResp(nonce, "pw") + ", qop=auth"
	lines := strings.Split(retry, "\r\n")
	var rebuilt []string
	for _, ln := range lines {
		rebuilt = append(rebuilt, ln)
		if strings.HasPrefix(ln, "Contact:") {
			rebuilt = append(rebuilt, authz)
		}
	}
	retry = strings.Join(rebuilt, "\r\n")
	go func() { _, _ = newClient.Write([]byte(retry)) }()

	var renewed bool
	end2 := time.Now().Add(6 * time.Second)
	for time.Now().Before(end2) {
		select {
		case got := <-r2.frames:
			if strings.Contains(got, "CSeq: 5 REGISTER") && strings.Contains(got, "Authorization") {
				info := parseOwedRegister(got)
				if info != nil && strings.Contains(info.authz, digestResp(nonce, "pw")) {
					_, _ = r2conn.Write([]byte(regRespFor(info, "SIP/2.0 200 OK", "")))
					renewed = true
				} else {
					_, _ = r2conn.Write([]byte(regRespFor(info, "SIP/2.0 500 bad auth", "")))
				}
			}
		case <-time.After(500 * time.Millisecond):
		}
		if renewed {
			break
		}
	}
	if !renewed {
		t.Errorf("RED #1618/#1241 challenge/401: renewal never succeeded with the re-calculated Authorization")
	}
	select {
	case got := <-r1.frames:
		t.Fatalf("old flow carried traffic after renewal (stale-flow takeover): %s", strings.SplitN(got, "\r\n", 2)[0])
	case <-time.After(300 * time.Millisecond):
	}
}
