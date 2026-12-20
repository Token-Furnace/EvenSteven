package tsbridge

import (
	"errors"
	"fmt"
	"net"
	"os"
	"sync"
)

// --- Loopback peer gate (issue #491 v2) ---
//
// peerIsLoopback only proves the caller is on this host; any local
// process (another Android app, `adb shell` UID 2000) passes it. For
// the TCP legs (plaintext TCP, TLS-terminating, SOCKS/SOCKS+TURN) the
// bridge therefore additionally requires proof that the dialer is
// this very process before a single byte is read from the
// connection, let alone forwarded or used to dial an upstream leg.
// The check runs in each accept loop and again at the top of each
// handler, so direct handler calls get the same gate.
//
// Kernel reality check (verified on Linux and against the Android
// ACK android14-6.1 / android16-6.12 sources): SO_PEERCRED
// credentials are recorded only for AF_UNIX sockets. The generic
// handler (net/core/sock.c, cred_to_ucred) fills uid/gid with -1
// when sk_peer_cred is NULL, and nothing in the TCP/UDP paths ever
// sets sk_peer_cred (only net/unix/af_unix.c does). getsockopt
// therefore returns pid=0, uid=4294967295 on every real TCP/UDP
// socket; it does not return the peer's UID and does not error.
// v1 classified that sentinel as "allow" — which left the gate
// open for every real TCP connection. v2 makes the /proc inode
// ownership check (peer_inode.go) the primary decision and treats
// SO_PEERCRED only as an additional signal:
//
//   - cred obtained, UID != own UID: REFUSE (even if the inode
//     check would pass — impossible for a genuine same-process
//     dialer, so this is defense in depth against a future kernel
//     or wrapper that fabricates one signal without the other).
//   - cred obtained, UID == own UID: NOT sufficient alone; the
//     inode check still decides (a same-UID foreign process is
//     still foreign).
//   - cred lookup errored (getsockopt/SyscallConn failure): REFUSE
//     (fail-closed).
//   - errPeerCredUnavailable (TCP/UDP SO_PEERCRED sentinel, the
//     normal case on Linux/Android): the inode check decides.
//   - inode check: accept iff the CLIENT-side socket's inode
//     (see peer_inode.go for why the client orientation is the
//     discriminator) is in this process's own fd table. Not
//     found / not own / unreadable tables: REFUSE (fail-closed).
//
// Legitimate peers always pass: the engine leg is in-process
// (gomobile AAR loaded into the app process, liblinphone/baresip
// likewise in-process JNI — there is no android:process engine
// component in this repo), so its client socket is in our fd
// table. Foreign apps/shell never pass: their client socket
// inode is in their fd table, not ours. If a future build moved
// an engine to a separate process, this gate would (fail-closed)
// refuse its legitimate connections and would have to be revisited
// — see FINDINGS for the repo evidence behind the in-process
// assumption.
//
// UDP legs are unchanged: SO_PEERCRED cannot gate packet sources
// either (and the inode table gives no per-packet peer socket),
// so UDP keeps its SDP/token-bound source logic plus the
// one-shot unverified-source note in sip_relay.go.

// errPeerCredUnavailable marks "the kernel records no peer
// credential for this socket" (TCP/UDP SO_PEERCRED sentinel) and
// "this conn exposes no fd" outcomes, as opposed to a genuine
// lookup failure.
var errPeerCredUnavailable = errors.New("peer credentials unavailable for socket type")

// peerCredUID is the test seam for the SO_PEERCRED signal:
// production uses productionPeerCredUID (SO_PEERCRED via
// golang.org/x/sys/unix); tests replace it with a fake returning
// same/foreign/error/sentinel creds.
var peerCredUID func(conn net.Conn) (int, error) = productionPeerCredUID

// peerOwnProcessCheck is the test seam for the /proc inode
// ownership check: production uses productionPeerIsOwnProcess;
// tests replace it to exercise handler/decision logic without a
// real socket in the fd table (see also the TestMain shim in
// peer_cred_test.go for pre-existing net.Pipe handler tests).
var peerOwnProcessCheck func(conn net.Conn) bool = productionPeerIsOwnProcess

// peerIsOwnProcess reports whether conn's dialer is this process,
// via the /proc inode ownership check (peer_inode.go).
func peerIsOwnProcess(conn net.Conn) bool {
	if peerOwnProcessCheck == nil {
		return false
	}
	return peerOwnProcessCheck(conn)
}

var peerInodeRefusedOnce sync.Once

// relayPeerUIDRefused reports whether a loopback client connection
// must be closed before any frame is read or forwarded and before
// any upstream leg is dialed. Despite the historical name it now
// enforces both signals (#491 v2): peer credentials (when the
// kernel provides real ones) and — primarily — /proc inode
// ownership. See the block comment above.
func relayPeerUIDRefused(conn net.Conn) bool {
	uid, err := peerCredUID(conn)
	if err != nil {
		if !errors.Is(err, errPeerCredUnavailable) {
			emitLog(fmt.Sprintf("SIP relay rejected peer: peer-cred lookup failed remote=%s err=%v", remoteAddrString(conn), err))
			return true
		}
		// Sentinel (normal TCP case): inode check below decides.
	} else if uid != os.Getuid() {
		emitLog(fmt.Sprintf("SIP relay rejected foreign peer UID remote=%s peerUID=%d ownUID=%d", remoteAddrString(conn), uid, os.Getuid()))
		return true
	}
	if !peerIsOwnProcess(conn) {
		peerInodeRefusedOnce.Do(func() {
			emitLog(fmt.Sprintf("SIP relay rejected peer: /proc inode ownership check failed (not same process or table unreadable; fail-closed, #491) localPort=%d", localPortOf(conn)))
		})
		return true
	}
	return false
}
