package tsbridge

import (
	"bytes"
	"context"
	"net"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// A transaction match selects the return connection (RFC 3261 §18.2.2).
// It does not establish the identity of the local writer. Exercise the actual
// handlers, including the first-frame peek, with no listener or network.
func TestAdoptedPeerAuthorization(t *testing.T) {
	withToken := strings.Replace(adoptAuthOK, ";transport=tcp", ";transport=tcp;xev="+adoptAuthTestToken, 1)
	bye := advOutRequest("BYE", "z9hG4bK-local", "adopt-1", 2)
	for _, transport := range []string{"tls", "tcp", "socks", "socks-turn"} {
		for _, tc := range []struct {
			name  string
			owner peerOwnership
			frame string
			allow bool
		}{
			{"own-provisional", peerOwn, adoptAuthProvisional, true},
			{"own-answer", peerOwn, adoptAuthOK, true},
			{"own-dialog", peerOwn, bye, true},
			{"unverified-answer", peerUnverifiable, adoptAuthOK, false},
			{"unverified-dialog", peerUnverifiable, bye, false},
			{"unverified-token", peerUnverifiable, withToken, true},
			{"foreign-token", peerForeign, withToken, false},
		} {
			t.Run(transport+"/"+tc.name, func(t *testing.T) {
				// TestMain treats a pipe as verified-own unless we override it.
				stubPeerCredUID(t, 0, errPeerCredUnavailable)
				stubPeerOwnership(t, tc.owner, "")
				ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
				defer cancel()
				var dials atomic.Int32
				noDial := func(context.Context) (net.Conn, error) {
					dials.Add(1)
					cancel()
					return nil, net.ErrClosed
				}
				s := &sipRelayInstance{
					authToken:         adoptAuthTestToken,
					socksMode:         strings.HasPrefix(transport, "socks"),
					turnMode:          transport == "socks-turn",
					dialTCP:           func(ctx context.Context, _ string) (net.Conn, error) { return noDial(ctx) },
					dialSocksRemoteFn: noDial,
				}
				if s.relayToken() == "" || s.tokenGate() == "" {
					t.Fatal("test requires an armed relay")
				}

				initial, remote := net.Pipe()
				defer initial.Close()
				defer remote.Close()
				wire := &reviveBatchConn{Conn: remote, remaining: 2}
				leg := newInboundFramedSession(initial, wire)
				var session adoptableSession = leg
				var turn *framedSession
				if s.turnMode {
					turn = newFramedSession(initial, wire)
					session = turn
				}
				s.registerInboundAdoption(session, []byte(advRemoteRequest("INVITE", "z9hG4bK-inv1", "adopt-1", 1)))
				if s.lookupAdoptedSession([]byte(tc.frame)) != session {
					t.Fatal("fixture did not select the existing session")
				}

				// The handler reads exactly the supplied frame, then EOF.
				local, other := net.Pipe()
				defer local.Close()
				other.Close()
				client := &replayConn{Conn: local, pre: []byte(tc.frame)}
				handle := s.handleSocksConnection
				switch transport {
				case "tcp":
					handle = s.handleTcpConnection
				case "tls":
					handle = s.handleTlsConnection
				}
				handle(ctx, client, "127.0.0.1:5060")
				if dials.Load() != 0 || ctx.Err() != nil || session.isClosed() {
					t.Fatalf("dials=%d context=%v closed=%t", dials.Load(), ctx.Err(), session.isClosed())
				}
				if tc.owner != peerForeign && len(client.pre) != 0 {
					t.Fatal("handler never read the matched frame")
				}
				// Both session types allocate their adopted map on the first
				// adoption. Detach removes the entry but retains the map, so
				// even a transient adoption followed by refusal is observable.
				adopted := leg.adopted != nil
				if turn != nil {
					adopted = turn.adopted != nil
				}
				if adopted != tc.allow || len(wire.got) != map[bool]int{true: 1}[tc.allow] {
					t.Fatalf("adopted=%t writes=%d want allowed=%t", adopted, len(wire.got), tc.allow)
				}
				if tc.allow && (!bytes.HasPrefix(wire.got[0], []byte(strings.SplitN(tc.frame, " ", 2)[0])) ||
					bytes.Contains(wire.got[0], []byte(";xev="))) {
					t.Fatal("wrong frame or unstripped token")
				}
			})
		}
	}
}
