//go:build linux || android

package tsbridge

import (
	"fmt"
	"net"
	"syscall"

	"golang.org/x/sys/unix"
)

// productionPeerIsOwnProcess on Linux/Android implements the
// /proc inode ownership check (peer_inode.go) against the real
// kernel tables: /proc/net/tcp{,6} (falling back to
// /proc/self/net/tcp{,6}) and /proc/self/fd. /proc/self/fd is
// always readable by this process itself (hidepid hides other
// pids, never self); /proc/net readability for an Android app
// process still needs a device probe (see FINDINGS) — the
// /proc/self/net fallback exists for exactly that case, and any
// unreadable/missing result fails closed in relayPeerUIDRefused.
func productionPeerIsOwnProcess(conn net.Conn) bool {
	return peerIsOwnProcessFromProc(conn, procNetTCPPaths, procNetTCP6Paths, procSelfFDPath)
}

// productionPeerCredUID returns the peer UID from SO_PEERCRED on the
// connection's fd. On Android arm64 struct ucred is
// pid_t,uid_t,gid_t (12 bytes), matching x/sys/unix.Ucred.
//
// The fd is obtained via SyscallConn().Control(), NOT File(): File()
// dups the fd and puts the socket in blocking mode, which silently
// breaks the Go poller's read deadlines (proven in development:
// TestIdleConnectionDialsAfterPeekGrace hung deterministically with
// a File()-based read, because peekFirstFrame's 30ms deadline never
// fires on a blocking fd). SyscallConn leaves fd mode untouched.
//
// The kernel only records peer credentials for AF_UNIX sockets, so
// on TCP/UDP GetsockoptUcred succeeds but reports uid=4294967295
// (-1); that sentinel is reported as errPeerCredUnavailable (see
// peer_cred.go). A conn without SyscallConn (net.Pipe, wrappers in
// tests) likewise reports errPeerCredUnavailable. Genuine failures
// (SyscallConn/Control/getsockopt error) are returned as errors so
// the caller refuses. A TLS-wrapped conn is unwrapped first.
func productionPeerCredUID(conn net.Conn) (int, error) {
	if conn == nil {
		return 0, errPeerCredUnavailable
	}
	raw := conn
	if unwrapped, ok := any(raw).(interface{ NetConn() net.Conn }); ok && unwrapped.NetConn() != nil {
		raw = unwrapped.NetConn()
	}
	sc, ok := any(raw).(interface {
		SyscallConn() (syscall.RawConn, error)
	})
	if !ok {
		return 0, errPeerCredUnavailable
	}
	rawConn, err := sc.SyscallConn()
	if err != nil {
		return 0, fmt.Errorf("peer creds: SyscallConn: %w", err)
	}
	var ucred *unix.Ucred
	var getErr error
	cerr := rawConn.Control(func(fd uintptr) {
		ucred, getErr = unix.GetsockoptUcred(int(fd), unix.SOL_SOCKET, unix.SO_PEERCRED)
	})
	if cerr != nil {
		return 0, fmt.Errorf("peer creds: fd control: %w", cerr)
	}
	if getErr != nil {
		return 0, fmt.Errorf("peer creds: SO_PEERCRED: %w", getErr)
	}
	if ucred == nil || ucred.Uid == ^uint32(0) {
		return 0, errPeerCredUnavailable
	}
	return int(ucred.Uid), nil
}
