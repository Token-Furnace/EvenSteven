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
//   - inode check (#491 Android follow-up): three-valued lookup
//     (netlink inet_diag dump, then /proc/net/tcp{,6}, then
//     /proc/self/net/tcp{,6} — peer_inode.go / peer_netlink.go).
//     Verified-own (client inode in our fd table): accept.
//     Verified-foreign (client inode found, not in our readable
//     fd table): REFUSE, always — including when the peer cred
//     is same-UID. Unverifiable (every lookup errored, was
//     denied, or found nothing): ACCEPT with a one-shot log
//     ("peer check unverifiable ... token gate only"). This is
//     the Android path: the app UID cannot read /proc/net/tcp
//     nor /proc/self/net/tcp (proven on emu5594), and if the
//     netlink dump is denied to untrusted_app too, refusing
//     would (as #646 did) break every legitimate TCP relay leg.
//     Unverifiable never refuses; only a positively identified
//     foreign peer (foreign inode or real foreign UID) does.
//
// Legitimate peers pass on every platform where ownership is
// verifiable: the engine leg is in-process (gomobile AAR loaded
// into the app process, liblinphone/baresip likewise in-process
// JNI — there is no android:process engine component in this
// repo), so its client socket is in our fd table. Where
// ownership is not verifiable at all (Android app UID vs /proc,
// possibly vs netlink too) legitimate peers pass via the
// unverifiable/token-gate posture instead of being refused.
// Foreign apps/shell still never pass where verification works:
// their client socket inode is in their fd table, not ours. If a
// future build moved an engine to a separate process, this gate
// would refuse its (verified-foreign) connections where
// verification works and would have to be revisited — see
// FINDINGS for the repo evidence behind the in-process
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

// peerOwnershipCheck is the test seam for the three-valued
// socket-inode ownership check: production uses
// productionPeerOwnership (netlink inet_diag, then /proc);
// tests replace it to exercise the decision matrix without a
// real socket in the fd table. peerOwnProcessCheck is retained
// as the boolean (verified-own only) projection seam used by
// pre-existing tests/helpers; productionPeerOwnership is the
// gate's path.
var peerOwnershipCheck func(conn net.Conn) (peerOwnership, string) = productionPeerOwnership

var peerOwnProcessCheck func(conn net.Conn) bool = func(conn net.Conn) bool {
	ownership, _ := peerOwnershipOf(conn)
	return ownership == peerOwn
}

// peerOwnershipOf runs the three-valued ownership check via the
// seam, returning (unverifiable, "") when the seam is unset
// (never own, never foreign — the gate then applies the
// unverifiable/token-gate posture).
func peerOwnershipOf(conn net.Conn) (peerOwnership, string) {
	if peerOwnershipCheck == nil {
		return peerUnverifiable, ""
	}
	return peerOwnershipCheck(conn)
}

// peerIsOwnProcess reports whether conn's dialer is verified to
// be this process (peerOwn only). It is the boolean projection
// for callers/tests that need "proven own"; the gate itself uses
// the three-valued peerOwnershipOf because unverifiable must
// accept while verified-foreign must refuse.
func peerIsOwnProcess(conn net.Conn) bool {
	if peerOwnProcessCheck == nil {
		return false
	}
	return peerOwnProcessCheck(conn)
}

var peerInodeRefusedOnce sync.Once
var peerUnverifiableOnce sync.Once

// PeerProbeResult is the string form of a production ownership
// check, for the on-device diagnostic in cmd/peerprobe.
type PeerProbeResult struct {
	// Result is "verified-own", "verified-foreign", or
	// "unverifiable".
	Result string
	// Source names the lookup path that supplied the inode
	// ("netlink inet_diag", a /proc path, or "").
	Source string
	// Detail summarises every lookup attempt.
	Detail string
}

// PeerOwnershipProbe runs the production three-valued ownership
// check against conn (an accepted server-side TCP conn).
// Exported only so the probe binary can reuse the exact
// production lookup; the relay gate itself uses peerOwnershipOf.
// A struct return (rather than multiple values) keeps this
// gomobile-bindable.
func PeerOwnershipProbe(conn net.Conn) PeerProbeResult {
	ownership, src, det := productionPeerOwnershipDetailed(conn)
	return PeerProbeResult{Result: ownership.String(), Source: src, Detail: det}
}

// relayPeerUIDRefused reports whether a loopback client connection
// must be closed before any frame is read or forwarded and before
// any upstream leg is dialed. Despite the historical name it now
// enforces both signals (#491 v2 + Android follow-up): peer
// credentials (when the kernel provides real ones) and —
// primarily — the three-valued socket-inode ownership check.
// See the block comment above.
//
// Decision matrix (cred signal x inode signal):
//
//	real foreign UID          -> REFUSE (even if inode own/unverifiable)
//	cred lookup genuine error -> REFUSE (fail-closed; not the TCP sentinel)
//	same UID + verified-own   -> accept
//	same UID + verified-foreign -> REFUSE (same UID never bypasses inode)
//	same UID + unverifiable   -> accept (token gate only, one-shot log)
//	sentinel + verified-own   -> accept
//	sentinel + verified-foreign -> REFUSE
//	sentinel + unverifiable   -> accept (token gate only, one-shot log)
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
	ownership, source := peerOwnershipOf(conn)
	switch ownership {
	case peerOwn:
		return false
	case peerForeign:
		peerInodeRefusedOnce.Do(func() {
			emitLog(fmt.Sprintf("SIP relay rejected peer: socket-inode ownership check verified-foreign (client inode found via %s, not in own fd table; #491) localPort=%d", source, localPortOf(conn)))
		})
		return true
	default: // peerUnverifiable
		peerUnverifiableOnce.Do(func() {
			emitLog(fmt.Sprintf("peer check unverifiable: socket-inode lookup failed/denied/not-found on all paths (netlink inet_diag, /proc/net/tcp, /proc/self/net/tcp); accepting on token gate only (#491 Android) localPort=%d", localPortOf(conn)))
		})
		return false
	}
}
