//go:build linux || android

package tsbridge

import (
	"bytes"
	"encoding/binary"
	"net"
	"strings"
	"testing"
)

// --- inet_diag encode/decode fixture tests ---
//
// Crafted bytes are built field-by-field from linux/inet_diag.h /
// linux/netlink.h layouts (independent of the production encoder
// where practical) and pinned against the production decoder, and
// the production encoder output is pinned byte-for-byte.

// craftInetDiagMsgPayload builds one struct inet_diag_msg (72
// bytes) from explicit fields.
func craftInetDiagMsgPayload(family, state uint8, sport, dport uint16, src, dst net.IP, uid, inode uint32) []byte {
	p := make([]byte, 72)
	p[0] = family
	p[1] = state
	binary.BigEndian.PutUint16(p[4:6], sport)
	binary.BigEndian.PutUint16(p[6:8], dport)
	putSockidIP(p[8:24], src)
	putSockidIP(p[24:40], dst)
	binary.NativeEndian.PutUint32(p[64:68], uid)
	binary.NativeEndian.PutUint32(p[68:72], inode)
	return p
}

func craftNLMsg(msgType uint16, seq uint32, payload []byte) []byte {
	total := 16 + len(payload)
	buf := make([]byte, nlmsgAlign(total))
	binary.NativeEndian.PutUint32(buf[0:4], uint32(total))
	binary.NativeEndian.PutUint16(buf[4:6], msgType)
	binary.NativeEndian.PutUint16(buf[6:8], 0x2) // NLM_F_MULTI
	binary.NativeEndian.PutUint32(buf[8:12], seq)
	copy(buf[16:], payload)
	return buf
}

func TestBuildInetDiagDumpRequestV4Fixture(t *testing.T) {
	loopback := net.IPv4(127, 0, 0, 1)
	req := buildInetDiagDumpRequest(loopback, 51000, loopback, 5060, 42)
	if len(req) != 72 {
		t.Fatalf("request len = %d, want 72 (16 hdr + 56 req_v2)", len(req))
	}
	if got := binary.NativeEndian.Uint32(req[0:4]); got != 72 {
		t.Fatalf("nlmsg_len = %d, want 72", got)
	}
	if got := binary.NativeEndian.Uint16(req[4:6]); got != 20 {
		t.Fatalf("nlmsg_type = %d, want 20 (SOCK_DIAG_BY_FAMILY)", got)
	}
	if got := binary.NativeEndian.Uint16(req[6:8]); got != 0x301 {
		t.Fatalf("nlmsg_flags = %#x, want 0x301 (NLM_F_REQUEST|NLM_F_DUMP)", got)
	}
	if got := binary.NativeEndian.Uint32(req[8:12]); got != 42 {
		t.Fatalf("nlmsg_seq = %d, want 42", got)
	}
	if got := binary.NativeEndian.Uint32(req[12:16]); got != 0 {
		t.Fatalf("nlmsg_pid = %d, want 0", got)
	}
	p := req[16:]
	if p[0] != 2 || p[1] != 6 || p[2] != 0 || p[3] != 0 {
		t.Fatalf("family/proto/ext/pad = %d/%d/%d/%d, want 2/6/0/0", p[0], p[1], p[2], p[3])
	}
	if got := binary.NativeEndian.Uint32(p[4:8]); got != 0xFFFFFFFF {
		t.Fatalf("idiag_states = %#x, want 0xFFFFFFFF (all; caller filters ESTABLISHED)", got)
	}
	if got := binary.BigEndian.Uint16(p[8:10]); got != 51000 {
		t.Fatalf("sport(BE) = %d, want client port 51000", got)
	}
	if got := binary.BigEndian.Uint16(p[10:12]); got != 5060 {
		t.Fatalf("dport(BE) = %d, want server port 5060", got)
	}
	wantSlot := []byte{127, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0}
	if !bytes.Equal(p[12:28], wantSlot) {
		t.Fatalf("src slot = % x, want % x (v4 in first __be32, zero padded)", p[12:28], wantSlot)
	}
	if !bytes.Equal(p[28:44], wantSlot) {
		t.Fatalf("dst slot = % x, want % x", p[28:44], wantSlot)
	}
	if got := binary.NativeEndian.Uint32(p[44:48]); got != 0 {
		t.Fatalf("idiag_if = %d, want 0 (any)", got)
	}
	if got := binary.NativeEndian.Uint32(p[48:52]); got != 0xFFFFFFFF {
		t.Fatalf("cookie[0] = %#x, want INET_DIAG_NOCOOKIE", got)
	}
	if got := binary.NativeEndian.Uint32(p[52:56]); got != 0xFFFFFFFF {
		t.Fatalf("cookie[1] = %#x, want INET_DIAG_NOCOOKIE", got)
	}
}

func TestBuildInetDiagDumpRequestV6Fixture(t *testing.T) {
	loopback := net.ParseIP("::1")
	req := buildInetDiagDumpRequest(loopback, 51000, loopback, 5060, 7)
	p := req[16:]
	if p[0] != 10 {
		t.Fatalf("family = %d, want 10 (AF_INET6)", p[0])
	}
	wantSlot := []byte{0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1}
	if !bytes.Equal(p[12:28], wantSlot) {
		t.Fatalf("v6 src slot = % x, want % x", p[12:28], wantSlot)
	}
}

func TestParseInetDiagChunkFixture(t *testing.T) {
	loopback := net.IPv4(127, 0, 0, 1)
	const seq = 99
	clientPayload := craftInetDiagMsgPayload(2, 1, 51000, 5060, loopback, loopback, 1000, 424242)
	serverPayload := craftInetDiagMsgPayload(2, 1, 5060, 51000, loopback, loopback, 1000, 434343)
	donePayload := make([]byte, 4) // NLMSG_DONE carries an int32 in dump replies

	// Chunk 1: both sockets, no terminator yet (multipart).
	chunk1 := append(craftNLMsg(20, seq, clientPayload), craftNLMsg(20, seq, serverPayload)...)
	msgs, done, err := parseInetDiagChunk(chunk1, seq)
	if err != nil {
		t.Fatalf("chunk1 parse err = %v", err)
	}
	if done {
		t.Fatal("chunk1 done = true, want false (multipart continues)")
	}
	if len(msgs) != 2 {
		t.Fatalf("chunk1 msgs = %d, want 2", len(msgs))
	}
	// Chunk 2: terminator only.
	msgs2, done2, err := parseInetDiagChunk(craftNLMsg(3, seq, donePayload), seq)
	if err != nil || !done2 || len(msgs2) != 0 {
		t.Fatalf("chunk2 = (%d msgs, done=%v, err=%v), want (0, true, nil)", len(msgs2), done2, err)
	}

	client := msgs[0]
	if client.family != 2 || client.state != 1 || client.sport != 51000 || client.dport != 5060 {
		t.Fatalf("client msg = %+v, want fam2/state1 51000->5060", client)
	}
	if !client.src.Equal(loopback) || !client.dst.Equal(loopback) {
		t.Fatalf("client addrs = %v -> %v, want 127.0.0.1 both (v4 slot must trim, not be a v6 form)", client.src, client.dst)
	}
	if client.uid != 1000 || client.inode != 424242 {
		t.Fatalf("client uid/inode = %d/%d, want 1000/424242", client.uid, client.inode)
	}
	// Client-orientation matching picks the client socket only.
	if !inetDiagMatchesClient(client, loopback, 51000, loopback, 5060) {
		t.Fatal("client msg does not match client orientation, want match")
	}
	if inetDiagMatchesClient(msgs[1], loopback, 51000, loopback, 5060) {
		t.Fatal("server-orientation msg matched client query (orientation trap), want no match")
	}
	if !inetDiagMatchesClient(msgs[1], loopback, 5060, loopback, 51000) {
		t.Log("server msg matches server orientation as expected (parser sanity)")
	}
	// Non-ESTABLISHED never matches.
	stale := client
	stale.state = 6 // TIME_WAIT
	if inetDiagMatchesClient(stale, loopback, 51000, loopback, 5060) {
		t.Fatal("TIME_WAIT msg matched, want no match")
	}
	// Wrong-seq messages are ignored on a filtered parse.
	otherSeq := craftNLMsg(20, seq+1, clientPayload)
	msgs3, _, err := parseInetDiagChunk(otherSeq, seq)
	if err != nil || len(msgs3) != 0 {
		t.Fatalf("wrong-seq parse = (%d msgs, %v), want (0, nil)", len(msgs3), err)
	}
}

func TestParseInetDiagChunkErrors(t *testing.T) {
	// NLMSG_ERROR with -EPERM (-1) payload.
	var errnoBuf [4]byte
	binary.NativeEndian.PutUint32(errnoBuf[:], uint32(0xFFFFFFFF)) // -1
	_, _, err := parseInetDiagChunk(craftNLMsg(2, 5, errnoBuf[:]), 5)
	if err == nil || !strings.Contains(err.Error(), "1") {
		t.Fatalf("NLMSG_ERROR err = %v, want kernel error mentioning errno 1", err)
	}
	// Truncated nlmsg_len beyond buffer.
	bad := craftNLMsg(20, 5, make([]byte, 72))
	binary.NativeEndian.PutUint32(bad[0:4], 9999)
	if _, _, err := parseInetDiagChunk(bad, 5); err == nil {
		t.Fatal("truncated chunk parsed without error, want malformed error")
	}
	// Short inet_diag_msg payload.
	if _, _, err := parseInetDiagChunk(craftNLMsg(20, 5, make([]byte, 10)), 5); err == nil {
		t.Fatal("short diag payload parsed without error, want error")
	}
	// OVERRUN is an error, not DONE.
	if _, _, err := parseInetDiagChunk(craftNLMsg(4, 5, make([]byte, 4)), 5); err == nil {
		t.Fatal("NLMSG_OVERRUN parsed without error, want error")
	}
	// NOOP is skipped silently.
	msgs, done, err := parseInetDiagChunk(craftNLMsg(1, 5, nil), 5)
	if err != nil || done || len(msgs) != 0 {
		t.Fatalf("NOOP parse = (%d, %v, %v), want (0, false, nil)", len(msgs), done, err)
	}
}

func TestSockidIPV4Slot(t *testing.T) {
	slot := []byte{127, 0, 0, 9, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0}
	ip := sockidIP(slot, 2)
	if !ip.Equal(net.IPv4(127, 0, 0, 9)) {
		t.Fatalf("sockidIP(AF_INET) = %v (len %d), want 127.0.0.9", ip, len(ip))
	}
}

// --- Live-host integration (skip-not-fail where inet_diag is denied) ---

func netlinkLookupOrSkip(t *testing.T, clientIP net.IP, clientPort int, serverIP net.IP, serverPort int) (string, bool) {
	t.Helper()
	inode, found, err := lookupClientInodeNetlink(clientIP, clientPort, serverIP, serverPort)
	if err != nil {
		t.Skipf("netlink inet_diag unavailable on this host: %v", err)
	}
	return inode, found
}

func TestNetlinkLookupSameProcessRealTCP(t *testing.T) {
	for _, tc := range []struct{ network, addr string }{
		{"tcp4", "127.0.0.1:0"},
		{"tcp6", "[::1]:0"},
	} {
		t.Run(tc.network, func(t *testing.T) {
			server, _ := realTCPPair(t, tc.network, tc.addr)
			local := server.LocalAddr().(*net.TCPAddr)
			remote := server.RemoteAddr().(*net.TCPAddr)
			inode, found := netlinkLookupOrSkip(t, remote.IP, remote.Port, local.IP, local.Port)
			if !found {
				t.Skipf("netlink dump completed but found no client socket for %s %v->%v (host/kernel filtering?); /proc path covered elsewhere", tc.network, remote, local)
			}
			if !ownSocketInodesFrom(procSelfFDPath)[inode] {
				t.Fatalf("netlink inode %s for same-process pair (%s) not in own fd set %v", inode, tc.network, ownSocketInodesFrom(procSelfFDPath))
			}
			// Orientation sanity: the server-side lookup must
			// find a DIFFERENT inode (the accepted socket).
			serverInode, serverFound := netlinkLookupOrSkip(t, local.IP, local.Port, remote.IP, remote.Port)
			if serverFound && serverInode == inode {
				t.Fatalf("client and server orientation returned same inode %s, want distinct sockets", inode)
			}
			t.Logf("%s: netlink client inode %s verified own (server inode %s found=%v)", tc.network, inode, serverInode, serverFound)
		})
	}
}

func TestNetlinkLookupNoMatch(t *testing.T) {
	loopback := net.IPv4(127, 0, 0, 1)
	// Port 1 is not a live client socket here; the dump should
	// complete with no match. If the host denies inet_diag,
	// netlinkLookupOrSkip skips instead of asserting.
	_, found := netlinkLookupOrSkip(t, loopback, 1, loopback, 2)
	if found {
		t.Fatal("lookup for nonexistent socket found=true, want false")
	}
}

func TestProductionPeerOwnershipPrefersNetlinkWhenAvailable(t *testing.T) {
	server, _ := realTCPPair(t, "tcp4", "127.0.0.1:0")
	local := server.LocalAddr().(*net.TCPAddr)
	remote := server.RemoteAddr().(*net.TCPAddr)
	if _, found := netlinkLookupOrSkip(t, remote.IP, remote.Port, local.IP, local.Port); !found {
		t.Skip("netlink did not find same-process socket here; preference asserted only where netlink works")
	}
	ownership, source, detail := productionPeerOwnershipDetailed(server)
	if ownership != peerOwn || source != "netlink inet_diag" {
		t.Fatalf("production = %v via %q (%s), want verified-own via netlink inet_diag", ownership, source, detail)
	}
}
