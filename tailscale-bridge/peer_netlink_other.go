//go:build !(linux || android)

package tsbridge

import (
	"errors"
	"net"
)

// lookupClientInodeNetlink on non-Linux/Android platforms: there is
// no NETLINK_INET_DIAG, so the lookup is simply unavailable and the
// caller falls through to /proc (also unavailable there) and then
// to the unverifiable path. See peer_netlink.go / peer_cred.go.
func lookupClientInodeNetlink(_ net.IP, _ int, _ net.IP, _ int) (string, bool, error) {
	return "", false, errors.New("netlink inet_diag unavailable on this platform")
}
