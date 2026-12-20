//go:build linux || android

package tsbridge

import (
	"encoding/binary"
	"fmt"
	"net"
	"os"
	"time"

	"golang.org/x/sys/unix"
)

// --- Netlink inet_diag lookup for the TCP peer gate (issue #491) ---
//
// Why this exists: the /proc inode tables that peer_inode.go reads
// are denied to an Android app UID on emu5594 ("Permission denied"
// for both /proc/net/tcp and /proc/self/net/tcp, proven by the
// rc-transport lead; /proc/self/fd stays readable by self). The
// #646 gate therefore fail-closed every TCP relay leg on Android.
// The kernel's inet_diag dump interface over NETLINK_INET_DIAG is
// the remaining source for a socket's inode that does not go
// through /proc. Whether Android's untrusted_app SELinux domain
// may open/bind/dump on that socket is exactly what the on-device
// probe (cmd/peerprobe) decides; if it is also denied, the gate's
// caller treats the result as unverifiable (see peer_cred.go).
//
// Layouts below are copied from the kernel UAPI headers
// (linux/netlink.h, linux/sock_diag.h, linux/inet_diag.h) and were
// verified against /usr/include on the development host and
// against a live dump (see FINDINGS):
//
//   - NETLINK_INET_DIAG == NETLINK_SOCK_DIAG == 4; the dump
//     request type is SOCK_DIAG_BY_FAMILY == 20 (not
//     TCPDIAG_GETSOCK == 18, which is the single-socket lookup).
//   - struct nlmsghdr is 16 bytes: len/type/flags/seq/pid, all in
//     native byte order.
//   - The dump payload is struct inet_diag_req_v2 (56 bytes):
//     sdiag_family, sdiag_protocol, idiag_ext, pad, idiag_states
//     (native u32), then struct inet_diag_sockid (48 bytes):
//     idiag_sport/idiag_dport (__be16, network order),
//     idiag_src[4]/idiag_dst[4] (__be32 words; the address bytes
//     in network order, zero-padded for IPv4), idiag_if (native
//     u32, 0 = any), idiag_cookie[2] (native u32s;
//     INET_DIAG_NOCOOKIE == ~0U matches any cookie).
//   - Replies are multipart nlmsghdr messages of type
//     SOCK_DIAG_BY_FAMILY whose payload is struct inet_diag_msg
//     (72 bytes: 4-byte family/state/timer/retrans, the 48-byte
//     sockid, then native u32 expires/rqueue/wqueue/uid/inode),
//     terminated by NLMSG_DONE. NLMSG_ERROR carries a negative
//     errno as its first payload word. Messages are advanced by
//     NLMSG_ALIGN(4).
//   - Native byte order is little-endian on every Linux/Android
//     target this bridge ships for (arm64, x86_64); the code uses
//     binary.NativeEndian for the native fields so the wire
//     format follows the running kernel's ABI rather than a
//     hard-coded order.
//
// The request carries the CLIENT endpoint as the sockid (local =
// dialer's address:port, remote = our listener address:port) so
// the kernel filters the dump to (at most) the one socket that
// matters; see peer_inode.go for why the client orientation, not
// the accepted server-side socket, is the discriminator. We still
// re-match state/address/ports in code: a kernel is free to
// return more than the filter asked for (and the exact states
// bitmask encoding is avoided by requesting all states,
// 0xFFFFFFFF, and filtering for TCP_ESTABLISHED == 1 here).

const (
	netlinkInetDiag    = 4  // NETLINK_INET_DIAG == NETLINK_SOCK_DIAG (linux/netlink.h)
	sockDiagByFamily   = 20 // SOCK_DIAG_BY_FAMILY (linux/sock_diag.h)
	nlmFRequest        = 0x01
	nlmFDump           = 0x100 | 0x200 // NLM_F_ROOT|NLM_F_MATCH
	nlmsgDone          = 3
	nlmsgError         = 2
	nlmsgNoop          = 1
	nlmsgOverrun       = 4
	afInet             = 2
	afInet6            = 10
	ipprotoTCP         = 6
	tcpEstablished     = 1
	inetDiagStatesAll  = 0xFFFFFFFF
	inetDiagNoCookie   = 0xFFFFFFFF
	inetyDiagMsgMinLen = 72 // sizeof(struct inet_diag_msg)
	nlmsgHdrLen        = 16 // sizeof(struct nlmsghdr)
	inetDiagReqV2Len   = 56 // sizeof(struct inet_diag_req_v2)
)

// inetDiagMsg is the decoded subset of struct inet_diag_msg.
type inetDiagMsg struct {
	family uint8
	state  uint8
	sport  uint16
	dport  uint16
	src    net.IP
	dst    net.IP
	uid    uint32
	inode  uint32
}

// putSockidIP writes ip into a 16-byte inet_diag_sockid address
// slot in network byte order (IPv4 in the first 4 bytes, the rest
// zero, matching the kernel's __be32[4] layout).
func putSockidIP(dst []byte, ip net.IP) {
	for i := range dst {
		dst[i] = 0
	}
	if ip == nil {
		return
	}
	if v4 := ip.To4(); v4 != nil {
		copy(dst, v4)
		return
	}
	copy(dst, ip.To16())
}

// buildInetDiagDumpRequest builds one SOCK_DIAG_BY_FAMILY dump
// request (nlmsghdr + inet_diag_req_v2) filtered to the TCP
// socket whose local endpoint is clientIP:clientPort and remote
// endpoint is serverIP:serverPort, in any state (the caller
// filters for ESTABLISHED). Pure byte construction; the fixture
// tests pin it exactly.
func buildInetDiagDumpRequest(clientIP net.IP, clientPort int, serverIP net.IP, serverPort int, seq uint32) []byte {
	family := uint8(afInet)
	if clientIP != nil && clientIP.To4() == nil {
		family = afInet6
	}
	buf := make([]byte, nlmsgHdrLen+inetDiagReqV2Len)
	binary.NativeEndian.PutUint32(buf[0:4], uint32(len(buf)))
	binary.NativeEndian.PutUint16(buf[4:6], sockDiagByFamily)
	binary.NativeEndian.PutUint16(buf[6:8], nlmFRequest|nlmFDump)
	binary.NativeEndian.PutUint32(buf[8:12], seq)
	// buf[12:16] pid = 0 (kernel fills our port id; must be 0 or
	// the pid we bound with — see lookupClientInodeNetlink).

	req := buf[nlmsgHdrLen:]
	req[0] = family
	req[1] = ipprotoTCP
	req[2] = 0 // idiag_ext = 0 (no extensions wanted)
	req[3] = 0 // pad
	binary.NativeEndian.PutUint32(req[4:8], inetDiagStatesAll)
	binary.BigEndian.PutUint16(req[8:10], uint16(clientPort))
	binary.BigEndian.PutUint16(req[10:12], uint16(serverPort))
	putSockidIP(req[12:28], clientIP)
	putSockidIP(req[28:44], serverIP)
	binary.NativeEndian.PutUint32(req[44:48], 0) // idiag_if = 0 (any)
	binary.NativeEndian.PutUint32(req[48:52], inetDiagNoCookie)
	binary.NativeEndian.PutUint32(req[52:56], inetDiagNoCookie)
	return buf
}

func nlmsgAlign(n int) int { return (n + 3) &^ 3 }

// parseInetDiagChunk parses one recv buffer of netlink messages.
// It returns the decoded SOCK_DIAG_BY_FAMILY payloads, whether a
// NLMSG_DONE terminator was seen, and an error for malformed or
// NLMSG_ERROR/OVERRUN chunks. Messages whose seq does not match
// wantSeq (when wantSeq != 0) are ignored: they belong to another
// dump on a reused socket (ours is per-call, but filter anyway).
// Pure parsing; the fixture tests pin it with crafted bytes.
func parseInetDiagChunk(buf []byte, wantSeq uint32) ([]inetDiagMsg, bool, error) {
	var msgs []inetDiagMsg
	done := false
	for off := 0; off+nlmsgHdrLen <= len(buf); {
		msgLen := int(binary.NativeEndian.Uint32(buf[off : off+4]))
		msgType := binary.NativeEndian.Uint16(buf[off+4 : off+6])
		seq := binary.NativeEndian.Uint32(buf[off+8 : off+12])
		if msgLen < nlmsgHdrLen || off+msgLen > len(buf) {
			return msgs, done, fmt.Errorf("netlink inet_diag: malformed nlmsg_len %d at offset %d (buffer %d bytes)", msgLen, off, len(buf))
		}
		if wantSeq == 0 || seq == wantSeq {
			payload := buf[off+nlmsgHdrLen : off+msgLen]
			switch msgType {
			case nlmsgDone:
				done = true
			case nlmsgError:
				if len(payload) < 4 {
					return msgs, done, fmt.Errorf("netlink inet_diag: NLMSG_ERROR with %d-byte payload", len(payload))
				}
				errno := -int(int32(binary.NativeEndian.Uint32(payload[0:4])))
				return msgs, done, fmt.Errorf("netlink inet_diag: kernel error %s (%d)", unix.Errno(errno).Error(), errno)
			case nlmsgOverrun:
				return msgs, done, fmt.Errorf("netlink inet_diag: NLMSG_OVERRUN (dump lost data)")
			case nlmsgNoop:
				// skip
			case sockDiagByFamily:
				m, err := parseInetDiagMsg(payload)
				if err != nil {
					return msgs, done, err
				}
				msgs = append(msgs, m)
			default:
				// Unknown type on a sock_diag socket: ignore.
			}
		}
		if done {
			break
		}
		off += nlmsgAlign(msgLen)
	}
	return msgs, done, nil
}

func parseInetDiagMsg(payload []byte) (inetDiagMsg, error) {
	if len(payload) < inetyDiagMsgMinLen {
		return inetDiagMsg{}, fmt.Errorf("netlink inet_diag: inet_diag_msg payload %d bytes, want >= %d", len(payload), inetyDiagMsgMinLen)
	}
	m := inetDiagMsg{
		family: payload[0],
		state:  payload[1],
		sport:  binary.BigEndian.Uint16(payload[4:6]),
		dport:  binary.BigEndian.Uint16(payload[6:8]),
		src:    sockidIP(payload[8:24], payload[0]),
		dst:    sockidIP(payload[24:40], payload[0]),
		uid:    binary.NativeEndian.Uint32(payload[64:68]),
		inode:  binary.NativeEndian.Uint32(payload[68:72]),
	}
	return m, nil
}

// sockidIP converts one 16-byte inet_diag_sockid address slot to
// a net.IP. For AF_INET the kernel uses only the first __be32
// (the remaining 12 bytes are zero padding, NOT a v4-mapped
// IPv6 form), so the address is the first 4 bytes; returning all
// 16 would make net.IP.Equal fail against a 4-byte IPv4 want.
func sockidIP(slot []byte, family uint8) net.IP {
	if family == afInet && len(slot) >= 4 {
		return net.IP(append([]byte(nil), slot[:4]...))
	}
	return net.IP(append([]byte(nil), slot...))
}

// inetDiagMatchesClient reports whether m is the ESTABLISHED TCP
// socket whose local endpoint is the client (dialer) and remote
// endpoint is our listener — the client-side orientation (see
// peer_inode.go). IP comparison uses net.IP.Equal, which matches
// IPv4 and IPv4-in-IPv6 forms.
func inetDiagMatchesClient(m inetDiagMsg, clientIP net.IP, clientPort int, serverIP net.IP, serverPort int) bool {
	if m.state != tcpEstablished {
		return false
	}
	if int(m.sport) != clientPort || int(m.dport) != serverPort {
		return false
	}
	return diagIPEqual(m.src, clientIP) && diagIPEqual(m.dst, serverIP)
}

// diagIPEqual matches a decoded sockid address against a conn
// address, tolerating the zero-padded 16-byte IPv4 slot form as
// well as plain 4/16-byte forms.
func diagIPEqual(got, want net.IP) bool {
	if got.Equal(want) {
		return true
	}
	if v4 := want.To4(); v4 != nil {
		if got4 := got.To4(); got4 != nil && got4.Equal(v4) {
			return true
		}
		if len(got) == 16 {
			// Zero-padded (not v4-mapped) IPv4 slot.
			match := true
			for i := 0; i < 4; i++ {
				if got[i] != v4[i] {
					match = false
				}
			}
			if match {
				for i := 4; i < 16; i++ {
					if got[i] != 0 {
						match = false
					}
				}
			}
			if match {
				return true
			}
		}
	}
	return false
}

// lookupClientInodeNetlink runs one inet_diag dump for the
// client-side socket (clientIP:clientPort -> serverIP:serverPort)
// and returns its inode as a decimal string (the same spelling
// /proc/self/fd uses). found=false with err=nil means the dump
// completed (NLMSG_DONE) with no matching ESTABLISHED socket.
// Any socket/bind/send/recv/kernel error is returned as err so
// the caller can fall through to /proc (and, failing that, treat
// the peer as unverifiable). A short receive timeout bounds the
// call: a dump that never terminates must not hang the gate.
func lookupClientInodeNetlink(clientIP net.IP, clientPort int, serverIP net.IP, serverPort int) (inode string, found bool, err error) {
	fd, err := unix.Socket(unix.AF_NETLINK, unix.SOCK_RAW, netlinkInetDiag)
	if err != nil {
		return "", false, fmt.Errorf("netlink inet_diag socket: %w", err)
	}
	defer func() { _ = unix.Close(fd) }()

	// Bound the waits so a broken dump degrades to
	// unverifiable (via the caller) instead of hanging a relay
	// accept loop.
	_ = unix.SetsockoptTimeval(fd, unix.SOL_SOCKET, unix.SO_RCVTIMEO, &unix.Timeval{Sec: 2, Usec: 0})
	_ = unix.SetsockoptTimeval(fd, unix.SOL_SOCKET, unix.SO_SNDTIMEO, &unix.Timeval{Sec: 2, Usec: 0})

	// Bind with pid 0: the kernel allocates a port id. On
	// Android SELinux may deny bind/send here — that surfaces as
	// the returned error and the caller falls through.
	if err := unix.Bind(fd, &unix.SockaddrNetlink{Family: unix.AF_NETLINK}); err != nil {
		return "", false, fmt.Errorf("netlink inet_diag bind: %w", err)
	}

	seq := uint32(os.Getpid())<<16 ^ uint32(clientPort)<<0 ^ uint32(serverPort)
	if seq == 0 {
		seq = 1
	}
	req := buildInetDiagDumpRequest(clientIP, clientPort, serverIP, serverPort, seq)
	if err := unix.Sendmsg(fd, req, nil, &unix.SockaddrNetlink{Family: unix.AF_NETLINK}, 0); err != nil {
		return "", false, fmt.Errorf("netlink inet_diag send: %w", err)
	}

	buf := make([]byte, 1<<20)
	deadline := time.Now().Add(5 * time.Second)
	for iter := 0; iter < 10000; iter++ {
		if time.Now().After(deadline) {
			return "", false, fmt.Errorf("netlink inet_diag: timed out waiting for NLMSG_DONE")
		}
		n, _, _, _, recvErr := unix.Recvmsg(fd, buf, nil, 0)
		if recvErr != nil {
			return "", false, fmt.Errorf("netlink inet_diag recv: %w", recvErr)
		}
		if n == 0 {
			continue
		}
		msgs, done, parseErr := parseInetDiagChunk(buf[:n], seq)
		if parseErr != nil {
			return "", false, parseErr
		}
		for _, m := range msgs {
			if inetDiagMatchesClient(m, clientIP, clientPort, serverIP, serverPort) {
				if m.inode == 0 {
					continue
				}
				return fmt.Sprintf("%d", m.inode), true, nil
			}
		}
		if done {
			return "", false, nil
		}
		// Multipart dump continues; loop for the next chunk.
	}
	return "", false, fmt.Errorf("netlink inet_diag: too many chunks without NLMSG_DONE")
}
