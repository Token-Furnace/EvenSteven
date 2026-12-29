package tsbridge

import (
	"fmt"
	"net"
	"strings"
	"testing"
	"time"
)

func orderRegOK(line, callID string) string {
	branch := "z9hG4bK-" + callID
	return "SIP/2.0 200 OK\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=" + branch + "\r\n" +
		"From: <sip:" + line + "@127.0.0.1>;tag=e0\r\n" +
		"To: <sip:" + line + "@127.0.0.1>;tag=pbx\r\n" +
		"Call-ID: " + callID + "\r\n" +
		"CSeq: 1 REGISTER\r\n" +
		"Content-Length: 0\r\n\r\n"
}

func readRegOKKeepingOrphan(t *testing.T, engine net.Conn, callID, heldID string) bool {
	t.Helper()
	held := false
	for {
		frame, err := orphRead(engine, 5*time.Second)
		if err != nil {
			t.Fatalf("engine did not receive REGISTER 200 for %s (err=%v)", callID, err)
		}
		got := string(frame)
		if strings.Contains(got, "200 OK") && strings.Contains(got, callID) {
			return held
		}
		if strings.Contains(got, "INVITE") && strings.Contains(got, heldID) {
			if held {
				t.Fatal("duplicate held INVITE while waiting for REGISTER response")
			}
			held = true
			continue
		}
		t.Fatalf("unexpected frame while awaiting REGISTER 200 %s: %q", callID, got)
	}
}

func TestIssue1241_MultilineOrphanDeliveryIndependentOfReregisterOrder(t *testing.T) {
	for _, order := range []struct {
		name  string
		lines []string
	}{
		{name: "A_then_B", lines: []string{"u1", "u2"}},
		{name: "B_then_A", lines: []string{"u2", "u1"}},
	} {
		t.Run(order.name, func(t *testing.T) {
			h := newOrphanHarness(t)
			engineOld := h.engineConn()

			// The first old REGISTER creates one remote socket. Both line
			// registrations must use it and receive their own 200 responses.
			oldA := "order-old-a-" + order.name
			go func() { _, _ = engineOld.Write([]byte(orphRegFrame("u1", oldA, true))) }()
			regOld := h.regConn(5 * time.Second)
			frame, err := orphRead(regOld, 5*time.Second)
			if err != nil || !strings.Contains(string(frame), "REGISTER") || !strings.Contains(string(frame), "sip:u1@") || !strings.Contains(string(frame), oldA) {
				t.Fatalf("old flow did not receive A REGISTER (err=%v frame=%q)", err, frame)
			}
			_, _ = regOld.Write([]byte(orderRegOK("u1", oldA)))
			if f, err := orphRead(engineOld, 5*time.Second); err != nil || !strings.Contains(string(f), "200 OK") || !strings.Contains(string(f), oldA) {
				t.Fatalf("old engine did not receive A 200 (err=%v frame=%q)", err, f)
			}

			oldB := "order-old-b-" + order.name
			go func() { _, _ = engineOld.Write([]byte(orphRegFrame("u2", oldB, true))) }()
			frame, err = orphRead(regOld, 5*time.Second)
			if err != nil || !strings.Contains(string(frame), "REGISTER") || !strings.Contains(string(frame), "sip:u2@") || !strings.Contains(string(frame), oldB) {
				t.Fatalf("B REGISTER was not forwarded on A's same remote socket (err=%v frame=%q)", err, frame)
			}
			_, _ = regOld.Write([]byte(orderRegOK("u2", oldB)))
			if f, err := orphRead(engineOld, 5*time.Second); err != nil || !strings.Contains(string(f), "200 OK") || !strings.Contains(string(f), oldB) {
				t.Fatalf("old engine did not receive B 200 (err=%v frame=%q)", err, f)
			}
			if got := h.dials.Load(); got != 1 {
				t.Fatalf("old A+B registrations used %d remote dials, want one shared PBX flow", got)
			}

			_ = engineOld.Close()
			time.Sleep(700 * time.Millisecond)
			if !orphConnOpen(regOld, 400*time.Millisecond) {
				t.Fatal("old shared remote flow closed instead of remaining as orphan")
			}
			heldID := "order-held-a-" + order.name
			_, _ = regOld.Write([]byte(orphInvite("u1", heldID, "z9hG4bK-"+heldID)))
			time.Sleep(300 * time.Millisecond)

			engineNew := h.engineConn()
			var regNew net.Conn
			heldSeen := false
			for i, line := range order.lines {
				id := fmt.Sprintf("order-new-%s-%d", order.name, i)
				go func(line, id string) { _, _ = engineNew.Write([]byte(orphRegFrame(line, id, true))) }(line, id)
				if i == 0 {
					regNew = h.regConn(5 * time.Second)
				}
				frame, err = orphRead(regNew, 5*time.Second)
				if err != nil || !strings.Contains(string(frame), "REGISTER") || !strings.Contains(string(frame), "sip:"+line+"@") || !strings.Contains(string(frame), id) {
					t.Fatalf("new shared flow did not receive %s REGISTER %d (err=%v frame=%q)", line, i+1, err, frame)
				}
				_, _ = regNew.Write([]byte(orderRegOK(line, id)))
				if readRegOKKeepingOrphan(t, engineNew, id, heldID) {
					if heldSeen || line != "u1" {
						t.Fatal("duplicate or wrong-line held INVITE")
					}
					heldSeen = true
				}
				if i == 0 && line == "u2" {
					if f, err := orphRead(engineNew, 300*time.Millisecond); err == nil {
						t.Fatalf("A delivered while only B registered: %q", f)
					}
				}
				if line == "u1" && !heldSeen {
					if heldFrame, heldErr := orphRead(engineNew, 1200*time.Millisecond); heldErr == nil && strings.Contains(string(heldFrame), heldID) {
						heldSeen = true
					} else if heldErr != nil {
						t.Fatalf("A registration did not flush held INVITE (err=%v)", heldErr)
					} else {
						t.Fatalf("unexpected frame after A registration: %q", heldFrame)
					}
				}
				if line == "u1" && heldSeen {
					provisional := "SIP/2.0 180 Ringing\r\nVia: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-" + heldID + "\r\nFrom: <sip:pbx@127.0.0.1>;tag=p1\r\nTo: <sip:u1@127.0.0.1>\r\nCall-ID: " + heldID + "\r\nCSeq: 1 INVITE\r\nContent-Length: 0\r\n\r\n"
					_, _ = engineNew.Write([]byte(provisional + orphResp200("z9hG4bK-"+heldID, heldID, "INVITE")))
					for _, status := range []string{"180", "200"} {
						answer, answerErr := orphRead(regOld, 5*time.Second)
						if answerErr != nil || !strings.Contains(string(answer), status) || !strings.Contains(string(answer), heldID) {
							t.Fatalf("held A %s answer did not use old shared remote leg (err=%v frame=%q)", status, answerErr, answer)
						}
					}
				}
			}
			if got := h.dials.Load(); got != 2 {
				t.Fatalf("new A+B registrations used %d total remote dials, want one fresh shared flow", got)
			}

			// Positive control: a fresh B INVITE on the new shared remote flow
			// must reach this engine stream.
			freshID := "order-fresh-b-" + order.name
			_, _ = regNew.Write([]byte(orphInvite("u2", freshID, "z9hG4bK-"+freshID)))
			freshSeen := false
			for !freshSeen || !heldSeen {
				frame, readErr := orphRead(engineNew, 1200*time.Millisecond)
				if readErr != nil {
					if !freshSeen {
						t.Fatalf("fresh B INVITE did not reach new shared engine conn (err=%v)", readErr)
					}
					oldRemoteOpen := orphConnOpen(regOld, 300*time.Millisecond)
					t.Fatalf("held A INVITE was not delivered after A re-registered on same new stream (err=%v old_remote_open=%v)", readErr, oldRemoteOpen)
				}
				got := string(frame)
				if strings.Contains(got, freshID) && strings.Contains(got, "INVITE") {
					freshSeen = true
					continue
				}
				if strings.Contains(got, heldID) && strings.Contains(got, "INVITE") {
					if heldSeen {
						t.Fatalf("held A INVITE was delivered more than once: %q", got)
					}
					heldSeen = true
					continue
				}
				t.Fatalf("unexpected frame after registration: %q", got)
			}
			if extra, readErr := orphRead(engineNew, 300*time.Millisecond); readErr == nil && strings.Contains(string(extra), heldID) {
				t.Fatalf("held A INVITE was delivered more than once: %q", extra)
			}
			if !orphConnOpen(regOld, 400*time.Millisecond) {
				t.Fatal("old remote flow carrying the held call closed during registration supersession")
			}
		})
	}
}
