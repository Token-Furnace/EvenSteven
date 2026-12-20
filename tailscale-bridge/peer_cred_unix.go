//go:build linux || android

package tsbridge

import (
	"fmt"
	"net"
	"strings"
	"syscall"

	"golang.org/x/sys/unix"
)

// productionPeerOwnership on Linux/Android implements the
// three-valued inode ownership check in lookup order:
// (a) netlink inet_diag dump (peer_netlink.go), (b) /proc/net/tcp{,6},
// (c) /proc/self/net/tcp{,6} (peer_inode.go), each compared
// against /proc/self/fd. On Android the app UID cannot read
// either /proc spelling (proven on emu5594) and /proc/self/fd
// stays readable by self; netlink is the remaining hope, and if
// it is denied too the result is unverifiable (the gate then
// accepts on the token gate only — see peer_cred.go).
func productionPeerOwnership(conn net.Conn) (peerOwnership, string) {
	ownership, source, _ := productionPeerOwnershipDetailed(conn)
	return ownership, source
}

func productionPeerOwnershipDetailed(conn net.Conn) (peerOwnership, string, string) {
	local, remote, ok := tcpConnAddrs(conn)
	if !ok {
		return peerUnverifiable, "", "netlink: conn has no TCP addresses; proc: conn has no TCP addresses"
	}
	var attempts []string
	// (a) Netlink inet_diag dump, client orientation.
	if inode, found, err := lookupClientInodeNetlink(remote.IP, remote.Port, local.IP, local.Port); err == nil && found {
		own, fdReadable := ownSocketInodesFromReadable(procSelfFDPath)
		return peerOwnershipForInode(inode, own, fdReadable), "netlink inet_diag", fmt.Sprintf("netlink inet_diag: found inode %s", inode)
	} else if err != nil {
		attempts = append(attempts, fmt.Sprintf("netlink inet_diag: %v", err))
	} else {
		attempts = append(attempts, "netlink inet_diag: not-found")
	}
	// (b)+(c) /proc tables, in order.
	ownership, source, procDetail := peerOwnershipFromProcDetailed(conn, procNetTCPPaths, procNetTCP6Paths, procSelfFDPath)
	if ownership != peerUnverifiable {
		return ownership, source, strings.Join(append(attempts, procDetail), "; ")
	}
	attempts = append(attempts, procDetail)
	return peerUnverifiable, "", strings.Join(attempts, "; ")
}

// productionPeerIsOwnProcess is the boolean (verified-own only)
// projection kept for existing callers/tests. The gate uses the
// three-valued productionPeerOwnership instead.
func productionPeerIsOwnProcess(conn net.Conn) bool {
	ownership, _ := productionPeerOwnership(conn)
	return ownership == peerOwn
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
