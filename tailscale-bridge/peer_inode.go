package tsbridge

import (
	"encoding/hex"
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
// peerIsOwnProcess therefore looks up the CLIENT endpoint's inode in
// /proc/net/tcp (or tcp6) and requires it to be present in
// /proc/self/fd.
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
// Fail-closed: any unreadable table, missing entry, non-ESTABLISHED
// state, or inode absent from our fd table refuses the connection.

// procNetTCPPaths / procNetTCP6Paths are tried in order. The first
// path is the kernel-global table; the /proc/self/net fallback
// names the same network-namespace table through our own pid
// directory, which stays readable by this process itself even
// under hidepid / SELinux policies that deny other pids' (or the
// global) /proc/net entries to an app process. Whether Android's
// untrusted_app domain may read either path must still be probed
// on a device (see FINDINGS); both are attempted so a denial on
// one does not decide the outcome.
var (
	procNetTCPPaths  = []string{"/proc/net/tcp", "/proc/self/net/tcp"}
	procNetTCP6Paths = []string{"/proc/net/tcp6", "/proc/self/net/tcp6"}
	procSelfFDPath   = "/proc/self/fd"
)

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
// skipped individually; a directory that cannot be listed at all
// yields an empty set (caller fails closed).
func ownSocketInodesFrom(fdDir string) map[string]bool {
	own := make(map[string]bool)
	entries, err := os.ReadDir(fdDir)
	if err != nil {
		return own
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
	return own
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

func readFirstReadable(paths []string) ([]byte, bool) {
	for _, p := range paths {
		data, err := os.ReadFile(p)
		if err == nil {
			return data, true
		}
	}
	return nil, false
}

// peerIsOwnProcessFromProc is the injectable core of
// productionPeerIsOwnProcess: paths are the proc tables and the
// fd directory to consult. It expects conn to be the ACCEPTED
// (server-side) connection — LocalAddr is our listener,
// RemoteAddr is the dialer — and verifies that the CLIENT-side
// socket entry (local = RemoteAddr, remote = LocalAddr) carries
// an inode owned by this process. See the file header for why
// the client orientation, not the server orientation, is the
// discriminator.
func peerIsOwnProcessFromProc(conn net.Conn, tcpPaths, tcp6Paths []string, fdDir string) bool {
	local, remote, ok := tcpConnAddrs(conn)
	if !ok {
		return false
	}
	// Listeners in this package are tcp4 127.0.0.1; a v6 endpoint
	// on either side selects the tcp6 table.
	paths := tcpPaths
	if (local.IP != nil && local.IP.To4() == nil) || (remote.IP != nil && remote.IP.To4() == nil) {
		paths = tcp6Paths
	}
	data, readable := readFirstReadable(paths)
	if !readable {
		return false
	}
	// Client endpoint is the dialer's socket.
	inode, found := parseProcNetTCP(data, remote.IP, remote.Port, local.IP, local.Port)
	if !found {
		return false
	}
	return ownSocketInodesFrom(fdDir)[inode]
}
