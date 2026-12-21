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

// productionPeerOwnership on non-Linux/Android platforms: there
// is no netlink inet_diag and no /proc/net/tcp table to consult,
// so ownership is unverifiable (the gate accepts on the token
// gate only). The bridge targets Linux/Android (gomobile AAR);
// CI runs its Go tests on Linux. See peer_cred.go.
func productionPeerOwnership(_ net.Conn) (peerOwnership, string) {
	ownership, source, _ := productionPeerOwnershipDetailed(nil)
	return ownership, source
}

func productionPeerOwnershipDetailed(_ net.Conn) (peerOwnership, string, string) {
	return peerUnverifiable, "", "netlink inet_diag: unavailable on this platform; proc: unavailable on this platform"
}

// productionPeerIsOwnProcess on non-Linux/Android platforms: the
// boolean projection of unverifiable is false (not proven own).
// The gate uses the three-valued check instead.
func productionPeerIsOwnProcess(_ net.Conn) bool {
	return false
}
