package tsbridge

import (
	"encoding/hex"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"strconv"
	"strings"
)

// --- /proc socket-inode ownership check (issue #491 v2) ---
//
// SO_PEERCRED cannot identify a TCP peer on Linux/Android (kernel
// records peer credentials only for AF_UNIX sockets; TCP always
// returns the pid=0/uid=-1 sentinel — see peer_cred.go). The primary
// TCP-leg check is therefore socket ownership:
//
//   - The legitimate engine leg is in-process (gomobile AAR loaded
//     into the app process; liblinphone/baresip likewise in-process
//     — no android:process component exists in this repo). Its
//     client socket is one of OUR fds.
//   - A foreign app / adb shell dialer holds its client socket in
//     ITS process, so that socket's inode is never in our fd table.
//
// The gate therefore looks up the CLIENT endpoint's inode — first
// via the netlink inet_diag dump (peer_netlink.go), then in
// /proc/net/tcp{,6}, then in /proc/self/net/tcp{,6} — and compares
// it with /proc/self/fd. The result is three-valued
// (peerOwnership, below): verified-own, verified-foreign, or
// unverifiable. Only verified-foreign (or a real foreign
// SO_PEERCRED UID, see peer_cred.go) refuses; unverifiable
// accepts with a one-shot log — on Android the app UID cannot
// read either /proc table (proven on emu5594), so the fail-closed
// #646 posture refused every legitimate relay leg there, and
// unverifiable restores the pre-#646 token-gate posture ONLY
// where socket ownership cannot be established at all. A found
// inode that is not ours is still a hard refusal on every path.
//
// Orientation matters (verified live, see FINDINGS): an accepted
// connection has two /proc/net/tcp entries — the SERVER-side socket
// (local = listener addr:port, remote = client addr:port) and the
// CLIENT-side socket (local = client addr:port, remote = listener
// addr:port). The server-side inode is the accepted socket, which
// accept() put in OUR fd table regardless of who dialed — matching
// it would accept every foreign dialer. The client-side inode is
// the discriminator: same-process dialer -> inode in our fd set;
// foreign dialer -> inode absent. This file deliberately queries
// the client-side orientation.
//
// Races: the accepted connection is live for the whole check and
// its client socket must stay open for the connection to carry
// frames, so the client inode is stable while it is looked up.
// Inode-keyed (not pid-keyed), so pid reuse is irrelevant.
//
// Decision: a found client inode in our fd table is
// verified-own; a found client inode not in our (readable) fd
// table is verified-foreign; every lookup failing (denied,
// unreadable, not found) or the fd table itself being unreadable
// is unverifiable. relayPeerUIDRefused (peer_cred.go) refuses
// only verified-foreign (plus real foreign peer creds).

// procNetTCPPaths / procNetTCP6Paths are tried in lookup order
// after netlink: (b) /proc/net/tcp{,6} (kernel-global table),
// then (c) /proc/self/net/tcp{,6} (same netns table through our
// own pid directory). On Android both are denied to the app UID
// (proven on emu5594), so (c) is a belt-and-braces fallback for
// policies that deny only one spelling; a denial or empty result
// on one path never decides the outcome by itself — all paths
// are attempted before the peer is called unverifiable.
var (
	procNetTCPPaths  = []string{"/proc/net/tcp", "/proc/self/net/tcp"}
	procNetTCP6Paths = []string{"/proc/net/tcp6", "/proc/self/net/tcp6"}
	procSelfFDPath   = "/proc/self/fd"
)

// peerOwnership is the three-valued result of the socket-inode
// ownership check. The zero value is the safe-to-log default
// (unverifiable), never "own".
type peerOwnership int

const (
	// peerUnverifiable: no lookup path could establish the
	// client socket's inode (netlink and every /proc table
	// errored/denied/not-found, the fd table was unreadable, or
	// the conn has no TCP addresses). The gate ACCEPTS
	// (token gate only) — refusing here is what broke Android.
	peerUnverifiable peerOwnership = iota
	// peerOwn: the client socket's inode was found and is in
	// our own fd table (verified-own).
	peerOwn
	// peerForeign: the client socket's inode was found and is
	// NOT in our (readable) fd table (verified-foreign). The
	// gate refuses.
	peerForeign
)

func (o peerOwnership) String() string {
	switch o {
	case peerOwn:
		return "verified-own"
	case peerForeign:
		return "verified-foreign"
	default:
		return "unverifiable"
	}
}

// peerOwnershipForInode classifies one found inode against this
// process's fd set. An unreadable fd directory makes the result
// unverifiable, not foreign: "not in a set we could not read"
// proves nothing about the dialer.
func peerOwnershipForInode(inode string, own map[string]bool, fdReadable bool) peerOwnership {
	if !fdReadable {
		return peerUnverifiable
	}
	if own[inode] {
		return peerOwn
	}
	return peerForeign
}

// tcpConnAddrs unwraps a (possibly TLS-wrapped) conn one NetConn
// level like productionPeerCredUID, then requires both addresses
// to be concrete *net.TCPAddr. A net.Pipe conn (PipeAddr) or any
// other non-TCP conn reports ok=false. Production handlers only
// ever receive accepted *net.TCPConn values, so ok=false in
// production means a non-TCP conn was handed to the gate and must
// be refused; test-only handling of Pipe fakes lives in
// peer_cred_test.go's TestMain.
func tcpConnAddrs(conn net.Conn) (local, remote *net.TCPAddr, ok bool) {
	if conn == nil {
		return nil, nil, false
	}
	raw := conn
	if unwrapped, ok := any(raw).(interface{ NetConn() net.Conn }); ok && unwrapped.NetConn() != nil {
		raw = unwrapped.NetConn()
	}
	local, lok := raw.LocalAddr().(*net.TCPAddr)
	remote, rok := raw.RemoteAddr().(*net.TCPAddr)
	if !lok || !rok || local == nil || remote == nil {
		return nil, nil, false
	}
	return local, remote, true
}

// localPortOf returns our listener port for a TCP conn, or -1
// when the conn has no TCP addresses. Used only for log lines
// (port is fine to log; no peer address is added by this gate).
func localPortOf(conn net.Conn) int {
	if local, _, ok := tcpConnAddrs(conn); ok {
		return local.Port
	}
	return -1
}

// decodeProcIPHex decodes one hex IP column from /proc/net/tcp{,6}
// ("0100007F" for 127.0.0.1, 32 hex chars for an IPv6 address) and
// returns the candidate interpretations: the kernel prints each
// 32-bit word in host byte order, so reversing the bytes within
// each 4-byte word yields the address on little-endian kernels
// (Linux/Android arm64 and x86_64 both verified live, including
// ::1 in tcp6); the direct byte order is kept as a second
// candidate so a big-endian kernel still matches. Matching either
// candidate against the conn's expected address is unambiguous in
// practice because the ports and inode must also match.
func decodeProcIPHex(hexIP string) []net.IP {
	raw, err := hex.DecodeString(hexIP)
	if err != nil || (len(raw) != 4 && len(raw) != 16) {
		return nil
	}
	perWord := make([]byte, len(raw))
	for i := 0; i+4 <= len(raw); i += 4 {
		perWord[i] = raw[i+3]
		perWord[i+1] = raw[i+2]
		perWord[i+2] = raw[i+1]
		perWord[i+3] = raw[i]
	}
	out := []net.IP{net.IP(perWord)}
	if !ipBytesEqual(perWord, raw) {
		out = append(out, net.IP(append([]byte(nil), raw...)))
	}
	return out
}

func ipBytesEqual(a, b []byte) bool {
	if len(a) != len(b) {
		return false
	}
	for i := range a {
		if a[i] != b[i] {
			return false
		}
	}
	return true
}

// ipMatchesProc reports whether got is one of the proc-hex
// candidates for want, comparing in the 4-byte form for IPv4 and
// the 16-byte form for IPv6 (a v4-mapped v6 want matches its v4
// form too).
func ipMatchesProc(candidates []net.IP, want net.IP) bool {
	if want == nil {
		return false
	}
	for _, c := range candidates {
		if c.Equal(want) {
			return true
		}
		if v4 := want.To4(); v4 != nil && len(c) == 16 && c.To4() != nil && c.To4().Equal(v4) {
			return true
		}
	}
	return false
}

// parseProcNetTCP scans one /proc/net/tcp{,6} table (already read)
// for an ESTABLISHED (state 01) entry whose local endpoint is
// wantLocalIP:wantLocalPort and remote endpoint is
// wantRemoteIP:wantRemotePort, returning that entry's inode
// (field 10, 1-based). Malformed lines are skipped, never fatal.
func parseProcNetTCP(data []byte, wantLocalIP net.IP, wantLocalPort int, wantRemoteIP net.IP, wantRemotePort int) (string, bool) {
	lines := strings.Split(string(data), "\n")
	for _, line := range lines {
		fields := strings.Fields(line)
		// Header ("sl local_address ...") and short lines skip.
		// Fields: 0 sl, 1 local_address, 2 rem_address, 3 st,
		// 4 tx_queue:rx_queue, 5 tr:tm_when, 6 retrnsmt,
		// 7 uid, 8 timeout, 9 inode, ...
		if len(fields) < 10 || fields[3] != "01" {
			continue
		}
		lHexIP, lHexPort, lok := strings.Cut(fields[1], ":")
		rHexIP, rHexPort, rok := strings.Cut(fields[2], ":")
		if !lok || !rok {
			continue
		}
		lport, err1 := strconv.ParseUint(lHexPort, 16, 32)
		rport, err2 := strconv.ParseUint(rHexPort, 16, 32)
		if err1 != nil || err2 != nil {
			continue
		}
		if int(lport) != wantLocalPort || int(rport) != wantRemotePort {
			continue
		}
		if !ipMatchesProc(decodeProcIPHex(lHexIP), wantLocalIP) {
			continue
		}
		if !ipMatchesProc(decodeProcIPHex(rHexIP), wantRemoteIP) {
			continue
		}
		inode := fields[9]
		if inode == "" || inode == "0" {
			continue
		}
		return inode, true
	}
	return "", false
}

// ownSocketInodesFrom collects the socket inodes owned by this
// process by readlink-ing every entry of fdDir (normally
// /proc/self/fd). Entries that vanish or cannot be read are
// skipped individually; readable=false when the directory itself
// cannot be listed at all (callers must not treat an empty set
// from an unreadable directory as proof of foreign ownership).
func ownSocketInodesFrom(fdDir string) map[string]bool {
	own, _ := ownSocketInodesFromReadable(fdDir)
	return own
}

func ownSocketInodesFromReadable(fdDir string) (map[string]bool, bool) {
	own := make(map[string]bool)
	entries, err := os.ReadDir(fdDir)
	if err != nil {
		return own, false
	}
	for _, e := range entries {
		target, err := os.Readlink(filepath.Join(fdDir, e.Name()))
		if err != nil {
			continue
		}
		if inode, ok := parseSocketInodeLink(target); ok {
			own[inode] = true
		}
	}
	return own, true
}

func parseSocketInodeLink(target string) (string, bool) {
	if !strings.HasPrefix(target, "socket:[") || !strings.HasSuffix(target, "]") {
		return "", false
	}
	inode := strings.TrimSuffix(strings.TrimPrefix(target, "socket:["), "]")
	if inode == "" {
		return "", false
	}
	for _, ch := range inode {
		if ch < '0' || ch > '9' {
			return "", false
		}
	}
	return inode, true
}

// peerOwnershipFromProcDetailed is the injectable /proc core of
// the ownership check: paths are the proc tables (in lookup
// order; production passes /proc/net/tcp{,6} then
// /proc/self/net/tcp{,6}) and the fd directory to consult. It
// expects conn to be the ACCEPTED (server-side) connection —
// LocalAddr is our listener, RemoteAddr is the dialer — and
// looks up the CLIENT-side socket entry (local = RemoteAddr,
// remote = LocalAddr). See the file header for why the client
// orientation, not the server orientation, is the discriminator.
//
// Returns the three-valued ownership, the path that supplied the
// inode ("" when none did), and a short per-path attempt summary
// for logs/probe detail. Every path is tried: a readable table
// without the entry does not stop the next spelling from being
// consulted. No inode found anywhere -> unverifiable.
func peerOwnershipFromProcDetailed(conn net.Conn, tcpPaths, tcp6Paths []string, fdDir string) (peerOwnership, string, string) {
	local, remote, ok := tcpConnAddrs(conn)
	if !ok {
		return peerUnverifiable, "", "proc: conn has no TCP addresses"
	}
	// Listeners in this package are tcp4 127.0.0.1; a v6 endpoint
	// on either side selects the tcp6 table.
	paths := tcpPaths
	if (local.IP != nil && local.IP.To4() == nil) || (remote.IP != nil && remote.IP.To4() == nil) {
		paths = tcp6Paths
	}
	own, fdReadable := ownSocketInodesFromReadable(fdDir)
	var attempts []string
	for _, p := range paths {
		data, err := os.ReadFile(p)
		if err != nil {
			attempts = append(attempts, fmt.Sprintf("%s: %v", p, err))
			continue
		}
		// Client endpoint is the dialer's socket.
		inode, found := parseProcNetTCP(data, remote.IP, remote.Port, local.IP, local.Port)
		if !found {
			attempts = append(attempts, fmt.Sprintf("%s: not-found", p))
			continue
		}
		return peerOwnershipForInode(inode, own, fdReadable), p, fmt.Sprintf("%s: found inode %s", p, inode)
	}
	return peerUnverifiable, "", strings.Join(attempts, "; ")
}

// peerIsOwnProcessFromProc is the boolean projection of the
// three-valued /proc core, kept for existing callers/tests:
// true only for verified-own. Note the gate
// (relayPeerUIDRefused) does NOT use this projection — it must
// distinguish verified-foreign (refuse) from unverifiable
// (accept, token gate only).
func peerIsOwnProcessFromProc(conn net.Conn, tcpPaths, tcp6Paths []string, fdDir string) bool {
	ownership, _, _ := peerOwnershipFromProcDetailed(conn, tcpPaths, tcp6Paths, fdDir)
	return ownership == peerOwn
}
