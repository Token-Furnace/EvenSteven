//go:build !(linux || android)

package tsbridge

import "net"

// productionPeerCredUID on non-Linux/Android platforms: no
// SO_PEERCRED peer-UID source is assumed, so the caller treats
// this as the sentinel (errPeerCredUnavailable) and lets the
// inode check decide. See peer_cred.go.
func productionPeerCredUID(_ net.Conn) (int, error) {
	return 0, errPeerCredUnavailable
}

// productionPeerIsOwnProcess on non-Linux/Android platforms:
// there is no /proc/net/tcp table to consult, so the inode check
// cannot prove same-process ownership and fails closed (refuse).
// The bridge targets Linux/Android (gomobile AAR); CI runs its Go
// tests on Linux. See peer_cred.go / peer_inode.go.
func productionPeerIsOwnProcess(_ net.Conn) bool {
	return false
}
