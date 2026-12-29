package tsbridge

import (
	"bufio"
	"bytes"
	"context"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	tslocal "tailscale.com/client/local"
	"tailscale.com/tsnet"
)

// maxTailnetUDPPayload is the largest UDP payload the bridge may hand
// to a tsnet PacketConn: the tsnet TUN MTU is 1280 bytes
// (tstun.DefaultTUNMTU), minus the 20-byte IPv4 header and 8-byte UDP
// header. Anything larger forces the embedded gVisor stack to fragment
// it, and that stack emits every fragment set with IPv4 Identification
// 0 (its default PMTUD strategy sets DF, which suppresses ID
// assignment, and its fragment builder copies the ID-less header), so
// overlapping fragment sets collide at the receiver and are dropped —
// video over ~1252-byte packets never recovers. Dropping here keeps
// every tsnet-bound datagram fragmentation-free; senders must packetize
// to this size (the >1252 stats counters make violations visible).
const maxTailnetUDPPayload = 1252

// rtpRelay bridges bidirectional UDP RTP/RTCP packets (audio or video, including SRTP/ZRTP/DTLS)
// between local liblinphone (127.0.0.1) and a remote peer inside Tailscale's userspace network (tsnet)
// or via a TURN allocation (turnPacketConn).
type rtpRelay struct {
	mu           sync.Mutex
	localConn    *net.UDPConn
	tailConn     net.PacketConn
	localPort    int
	tailPort     int
	relayedIP    string
	pumpGen      uint64
	localTarget  *net.UDPAddr
	remoteTarget net.Addr
	lastActive   time.Time
	closed       bool
	// kind labels pump diagnostics (e.g. "audio-rtp"); loggedRx/loggedTx
	// make first-packet and first-drop logs one-shot per relay (#377).
	// loggedRxErr/loggedTxErr do the same for pump write failures,
	// which were previously swallowed (#377 diagnostics slice).
	kind        string
	loggedRx    bool
	loggedTx    bool
	loggedRxErr bool
	loggedTxErr bool
	// loggedTxOversize makes the TX oversize-drop log one-shot per relay.
	loggedTxOversize bool
	// tailSkipFragLimit exempts this relay's tail leg from the
	// maxTailnetUDPPayload drop in pumpLocalToTailnet. Set only for
	// TURN relays (newTurnRtpRelay): their packets never traverse the
	// 1280-byte-MTU tsnet TUN, so the embedded stack never fragments
	// them. Tsnet relays (newRtpRelay) keep the limit.
	tailSkipFragLimit bool
	// SDP-bound target flags (loopback hardening, #475): once SDP processing
	// sets a target, pumps only accept packets from that exact source
	// and drop+log (one-shot) mismatches instead of blindly (re)learning
	// return addresses from packet sources.
	localBound    bool
	remoteBound   bool
	loggedSpoofTx bool
	loggedSpoofRx bool
	// loggedRxRebind makes the one-shot NAT-source rebind log fire
	// once per SDP binding; setRemoteTarget re-arms it (#377 hop2).
	loggedRxRebind bool
	// loggedUnverifiedLocal makes the one-shot unverified-source log
	// in pumpLocalToTailnet fire once per relay (#491 UDP note).
	loggedUnverifiedLocal bool
	// Per-second window counters (telemetry MUST #5, #377 follow-up):
	// "big" counts packets over maxTailnetUDPPayload bytes; "dropbig"
	// counts the oversize TX packets dropped instead of letting the
	// embedded tsnet stack IP-fragment them (see the constant).
	// statsMu serializes each pump's
	// track-then-bump section against flushRelayStats' drain+idle
	// delete, so a bump can never land on an untracked relay and be
	// stranded (ccpump DEFECTS on #662). Lock order (never reversed):
	// r.mu -> statsMu -> relayLiveMu.
	txPkts, txBytes, txBig, txSpoof, txNil, txWerr, txDropBig atomic.Uint64
	rxPkts, rxBytes, rxBig, rxSpoof, rxNil, rxWerr            atomic.Uint64
	txMax, rxMax                                              atomic.Uint64
	statsMu                                                   sync.Mutex
	statsTracked                                              bool
}

// relayStatsInterval is the per-second window for pump counters.
// A var (not const) so tests can shorten it.
var relayStatsInterval = time.Second

// relayLive tracks relays with counters pending so the shared ticker
// only touches active relays. Guarded by relayLiveMu.
var (
	relayLiveMu     sync.Mutex
	relayLive       = make(map[*rtpRelay]struct{})
	relayTickerOnce sync.Once
)

// trackRelayLive registers r for the stats ticker (idempotent).
func trackRelayLive(r *rtpRelay) {
	r.statsMu.Lock()
	r.trackStatsLocked()
	r.statsMu.Unlock()
}

// relayStatsTicker flushes one counter line per active relay per
// interval via emitLog (logcat only, never through logSink).
func relayStatsTicker() {
	for {
		time.Sleep(relayStatsInterval)
		relayLiveMu.Lock()
		live := make([]*rtpRelay, 0, len(relayLive))
		for r := range relayLive {
			live = append(live, r)
		}
		relayLiveMu.Unlock()
		for _, r := range live {
			r.flushRelayStats()
		}
	}
}

// trackStatsLocked registers r with the ticker when untracked.
// Caller must hold r.statsMu.
func (r *rtpRelay) trackStatsLocked() {
	if r.statsTracked {
		return
	}
	relayLiveMu.Lock()
	relayLive[r] = struct{}{}
	relayLiveMu.Unlock()
	r.statsTracked = true
	relayTickerOnce.Do(func() { go relayStatsTicker() })
}

// bumpStats runs fn (counter bumps only, no I/O) under statsMu after
// ensuring the relay is tracked, so an idle flush can never
// unregister between tracking and bumping.
func (r *rtpRelay) bumpStats(fn func()) {
	r.statsMu.Lock()
	r.trackStatsLocked()
	fn()
	r.statsMu.Unlock()
}

// flushRelayStats drains one 1s window under statsMu: emits a line
// when any counter moved; after a fully idle window it unregisters
// the relay — statsMu guarantees no pump bump is in flight during
// that decision, and every later bump re-tracks first. Gate covers
// every drained counter incl bytes/big/max (ccpump DEFECT on #654).
func (r *rtpRelay) flushRelayStats() {
	r.statsMu.Lock()
	txp := r.txPkts.Swap(0)
	txb := r.txBytes.Swap(0)
	txbig := r.txBig.Swap(0)
	txspoof := r.txSpoof.Swap(0)
	txnil := r.txNil.Swap(0)
	txwerr := r.txWerr.Swap(0)
	txdropbig := r.txDropBig.Swap(0)
	rxp := r.rxPkts.Swap(0)
	rxb := r.rxBytes.Swap(0)
	rxbig := r.rxBig.Swap(0)
	rxspoof := r.rxSpoof.Swap(0)
	rxnil := r.rxNil.Swap(0)
	rxwerr := r.rxWerr.Swap(0)
	txmax := r.txMax.Swap(0)
	rxmax := r.rxMax.Swap(0)
	idle := txp == 0 && txb == 0 && txbig == 0 && txspoof == 0 && txnil == 0 && txwerr == 0 && txdropbig == 0 && txmax == 0 &&
		rxp == 0 && rxb == 0 && rxbig == 0 && rxspoof == 0 && rxnil == 0 && rxwerr == 0 && rxmax == 0
	if idle && r.statsTracked {
		relayLiveMu.Lock()
		delete(relayLive, r)
		relayLiveMu.Unlock()
		r.statsTracked = false
	}
	r.statsMu.Unlock()
	if idle {
		return
	}
	emitLog(fmt.Sprintf("SIP relay stats kind=%s tx=%d/%dB max=%d big=%d spoof=%d nil=%d werr=%d dropbig=%d rx=%d/%dB max=%d big=%d spoof=%d nil=%d werr=%d",
		r.kind, txp, txb, txmax, txbig, txspoof, txnil, txwerr, txdropbig, rxp, rxb, rxmax, rxbig, rxspoof, rxnil, rxwerr))
}

func bumpMax(m *atomic.Uint64, n int) {
	for {
		old := m.Load()
		if uint64(n) <= old || m.CompareAndSwap(old, uint64(n)) {
			return
		}
	}
}

// peerIsLoopback reports whether addr is a loopback peer. Loopback
// listeners only ever serve the in-process engine leg, so every
// accepted connection and every local-leg packet source must be
// loopback; anything else is rejected before handling. IP-only is
// not same-process proof (any local UID can dial 127.0.0.1): TCP legs
// are additionally gated by relayPeerUIDRefused (peer_cred.go /
// peer_inode.go / peer_netlink.go, #491: three-valued socket-
// inode ownership (netlink inet_diag, then /proc) is primary on
// TCP — verified-foreign refuses, unverifiable accepts on the
// token gate only — and SO_PEERCRED (sentinel-only on TCP) is
// an extra signal: a real foreign UID always refuses),
// and UDP legs by the SDP/token-bound source logic at their pumps.
func peerIsLoopback(addr net.Addr) bool {
	if addr == nil {
		return false
	}
	switch a := addr.(type) {
	case *net.TCPAddr:
		return a != nil && a.IP != nil && a.IP.IsLoopback()
	case *net.UDPAddr:
		return a != nil && a.IP != nil && a.IP.IsLoopback()
	}
	host, _, err := net.SplitHostPort(addr.String())
	if err != nil {
		return false
	}
	ip := net.ParseIP(stripAddrZone(host))
	return ip != nil && ip.IsLoopback()
}

func stripAddrZone(host string) string {
	if i := strings.Index(host, "%"); i > 0 {
		return host[:i]
	}
	return host
}

// addrToUDPAddr normalizes any host:port address (TCP/UDP concrete
// types or a generic net.Addr) to a *net.UDPAddr for value equality
// checks; nil when unparseable. Typed-nil addrs normalize to nil.
func addrToUDPAddr(addr net.Addr) *net.UDPAddr {
	if addr == nil {
		return nil
	}
	switch a := addr.(type) {
	case *net.UDPAddr:
		if a == nil {
			return nil
		}
		return a
	case *net.TCPAddr:
		if a == nil {
			return nil
		}
		return &net.UDPAddr{IP: a.IP, Port: a.Port, Zone: a.Zone}
	}
	host, portStr, err := net.SplitHostPort(addr.String())
	if err != nil {
		return nil
	}
	ip := net.ParseIP(stripAddrZone(host))
	if ip == nil {
		return nil
	}
	port, err := strconv.Atoi(portStr)
	if err != nil {
		return nil
	}
	return &net.UDPAddr{IP: ip, Port: port}
}

func udpAddrEqual(a *net.UDPAddr, b *net.UDPAddr) bool {
	if a == nil || b == nil {
		return false
	}
	return a.Port == b.Port && a.IP.Equal(b.IP)
}

// isTailnetAddr reports whether ip is in Tailscale's address ranges:
// IPv4 CGNAT 100.64.0.0/10 or the IPv6 ULA prefix fd7a:115c:a1e0::/48.
// Used by the RX pump's NAT-source learning (#377 hop2): return media
// from a PBX behind a subnet router arrives sourced from the
// router's tailnet IP, not the PBX LAN IP bound from SDP.
func isTailnetAddr(ip net.IP) bool {
	if ip == nil {
		return false
	}
	if v4 := ip.To4(); v4 != nil {
		return v4[0] == 100 && v4[1]&0xc0 == 0x40
	}
	return len(ip) == net.IPv6len && ip[0] == 0xfd && ip[1] == 0x7a && ip[2] == 0x11 && ip[3] == 0x5c &&
		ip[4] == 0xa1 && ip[5] == 0xe0
}

// --- Relay auth token (issue #491) ---
//
// TCP loopback on Android exposes no peer-UID credential, so foreign
// local processes can connect to relay listeners. The exercisable
// equivalent: a random per-relay token the in-process engine presents
// in its Contact URI params; the bridge refuses a connection whose
// first frame lacks it (before forwarding a single byte) and strips
// it before egress. The gate arms only once the app fetches the token
// via the JNI getters, so engines that cannot present it keep the
// IP-only gate instead of breaking.

func newRelayToken() string {
	var b [16]byte
	if _, err := rand.Read(b[:]); err != nil {
		return ""
	}
	return hex.EncodeToString(b[:])
}

func relayTokenParam(token string) []byte {
	return []byte(";xev=" + token)
}

func frameHasRelayToken(frame []byte, token string) bool {
	return token != "" && bytes.Contains(frame, relayTokenParam(token))
}

func stripRelayToken(frame []byte, token string) []byte {
	if token == "" {
		return frame
	}
	return bytes.ReplaceAll(frame, relayTokenParam(token), nil)
}

// udpTokenGate decides one UDP packet under the #491 gate: an
// already-authorized source passes as-is; a new source passes only by
// presenting the token (and becomes the authorized source). Nil
// authorized (first packet ever) is handled by udpAddrEqual's nil
// guard and falls through to the token check.
func udpTokenGate(src *net.UDPAddr, packet []byte, token string, authorized *net.UDPAddr) (bool, *net.UDPAddr) {
	if token == "" || udpAddrEqual(src, authorized) {
		return true, authorized
	}
	if frameHasRelayToken(packet, token) {
		return true, src
	}
	return false, authorized
}

// relayToken returns the instance token and arms the gate. Empty when
// the instance carries no token (generation failure / hand-built test
// instances), in which case the gate stays off.
func (s *sipRelayInstance) relayToken() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.authToken != "" {
		s.authTokenArmed = true
	}
	return s.authToken
}

// tokenGate returns the armed token, if the gate is active.
func (s *sipRelayInstance) tokenGate() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.authTokenArmed {
		return s.authToken
	}
	return ""
}

func tailnetUdpBindAddr(tailIP string) (string, error) {
	trimmed := strings.TrimSpace(tailIP)
	ip := net.ParseIP(trimmed)
	if ip == nil || ip.To4() == nil {
		return "", fmt.Errorf("tailnet IPv4 address not ready (%q)", trimmed)
	}
	return net.JoinHostPort(ip.To4().String(), "0"), nil
}

func listenTailnetUdp(srv *tsnet.Server, getIP func() string) (net.PacketConn, error) {
	ip := ""
	if getIP != nil {
		ip = strings.TrimSpace(getIP())
	}
	if ip == "" && srv != nil {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		ip = fetchTailscaleIPv4(ctx, srv)
		cancel()
	}
	bindAddr, err := tailnetUdpBindAddr(ip)
	if err != nil {
		return nil, err
	}
	return tailnetListenPacket(srv, bindAddr)
}

// tailnetListenPacket is a variable so tests can run without a tailnet.
var tailnetListenPacket = func(srv *tsnet.Server, addr string) (net.PacketConn, error) {
	return srv.ListenPacket("udp4", addr)
}

func newRtpRelay(srv *tsnet.Server, getIP func() string, kind string) (*rtpRelay, error) {
	localConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		return nil, fmt.Errorf("listen local rtp: %w", err)
	}
	// Larger socket buffers prevent packet drops under high-bitrate video RTP bursts
	_ = localConn.SetReadBuffer(256 * 1024)
	_ = localConn.SetWriteBuffer(256 * 1024)

	tailConn, err := listenTailnetUdp(srv, getIP)
	if err != nil {
		_ = localConn.Close()
		return nil, fmt.Errorf("listen tailnet rtp: %w", err)
	}

	localPort := localConn.LocalAddr().(*net.UDPAddr).Port
	_, tailPortStr, err := net.SplitHostPort(tailConn.LocalAddr().String())
	if err != nil {
		_ = localConn.Close()
		_ = tailConn.Close()
		return nil, fmt.Errorf("parse tailnet rtp port: %w", err)
	}
	tailPort, _ := strconv.Atoi(tailPortStr)

	r := &rtpRelay{
		localConn:  localConn,
		tailConn:   tailConn,
		localPort:  localPort,
		tailPort:   tailPort,
		lastActive: time.Now(),
		kind:       kind,
	}

	trackRelayLive(r)
	go r.pumpLocalToTailnet()
	go r.pumpTailnetToLocal(tailConn, 0)
	return r, nil
}

func newTurnRtpRelay(turnAlloc *turnAllocation, kind string) (*rtpRelay, error) {
	relayed := turnAlloc.RelayedAddr()
	if relayed == nil || relayed.IP == nil || relayed.Port <= 0 {
		return nil, errors.New("turn allocation missing relayed address")
	}
	localConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		return nil, fmt.Errorf("listen local turn rtp: %w", err)
	}
	_ = localConn.SetReadBuffer(256 * 1024)
	_ = localConn.SetWriteBuffer(256 * 1024)

	tc := &turnPacketConn{alloc: turnAlloc}
	r := &rtpRelay{
		localConn:  localConn,
		tailConn:   tc,
		localPort:  localConn.LocalAddr().(*net.UDPAddr).Port,
		tailPort:   relayed.Port,
		relayedIP:  relayed.IP.String(),
		lastActive: time.Now(),
		kind:       kind,
		// TURN legs never traverse the tsnet TUN: no frag limit.
		tailSkipFragLimit: true,
	}
	trackRelayLive(r)
	go r.pumpLocalToTailnet()
	go r.pumpTailnetToLocal(tc, 0)
	return r, nil
}

func (r *rtpRelay) replaceTailConn(newConn net.PacketConn, newIP string, newPort int) error {
	r.mu.Lock()
	if r.closed {
		r.mu.Unlock()
		_ = newConn.Close()
		return net.ErrClosed
	}
	oldConn := r.tailConn
	r.tailConn = newConn
	r.relayedIP = newIP
	r.tailPort = newPort
	r.pumpGen++
	gen := r.pumpGen
	r.lastActive = time.Now()
	r.mu.Unlock()

	if oldConn != nil {
		_ = oldConn.Close()
	}
	go r.pumpTailnetToLocal(newConn, gen)
	return nil
}

func (r *rtpRelay) getRemoteTarget() *net.UDPAddr {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.remoteTarget == nil {
		return nil
	}
	u := addrToUDPAddr(r.remoteTarget)
	if u == nil {
		return nil
	}
	return &net.UDPAddr{IP: append(net.IP(nil), u.IP...), Port: u.Port}
}

func (r *rtpRelay) setLocalTarget(port int) {
	if port <= 0 {
		return
	}
	r.mu.Lock()
	r.localTarget = &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: port}
	r.localBound = true
	r.lastActive = time.Now()
	r.mu.Unlock()
}

func (r *rtpRelay) setRemoteTarget(ip string, port int) {
	parsed := net.ParseIP(ip)
	if parsed == nil || port <= 0 {
		return
	}
	r.mu.Lock()
	r.remoteTarget = &net.UDPAddr{IP: parsed, Port: port}
	r.remoteBound = true
	// New SDP binding re-arms the one-shot NAT rebind log (#377 hop2).
	r.loggedRxRebind = false
	r.lastActive = time.Now()
	r.mu.Unlock()
}

func (r *rtpRelay) pumpLocalToTailnet() {
	defer func() { _ = recover() }()
	buf := make([]byte, 8192)
	for {
		n, src, err := r.localConn.ReadFromUDP(buf)
		if err != nil {
			return
		}
		r.mu.Lock()
		// Loopback hardening (#475): the local leg only ever carries the
		// in-process engine. Non-loopback sources drop; once SDP bound
		// the local target, only that exact source is accepted (no
		// blind re-learning from packet sources).
		//
		// Peer-UID note (#491), UDP legs: SO_PEERCRED cannot gate this
		// pump. The kernel records peer credentials only for AF_UNIX
		// sockets (net/unix/af_unix.c sets sk_peer_cred); on UDP (and
		// TCP) getsockopt returns the pid=0/uid=-1 sentinel — see
		// peer_cred.go — and the source here is a packet address, not
		// a connected socket. A /proc/net/udp scan (client entry's uid
		// column, matched by local port == packet source port) was
		// evaluated and rejected as an enforcement control: it is a
		// per-packet-cost race against socket close/port reuse on the
		// RTP hot path, and its visibility to an Android app process
		// for other UIDs' sockets (SELinux/proc restrictions) is
		// unverified with no device lane in this change. The control
		// for UDP remains this SDP-bound source logic (plus the relay
		// token on SIP-UDP legs); the one-shot unverified log below
		// marks the pre-binding window where any loopback UID's first
		// packet is learned. No behavior change.
		if !peerIsLoopback(src) ||
			(r.localBound && !udpAddrEqual(src, r.localTarget)) {
			r.bumpStats(func() { r.txSpoof.Add(1) })
			logLine := ""
			if !r.loggedSpoofTx {
				r.loggedSpoofTx = true
				logLine = fmt.Sprintf("SIP relay TX drop kind=%s spoofed-source src=%s", r.kind, src)
			}
			r.mu.Unlock()
			if logLine != "" {
				emitLog(logLine)
			}
			continue
		}
		unverifiedLine := ""
		if !r.localBound {
			r.localTarget = src
			// Loopback-but-unbound source (#491 UDP note): packet
			// passes the IP check but no SDP binding (and no peer
			// UID) has authenticated this exact source yet. Log
			// once per relay; forwarding behavior is unchanged.
			if !r.loggedUnverifiedLocal {
				r.loggedUnverifiedLocal = true
				unverifiedLine = fmt.Sprintf("SIP relay TX unverified-loopback-source kind=%s src=%s (UDP has no peer-UID credential; SDP-bound source is the control, #491)", r.kind, src)
			}
		}
		dst := r.remoteTarget
		tc := r.tailConn
		r.lastActive = time.Now()
		logLine := ""
		if n > 0 && !r.loggedTx {
			r.loggedTx = true
			if dst == nil {
				logLine = "SIP relay TX drop kind=" + r.kind + " remoteTarget=nil"
			} else {
				logLine = fmt.Sprintf("SIP relay TX first kind=%s dst=%s src=%s", r.kind, dst, src)
			}
		}
		r.mu.Unlock()
		if unverifiedLine != "" {
			emitLog(unverifiedLine)
		}
		if logLine != "" {
			emitLog(logLine)
		}
		if dst != nil && tc != nil && n > maxTailnetUDPPayload && !r.tailSkipFragLimit {
			// Oversize for the 1280-byte tsnet TUN: handing this to
			// the embedded stack would IP-fragment it with
			// Identification 0 on every fragment set (see
			// maxTailnetUDPPayload), poisoning reassembly at the
			// peer. Drop this one datagram instead — a lost packet
			// is recoverable, a colliding fragment stream is not —
			// and count it so an oversize sender is visible.
			r.bumpStats(func() {
				r.txBig.Add(1)
				r.txDropBig.Add(1)
				bumpMax(&r.txMax, n)
			})
			r.mu.Lock()
			first := !r.loggedTxOversize
			r.loggedTxOversize = true
			r.mu.Unlock()
			if first {
				emitLog(fmt.Sprintf("SIP relay TX drop oversize kind=%s size=%d limit=%d (would fragment with ID 0 over tailnet)", r.kind, n, maxTailnetUDPPayload))
			}
		} else if dst != nil && tc != nil && n > 0 {
			if _, werr := tc.WriteTo(buf[:n], dst); werr != nil {
				// Failed writes are errors only, never packets.
				r.bumpStats(func() { r.txWerr.Add(1) })
				r.mu.Lock()
				first := !r.loggedTxErr
				r.loggedTxErr = true
				r.mu.Unlock()
				if first {
					emitLog(fmt.Sprintf("SIP relay TX write-error kind=%s dst=%s err=%v", r.kind, dst, werr))
				}
			} else {
				r.bumpStats(func() {
					r.txPkts.Add(1)
					r.txBytes.Add(uint64(n))
					if n > maxTailnetUDPPayload {
						r.txBig.Add(1)
					}
					bumpMax(&r.txMax, n)
				})
			}
		} else if n > 0 {
			r.bumpStats(func() { r.txNil.Add(1) })
		}
	}
}

func (r *rtpRelay) pumpTailnetToLocal(tc net.PacketConn, gen uint64) {
	defer func() { _ = recover() }()
	buf := make([]byte, 8192)
	for {
		n, src, err := tc.ReadFrom(buf)
		if err != nil {
			return
		}
		r.mu.Lock()
		if r.closed || r.pumpGen != gen {
			r.mu.Unlock()
			return
		}
		// Loopback hardening (#475): once SDP bound the remote target, only
		// packets from that exact source are forwarded; mismatches
		// drop+log (one-shot) and never overwrite the bound target.
		// Unbound relays keep first-packet learning (needed where SDP
		// processing sets no remote target, e.g. outbound calls).
		//
		// Issue #377 hop2 exception: when the SDP-bound target is a
		// private (RFC1918/ULA) LAN address but the packet arrives
		// from a tailnet-range source, the peer sits behind a subnet
		// router that NATs return media to its own tailnet IP (bound
		// 10.203.63.1:20016, actual src 100.72.205.80:42441). Learn/
		// rebind to that actual source once and forward — the packet
		// still arrived over the authenticated tsnet leg, so this is
		// binding to the real peer, not disabling the spoof check.
		// Non-tailnet mismatches keep dropping below.
		rebindLine := ""
		if r.remoteBound && r.remoteTarget != nil &&
			!udpAddrEqual(addrToUDPAddr(src), addrToUDPAddr(r.remoteTarget)) {
			srcUDP := addrToUDPAddr(src)
			boundUDP := addrToUDPAddr(r.remoteTarget)
			if srcUDP != nil && boundUDP != nil && isTailnetAddr(srcUDP.IP) &&
				boundUDP.IP.IsPrivate() && !isTailnetAddr(boundUDP.IP) &&
				(srcUDP.IP.To4() != nil) == (boundUDP.IP.To4() != nil) {
				// Deep-copy: never alias the packet-read addr object.
				r.remoteTarget = &net.UDPAddr{
					IP:   append(net.IP(nil), srcUDP.IP...),
					Port: srcUDP.Port,
					Zone: srcUDP.Zone,
				}
				if !r.loggedRxRebind {
					r.loggedRxRebind = true
					rebindLine = fmt.Sprintf("SIP relay RX rebind kind=%s src=%s bound=%s", r.kind, src, boundUDP)
				}
				// fall through to forward with the rebound target
			} else {
				r.bumpStats(func() { r.rxSpoof.Add(1) })
				logLine := ""
				if !r.loggedSpoofRx {
					r.loggedSpoofRx = true
					logLine = fmt.Sprintf("SIP relay RX drop kind=%s spoofed-source src=%s bound=%s", r.kind, src, r.remoteTarget)
				}
				r.mu.Unlock()
				if logLine != "" {
					emitLog(logLine)
				}
				continue
			}
		}
		if r.remoteTarget == nil {
			r.remoteTarget = src
		}
		dst := r.localTarget
		r.lastActive = time.Now()
		logLine := ""
		if n > 0 && !r.loggedRx {
			r.loggedRx = true
			if dst == nil {
				logLine = fmt.Sprintf("SIP relay RX drop kind=%s localTarget=nil src=%s", r.kind, src)
			} else {
				logLine = fmt.Sprintf("SIP relay RX first kind=%s src=%s dst=%s", r.kind, src, dst)
			}
		}
		r.mu.Unlock()
		if rebindLine != "" {
			emitLog(rebindLine)
		}
		if logLine != "" {
			emitLog(logLine)
		}
		if dst != nil && n > 0 {
			if _, werr := r.localConn.WriteToUDP(buf[:n], dst); werr != nil {
				// Failed writes are errors only, never packets.
				r.bumpStats(func() { r.rxWerr.Add(1) })
				r.mu.Lock()
				first := !r.loggedRxErr
				r.loggedRxErr = true
				r.mu.Unlock()
				if first {
					emitLog(fmt.Sprintf("SIP relay RX write-error kind=%s dst=%s err=%v", r.kind, dst, werr))
				}
			} else {
				r.bumpStats(func() {
					r.rxPkts.Add(1)
					r.rxBytes.Add(uint64(n))
					if n > maxTailnetUDPPayload {
						r.rxBig.Add(1)
					}
					bumpMax(&r.rxMax, n)
				})
			}
		} else if n > 0 {
			r.bumpStats(func() { r.rxNil.Add(1) })
		}
	}
}

func (r *rtpRelay) isIdle(maxIdle time.Duration) bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	return time.Since(r.lastActive) > maxIdle
}

func (r *rtpRelay) isClosed() bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.closed
}

func (r *rtpRelay) close() {
	r.mu.Lock()
	if r.closed {
		r.mu.Unlock()
		return
	}
	r.closed = true
	tc := r.tailConn
	r.tailConn = nil
	r.mu.Unlock()
	_ = r.localConn.Close()
	if tc != nil {
		_ = tc.Close()
	}
}

// mediaRelayPair groups an RTP relay and its companion RTCP relay for one media stream (audio or video).
type mediaRelayPair struct {
	mu       sync.Mutex
	callID   string
	isVideo  bool
	rtp      *rtpRelay
	rtcp     *rtpRelay
	rtpTurn  *turnAllocation
	rtcpTurn *turnAllocation
	closed   bool
	// established is set once a 2xx INVITE response confirms the
	// dialog (#500 ccpump review): failed re-INVITE/CANCEL must not
	// release established media. Guarded by mu.
	established bool
	// failed is set by the allocation failure callback even before
	// the pair is registered, so getOrCreateTurnMediaRelay never
	// registers a pair whose allocation already died (#500 review).
	failed atomic.Bool
}

func newMediaRelayPair(srv *tsnet.Server, getIP func() string, isVideo bool) (*mediaRelayPair, error) {
	base := "audio"
	if isVideo {
		base = "video"
	}
	rtp, err := newRtpRelay(srv, getIP, base+"-rtp")
	if err != nil {
		return nil, err
	}
	rtcp, err := newRtpRelay(srv, getIP, base+"-rtcp")
	if err != nil {
		rtp.close()
		return nil, err
	}
	return &mediaRelayPair{isVideo: isVideo, rtp: rtp, rtcp: rtcp}, nil
}

func newTurnMediaRelayPair(ctx context.Context, cfg turnConfig, callID string, isVideo bool, onFailure func(pair *mediaRelayPair, reason string)) (*mediaRelayPair, error) {
	base := "audio"
	if isVideo {
		base = "video"
	}
	pair := &mediaRelayPair{callID: callID, isVideo: isVideo}
	failCb := func(reason string) {
		if onFailure != nil {
			onFailure(pair, reason)
		}
	}
	rtpAlloc, err := newTurnAllocation(ctx, cfg, failCb)
	if err != nil {
		return nil, err
	}
	rtcpAlloc, err := newTurnAllocation(ctx, cfg, failCb)
	if err != nil {
		_ = rtpAlloc.Close()
		return nil, err
	}
	rtp, err := newTurnRtpRelay(rtpAlloc, base+"-rtp")
	if err != nil {
		_ = rtpAlloc.Close()
		_ = rtcpAlloc.Close()
		return nil, err
	}
	rtcp, err := newTurnRtpRelay(rtcpAlloc, base+"-rtcp")
	if err != nil {
		rtp.close()
		_ = rtcpAlloc.Close()
		return nil, err
	}
	pair.mu.Lock()
	pair.rtp = rtp
	pair.rtcp = rtcp
	pair.rtpTurn = rtpAlloc
	pair.rtcpTurn = rtcpAlloc
	pair.mu.Unlock()
	return pair, nil
}

func (p *mediaRelayPair) turnAllocs() (*turnAllocation, *turnAllocation) {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.rtpTurn, p.rtcpTurn
}

func (p *mediaRelayPair) replaceTurnAllocs(newRtp, newRtcp *turnAllocation) error {
	rtpAddr := newRtp.RelayedAddr()
	rtcpAddr := newRtcp.RelayedAddr()
	if rtpAddr == nil || rtcpAddr == nil {
		_ = newRtp.Close()
		_ = newRtcp.Close()
		return errors.New("turn rebind missing relayed address")
	}
	p.mu.Lock()
	if p.closed {
		p.mu.Unlock()
		_ = newRtp.Close()
		_ = newRtcp.Close()
		return net.ErrClosed
	}
	oldRtp, oldRtcp := p.rtpTurn, p.rtcpTurn
	p.rtpTurn = newRtp
	p.rtcpTurn = newRtcp
	rtpRelay := p.rtp
	rtcpRelay := p.rtcp
	p.mu.Unlock()

	// Old allocations must be released once replaced (#500 follow-up:
	// every rebind previously leaked both TURN allocations).
	closeOld := func() {
		if oldRtp != nil && oldRtp != newRtp {
			_ = oldRtp.Close()
		}
		if oldRtcp != nil && oldRtcp != newRtcp {
			_ = oldRtcp.Close()
		}
	}
	if err := rtpRelay.replaceTailConn(&turnPacketConn{alloc: newRtp}, rtpAddr.IP.String(), rtpAddr.Port); err != nil {
		_ = newRtcp.Close()
		closeOld()
		return err
	}
	if err := rtcpRelay.replaceTailConn(&turnPacketConn{alloc: newRtcp}, rtcpAddr.IP.String(), rtcpAddr.Port); err != nil {
		closeOld()
		return err
	}
	closeOld()
	// Successful rebind cancels any pending grace-period failure.
	p.failed.Store(false)
	return nil
}

func (p *mediaRelayPair) isIdle(maxIdle time.Duration) bool {
	return p.rtp.isIdle(maxIdle) && (p.rtcp == nil || p.rtcp.isIdle(maxIdle))
}

func (p *mediaRelayPair) isClosed() bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.closed
}

func (p *mediaRelayPair) markEstablished() {
	p.mu.Lock()
	p.established = true
	p.mu.Unlock()
}

func (p *mediaRelayPair) isEstablished() bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.established
}

func (p *mediaRelayPair) close() {
	p.mu.Lock()
	if p.closed {
		p.mu.Unlock()
		return
	}
	p.closed = true
	rtp := p.rtp
	rtcp := p.rtcp
	rtpTurn := p.rtpTurn
	rtcpTurn := p.rtcpTurn
	p.mu.Unlock()

	if rtp != nil {
		rtp.close()
	}
	if rtcp != nil {
		rtcp.close()
	}
	if rtpTurn != nil {
		_ = rtpTurn.Close()
	}
	if rtcpTurn != nil {
		_ = rtcpTurn.Close()
	}
}

// sipRelayInstance manages a loopback SIP relay (UDP, TCP, or TLS tunnel) plus dynamic audio/video RTP+RTCP relays.
type sipRelayInstance struct {
	key        string
	transport  string
	remoteHost string
	remotePort int
	localPort  int

	srv    *tsnet.Server
	getIP  func() string
	ctx    context.Context
	cancel context.CancelFunc

	// tlsRootCAs verifies the remote TLS leg for TLS relays (issue #377).
	// Nil means system roots. Never insecure: a configured-but-unreadable
	// CA file fails relay creation in EnsureSipRelay instead of falling back.
	tlsRootCAs *x509.CertPool

	// dialTCP establishes the plain connection to the remote (tsnet leg).
	// Nil means srv.Dial; tests inject loopback dials to exercise the full
	// TLS-terminating handler without a tsnet server.
	dialTCP func(ctx context.Context, remoteTarget string) (net.Conn, error)

	// dialSocksRemoteFn overrides the whole SOCKS leg dial (retries included)
	// in tests; nil means dialSocksRemote. #573's race test fakes the dial
	// with a controllable failure time.
	dialSocksRemoteFn func(ctx context.Context) (net.Conn, error)

	// resolveTailIP memoizes fetch results briefly so an empty cache does
	// not turn every outbound frame into a blocking status lookup
	// (checker concern on #420). Guarded by resolveMu.
	resolveMu        sync.Mutex
	lastResolvedIP   string
	lastResolveAt    time.Time
	lastResolveEmpty bool

	// SOCKS mode (issue #52 Slice A / #53 Slice B): signaling leg dials the
	// remote via an authenticated SOCKS5 proxy (optionally over verified TLS
	// when socksProxyTls is true) + verified SIP-over-TLS instead of tsnet.
	// Plain SOCKS (turnMode=false) leaves SDP bodies byte-identical while
	// hiding/restoring SIP routing headers; TURN mode (turnMode=true) strictly
	// relays media via TURN allocations (fail-closed on unrewritten SDP).
	socksMode      bool
	socksProxyTls  bool
	socksProxyHost string
	socksProxy     string
	socksUser      string
	socksPassword  string
	// Hash of creds+options+CA path (#52): reuse is allowed only on an
	// exact fingerprint match, so credential rotation rebuilds the relay.
	socksCredHash string
	// Socks-only fingerprint (#598): EnsureSocksTurnRelay's full credHash
	// also folds in the TURN fields, so it changes on TURN-cred rotation
	// too. This field carries only the SOCKS leg's share (proxy creds, CA
	// path, TLS flag — the EnsureSocksRelay credHash construction), letting
	// a TURN-only rotation refresh the relay in place instead of
	// close+recreate. Populated by EnsureSocksTurnRelay at construction;
	// EnsureSocksRelay leaves it zero (its credHash already covers exactly
	// these inputs, and its keys never share a map entry with TURN relays).
	socksOnlyHash string

	turnMode bool
	turnCfg  *turnConfig

	// Relay auth token (issue #491): random per-relay credential the
	// in-process engine presents in its Contact URI params. The gate
	// arms only once the app fetches the token via the JNI getters
	// (relayToken), so engines without a contact-param seam (baresip
	// today) keep working with the IP-only gate. Token is stripped
	// before any frame leaves the bridge. Guarded by mu.
	authToken      string
	authTokenArmed bool
	udpAuthSource  *net.UDPAddr
	// loggedUdpUnverified makes the one-shot unverified-source log
	// in startUdp fire once per relay instance (#491 UDP note).
	// Guarded by mu.
	loggedUdpUnverified bool
	// loggedUdpOversize makes the one-shot oversize-drop log in
	// startUdp fire once per relay instance. Guarded by mu.
	loggedUdpOversize bool

	mu          sync.Mutex
	udpLocal    *net.UDPConn
	udpTail     net.PacketConn
	udpTailPort string
	tcpListen   net.Listener
	lastClient  *net.UDPAddr
	audioRelays []*mediaRelayPair
	videoRelays []*mediaRelayPair
	// failTimers tracks pending grace-period media-failure timers for
	// established pairs (overnight §2). Guarded by mu; lazily created.
	failTimers map[*mediaRelayPair]*time.Timer
	// rebindMu serializes allocation rebinds (network change vs retry).
	rebindMu sync.Mutex
	sessions []*framedSession
	// Inbound-answer adoption (#377 follow-up): inbound requests on a
	// framed (TCP/TLS-terminating) session register their Via branch and
	// Call-ID here so a reply the engine sends on a NEW loopback
	// connection can be spliced onto the session that carried the
	// request instead of dialing a second remote leg (a reply-only
	// remote connection is what the PBX kills after 32s). Guarded by
	// adoptMu; lazily created.
	adoptMu       sync.Mutex
	adoptByBranch map[string]adoptableSession
	adoptByCallID map[string]adoptableSession
	adoptOrder    []adoptEntry // the same entries, oldest first
	// setupInviteSess binds an outbound INVITE's Call-ID to the session whose
	// client conn dialed it (setup call legs, #1282): the F kept-leg guard
	// needs the ringing dialog's own session even though no far-side request
	// ever registered inbound adoption for an outbound Call-ID. Guarded by
	// adoptMu; cleared on 2xx (markCallEstablished) and dialog end.
	setupInviteSess map[string]*inboundFramedSession
	// inboundSessions tracks every live inboundFramedSession so
	// instance close() can tear down sessions that were never adopted
	// (guarded by mu).
	inboundSessions []*inboundFramedSession
	// orphanSessions tracks orphaned (#1241) inboundFramedSessions: engine conn
	// gone, remote leg kept listening. Guarded by mu; cap orphanMaxPerInstance.
	orphanSessions []*inboundFramedSession
	// currentAuthed is the engine loopback conn that passed the token gate most
	// recently; orphan deliveries go to it (single-current-conn rule).
	currentAuthed net.Conn
	// All lines registered on the current authenticated stream. Snapshots
	// are immutable so a flush can use one without holding s.mu over I/O.
	currentLines map[string]bool
	// #1241 second cause stale-contact guard state. regFlows maps each
	// registered AOR to its newest confirmed registration flow (set on a
	// REGISTER 2xx, cleared on failure/close); sessRegs maps every session
	// that carried a confirmed registration to its AORs. flowAlloc hands out
	// dial order per remote leg so older flows can never supersede newer
	// ones. All guarded by mu; maps lazily
	// created.
	regFlows  map[string]*regFlowState
	sessRegs  map[*inboundFramedSession]map[string]bool
	flowAlloc uint64
	// lastRegRaw remembers the most recent REGISTER request this relay passed
	// upstream per AOR (#1618 newhead): when the heal refuses a late old-flow
	// success, the owed registration is re-sent at once on the newer flow
	// instead of waiting for the engine's next ordinary refresh.
	lastRegRaw    map[string][]byte
	owedSeq       uint64
	orphanWriteMu sync.Mutex
	// rerouteHits counts inbound-pump write-before-mark reroutes into the
	// orphan window (test observability only; carries no behavior).
	rerouteHits  atomic.Int64
	dupDelivered map[string]bool
	dupLogged    map[string]bool
	// Route-hiding state (#53 Slice B): per-dialog upstream Contact /
	// Record-Route sets and REGISTER 200 OK Service-Route URIs, hidden
	// from the local engine and restored on outbound frames. Guarded by mu.
	dialogRoutes          map[string]*dialogRouteEntry
	dialogRouteSeq        uint64
	serviceRoutes         []string
	inboundTlsViaBranches map[string]*tlsViaBranch
	inboundTlsViaSeq      uint64
	cachedRemoteIP        net.IP
	cachedResolveAt       time.Time

	// #1209 async relay-setup test connection state. The TLS date probe
	// (probeSipTlsDateCode) runs OFF the Ensure* caller's thread so the
	// main thread never waits for network; the verdict is cached here so
	// a later Ensure* returns the date code fail-closed without waiting,
	// and a wrong-date cert still surfaces as the dedicated clock-skew
	// refusal reason when the test completes (RelayDateFailureCallback).
	// Guarded by dateMu.
	dateMu        sync.Mutex
	dateProbeRun  bool // single-flight: a test connection is in flight
	dateProbeDone bool // any test completed since creation
	dateCode      int  // -1 healthy/non-cert, -2/-3 date-bad, -4 trust-bad (#1116); valid once done
}

// redactedLogKey returns the relay key with the SOCKS username field redacted
// for logcat (issue #52 diagnostics scrubbing). Callback payloads keep the raw
// key: the app layer matches relays by it and must never log it verbatim.
func (s *sipRelayInstance) redactedLogKey() string { return redactSocksUsername(s.key) }

const maxTrackedRouteDialogs = 64

// maxAdoptEntries bounds the requests remembered for adoption. A registration
// lives for days and the server sends OPTIONS all the time. INVITEs go last,
// so that OPTIONS never push out a call that is still up.
const maxAdoptEntries = 1024

// #1241 orphan bounds. The orphaned remote leg is kept listening at most
// orphanHoldTTL; frames held while no current engine conn exists are bounded
// by orphanHoldMaxFrames frames and orphanHoldMaxBytes bytes; exceeding either
// closes the orphan fail-closed. At most orphanMaxPerInstance orphaned legs:
// phones with several lines to one PBX share this relay instance (keyed by
// host:port:transport), so the cap must cover every line's old leg or the
// later lines' healthy old legs close at client EOF and lose old-connection
// delivery; delivery itself stays line-scoped (currentLines).
const (
	orphanHoldMaxFrames  = 128
	orphanHoldMaxBytes   = 512 << 10
	orphanMaxPerInstance = 8
)

var orphanHoldTTL = 30 * time.Second

type adoptEntry struct {
	branch, callID string
	invite         bool
	sess           adoptableSession
}

type dialogRouteEntry struct {
	upstreamRecordRoutes []string
	remoteContactURI     string
	isUAS                bool
	earlyInitialized     bool
	established          bool
	seq                  uint64
}

type framedSession struct {
	mu           sync.Mutex
	dialMu       sync.Mutex
	clientWrMu   sync.Mutex
	clientConn   net.Conn
	remoteConn   net.Conn
	remoteGen    uint64
	changedCh    chan struct{}
	closed       bool
	origViaAddr  string
	origViaProto string
	headerAddr   string
	// adopted holds further loopback connections on which the engine
	// answers requests of this session. Delivery to the engine stays on
	// clientConn; these are only read from.
	adopted map[net.Conn]struct{}
}

// adoptableSession is a relay session onto which a later loopback connection
// of the engine can be spliced when it answers one of the session's requests.
type adoptableSession interface {
	isClosed() bool
	adoptClient(net.Conn) bool
	detachClient(net.Conn)
	close()
}

func newFramedSession(clientConn, remoteConn net.Conn) *framedSession {
	return &framedSession{
		clientConn: clientConn,
		remoteConn: remoteConn,
		changedCh:  make(chan struct{}),
	}
}

func (fs *framedSession) snapshotRemote() (net.Conn, uint64, <-chan struct{}, bool) {
	fs.mu.Lock()
	defer fs.mu.Unlock()
	return fs.remoteConn, fs.remoteGen, fs.changedCh, fs.closed
}

func (fs *framedSession) swapRemote(newConn net.Conn) net.Conn {
	fs.mu.Lock()
	old := fs.remoteConn
	if fs.closed {
		fs.mu.Unlock()
		if newConn != nil {
			_ = newConn.Close()
		}
		return old
	}
	fs.remoteConn = newConn
	fs.remoteGen++
	oldCh := fs.changedCh
	fs.changedCh = make(chan struct{})
	fs.mu.Unlock()
	close(oldCh)
	return old
}

func (fs *framedSession) close() {
	fs.mu.Lock()
	if fs.closed {
		fs.mu.Unlock()
		return
	}
	fs.closed = true
	old := fs.remoteConn
	fs.remoteConn = nil
	oldCh := fs.changedCh
	fs.changedCh = make(chan struct{})
	clients := []net.Conn{fs.clientConn}
	for c := range fs.adopted {
		clients = append(clients, c)
	}
	fs.mu.Unlock()
	close(oldCh)
	if old != nil {
		_ = old.Close()
	}
	for _, c := range clients {
		_ = c.Close()
	}
}

func (fs *framedSession) isClosed() bool {
	fs.mu.Lock()
	defer fs.mu.Unlock()
	return fs.closed
}

// adoptClient ties a loopback connection that answers a request of this
// session to the session's lifetime. False when the session has ended.
func (fs *framedSession) adoptClient(c net.Conn) bool {
	fs.mu.Lock()
	defer fs.mu.Unlock()
	if fs.closed {
		return false
	}
	if fs.adopted == nil {
		fs.adopted = make(map[net.Conn]struct{})
	}
	fs.adopted[c] = struct{}{}
	return true
}

func (fs *framedSession) detachClient(c net.Conn) {
	fs.mu.Lock()
	delete(fs.adopted, c)
	fs.mu.Unlock()
}

func (fs *framedSession) writeClient(b []byte) error {
	fs.clientWrMu.Lock()
	defer fs.clientWrMu.Unlock()
	_, err := fs.clientConn.Write(b)
	return err
}

func (fs *framedSession) rememberVia(origAddr, origProto, headerAddr string) {
	fs.mu.Lock()
	if origAddr != "" {
		fs.origViaAddr = origAddr
	}
	if origProto != "" {
		fs.origViaProto = origProto
	}
	if headerAddr != "" {
		fs.headerAddr = headerAddr
	}
	fs.mu.Unlock()
}

func (fs *framedSession) viaState() (origAddr, origProto, headerAddr string) {
	fs.mu.Lock()
	defer fs.mu.Unlock()
	return fs.origViaAddr, fs.origViaProto, fs.headerAddr
}

// inboundFramedSession is one framed TCP/TLS-terminating relay session:
// a fixed remote leg plus the loopback client connection currently
// receiving inbound frames. The engine usually answers an inbound
// INVITE on a second loopback connection; when that happens the
// answering connection is adopted (becomes the delivery target) and
// its outbound frames are written to this session's remote leg, so
// replies leave on the connection the INVITE arrived on and no
// second remote leg exists for the PBX to idle-kill after 32s.
type inboundFramedSession struct {
	owner      *sipRelayInstance
	mu         sync.Mutex
	remoteConn net.Conn
	// flowSeq is the instance-wide dial order of this session's remote leg
	// (#1241 stale-contact guard): older flows must not supersede newer ones.
	// Atomic: stamped under the instance mu at creation, read guard-side
	// without it.
	flowSeq       atomic.Uint64
	tailAddr      string
	initialClient net.Conn
	activeClient  net.Conn
	adopted       map[net.Conn]struct{} // every adopted connection still open
	closed        bool
	clientWriteMu sync.Mutex
	remoteWriteMu sync.Mutex
	closeOnce     sync.Once

	// #1241 orphan state. orphaned means the engine's loopback conn ended but
	// the remote leg is kept listening (RFC 3261 section 18.1.1 connection
	// reuse RECOMMENDED, section 18.2.2 responses MUST use the existing
	// connection if still open; RFC 5626 section 4.2.2 same-flow refresh /
	// SHOULD NOT tear down on recoverable error, section 5.3.1 forward over
	// the identified flow) until the call ends or the orphan TTL expires.
	orphaned     bool
	orphanTimer  *time.Timer
	remoteDead   bool
	crlfPending  bool
	crlfAnswered chan struct{}
	// crlfGen tags the in-flight CRLF ping registration (E1 double-kick): a
	// stale ping's exit must not clear a newer kick's registration.
	crlfGen uint64
	// inconclusive counts consecutive INCONCLUSIVE verdicts per leg (E2).
	inconclusive    int
	kickCh          chan bool
	kickDeadline    time.Time
	orphanHold      [][]byte
	orphanHoldBytes int
	orphanCall      bool // answered call active on this orphaned leg
	byeSeen         bool
	byeFinalSeen    bool
	clientsOrphaned bool // engine-side conns closed by orphanInboundSession
	// regDead marks a registration flow the kept-leg failure branch or the
	// orphan window already retired (#1241 second cause): its remote leg may
	// still be listening for call dialogs, but no line may re-register
	// through it as if it were the live flow.
	regDead bool
	// regPending marks AORs whose REGISTER this flow already forwarded
	// upstream without a final response yet (#1241 stale-contact carry-call
	// race): the request may still be waiting in the old connection's
	// kernel buffer and flush late, replacing a newer registration. Guarded
	// by mu; value is the in-flight REGISTER's Call-ID.
	regPending map[string]string
	// servedAnswer marks answering connections currently served by
	// serveAdoptedOutbound (#1241 round 6): close() must not tear a
	// just-adopted answering conn mid-answer when the old Wi-Fi leg dies.
	servedAnswer map[net.Conn]bool
	// lineUser is the SIP user (line) this session serves, learned from its
	// REGISTER Contact/To user or an inbound INVITE's To user ("" until
	// known); orphan delivery scopes to it so one line's held frames never
	// flush onto another line's conn.
	lineUser string
}

func newInboundFramedSession(clientConn, remoteConn net.Conn) *inboundFramedSession {
	sess := &inboundFramedSession{
		remoteConn:    remoteConn,
		initialClient: clientConn,
		activeClient:  clientConn,
	}
	if remoteConn != nil && remoteConn.LocalAddr() != nil {
		sess.tailAddr = remoteConn.LocalAddr().String()
	}
	return sess
}

func (sess *inboundFramedSession) isClosed() bool {
	sess.mu.Lock()
	defer sess.mu.Unlock()
	return sess.closed
}

func (sess *inboundFramedSession) activeClientConn() net.Conn {
	sess.mu.Lock()
	defer sess.mu.Unlock()
	return sess.activeClient
}

// adoptClient switches inbound delivery to a newly arrived loopback
// connection whose first frame answers a request from this session.
//
// #1282 revive: when the session sits orphaned (engine conn ended, leg kept
// listening), the answering connection takes the dialog back over: direct
// delivery resumes on it (RFC 3261 section 18.2.2 responses travel on the
// connection that answered) instead of the orphan window continuing to hijack
// the dialog's inbound frames onto the instance's current authed registration
// conn. Without the revive the adopted connection is starved, the INVITE
// server transaction loses its dialog frames and the SDK ends the call
// Error [in] with a 503-class transport failure (S20 ringing-loss rounds).
func (sess *inboundFramedSession) adoptClient(newConn net.Conn) bool {
	sess.mu.Lock()
	orphaned := sess.orphaned
	closed := sess.closed
	sess.mu.Unlock()
	if closed {
		return false
	}
	if orphaned {
		if owner := sess.owner; owner != nil {
			owner.reviveOrphanedSession(sess, newConn)
		}
	}
	sess.mu.Lock()
	defer sess.mu.Unlock()
	if sess.closed {
		return false
	}
	if sess.adopted == nil {
		sess.adopted = make(map[net.Conn]struct{})
	}
	sess.adopted[newConn] = struct{}{}
	sess.activeClient = newConn
	return true
}

// holdServedAnswer marks an answering connection as currently served by
// serveAdoptedOutbound (#1241 round 6): close() leaves it to engine EOF so a
// remote-leg death racing the adoption cannot tear the just-adopted answer
// conn within milliseconds.
func (sess *inboundFramedSession) holdServedAnswer(c net.Conn) {
	sess.mu.Lock()
	if sess.servedAnswer == nil {
		sess.servedAnswer = make(map[net.Conn]bool)
	}
	sess.servedAnswer[c] = true
	sess.mu.Unlock()
}

// releaseServedAnswer clears the in-flight answer-serve mark.
func (sess *inboundFramedSession) releaseServedAnswer(c net.Conn) {
	sess.mu.Lock()
	if sess.servedAnswer != nil {
		delete(sess.servedAnswer, c)
	}
	sess.mu.Unlock()
}

// detachClient releases an adopted loopback connection. When it is still
// the delivery target, inbound frames fall back to the request's original
// engine connection; the session itself stays alive. An adopted
// connection ending must never tear down the session that carries the
// registration transport (inbound-adoption defect, #755 family).
func (sess *inboundFramedSession) detachClient(c net.Conn) {
	sess.mu.Lock()
	delete(sess.adopted, c)
	if sess.activeClient == c {
		if sess.clientsOrphaned {
			// The request's original engine conn was closed when the session
			// was orphaned: never resurrect delivery onto a closed conn
			// (#1282 adopted-answer round) — no fallback target until the
			// engine re-dials one.
			sess.activeClient = nil
		} else {
			sess.activeClient = sess.initialClient
		}
	}
	sess.mu.Unlock()
}

// orphanedFlag reports the orphaned state under the session lock.
func (sess *inboundFramedSession) orphanedFlag() bool {
	sess.mu.Lock()
	defer sess.mu.Unlock()
	return sess.orphaned
}

// orphanInboundSession marks sess orphaned after its engine conn ended while
// the remote leg is healthy: the leg keeps listening (RFC 3261 section 18.1.1
// connection reuse RECOMMENDED, section 18.2.2 responses MUST use the existing
// connection to the source of the original request if still open; RFC 5626
// section 4.2.2 refresh on the same flow / SHOULD NOT tear down on recoverable
// error, section 5.3.1 forward over the identified flow) instead of closing.
// Returns false when the session closes as today (remote dead/errored, SOCKS
// leg, or the per-instance orphan cap is reached).
func (s *sipRelayInstance) orphanInboundSession(sess *inboundFramedSession) bool {
	if s.socksMode {
		return false
	}
	sess.mu.Lock()
	remoteDead := sess.remoteDead
	sess.mu.Unlock()
	if remoteDead || sess.isClosed() {
		return false
	}
	s.mu.Lock()
	if len(s.orphanSessions) >= orphanMaxPerInstance {
		s.mu.Unlock()
		return false
	}
	s.orphanSessions = append(s.orphanSessions, sess)
	s.mu.Unlock()
	// #1385: the dying engine conn must stop being the orphan window's
	// delivery target BEFORE the session looks orphaned: orphanDeliverOrHold
	// writes held-class frames straight to s.currentAuthed, and a Write to the
	// just-closed peer can still return nil (first write after FIN is buffered
	// by the kernel), silently losing the frame instead of holding it for the
	// tokened reconnect.
	s.clearCurrentAuthed(sess.initialClient)
	sess.mu.Lock()
	if sess.closed || sess.orphaned {
		sess.mu.Unlock()
		s.removeOrphan(sess)
		return false
	}
	sess.orphaned = true
	sess.clientsOrphaned = true
	sess.regDead = true
	clients := []net.Conn{sess.initialClient}
	for c := range sess.adopted {
		clients = append(clients, c)
		delete(sess.adopted, c)
	}
	if sess.adopted != nil && len(sess.adopted) == 0 {
		sess.adopted = nil
	}
	sess.activeClient = nil
	if sess.orphanTimer != nil {
		sess.orphanTimer.Stop()
	}
	sess.orphanTimer = time.AfterFunc(orphanHoldTTL, func() { s.dropOrphan(sess, "ttl") })
	sess.mu.Unlock()
	for _, c := range clients {
		if c != nil {
			_ = c.Close()
		}
	}
	emitLog("SIP relay orphan-marked remote=" + remoteAddrString(sess.remoteConn) + " reason=client-eof")
	return true
}

// noteInboundCallEnd flags BYE/CANCEL requests and final responses arriving on
// an orphaned leg. An inbound final response to an engine-initiated BYE
// (200-class with CSeq BYE/CANCEL) sets byeFinalSeen so the call-end close
// fires; far-end-initiated BYE's final response is tracked by the outbound
// writeRemote hook (noteCallEndFrame) when the engine answers it.
func (sess *inboundFramedSession) noteInboundCallEnd(b []byte) {
	headers, _, sep := splitSipMessage(b)
	if sep == "" {
		return
	}
	meta := parseSipMeta(headers)
	sess.mu.Lock()
	if !sess.orphaned {
		sess.mu.Unlock()
		return
	}
	if meta.isResponse {
		if meta.statusCode >= 200 && (meta.cseqMethod == "BYE" || meta.cseqMethod == "CANCEL") {
			sess.byeFinalSeen = true
		} else if meta.statusCode >= 200 && meta.cseqMethod == "INVITE" {
			// far-end-answered call on the orphaned leg: orphanCall arms the
			// call-end close (checker LOW #4).
			sess.orphanCall = true
		}
	} else if meta.method == "BYE" || meta.method == "CANCEL" {
		sess.byeSeen = true
	}
	closeIt := sess.orphanCall && sess.byeSeen && sess.byeFinalSeen
	owner := sess.owner
	sess.mu.Unlock()
	if closeIt && owner != nil {
		owner.dropOrphan(sess, "call-end")
	}
}

func (s *sipRelayInstance) removeOrphan(sess *inboundFramedSession) {
	s.mu.Lock()
	defer s.mu.Unlock()
	kept := s.orphanSessions[:0]
	for _, cur := range s.orphanSessions {
		if cur != sess {
			kept = append(kept, cur)
		}
	}
	s.orphanSessions = kept
	if len(s.orphanSessions) == 0 {
		s.dupDelivered = nil
		s.dupLogged = nil
	}
}

// regFlowState is the newest confirmed registration flow of one AOR (#1241
// second cause stale-contact guard): sess is the session whose remote leg
// carried the REGISTER 2xx, seq orders confirmations instance-wide.
type regFlowState struct {
	sess *inboundFramedSession
}

// registerAor extracts the Address-of-Record identity of a REGISTER from its
// To header URI (user@host, no params). Empty when unparsable.
func registerAor(headers string) string {
	to := ""
	for _, line := range strings.Split(headers, "\r\n") {
		trimmed := strings.TrimSpace(line)
		lower := strings.ToLower(trimmed)
		if strings.HasPrefix(lower, "to:") || strings.HasPrefix(lower, "t:") {
			to = trimmed
			break
		}
	}
	if to == "" {
		return ""
	}
	uri := to
	if i := strings.Index(uri, "<"); i >= 0 {
		rest := uri[i+1:]
		if j := strings.Index(rest, ">"); j >= 0 {
			uri = rest[:j]
		} else {
			uri = rest
		}
	} else {
		if i := strings.Index(uri, ":"); i >= 0 {
			uri = uri[i+1:]
		}
	}
	if i := strings.Index(uri, ";"); i >= 0 {
		uri = uri[:i]
	}
	uri = strings.TrimSpace(uri)
	if i := strings.Index(uri, ":"); i >= 0 {
		uri = uri[i+1:] // scheme sip:/sips:
	}
	uri = strings.TrimSuffix(strings.TrimSpace(uri), ".")
	return uri
}

// fromAor extracts the Address-of-Record identity of a dialog owner from its
// From header URI (user@host, no params), mirroring registerAor on To. Empty
// when unparsable. For a call-ending frame the From URI is the original line's
// AOR (line@server); the To URI is the remote party and must never drive a
// delivery (#1618 reviewer finding).
func fromAor(headers string) string {
	from := ""
	for _, line := range strings.Split(headers, "\r\n") {
		trimmed := strings.TrimSpace(line)
		lower := strings.ToLower(trimmed)
		if strings.HasPrefix(lower, "from:") || strings.HasPrefix(lower, "f:") {
			from = trimmed
			break
		}
	}
	if from == "" {
		return ""
	}
	uri := from
	if i := strings.Index(uri, "<"); i >= 0 {
		rest := uri[i+1:]
		if j := strings.Index(rest, ">"); j >= 0 {
			uri = rest[:j]
		} else {
			uri = rest
		}
	} else {
		if i := strings.Index(uri, ":"); i >= 0 {
			uri = uri[i+1:]
		}
	}
	if i := strings.Index(uri, ";"); i >= 0 {
		uri = uri[:i]
	}
	uri = strings.TrimSpace(uri)
	if i := strings.Index(uri, ":"); i >= 0 {
		uri = uri[i+1:] // scheme sip:/sips:
	}
	uri = strings.TrimSuffix(strings.TrimSpace(uri), ".")
	return uri
}

// regFlowAlive reports whether the confirmed flow is still the live
// registration path: remote leg up, session open, and not retired by the
// kept-leg failure branch or the orphan window (#1241 second cause).
func (s *sipRelayInstance) regFlowAlive(rs *regFlowState) bool {
	if rs == nil || rs.sess == nil {
		return false
	}
	sess := rs.sess
	sess.mu.Lock()
	closed := sess.closed
	remote := sess.remoteConn
	remoteDead := sess.remoteDead
	regDead := sess.regDead
	sess.mu.Unlock()
	return !closed && remote != nil && !remoteDead && !regDead
}

// registerUnregisters reports whether a REGISTER (request or response context)
// removes bindings: Expires: 0 or Contact: *.
func registerUnregisters(headers string) bool {
	expiresZero := false
	contactStar := false
	for _, line := range strings.Split(headers, "\r\n") {
		trimmed := strings.TrimSpace(line)
		lower := strings.ToLower(trimmed)
		if strings.HasPrefix(lower, "expires:") {
			val := strings.TrimSpace(trimmed[len("expires:"):])
			if val == "0" {
				expiresZero = true
			}
		}
		if strings.HasPrefix(lower, "contact:") {
			val := strings.TrimSpace(trimmed[len("contact:"):])
			if val == "*" || strings.HasPrefix(val, "*") {
				contactStar = true
			}
		}
	}
	return expiresZero || contactStar
}

// noteRegisterResponse records a REGISTER outcome per flow (#1241 second
// cause stale-contact guard). A 2xx confirms the flow as the line's newest
// registration path unless an even newer flow already owns the line; a final
// failure on the newest flow releases it so re-registration may use any flow.
// Responses are still forwarded untouched by the caller; this only tracks,
// except one heal: a 2xx for a REGISTER that the PBX accepted on an older
// flow while a newer flow owns the line means the late old-connection
// REGISTER replaced the newer registration at the PBX; the success is
// refused to the engine (replacement response returned) so the app
// re-registers promptly instead of waiting for the ordinary refresh.
func (s *sipRelayInstance) noteRegisterResponse(sess *inboundFramedSession, raw []byte) []byte {
	headers, _, sep := splitSipMessage(raw)
	if sep == "" {
		return nil
	}
	meta := parseSipMeta(headers)
	if !meta.isResponse || meta.cseqMethod != "REGISTER" {
		return nil
	}
	aor := registerAor(headers)
	if aor == "" {
		return nil
	}
	finalResp := (meta.statusCode >= 200 && meta.statusCode < 300) ||
		(meta.statusCode >= 400 && meta.statusCode != 401 && meta.statusCode != 407 && meta.statusCode != 423)
	if finalResp {
		sess.noteRegAnswered(aor, meta.callID)
	}
	s.mu.Lock()
	if s.regFlows == nil {
		s.regFlows = make(map[string]*regFlowState)
	}
	if s.sessRegs == nil {
		s.sessRegs = make(map[*inboundFramedSession]map[string]bool)
	}
	rs := s.regFlows[aor]
	if meta.statusCode >= 200 && meta.statusCode < 300 {
		if registerUnregisters(headers) {
			// unregister 2xx: the line is gone; release the guard instead of
			// confirming (or superseding) flows for an unregistered line.
			delete(s.regFlows, aor)
			if s.sessRegs != nil && s.sessRegs[sess] != nil {
				delete(s.sessRegs[sess], aor)
			}
			s.mu.Unlock()
			return nil
		}
		sess.mu.Lock()
		regDead := sess.regDead
		sess.mu.Unlock()
		same := rs != nil && rs.sess == sess
		newer := rs != nil && rs.sess != nil && rs.sess != sess && sess.flowSeq.Load() >= rs.sess.flowSeq.Load()
		confirm := (rs == nil || same || !s.regFlowAlive(rs) || newer) &&
			(same || !regDead) && !regDead
		if confirm {
			s.regFlows[aor] = &regFlowState{sess: sess}
			if s.sessRegs[sess] == nil {
				s.sessRegs[sess] = make(map[string]bool)
			}
			s.sessRegs[sess][aor] = true
			keep := sess
			s.mu.Unlock()
			s.supersedeOldFlows(aor, keep)
			return nil
		}
		// #1241 stale-contact carry-call race heal: the PBX accepted a late
		// REGISTER on this older flow while a newer flow owns the line, so
		// the old connection replaced the newer registration at the PBX.
		// Refuse the success to the engine so it re-registers promptly on
		// the newer flow instead of waiting for the ordinary refresh.
		if rs != nil && rs.sess != nil && rs.sess != sess &&
			sess.flowSeq.Load() < rs.sess.flowSeq.Load() && s.regFlowAlive(rs) {
			emitLog("SIP relay stale-contact guard late REGISTER superseded old flow remote=" + remoteAddrString(sess.remoteConn) + " aor=" + aor + " refusing success re-register owed")
			newer := rs.sess
			s.mu.Unlock()
			// #1618 newhead: send the owed registration at once on the newer
			// flow so the registrar re-applies the newer contact immediately
			// instead of waiting for the engine's ordinary refresh.
			s.sendOwedRegistration(aor, newer)
			return synthesizeSipResponse(headers, "SIP/2.0 500 Stale registration superseded", "stale-register-superseded", false)
		}
		s.mu.Unlock()
		return nil
	}
	finalFail := meta.statusCode >= 400 && meta.statusCode != 401 && meta.statusCode != 407 && meta.statusCode != 423
	if finalFail && rs != nil && rs.sess == sess {
		delete(s.regFlows, aor)
	}
	s.mu.Unlock()
	return nil
}

// staleRegGuard drops an outbound REGISTER that would travel on a flow older
// than the line's newest confirmed registration on a live connection (#1241
// second cause): the PBX must never have its contact replaced by the old
// flow. Legitimate recovery is preserved: an older flow may re-register the
// moment the newer confirmed flow is dead, and the newest flow itself is
// never dropped.
func (s *sipRelayInstance) staleRegGuard(sess *inboundFramedSession, raw []byte) bool {
	headers, _, sep := splitSipMessage(raw)
	if sep == "" {
		return false
	}
	meta := parseSipMeta(headers)
	if meta.isResponse || meta.method != "REGISTER" {
		return false
	}
	aor := registerAor(headers)
	if aor == "" {
		return false
	}
	s.mu.Lock()
	rs := s.regFlows[aor]
	s.mu.Unlock()
	if rs == nil {
		s.noteLastRegRaw(aor, raw)
		sess.noteRegInFlight(aor, meta.callID)
		return false
	}
	sess.mu.Lock()
	regDead := sess.regDead
	sess.mu.Unlock()
	if rs.sess == sess && !regDead {
		s.noteLastRegRaw(aor, raw)
		sess.noteRegInFlight(aor, meta.callID)
		return false // the newest flow itself refreshes freely
	}
	if regDead {
		emitLog("SIP relay stale-contact guard dropped REGISTER on retired flow remote=" + remoteAddrString(sess.remoteConn) + " aor=" + aor)
		return true
	}
	if s.regFlowAlive(rs) && sess.flowSeq.Load() < rs.sess.flowSeq.Load() {
		emitLog("SIP relay stale-contact guard dropped late REGISTER aor=" + aor + " old-flow remote=" + remoteAddrString(sess.remoteConn) + " newer-flow remote=" + remoteAddrString(rs.sess.remoteConn))
		return true
	}
	s.noteLastRegRaw(aor, raw)
	sess.noteRegInFlight(aor, meta.callID)
	return false
}

// noteLastRegRaw remembers the passed REGISTER request bytes per AOR.
func (s *sipRelayInstance) noteLastRegRaw(aor string, raw []byte) {
	s.mu.Lock()
	if s.lastRegRaw == nil {
		s.lastRegRaw = make(map[string][]byte)
	}
	s.lastRegRaw[aor] = append([]byte(nil), raw...)
	s.mu.Unlock()
}

// sendOwedRegistration re-sends the line's last REGISTER on the newer flow at
// once (#1618 newhead): after the heal refuses the late old-flow success the
// engine may already believe the line registered, so the relay itself sends
// the owed registration with a fresh Via branch (new transaction, contact
// re-applied by the registrar) instead of waiting for the ordinary refresh.
func (s *sipRelayInstance) sendOwedRegistration(aor string, newer *inboundFramedSession) {
	s.mu.Lock()
	raw, ok := s.lastRegRaw[aor]
	var seq uint64
	if ok {
		s.owedSeq++
		seq = s.owedSeq
	}
	s.mu.Unlock()
	if !ok || newer == nil {
		return
	}
	headers, body, sep := splitSipMessage(raw)
	if sep == "" {
		return
	}
	fresh := headers
	lines := strings.Split(headers, "\r\n")
	for i, line := range lines {
		trimmed := strings.TrimSpace(line)
		lower := strings.ToLower(trimmed)
		if strings.HasPrefix(lower, "via:") || strings.HasPrefix(lower, "v:") {
			val := trimmed
			if j := strings.Index(val, "branch="); j >= 0 {
				rest := val[j+len("branch="):]
				end := strings.IndexAny(rest, ";\r\n ")
				if end < 0 {
					end = len(rest)
				}
				newVal := val[:j+len("branch=")] + rest[:end] + fmt.Sprintf("owed%d", seq) + rest[end:]
				lines[i] = newVal
				fresh = strings.Join(lines, "\r\n")
			}
			break
		}
	}
	// #1618/#1241 follow-up strict registrar: the replay reuses the engine's
	// Call-ID, so RFC 3261 requires a higher CSeq than the replayed REGISTER's
	// (the registrar aborts the binding update when the same Call-ID arrives
	// with a lower or equal CSeq). Bump the sequence number by one and keep
	// the method, Call-ID, Contact and Authorization headers unchanged.
	fresh = owedBumpCSeq(fresh)
	rewritten, _, failReason := s.processOutboundSip([]byte(fresh+sep+string(body)), remoteAddrString(newer.initialClient), fmt.Sprintf("127.0.0.1:%d", s.localPort), newer.tailAddr, "")
	if failReason != "" {
		emitLog("SIP relay owed registration refused reason=" + failReason + " aor=" + aor)
		return
	}
	if err := newer.writeRemote(rewritten); err != nil {
		emitLog("SIP relay owed registration write failed remote=" + remoteAddrString(newer.remoteConn) + " aor=" + aor + " err=" + err.Error())
		return
	}
	emitLog("SIP relay owed registration sent remote=" + remoteAddrString(newer.remoteConn) + " aor=" + aor)
}

// owedBumpCSeq increments the CSeq sequence number of a replayed REGISTER by
// one (#1618/#1241 follow-up strict registrar): the replay reuses the engine's
// Call-ID, and RFC 3261 aborts the registrar's binding update when the same
// Call-ID arrives with a lower or equal CSeq. The method and the rest of the
// header value are preserved.
func owedBumpCSeq(headers string) string {
	lines := strings.Split(headers, "\r\n")
	for i, line := range lines {
		trimmed := strings.TrimSpace(line)
		lower := strings.ToLower(trimmed)
		if strings.HasPrefix(lower, "cseq:") {
			val := strings.TrimSpace(trimmed[len("cseq:"):])
			f := strings.Fields(val)
			if len(f) >= 1 {
				if n, err := strconv.Atoi(f[0]); err == nil {
					rest := val[len(f[0]):]
					prefix := line[:len(line)-len(trimmed)]
					lines[i] = prefix + "CSeq: " + strconv.Itoa(n+1) + rest
				}
			}
			break
		}
	}
	return strings.Join(lines, "\r\n")
}

// owedBranchSuffix reports whether branch carries the relay-initiated owed
// transaction marker (owed<seq> appended by sendOwedRegistration) and returns
// the engine's original branch with the marker stripped.
func owedBranchSuffix(branch string) (string, bool) {
	i := strings.LastIndex(branch, "owed")
	if i < 0 || i+4 >= len(branch) {
		return branch, false
	}
	tail := branch[i+4:]
	if tail == "" {
		return branch, false
	}
	for k := 0; k < len(tail); k++ {
		if tail[k] < '0' || tail[k] > '9' {
			return branch, false
		}
	}
	return branch[:i], true
}

// rewireOwedResponse re-originates a response that belongs to a relay-initiated
// owed REGISTER transaction back onto the engine's own REGISTER transaction
// (#1618/#1241 follow-up challenge/401): the top Via branch loses the owed<seq>
// marker so it matches the engine transaction's branch again, and the CSeq
// sequence number is restored to the replayed REGISTER's original number so
// the response's CSeq agrees with that transaction. Without this a registrar's
// 401/407 challenge for the owed REGISTER reaches the engine as a stray
// response no transaction matches, the engine never retries with re-calculated
// credentials, and the renewal dies on strict registrars.
func (s *sipRelayInstance) rewireOwedResponse(headers string) string {
	meta := parseSipMeta(headers)
	if !meta.isResponse || meta.topViaBranch == "" {
		return headers
	}
	if _, ok := owedBranchSuffix(meta.topViaBranch); !ok {
		return headers
	}
	aor := registerAor(headers)
	if aor == "" {
		return headers
	}
	s.mu.Lock()
	raw := s.lastRegRaw[aor]
	s.mu.Unlock()
	origCSeq := -1
	if len(raw) > 0 {
		if h2, _, sep2 := splitSipMessage(raw); sep2 != "" {
			for _, line := range strings.Split(h2, "\r\n") {
				tr := strings.TrimSpace(line)
				if strings.HasPrefix(strings.ToLower(tr), "cseq:") {
					val := strings.TrimSpace(tr[len("cseq:"):])
					f := strings.Fields(val)
					if len(f) >= 1 {
						if n, err := strconv.Atoi(f[0]); err == nil {
							origCSeq = n
						}
					}
					break
				}
			}
		}
	}
	lines := strings.Split(headers, "\r\n")
	viaTopDone := false
	for i, line := range lines {
		trimmed := strings.TrimSpace(line)
		lower := strings.ToLower(trimmed)
		if !viaTopDone && (strings.HasPrefix(lower, "via:") || strings.HasPrefix(lower, "v:")) {
			viaTopDone = true
			if j := strings.Index(trimmed, "branch="); j >= 0 {
				rest := trimmed[j+len("branch="):]
				end := strings.IndexAny(rest, ";\r\n ")
				if end < 0 {
					end = len(rest)
				}
				cur := rest[:end]
				if base, isOwed := owedBranchSuffix(cur); isOwed {
					newVal := trimmed[:j+len("branch=")] + base + rest[end:]
					lines[i] = line[:len(line)-len(trimmed)] + newVal
				}
			}
			continue
		}
		if strings.HasPrefix(lower, "cseq:") && origCSeq >= 0 {
			val := strings.TrimSpace(trimmed[len("cseq:"):])
			f := strings.Fields(val)
			if len(f) >= 1 {
				if _, err := strconv.Atoi(f[0]); err == nil {
					rest := val[len(f[0]):]
					prefix := line[:len(line)-len(trimmed)]
					lines[i] = prefix + "CSeq: " + strconv.Itoa(origCSeq) + rest
				}
			}
		}
	}
	return strings.Join(lines, "\r\n")
}

// noteRegInFlight records that this flow forwarded a REGISTER for aor whose
// final response has not come back yet (#1241 stale-contact carry-call race).
func (sess *inboundFramedSession) noteRegInFlight(aor, callID string) {
	sess.mu.Lock()
	if sess.regPending == nil {
		sess.regPending = make(map[string]string)
	}
	sess.regPending[aor] = callID
	sess.mu.Unlock()
}

// noteRegAnswered clears the in-flight marker once the final response for that
// REGISTER came back on this flow.
func (sess *inboundFramedSession) noteRegAnswered(aor, callID string) {
	sess.mu.Lock()
	if sess.regPending != nil {
		if cur, ok := sess.regPending[aor]; !ok || cur == callID {
			delete(sess.regPending, aor)
		}
	}
	sess.mu.Unlock()
}

// regInFlight reports whether this flow still has an unanswered forwarded
// REGISTER for aor upstream.
func (sess *inboundFramedSession) regInFlight(aor string) bool {
	sess.mu.Lock()
	defer sess.mu.Unlock()
	_, ok := sess.regPending[aor]
	return ok
}

// quarantineCarryCallOldFlow retires an old flow's registration for aor when
// supersedeOldFlows must leave its leg alone because it carries call or
// subscription state, while the flow may still hold an unanswered REGISTER
// for aor in its connection buffer (#1241 stale-contact carry-call race): the
// waiting bytes can flush late and replace the newer registration at the
// PBX. Retiring the flow stops any further REGISTER through it; the late
// delivery itself is healed when its success comes back superseded (see
// noteRegisterResponse). A flow that still carries another line's live
// registration is only logged: retiring it would block that line's refresh.
func (s *sipRelayInstance) quarantineCarryCallOldFlow(aor string, old *inboundFramedSession) {
	if !old.regInFlight(aor) {
		return
	}
	protect := false
	for a2 := range s.sessRegs[old] {
		if a2 == aor {
			continue
		}
		rf := s.regFlows[a2]
		if rf == nil || rf.sess == old {
			protect = true
			break
		}
	}
	if !protect {
		old.mu.Lock()
		old.regDead = true
		remote := old.remoteConn
		old.mu.Unlock()
		emitLog("SIP relay stale-contact guard quarantined call-carrying old flow remote=" + remoteAddrString(remote) + " aor=" + aor + " late REGISTER in flight protect=false")
		return
	}
	old.mu.Lock()
	remote := old.remoteConn
	old.mu.Unlock()
	emitLog("SIP relay stale-contact guard quarantined call-carrying old flow remote=" + remoteAddrString(remote) + " aor=" + aor + " late REGISTER in flight protect=true")
}

// quarantineSafeFilterOldFlow is quarantineCarryCallOldFlow for candidates
// skipped by the safe filter after s.mu is released: a closable old flow that
// carries call/setup state never still owns another AOR's live registration
// (stillOwns skipped it earlier), so retiring it for registration cannot
// block another line.
func (s *sipRelayInstance) quarantineSafeFilterOldFlow(aor string, old *inboundFramedSession) {
	if !old.regInFlight(aor) {
		return
	}
	old.mu.Lock()
	old.regDead = true
	remote := old.remoteConn
	old.mu.Unlock()
	emitLog("SIP relay stale-contact guard quarantined call-carrying old flow remote=" + remoteAddrString(remote) + " aor=" + aor + " late REGISTER in flight protect=false")
}

// supersedeOldFlows closes every older flow that still carries a confirmed
// registration of the same AOR once a newer flow confirmed it (#1241 second
// cause): nothing more may be sent for the line on the old connection,
// including bytes still waiting in its kernel buffer — the remote leg is
// reset (RST) so waiting REGISTER bytes are discarded instead of delivered
// late to replace the newer registration. Call legs, setup dialogs and
// orphaned legs with live call state are preserved (mid-call switch keeps
// working both ways), and a flow still owning another AOR is left alone.
func (s *sipRelayInstance) supersedeOldFlows(aor string, keep *inboundFramedSession) {
	s.mu.Lock()
	all := append([]*inboundFramedSession(nil), s.inboundSessions...)
	all = append(all, s.orphanSessions...)
	type cand struct {
		sess   *inboundFramedSession
		remote net.Conn
	}
	var closable []cand
	for _, old := range all {
		if old == keep || old.isClosed() {
			continue
		}
		if !s.sessRegs[old][aor] {
			continue
		}
		if old.flowSeq.Load() >= keep.flowSeq.Load() {
			continue
		}
		old.mu.Lock()
		orphaned := old.orphaned
		callish := orphaned && (old.orphanCall || old.byeSeen || len(old.orphanHold) > 0)
		busy := len(old.adopted) > 0 // adopted answering conns keep dialogs on this leg
		remote := old.remoteConn
		old.mu.Unlock()
		if callish || busy {
			s.quarantineCarryCallOldFlow(aor, old)
			continue
		}
		// Live non-INVITE dialogs (MWI/SUBSCRIBE) on the old flow must keep
		// their leg: resetting it would kill subscription delivery mid-switch.
		s.adoptMu.Lock()
		liveDialog := false
		for _, e := range s.adoptOrder {
			// After a held INVITE is delivered, a new REGISTER 200 may
			// arrive before the first answer. Keep its original response
			// path even without SDP, bounded by the orphan lifetime.
			if e.sess != adoptableSession(old) || (e.invite && !orphaned) {
				continue
			}
			if (e.branch != "" && s.adoptByBranch[e.branch] == adoptableSession(old)) ||
				(e.callID != "" && s.adoptByCallID[e.callID] == adoptableSession(old)) {
				liveDialog = true
				break
			}
		}
		s.adoptMu.Unlock()
		if liveDialog {
			s.quarantineCarryCallOldFlow(aor, old)
			continue
		}
		stillOwns := false
		for a2 := range s.sessRegs[old] {
			rf := s.regFlows[a2]
			if rf == nil || rf.sess == old {
				stillOwns = true
				break
			}
		}
		if stillOwns {
			s.quarantineCarryCallOldFlow(aor, old)
			continue
		}
		if remote != nil {
			closable = append(closable, cand{old, remote})
		}
	}
	s.mu.Unlock()
	var safe []cand
	for _, c := range closable {
		if s.sessIsCallLeg(c.sess) || s.sessHasSetupCallDialog(c.sess) {
			// #1241 twoconfirmed fault 2: the preserved ringing/call leg may
			// still hold an unanswered REGISTER in its connection buffer;
			// quarantine it exactly like the callish/busy skips above so the
			// late flush cannot replace the newer registration unnoticed.
			s.quarantineSafeFilterOldFlow(aor, c.sess)
			continue
		}
		safe = append(safe, c)
	}
	for _, c := range safe {
		if s.sessIsCallLeg(c.sess) || s.sessHasSetupCallDialog(c.sess) {
			continue
		}
		closeRemoteDiscard(c.remote)
		emitLog("SIP relay stale-contact guard superseded old flow remote=" + remoteAddrString(c.remote) + " aor=" + aor)
		c.sess.close()
	}
}

// closeRemoteDiscard resets a TCP-family connection so kernel-waiting bytes
// are discarded instead of flushed (graceful close would still deliver them).
func closeRemoteDiscard(conn net.Conn) {
	type lingerSetter interface{ SetLinger(sec int) error }
	switch t := conn.(type) {
	case *net.TCPConn:
		_ = t.SetLinger(0)
	case lingerSetter:
		_ = t.SetLinger(0)
	case interface{ NetConn() net.Conn }:
		if inner, ok := t.NetConn().(lingerSetter); ok {
			_ = inner.SetLinger(0)
		}
	}
	_ = conn.Close()
}

// noteRegFlowClosed forgets a session's registration state when its remote leg
// ends (#1241 second cause): a flow that carried a registration but lost its
// connection must not keep guarding the line, and the affected lines re-arm
// re-registration through whatever flow is live next.
func (s *sipRelayInstance) noteRegFlowClosed(sess *inboundFramedSession) {
	var closed []string
	s.mu.Lock()
	if s.sessRegs != nil {
		delete(s.sessRegs, sess)
	}
	if s.regFlows != nil {
		for aor, rs := range s.regFlows {
			if rs.sess == sess {
				delete(s.regFlows, aor)
				closed = append(closed, aor)
			}
		}
	}
	s.mu.Unlock()
	for _, aor := range closed {
		emitLog("SIP relay registration flow closed aor=" + aor + " re-register owed")
	}
}

// adopted answering connection (#1282): the orphan window (engine conn ended)
// kept the leg listening and routed inbound frames to the instance's current
// authed conn; the engine re-dialing an answering connection for the dialog
// must take direct delivery back — RFC 3261 section 18.2.2 responses travel
// on the connection that answers, and starving it leaves the INVITE server
// transaction without its dialog frames (Error [in], 503-class transport
// failure in the S20 ringing-loss rounds). Leftover held frames flush to the
// answering conn in order before delivery switches; a mid-batch write failure
// re-holds the suffix at the queue front (logged revive-flush-failed with the
// held-frames-lost count) and retries it once — nothing silently dropped.
func (s *sipRelayInstance) reviveOrphanedSession(sess *inboundFramedSession, answering net.Conn) {
	s.removeOrphan(sess)
	sess.mu.Lock()
	holds := sess.orphanHold
	sess.orphanHold = nil
	sess.orphanHoldBytes = 0
	sess.mu.Unlock()
	if len(holds) > 0 {
		if s.flushOrphanHoldsLocked(sess, answering, holds) {
			// revive-mid-batch-write-failure: the suffix was re-held at the
			// queue front; retry it to the answering conn once before delivery
			// switches so a transient write failure still delivers in order.
			s.retryReviveFlushOnce(sess, answering)
		}
	}
	sess.mu.Lock()
	if sess.orphaned {
		sess.orphaned = false
	}
	// #1241 second cause: a revived leg is live again for registration
	// purposes; the kept-leg/orphan retirement must not follow it.
	sess.regDead = false
	if sess.orphanTimer != nil {
		sess.orphanTimer.Stop()
		sess.orphanTimer = nil
	}
	// Delivery target before the orphan flag clears so no inbound frame can
	// observe orphaned=false with a nil activeClient in between.
	sess.activeClient = answering
	sess.mu.Unlock()
}

// flushOrphanHoldsLocked writes one already-collected hold batch to conn.
// A write failure mid-batch must not silently drop the suffix (#1282 ON-HOLD
// honesty, revive path): the failing frame onward is re-held at the queue
// front (order preserved, nothing delivered twice — dupNoteRequest runs only
// after a successful write) and retried on the next flush; the failure is
// logged with reason=revive-flush-failed and the re-held count as
// held-frames-lost so nothing is lost silently (close announces stranded
// holds held-frames-lost). Returns true when the batch failed mid-batch and
// the suffix was re-held at the queue front.
func (s *sipRelayInstance) flushOrphanHoldsLocked(sess *inboundFramedSession, conn net.Conn, batch [][]byte) bool {
	s.orphanWriteMu.Lock()
	failed := -1
	for i, f := range batch {
		if _, err := conn.Write(f); err != nil {
			failed = i
			break
		}
		s.dupNoteRequest(f)
		emitLog("SIP relay orphan-delivered remote=" + remoteAddrString(sess.remoteConn) + " reason=revive")
	}
	if failed >= 0 {
		rest := append([][]byte{}, batch[failed:]...)
		sess.mu.Lock()
		sess.orphanHold = append(rest, sess.orphanHold...)
		for _, f := range rest {
			sess.orphanHoldBytes += len(f)
		}
		sess.mu.Unlock()
		s.orphanWriteMu.Unlock()
		emitLog("SIP relay revive-flush failed, re-held remote=" + remoteAddrString(sess.remoteConn) + " count=" + fmt.Sprintf("%d", len(rest)) + " reason=revive-flush-failed held-frames-lost=" + fmt.Sprintf("%d", len(rest)))
		return true
	}
	s.orphanWriteMu.Unlock()
	return false
}

// retryReviveFlushOnce retries one revive-flush mid-batch failure: the re-held
// queue front drains to the answering conn once more (bounded single retry so
// a transient write failure still delivers in order before delivery switches;
// a still-failing conn re-holds and the honest terminal stands).
func (s *sipRelayInstance) retryReviveFlushOnce(sess *inboundFramedSession, answering net.Conn) {
	sess.mu.Lock()
	queue := append([][]byte{}, sess.orphanHold...)
	sess.orphanHold = nil
	sess.orphanHoldBytes = 0
	sess.mu.Unlock()
	if len(queue) == 0 {
		return
	}
	s.flushOrphanHoldsLocked(sess, answering, queue)
}

// dropOrphan closes an orphaned leg with a reason tag.
func (s *sipRelayInstance) dropOrphan(sess *inboundFramedSession, reason string) {
	sess.mu.Lock()
	if !sess.orphaned {
		sess.mu.Unlock()
		s.removeOrphan(sess)
		return
	}
	sess.orphaned = false
	if sess.orphanTimer != nil {
		sess.orphanTimer.Stop()
		sess.orphanTimer = nil
	}
	sess.mu.Unlock()
	s.removeOrphan(sess)
	emitLog("SIP relay orphan-closed remote=" + remoteAddrString(sess.remoteConn) + " reason=" + reason)
	sess.close()
}

// sipUserOfFrame returns the SIP user (line) a REGISTER request serves: the
// Contact user (the registering line's own contact) else the To AOR user.
// Non-REGISTER frames return "" (unknown line: legacy unscoped delivery);
// registration flows carry the line identity, call dialogs ride them.
func sipUserOfFrame(frame []byte) string {
	headers, _, sep := splitSipMessage(frame)
	if sep == "" {
		return ""
	}
	lines := strings.Split(headers, "\n")
	if len(lines) == 0 {
		return ""
	}
	first := strings.TrimSpace(lines[0])
	fields := strings.Fields(first)
	if len(fields) < 2 || strings.HasPrefix(fields[0], "SIP/2.0") {
		return ""
	}
	if !strings.EqualFold(fields[0], "REGISTER") {
		return ""
	}
	for _, ln := range lines {
		name, val := splitSipHeaderLine(ln)
		if name == "contact" || name == "m" {
			if u := uriUserOf(val); u != "" {
				return u
			}
		}
	}
	for _, ln := range lines {
		name, val := splitSipHeaderLine(ln)
		if name == "to" || name == "t" {
			if u := uriUserOf(val); u != "" {
				return u
			}
		}
	}
	return ""
}

// uriUserOf extracts the user part of the first sip: URI in val.
func uriUserOf(val string) string {
	low := strings.ToLower(val)
	off := 0
	if i := strings.Index(low, "sips:"); i >= 0 {
		off = i + 5
	} else if i := strings.Index(low, "sip:"); i >= 0 {
		off = i + 4
	} else {
		return ""
	}
	rest := val[off:]
	if semi := strings.IndexByte(rest, ';'); semi >= 0 {
		rest = rest[:semi]
	}
	user := rest
	if at := strings.IndexByte(rest, '@'); at >= 0 {
		user = rest[:at]
	}
	if colon := strings.IndexByte(user, ':'); colon >= 0 {
		user = user[:colon]
	}
	user = strings.Trim(user, "<> \t")
	if user == "" || strings.ContainsAny(user, "/?") {
		return ""
	}
	return user
}

// learnLineUser records the session's SIP user once known, from REGISTER
// frames (Contact user else To AOR user).
func (sess *inboundFramedSession) learnLineUser(frame []byte) {
	u := sipUserOfFrame(frame)
	if u == "" {
		return
	}
	sess.mu.Lock()
	if sess.lineUser == "" {
		sess.lineUser = u
	}
	sess.mu.Unlock()
}

// INVITE and its matching CANCEL (RFC 3261 §9.1) share the target.
// One old TCP flow can contain requests for more than one registered line.
func inboundRequestLine(frame []byte) string {
	headers, _, sep := splitSipMessage(frame)
	if sep == "" {
		return ""
	}
	lines := strings.Split(headers, "\n")
	if len(lines) == 0 {
		return ""
	}
	first := strings.TrimSpace(lines[0])
	fields := strings.Fields(first)
	if len(fields) < 2 || strings.HasPrefix(fields[0], "SIP/2.0") {
		return ""
	}
	if !strings.EqualFold(fields[0], "INVITE") && !strings.EqualFold(fields[0], "CANCEL") {
		return ""
	}
	u := ""
	for _, ln := range lines {
		name, val := splitSipHeaderLine(ln)
		if name == "to" || name == "t" {
			if x := uriUserOf(val); x != "" {
				u = x
				break
			}
		}
	}
	if u == "" && strings.Contains(fields[1], "@") {
		u = uriUserOf(fields[1])
	}
	return u
}

func (sess *inboundFramedSession) learnLineUserInbound(frame []byte) {
	u := inboundRequestLine(frame)
	if u == "" {
		return
	}
	sess.mu.Lock()
	if sess.lineUser == "" {
		sess.lineUser = u
	}
	sess.mu.Unlock()
}

// lineUserOf reports the session's learned line user under its lock.
func (sess *inboundFramedSession) lineUserOf() string {
	sess.mu.Lock()
	defer sess.mu.Unlock()
	return sess.lineUser
}

// setCurrentAuthed records the engine conn that passed the token gate and
// flushes any orphan-held frames to it (single-current-conn rule). Frames
// held by another line's orphan stay held: cross-line phones share one relay
// instance per PBX host:port:transport, and one line's held call must never
// flush onto another line's conn (responses would leave on the wrong
// connection). Unknown-line conns (legacy direct callers) keep flush-all.
func (s *sipRelayInstance) setCurrentAuthed(conn net.Conn) {
	s.setCurrentAuthedScoped(conn, nil)
}

// setCurrentAuthedScoped records conn as current with its frame's SIP user
// and flushes only same-line orphans to it.
func (s *sipRelayInstance) setCurrentAuthedScoped(conn net.Conn, frame []byte) {
	connUser := ""
	if frame != nil {
		connUser = sipUserOfFrame(frame)
	}
	s.registerCurrentLine(conn, connUser, true)
}

// A later REGISTER on the same stream adds a line. A refresh on a
// superseded stream must not take ownership back from the new connection.
func (s *sipRelayInstance) registerCurrentLine(conn net.Conn, user string, first bool) {
	s.mu.Lock()
	if !first && (conn != s.currentAuthed || user == "" || s.currentLines[user]) {
		s.mu.Unlock()
		return
	}
	lines := make(map[string]bool)
	if !first {
		for line := range s.currentLines {
			lines[line] = true
		}
	}
	if user != "" {
		lines[user] = true
	}
	s.currentAuthed = conn
	s.currentLines = lines
	orphans := append([]*inboundFramedSession(nil), s.orphanSessions...)
	s.mu.Unlock()
	for _, sess := range orphans {
		s.flushOrphanHolds(sess, conn, lines)
	}
}

func orphanLineMatches(lines map[string]bool, fallback string, frame []byte) bool {
	if len(lines) == 0 {
		return true
	}
	if target := inboundRequestLine(frame); target != "" {
		return lines[target]
	}
	return fallback == "" || lines[fallback]
}

func (s *sipRelayInstance) clearCurrentAuthed(conn net.Conn) {
	s.mu.Lock()
	if s.currentAuthed == conn {
		s.currentAuthed = nil
		s.currentLines = nil
	}
	s.mu.Unlock()
}

// flushOrphanHolds delivers held orphan frames to conn in received order.
// A write failure mid-batch must not silently drop the suffix (#1282 ON-HOLD
// honesty): the failing frame onward is re-held at the queue front (order
// preserved, nothing delivered twice — dupNoteRequest runs only after a
// successful write) and retried on the next flush; the failure is logged once.
func (s *sipRelayInstance) flushOrphanHolds(sess *inboundFramedSession, conn net.Conn, lines map[string]bool) {
	for {
		sess.mu.Lock()
		if len(sess.orphanHold) == 0 {
			sess.mu.Unlock()
			return
		}
		var batch, waiting [][]byte
		for _, f := range sess.orphanHold {
			if orphanLineMatches(lines, sess.lineUser, f) {
				batch = append(batch, f)
				sess.orphanHoldBytes -= len(f)
			} else {
				waiting = append(waiting, f)
			}
		}
		sess.orphanHold = waiting
		sess.mu.Unlock()
		if len(batch) == 0 {
			return
		}
		s.orphanWriteMu.Lock()
		failed := -1
		for i, f := range batch {
			if _, err := conn.Write(f); err != nil {
				failed = i
				break
			}
			s.dupNoteRequest(f)
			emitLog("SIP relay orphan-delivered remote=" + remoteAddrString(sess.remoteConn) + " reason=held")
		}
		if failed >= 0 {
			rest := append([][]byte{}, batch[failed:]...)
			sess.mu.Lock()
			sess.orphanHold = append(rest, sess.orphanHold...)
			for _, f := range rest {
				sess.orphanHoldBytes += len(f)
			}
			sess.mu.Unlock()
			s.orphanWriteMu.Unlock()
			emitLog("SIP relay orphan-held flush failed, re-held remote=" + remoteAddrString(sess.remoteConn) + " count=" + fmt.Sprintf("%d", len(rest)))
			return
		}
		s.orphanWriteMu.Unlock()
	}
}

// orphanDeliverable classifies a frame arriving on an orphaned leg: requests
// deliver; responses deliver only when they belong to an adopted call/dialog
// registered on this leg. Responses to transactions of the dead engine conn
// (e.g. the old REGISTER 200) are dropped.
func (s *sipRelayInstance) orphanDeliverable(sess *inboundFramedSession, frame []byte) bool {
	headers, _, sep := splitSipMessage(frame)
	if sep == "" {
		return false
	}
	meta := parseSipMeta(headers)
	if !meta.isResponse {
		return true
	}
	branch := topViaBranch(headers)
	callID := meta.callID
	if callID == "" {
		return false
	}
	s.adoptMu.Lock()
	byCall := s.adoptByCallID[callID]
	byBranch := s.adoptByBranch[branch]
	s.adoptMu.Unlock()
	if byCall == adoptableSession(sess) {
		return true
	}
	if branch != "" && byBranch == adoptableSession(sess) {
		return true
	}
	return false
}

// orphanDeliverOrHold delivers one classified orphan frame to the instance's
// current authed conn, or holds it bounded until one appears.
func (s *sipRelayInstance) orphanDeliverOrHold(sess *inboundFramedSession, frame []byte, raw []byte) bool {
	s.mu.Lock()
	cur := s.currentAuthed
	lines := s.currentLines
	s.mu.Unlock()
	sessUser := sess.lineUserOf()
	if cur != nil && !orphanLineMatches(lines, sessUser, raw) {
		cur = nil // another line's conn: never deliver this line's held frame onto it
	}
	if cur != nil {
		s.orphanWriteMu.Lock()
		_, err := cur.Write(frame)
		s.orphanWriteMu.Unlock()
		if err == nil {
			emitLog("SIP relay orphan-delivered remote=" + remoteAddrString(sess.remoteConn) + " reason=current")
			s.dupNoteRequest(raw)
			return true
		}
		s.clearCurrentAuthed(cur)
	}
	sess.mu.Lock()
	if len(sess.orphanHold) >= orphanHoldMaxFrames || sess.orphanHoldBytes+len(frame) > orphanHoldMaxBytes {
		sess.mu.Unlock()
		s.dropOrphan(sess, "overflow")
		return false
	}
	sess.orphanHold = append(sess.orphanHold, frame)
	sess.orphanHoldBytes += len(frame)
	sess.mu.Unlock()
	// #1241 D9: note the held request ring-once BEFORE it can be retransmitted
	// while held — without dupNoteRequest a far-end retransmission of the same
	// request passes dupSuppress (never noted) and is held again, then flushed
	// twice when the conn authenticates (ring-once broken in the held window).
	// The map is bounded and cleared with the orphan window (removeOrphan).
	s.dupNoteRequest(raw)
	return true
}

// dupRequestKey identifies a request for cross-leg duplicate suppression:
// method + Via branch + Call-ID (method part of the key, so a CANCEL reusing
// the INVITE branch is a different request and still delivered).
func (s *sipRelayInstance) dupRequestKey(frame []byte) string {
	headers, _, sep := splitSipMessage(frame)
	if sep == "" {
		return ""
	}
	meta := parseSipMeta(headers)
	if meta.isResponse {
		return ""
	}
	branch := topViaBranch(headers)
	if branch == "" && meta.callID == "" {
		return ""
	}
	return meta.method + "|" + branch + "|" + meta.callID
}

// dupSuppress checks the ring-once dedupe: an identical request already
// delivered from either leg of this relay instance is not delivered again.
func (s *sipRelayInstance) dupSuppress(frame []byte) bool {
	key := s.dupRequestKey(frame)
	if key == "" {
		return false
	}
	s.mu.Lock()
	active := len(s.orphanSessions) > 0
	seen := s.dupDelivered[key]
	s.mu.Unlock()
	if !active || !seen {
		return false
	}
	s.mu.Lock()
	if !s.dupLogged[key] {
		if s.dupLogged == nil {
			s.dupLogged = make(map[string]bool)
		}
		s.dupLogged[key] = true
		s.mu.Unlock()
		emitLog("SIP relay duplicate-request-suppressed key=" + key)
	} else {
		s.mu.Unlock()
	}
	return true
}

// dupNoteRequest records a delivered request while any orphan exists.
func (s *sipRelayInstance) dupNoteRequest(frame []byte) {
	key := s.dupRequestKey(frame)
	if key == "" {
		return
	}
	s.mu.Lock()
	if len(s.orphanSessions) > 0 {
		if s.dupDelivered == nil {
			s.dupDelivered = make(map[string]bool)
		}
		s.dupDelivered[key] = true
	}
	s.mu.Unlock()
}

func (sess *inboundFramedSession) writeClient(b []byte) error {
	sess.clientWriteMu.Lock()
	defer sess.clientWriteMu.Unlock()
	sess.mu.Lock()
	client := sess.activeClient
	closed := sess.closed
	sess.mu.Unlock()
	if closed || client == nil {
		return net.ErrClosed
	}
	_, err := client.Write(b)
	return err
}

func (sess *inboundFramedSession) writeRemote(b []byte) error {
	sess.remoteWriteMu.Lock()
	defer sess.remoteWriteMu.Unlock()
	sess.mu.Lock()
	remote := sess.remoteConn
	closed := sess.closed
	sess.mu.Unlock()
	if closed || remote == nil {
		return net.ErrClosed
	}
	_, err := remote.Write(b)
	if err == nil {
		sess.noteCallEndFrame(b)
	}
	return err
}

// noteCallEndFrame tracks the pragmatic call-end rule on an answered orphaned
// leg: the orphan closes once a BYE (or CANCEL) for the answered dialog
// completes (request seen and its final response observed).
func (sess *inboundFramedSession) noteCallEndFrame(b []byte) {
	headers, _, sep := splitSipMessage(b)
	if sep == "" {
		return
	}
	meta := parseSipMeta(headers)
	sess.mu.Lock()
	if !sess.orphaned {
		sess.mu.Unlock()
		return
	}
	if !meta.isResponse && (meta.method == "BYE" || meta.method == "CANCEL") {
		sess.byeSeen = true
	} else if meta.isResponse && meta.statusCode >= 200 && meta.cseqMethod == "BYE" {
		sess.byeFinalSeen = true
	} else if meta.isResponse && meta.statusCode >= 200 && meta.cseqMethod == "CANCEL" {
		sess.byeFinalSeen = true
	} else if meta.isResponse && meta.statusCode >= 200 && meta.cseqMethod == "INVITE" {
		sess.orphanCall = true
	}
	closeIt := sess.orphanCall && sess.byeSeen && sess.byeFinalSeen
	owner := sess.owner
	sess.mu.Unlock()
	if closeIt && owner != nil {
		owner.dropOrphan(sess, "call-end")
	}
}

func (sess *inboundFramedSession) close() {
	sess.closeOnce.Do(func() {
		sess.mu.Lock()
		sess.closed = true
		sess.orphaned = false
		if sess.orphanTimer != nil {
			sess.orphanTimer.Stop()
			sess.orphanTimer = nil
		}
		remote := sess.remoteConn
		held := len(sess.orphanHold)
		clients := []net.Conn{sess.initialClient}
		for c := range sess.adopted {
			if sess.servedAnswer != nil && sess.servedAnswer[c] {
				continue // #1241 round 6: leave a just-adopted answering conn to engine EOF
			}
			clients = append(clients, c)
		}
		sess.mu.Unlock()
		if held > 0 && sess.owner != nil {
			remoteDesc := "nil"
			if remote != nil {
				remoteDesc = remoteAddrString(remote)
			}
			emitLog("SIP relay orphan-close held-frames-lost count=" + fmt.Sprintf("%d", held) + " remote=" + remoteDesc)
		}
		if sess.owner != nil {
			sess.owner.unregisterInboundAdoption(sess)
			sess.owner.removeOrphan(sess)
		}
		if remote != nil {
			_ = remote.Close()
		}
		for _, c := range clients {
			if c != nil {
				_ = c.Close()
			}
		}
		if sess.owner != nil {
			sess.owner.noteRegFlowClosed(sess)
		}
	})
}

// topViaBranch returns the branch parameter of the top Via header.
func topViaBranch(headers string) string {
	for _, line := range strings.Split(strings.ReplaceAll(headers, "\r\n", "\n"), "\n") {
		trimmed := strings.TrimSpace(line)
		lower := strings.ToLower(trimmed)
		if !strings.HasPrefix(lower, "via:") && !strings.HasPrefix(lower, "v:") {
			continue
		}
		idx := strings.Index(lower, "branch=")
		if idx < 0 {
			return ""
		}
		rest := trimmed[idx+len("branch="):]
		end := len(rest)
		for i := 0; i < len(rest); i++ {
			if rest[i] == ';' || rest[i] == ',' || rest[i] == ' ' || rest[i] == '\t' {
				end = i
				break
			}
		}
		return strings.TrimSpace(rest[:end])
	}
	return ""
}

// registerInboundAdoption records an inbound request's branch/Call-ID
// against its session so a later reply on a new loopback connection
// can be adopted onto that session.
func (s *sipRelayInstance) registerInboundAdoption(sess adoptableSession, raw []byte) {
	headers, _, sep := splitSipMessage(raw)
	if sep == "" {
		return
	}
	meta := parseSipMeta(headers)
	if meta.isResponse {
		return
	}
	branch := topViaBranch(headers)
	if branch == "" && meta.callID == "" {
		return
	}
	s.adoptMu.Lock()
	defer s.adoptMu.Unlock()
	if s.adoptByBranch == nil {
		s.adoptByBranch = make(map[string]adoptableSession)
	}
	if s.adoptByCallID == nil {
		s.adoptByCallID = make(map[string]adoptableSession)
	}
	if branch != "" {
		s.adoptByBranch[branch] = sess
	}
	if meta.callID != "" {
		s.adoptByCallID[meta.callID] = sess
	}
	s.adoptOrder = append(s.adoptOrder, adoptEntry{branch, meta.callID, meta.method == "INVITE", sess})
	if len(s.adoptOrder) <= maxAdoptEntries {
		return
	}
	// Never the entry just added: its answer is still to come.
	oldest := 0
	for i, e := range s.adoptOrder[:len(s.adoptOrder)-1] {
		if !e.invite {
			oldest = i
			break
		}
	}
	s.keepAdoptEntriesLocked(func(i int, _ adoptEntry) bool { return i != oldest })
}

// keepAdoptEntriesLocked drops the other entries and rebuilds both maps from
// what is left; the latest entry of an identifier wins. Caller holds adoptMu.
func (s *sipRelayInstance) keepAdoptEntriesLocked(keep func(int, adoptEntry) bool) {
	var kept []adoptEntry
	s.adoptByBranch = make(map[string]adoptableSession)
	s.adoptByCallID = make(map[string]adoptableSession)
	for i, e := range s.adoptOrder {
		if !keep(i, e) {
			continue
		}
		kept = append(kept, e)
		if e.branch != "" {
			s.adoptByBranch[e.branch] = e.sess
		}
		if e.callID != "" {
			s.adoptByCallID[e.callID] = e.sess
		}
	}
	s.adoptOrder = kept
}

func (s *sipRelayInstance) unregisterInboundAdoption(sess adoptableSession) {
	s.adoptMu.Lock()
	defer s.adoptMu.Unlock()
	s.keepAdoptEntriesLocked(func(_ int, e adoptEntry) bool { return e.sess != sess })
}

// inDialogAdoptMethods are the methods an engine may send for an
// existing dialog on a freshly opened loopback connection (ACK for a
// 2xx, BYE, mid-dialog UPDATE, ...). New-dialog methods (INVITE,
// REGISTER, SUBSCRIBE, ...) are excluded from Call-ID adoption so a
// reused Call-ID can never splice an unrelated request onto another
// session's remote leg (checker find on #574).
var inDialogAdoptMethods = map[string]bool{
	"ACK": true, "BYE": true, "CANCEL": true, "PRACK": true,
	"UPDATE": true, "INFO": true, "NOTIFY": true, "REFER": true,
}

// lookupAdoptedSession matches the first frame on a new loopback
// connection against sessions that delivered an inbound request:
// replies match by Via branch; in-dialog requests the engine opens a
// fresh connection for (ACK/BYE) match by Call-ID.
//
// A response must carry BOTH identifiers and they must agree: the branch
// alone is a weak capability (it is a protocol identifier, not a secret), so
// a frame whose Call-ID is missing or maps to a different session - or to
// none - is not adopted even with a registered branch (#755 adversarial
// review). A request never matches by branch: the engine gives its own
// requests a branch of its own (RFC 3261 section 8.1.1.7).
func (s *sipRelayInstance) lookupAdoptedSession(firstFrame []byte) adoptableSession {
	headers, _, sep := splitSipMessage(firstFrame)
	if sep == "" {
		return nil
	}
	meta := parseSipMeta(headers)
	branch := topViaBranch(headers)
	s.adoptMu.Lock()
	defer s.adoptMu.Unlock()
	if meta.isResponse && branch != "" && meta.callID != "" {
		if sess, ok := s.adoptByBranch[branch]; ok && !sess.isClosed() && s.adoptByCallID[meta.callID] == sess {
			return sess
		}
	}
	if meta.callID != "" && !meta.isResponse && inDialogAdoptMethods[meta.method] {
		if sess, ok := s.adoptByCallID[meta.callID]; ok && !sess.isClosed() {
			return sess
		}
	}
	return nil
}

func (s *sipRelayInstance) trackInboundSession(sess *inboundFramedSession) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.inboundSessions = append(s.inboundSessions, sess)
}

func (s *sipRelayInstance) untrackInboundSession(sess *inboundFramedSession) {
	s.mu.Lock()
	defer s.mu.Unlock()
	kept := s.inboundSessions[:0]
	for _, cur := range s.inboundSessions {
		if cur != sess {
			kept = append(kept, cur)
		}
	}
	s.inboundSessions = kept
}

// adoptPeekGrace bounds how long a peeking handler waits for the
// engine's first frame before dialing anyway (idle pre-connect). The
// peek returns as soon as the frame is there; the grace only matters for
// engines that open a connection and send nothing first — those get their
// remote leg after the grace, with any partially-read bytes replayed
// byte-exactly.
//
// The engine connects in one pass of its main loop and writes in a later
// one. While the app shows an incoming call that loop is busy: on an
// emulator the 100 Trying came 611 ms after the connect (#1020). An answer
// that misses the grace is not adopted and the token gate refuses it, so
// the grace must be well above such a stall.
var adoptPeekGrace = 5 * time.Second

// recordingConn tees every byte read from the underlying connection
// so a timed-out peek can replay the exact prefix later.
type recordingConn struct {
	net.Conn
	mu      sync.Mutex
	rec     []byte
	stopped bool
}

// stop ends the recording: the connection may live as long as a registration.
func (c *recordingConn) stop() {
	c.mu.Lock()
	c.stopped, c.rec = true, nil
	c.mu.Unlock()
}

func (c *recordingConn) Read(p []byte) (int, error) {
	n, err := c.Conn.Read(p)
	if n > 0 {
		c.mu.Lock()
		if !c.stopped {
			c.rec = append(c.rec, p[:n]...)
		}
		c.mu.Unlock()
	}
	return n, err
}

// peekReplayConn serves a recorded prefix first, then the live conn.
type peekReplayConn struct {
	net.Conn
	prefix *bytes.Reader
}

func (c *peekReplayConn) Read(p []byte) (int, error) {
	if c.prefix.Len() > 0 {
		return c.prefix.Read(p)
	}
	return c.Conn.Read(p)
}

// peekFirstFrame reads the engine's first frame on a new loopback
// connection. It returns the reader to continue with and the frame
// (nil on the grace path, where the connection sent nothing complete
// within adoptPeekGrace and the recorded prefix is replayed instead).
// A non-nil error means the connection died or the relay stopped while peeking.
func peekFirstFrame(ctx context.Context, clientConn net.Conn) (*bufio.Reader, []byte, error) {
	rec := &recordingConn{Conn: clientConn}
	reader := bufio.NewReader(rec)
	type result struct {
		frame []byte
		err   error
	}
	ch := make(chan result, 1)
	go func() {
		frame, err := readSipTcpFrame(reader)
		ch <- result{frame, err}
	}()
	select {
	case r := <-ch:
		if r.err != nil {
			return reader, nil, r.err
		}
		rec.stop()
		return reader, r.frame, nil
	case <-ctx.Done():
		_ = clientConn.SetReadDeadline(time.Now())
		<-ch
		return reader, nil, ctx.Err()
	case <-time.After(adoptPeekGrace):
		_ = clientConn.SetReadDeadline(time.Now())
		r := <-ch
		_ = clientConn.SetReadDeadline(time.Time{})
		if r.err == nil {
			rec.stop()
			return reader, r.frame, nil
		}
		rec.mu.Lock()
		prefix := append([]byte(nil), rec.rec...)
		rec.mu.Unlock()
		replay := &peekReplayConn{Conn: clientConn, prefix: bytes.NewReader(prefix)}
		return bufio.NewReader(replay), nil, nil
	}
}

func startSipRelay(
	parentCtx context.Context,
	srv *tsnet.Server,
	getIP func() string,
	remoteHost string,
	remotePort int,
	transport string,
	tlsRootCAs *x509.CertPool,
) (*sipRelayInstance, error) {
	ctx, cancel := context.WithCancel(parentCtx)
	t := strings.ToUpper(strings.TrimSpace(transport))
	if t != "TCP" && t != "TLS" {
		t = "UDP"
	}

	inst := &sipRelayInstance{
		key:        fmt.Sprintf("%s:%d:%s", strings.ToLower(remoteHost), remotePort, t),
		transport:  t,
		remoteHost: remoteHost,
		remotePort: remotePort,
		srv:        srv,
		getIP:      getIP,
		ctx:        ctx,
		cancel:     cancel,
		tlsRootCAs: tlsRootCAs,
		authToken:  newRelayToken(),
	}

	switch t {
	case "UDP":
		if err := inst.startUdp(ctx); err != nil {
			cancel()
			return nil, err
		}
	case "TCP":
		if err := inst.startTcp(ctx); err != nil {
			cancel()
			return nil, err
		}
	case "TLS":
		if err := inst.startTlsTunnel(ctx); err != nil {
			cancel()
			return nil, err
		}
	}

	go inst.cleanupLoop(ctx)
	return inst, nil
}

func (s *sipRelayInstance) startUdp(ctx context.Context) error {
	localConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		return fmt.Errorf("listen local sip udp: %w", err)
	}
	tailConn, tailPortStr, err := s.openTailUdp()
	if err != nil {
		_ = localConn.Close()
		return err
	}

	s.mu.Lock()
	s.udpLocal = localConn
	s.udpTail = tailConn
	s.udpTailPort = tailPortStr
	s.localPort = localConn.LocalAddr().(*net.UDPAddr).Port
	s.mu.Unlock()

	localProxyAddr := fmt.Sprintf("127.0.0.1:%d", s.localPort)

	// Local liblinphone -> Tailnet PBX
	go func() {
		defer func() { _ = recover() }()
		buf := make([]byte, 65535)
		for {
			n, src, err := localConn.ReadFromUDP(buf)
			if err != nil {
				return
			}
			if !peerIsLoopback(src) {
				emitLog("SIP relay rejected non-loopback UDP peer: " + src.String())
				continue
			}
			// Peer-UID note (#491), UDP SIP leg: SO_PEERCRED cannot
			// gate UDP packet sources (kernel records peer creds only
			// for AF_UNIX; unconnected UDP has no peer socket at all —
			// see peer_cred.go and pumpLocalToTailnet). The controls
			// here are the loopback check above plus the token gate /
			// authorized-source binding below. No behavior change.
			// Auth gate (#491): when armed, a packet from a source that
			// has not presented the relay token is dropped; presenting
			// it authorizes that exact source for the relay's lifetime.
			token := s.tokenGate()
			packet := buf[:n]
			if token != "" {
				s.mu.Lock()
				authorized := s.udpAuthSource
				s.mu.Unlock()
				pass, newAuthorized := udpTokenGate(src, packet, token, authorized)
				if !pass {
					emitLog("SIP relay rejected unauthenticated UDP peer: " + src.String())
					continue
				}
				if newAuthorized != nil {
					s.mu.Lock()
					s.udpAuthSource = newAuthorized
					s.mu.Unlock()
				}
				// Strip before the outbound transform as well as after
				// it, so a rewrite that re-emits the param cannot leak it.
				packet = stripRelayToken(packet, token)
			} else {
				// Loopback-but-unbound/unverified source (#491 UDP
				// note): the token gate is not armed, so this packet
				// is accepted on the loopback IP check alone and no
				// authorized source is bound. Log once per relay;
				// forwarding behavior is unchanged.
				s.mu.Lock()
				firstUnverified := !s.loggedUdpUnverified
				s.loggedUdpUnverified = true
				s.mu.Unlock()
				if firstUnverified {
					emitLog("SIP relay UDP unverified-loopback-source accepted (token gate unarmed; UDP has no peer-UID credential) src=" + src.String())
				}
			}
			s.mu.Lock()
			s.lastClient = src
			tc := s.udpTail
			tp := s.udpTailPort
			s.mu.Unlock()

			if tc == nil {
				continue
			}

			remoteAddr, err := s.resolveRemoteUdp(ctx)
			if err != nil {
				continue
			}

			tailIP := s.resolveTailIP(ctx)
			tailAddr := ""
			if tailIP != "" && tp != "" {
				tailAddr = net.JoinHostPort(tailIP, tp)
			}

			outPacket, refusal, failReason := s.processOutboundSip(packet, src.String(), localProxyAddr, tailAddr, tailIP)
			if failReason != "" {
				refuseUnrelayedMedia(refusal, failReason, func(b []byte) error {
					_, err := s.udpLocal.WriteToUDP(b, src)
					return err
				})
				continue
			}
			if token != "" {
				outPacket = stripRelayToken(outPacket, token)
			}
			if len(outPacket) > maxTailnetUDPPayload {
				// Same ID-0 fragmentation hazard as the media pumps
				// (see maxTailnetUDPPayload): never hand an oversize
				// datagram to the tsnet stack. SIP over UDP has no
				// segmentation fallback, so drop and log once —
				// an oversize sender must packetize, switch to TCP,
				// or shrink its headers; silently fragmenting only
				// worked while a lone datagram reassembled by luck.
				s.mu.Lock()
				firstOversize := !s.loggedUdpOversize
				s.loggedUdpOversize = true
				s.mu.Unlock()
				if firstOversize {
					emitLog(fmt.Sprintf("SIP relay UDP drop oversize size=%d limit=%d (would fragment with ID 0 over tailnet)", len(outPacket), maxTailnetUDPPayload))
				}
				continue
			}
			if _, werr := tc.WriteTo(outPacket, remoteAddr); werr != nil && ctx.Err() == nil {
				// Socket went stale after network change or Doze — trigger self-healing rebind
				s.rebindTailUdp()
			}
		}
	}()

	// Tailnet PBX -> Local liblinphone (self-healing: never dies on transient ReadFrom errors)
	go func() {
		defer func() { _ = recover() }()
		buf := make([]byte, 65535)
		for {
			if ctx.Err() != nil {
				return
			}
			s.mu.Lock()
			tc := s.udpTail
			s.mu.Unlock()

			if tc == nil {
				newConn, newPort, err := s.openTailUdp()
				if err != nil {
					select {
					case <-ctx.Done():
						return
					case <-time.After(1 * time.Second):
						continue
					}
				}
				s.mu.Lock()
				s.udpTail = newConn
				s.udpTailPort = newPort
				tc = newConn
				s.mu.Unlock()
			}

			n, _, err := tc.ReadFrom(buf)
			if err != nil {
				if ctx.Err() != nil {
					return
				}
				// Reopen tailnet UDP socket while keeping local 127.0.0.1 port alive
				_ = tc.Close()
				s.mu.Lock()
				if s.udpTail == tc {
					s.udpTail = nil
					s.udpTailPort = ""
				}
				s.mu.Unlock()
				select {
				case <-ctx.Done():
					return
				case <-time.After(400 * time.Millisecond):
				}
				continue
			}
			s.mu.Lock()
			client := s.lastClient
			s.mu.Unlock()
			if client == nil {
				continue
			}
			inPacket := s.processInboundSip(buf[:n])
			_, _ = localConn.WriteToUDP(inPacket, client)
		}
	}()

	go func() {
		<-ctx.Done()
		_ = localConn.Close()
		s.mu.Lock()
		tc := s.udpTail
		s.udpTail = nil
		s.mu.Unlock()
		if tc != nil {
			_ = tc.Close()
		}
	}()

	return nil
}

func (s *sipRelayInstance) openTailUdp() (net.PacketConn, string, error) {
	tailConn, err := listenTailnetUdp(s.srv, s.getIP)
	if err != nil {
		return nil, "", fmt.Errorf("listen tailnet sip udp: %w", err)
	}
	_, tailPortStr, _ := net.SplitHostPort(tailConn.LocalAddr().String())
	return tailConn, tailPortStr, nil
}

// rebindTailUdp closes the current tailnet UDP socket so the inbound pump reopens a fresh one
// bound to the active WireGuard/MagicSock stack without disrupting liblinphone's loopback port.
func (s *sipRelayInstance) rebindTailUdp() {
	s.mu.Lock()
	tc := s.udpTail
	s.udpTail = nil
	s.udpTailPort = ""
	s.cachedResolveAt = time.Time{}
	s.mu.Unlock()
	if tc != nil {
		_ = tc.Close()
	}
}

func (s *sipRelayInstance) startTcp(ctx context.Context) error {
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return fmt.Errorf("listen local sip tcp: %w", err)
	}
	s.tcpListen = ln
	s.localPort = ln.Addr().(*net.TCPAddr).Port
	localProxyAddr := fmt.Sprintf("127.0.0.1:%d", s.localPort)

	go func() {
		for {
			clientConn, err := ln.Accept()
			if err != nil {
				return
			}
			if !peerIsLoopback(clientConn.RemoteAddr()) {
				emitLog("SIP relay rejected non-loopback peer: " + clientConn.RemoteAddr().String())
				_ = clientConn.Close()
				continue
			}
			// Peer gate (#491): refuse verified-foreign dialers
			// (socket-inode ownership via netlink/proc, peer_inode.go;
			// real foreign SO_PEERCRED UIDs also refuse; unverifiable
			// accepts on the token gate only) here,
			// before the handler reads a byte or dials upstream.
			// See peer_cred.go.
			if relayPeerUIDRefused(clientConn) {
				_ = clientConn.Close()
				continue
			}
			go s.handleTcpConnection(ctx, clientConn, localProxyAddr)
		}
	}()

	go func() {
		<-ctx.Done()
		_ = ln.Close()
	}()
	return nil
}

// probeSipTlsDateCode dials inst's remote TLS leg — riding out transient
// first-dial failures (#1209 slow starts: tsnet reports connected while
// the peer path is still settling, so the first dial can hang until its
// window expires; retries ride out the settle window up to
// firstDialRideBudget) — and returns the
// certificate-setup failure code (-2 expired / -3 not yet valid via
// relayTLSDateFailureCode, -4 certificate not trusted via
// relayTLSSetupFailureCode, see bridge.go) plus the raw probe error;
// code -1 means the probe succeeded or failed for a non-cert reason.
// Shared by the async creation/reuse test connections (#1209, formerly
// the eager creation probe in startTlsTunnel and the #598 reuse probe
// in EnsureSipRelay's existing-hit branch), so a certificate rotated
// expired — or rotated untrusted (#1116) — on a live reused relay
// classifies exactly like creation-time failures. A successful probe
// connection is closed immediately; it carries no frames. On handshake
// error dialSipRemoteTLS has already closed the plain leg — never close
// it twice. Final verdicts never retry: a fast refusal (path up, peer
// refusing) and a certificate date/trust failure retrying cannot help,
// exactly as before; only hang-style transient failures keep retrying
// until the leg answers or firstDialRideBudget expires (each attempt gets
// its own growing window by attempt number, capped by the budget left). Non-cert
// failures stay lazy in both callers. Callers never wait
// for this on their own thread: kickAsyncDateProbe runs it off-thread and
// caches the verdict; the retry stays inside that one test connection
// (single-flight coalescing unchanged).
func probeSipTlsDateCode(inst *sipRelayInstance, parent context.Context) (int, error) {
	remoteTarget := net.JoinHostPort(inst.remoteHost, strconv.Itoa(inst.remotePort))
	var probeErr error
	// Ride out the settling peer path inside the one coalesced test
	// connection (#1209 pass mark): keep retrying until the remote TLS leg
	// answers, a final verdict (fast refusal, certificate date/trust), or
	// the ride-out budget expires; the verdict stays cached fail-closed
	// exactly as before once the test completes either way.
	rideEnd := time.Now().Add(firstDialRideBudget)
	attempt := 0
	for {
		if attempt > 0 {
			select {
			case <-parent.Done():
				return relayTLSSetupFailureCode(probeErr), probeErr
			case <-time.After(firstDialRetryGap):
			}
		}
		remaining := time.Until(rideEnd)
		if remaining <= 0 {
			break
		}
		if inst.ctx != nil && inst.ctx.Err() != nil {
			break // relay closed mid-probe: stop retrying
		}
		window := firstDialWindowByAttempt(attempt + 1)
		if window > remaining {
			window = remaining
		}
		probeCtx, probeCancel := context.WithTimeout(parent, window)
		probePlain, perr := inst.dialTCPImpl(probeCtx, remoteTarget)
		if perr != nil {
			probeCancel()
			probeErr = perr
			if isConnRefused(perr) || relayTLSSetupFailureCode(perr) != -1 ||
				errors.Is(perr, context.Canceled) {
				break // final verdict: retrying cannot help (give-up cancel)
			}
			attempt++
			continue
		}
		var probeTLS net.Conn
		probeTLS, terr := dialSipRemoteTLS(probeCtx, probePlain, inst.remoteHost, inst.tlsRootCAs)
		probeCancel()
		if terr != nil {
			probeErr = terr
			if isConnRefused(terr) || relayTLSSetupFailureCode(terr) != -1 ||
				errors.Is(terr, context.Canceled) {
				break // final verdict: retrying cannot help
			}
			attempt++
			continue
		}
		_ = probeTLS.Close()
		probeErr = nil
		break // healthy leg answered
	}
	return relayTLSSetupFailureCode(probeErr), probeErr
}

// isConnRefused reports fast-refusal dial errors (path up, peer refusing).
func isConnRefused(err error) bool {
	var opErr *net.OpError
	if errors.As(err, &opErr) {
		inner := opErr.Err
		if sc, ok := inner.(*os.SyscallError); ok {
			inner = sc.Err
		}
		msg := strings.ToLower(fmt.Sprint(inner))
		return strings.Contains(msg, "refused") || strings.Contains(msg, "reset")
	}
	msg := strings.ToLower(err.Error())
	return strings.Contains(msg, "refused") || strings.Contains(msg, "reset")
}

// kickAsyncDateProbe starts the relay-setup TLS test connection for inst
// OFF the caller's thread (#1209: the main thread never waits for network,
// including the retest of an existing relay). Only TLS legs probe the
// remote certificate date; TCP/UDP have no TLS leg and no-op. While one
// test is in flight a second kick coalesces into it (quick double-calls
// produce exactly one test connection), preserving the retest-on-each-
// call contract asynchronously: after a completion the next Ensure kicks
// a fresh test.
//
// The verdict is cached on inst (dateProbeDone/dateCode) so a later
// EnsureSipRelay returns -2/-3 fail-closed WITHOUT waiting and without
// network, and a wrong-date verdict emits RelayDateFailureCallback so
// the app surfaces the dedicated clock-skew refusal when the test
// completes (issue #598 semantics preserved). A not-trusted verdict
// (-4, #1116) is cached and emitted the same way. runGenAt/stopGenAt are
// the generations captured by the Ensure* caller: a stop/start or
// StopAllRelays that raced the test invalidates the completion (stale
// completions are discarded, never applied to a resurrected relay).
func kickAsyncDateProbe(inst *sipRelayInstance, runGenAt, stopGenAt uint64) {
	if inst.transport != "TLS" {
		return
	}
	inst.dateMu.Lock()
	if inst.dateProbeRun {
		inst.dateMu.Unlock()
		return // coalesce: one test connection per in-flight window
	}
	inst.dateProbeRun = true
	inst.dateMu.Unlock()

	go func() {
		code, probeErr := probeSipTlsDateCode(inst, context.Background())
		inst.dateMu.Lock()
		inst.dateProbeRun = false
		inst.dateProbeDone = true
		inst.dateCode = code
		inst.dateMu.Unlock()
		if probeErr != nil && code == -1 {
			// Non-date test failures stay lazy, exactly as before; the
			// line moves off the caller's thread with the test itself.
			emitLog("SIP relay probe dial failed (continuing lazy): " + inst.redactedLogKey() + ": " + probeErr.Error())
		}

		mu.Lock()
		stale := runGen != runGenAt || relayStopGen != stopGenAt || server == nil
		cur, ok := relays[inst.key]
		same := ok && cur == inst
		mu.Unlock()
		if stale || !same {
			// Stop/start or StopAllRelays raced the test connection:
			// discard the stale completion; never resurrect a closed
			// relay nor hand its verdict to a replacement.
			return
		}
		if code == -2 || code == -3 || code == -4 {
			// -4 rides the same callback channel (issue #1116): the
			// app re-syncs accounts and the gate renders the
			// certificate-not-trusted refusal from the cached code.
			emitLog(fmt.Sprintf("SIP relay cert probe failed (async): %s code=%d", inst.redactedLogKey(), code))
			emitRelayDateFailure(inst.key, code)
		}
	}()
}

// startTlsTunnel accepts the plaintext loopback leg from liblinphone and
// terminates TLS at the bridge (issue #377): the bridge dials the remote
// over tsnet and wraps that leg in TLS (ServerName = remote host, verified
// against tlsRootCAs or system roots — never insecure), then runs the same
// framed SIP/SDP processing and RTP relaying as the TCP path. The old
// blind io.Copy tunnel left SDP advertising c=127.0.0.1 with no media
// relay, so return RTP went to the far end's own loopback (RX=0).
// Plaintext exists only on the in-process loopback leg; the tsnet leg is
// TLS end-to-end between bridge and remote.
func (s *sipRelayInstance) startTlsTunnel(ctx context.Context) error {
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return fmt.Errorf("listen local sip tls: %w", err)
	}
	s.tcpListen = ln
	s.localPort = ln.Addr().(*net.TCPAddr).Port
	localProxyAddr := fmt.Sprintf("127.0.0.1:%d", s.localPort)

	// Issue #598 (parity with the startSocksTunnel eager probe, #625):
	// one test connection classifies a certificate-date failure on the
	// remote TLS leg. #1209: it runs OFF the caller's thread (kicked by
	// EnsureSipRelay after insertion, coalesced single-flight), so the
	// main thread never waits for network; the verdict is cached on the
	// relay and a wrong-date cert surfaces as the dedicated clock-skew
	// refusal via RelayDateFailureCallback when the test completes.
	// Non-date test failures stay lazy exactly as before: the lazy
	// per-connection dial keeps today's behavior either way.

	go func() {
		for {
			clientConn, err := ln.Accept()
			if err != nil {
				return
			}
			if !peerIsLoopback(clientConn.RemoteAddr()) {
				emitLog("SIP relay rejected non-loopback peer: " + clientConn.RemoteAddr().String())
				_ = clientConn.Close()
				continue
			}
			// Peer gate (#491 v2), as in startTcp. See peer_cred.go.
			if relayPeerUIDRefused(clientConn) {
				_ = clientConn.Close()
				continue
			}
			go s.handleTlsConnection(ctx, clientConn, localProxyAddr)
		}
	}()

	go func() {
		<-ctx.Done()
		_ = ln.Close()
	}()
	return nil
}

// dialTCPImpl dials the remote plain leg via tsnet, or via the injected
// dialTCP seam when set (tests).
func (s *sipRelayInstance) dialTCPImpl(ctx context.Context, remoteTarget string) (net.Conn, error) {
	if s.dialTCP != nil {
		return s.dialTCP(ctx, remoteTarget)
	}
	return s.srv.Dial(ctx, "tcp", remoteTarget)
}

func (s *sipRelayInstance) handleTlsConnection(ctx context.Context, clientConn net.Conn, localProxyAddr string) {
	defer func() { _ = recover() }()
	defer clientConn.Close()

	// Peer gate (#491): refuse verified-foreign dialers (socket-
	// inode ownership via netlink/proc; see peer_cred.go) before peeking a frame or
	// dialing upstream (accept loop checks too; direct handler
	// calls get the same gate).
	if relayPeerUIDRefused(clientConn) {
		return
	}

	// Peek the engine's first frame before dialing: if it answers an
	// inbound request delivered on another session, splice it onto
	// that session instead of dialing a reply-only remote leg (the
	// 32s inbound-break cure). A
	// connection that sends nothing within adoptPeekGrace is dialed
	// anyway with its recorded bytes replayed (see peekFirstFrame).
	clientReader, firstFrame, err := peekFirstFrame(ctx, clientConn)
	if err != nil {
		return
	}
	if firstFrame != nil {
		if sess := s.lookupAdoptedSession(firstFrame); sess != nil && sess.adoptClient(clientConn) {
			if ifs, ok := sess.(*inboundFramedSession); ok {
				ifs.holdServedAnswer(clientConn)
			}
			emitLog("SIP relay inbound answer adopted onto the request's connection")
			s.serveAdoptedOutbound(ctx, sess, clientConn, clientReader, firstFrame, localProxyAddr)
			return
		}
	}

	remoteTarget := net.JoinHostPort(s.remoteHost, strconv.Itoa(s.remotePort))
	// First real dial retry inside the relay (#1209 slow starts): a fresh
	// relay's first SIP TLS dial can fail transiently while the peer path
	// settles right after tsnet reports connected; dropping the connection
	// sends the engine into the 503 io-error refresher ladder and the line
	// registers only after ladder rungs. Ride the whole TLS dial out until
	// the remote leg answers, a final verdict (fast refusal, certificate
	// date/trust), or firstDialRideBudget expires — only then drop. The
	// engine keeps one connection and the REGISTER is delivered once the
	// dial succeeds; no 503 reaches the engine on a transient first
	// failure within the settle window.
	var tlsConn net.Conn
	var lastErr error
	success := false
	// Ride out the settling peer path (#1209 pass mark): the first dial can
	// hang until its window expires while tsnet still reports connected;
	// keep retrying until the remote leg answers, a final verdict, or the
	// ride-out budget expires — never drop the engine's connection into
	// the 503 io-error ladder on a transient first failure. #1319 revision:
	// the engine's loopback connection, not the relay ctx, is the caller's
	// give-up signal — watch it and stop the retry as soon as it closes.
	watch := watchEngine(clientConn, clientReader)
	rideEnd := time.Now().Add(firstDialRideBudget)
	attempt := 0
	for !success {
		if watch.fired() {
			return // engine hung up while retrying: nothing goes upstream
		}
		if attempt > 0 {
			select {
			case <-ctx.Done():
				return
			case <-watch.gone:
				return // engine hung up during the retry gap
			case <-time.After(firstDialRetryGap):
			}
		}
		remaining := time.Until(rideEnd)
		if remaining <= 0 {
			break
		}
		window := firstDialWindowByAttempt(attempt + 1)
		if window > remaining {
			window = remaining
		}
		// dialCtx must outlive the TLS handshake below (dialRemoteTLS derives
		// its handshake context from it): cancelling after Dial but before
		// the handshake fails every connection with context.Canceled
		// (review find). Every attempt gets its own growing window.
		dialCtx, dialCancel := context.WithTimeout(ctx, window)
		plainConn, perr := s.dialTCPImpl(dialCtx, remoteTarget)
		if perr != nil {
			dialCancel()
			lastErr = perr
			if watch.fired() {
				return // engine hung up while the dial failed: stop retrying
			}
			if ctx.Err() != nil {
				return // relay closed: stop retrying
			}
			if isConnRefused(perr) || errors.Is(perr, context.Canceled) {
				break // final verdict: retrying cannot help
			}
			attempt++
			continue
		}
		tc, terr := dialSipRemoteTLS(dialCtx, plainConn, s.remoteHost, s.tlsRootCAs)
		dialCancel()
		if terr != nil {
			// dialSipRemoteTLS has already closed the plain leg on
			// handshake error — never close it twice.
			lastErr = terr
			if watch.fired() {
				return // engine hung up during the handshake: nothing upstream
			}
			if ctx.Err() == nil {
				emitLog("SIP relay TLS handshake failed: " + s.redactedLogKey() + ": " + terr.Error())
			} else {
				return
			}
			if relayTLSSetupFailureCode(terr) != -1 || errors.Is(terr, context.Canceled) {
				break // certificate date/trust or give-up cancel: fail closed
			}
			attempt++
			continue
		}
		tlsConn = tc
		success = true
	}
	if !success {
		if lastErr != nil && ctx.Err() == nil {
			emitLog("SIP relay dial failed after retries: " + s.redactedLogKey() + ": " + lastErr.Error())
		}
		return
	}
	defer tlsConn.Close()
	// #1319 revision: the engine may hang up exactly while the remote leg
	// answered — check again right before the first frame goes upstream
	// (any byte the check tastes is replayed, nothing already read is lost)
	// so a call the user gave up never reaches the server late.
	watched := watch.shutdown()
	if !engineStillThere(clientConn, clientReader, &watched) {
		return
	}

	s.serveFramedConnectionWithFirst(ctx, clientConn, tlsConn, localProxyAddr, replayWatched(watched, clientReader), firstFrame)
}

// startSocksTunnel accepts the plaintext loopback leg and dials the
// remote through the configured SOCKS5 proxy (optionally over verified
// TLS when socksProxyTls is true), then verified SIP-over-TLS.
// relayProbeTimeout bounds the eager setup probe in startSocksTunnel
// (issue #625): healthy handshakes complete in milliseconds on LAN/
// tailnet paths; the bound only caps how long the ASYNC test connection
// may take before falling back to lazy per-connection dials (#1209: the
// test connection itself never blocks the Ensure* caller).
const relayProbeTimeout = 3 * time.Second

// firstDialRetryGap is the pause between bounded first-dial retry attempts
// (#1209 slow starts): tsnet reports connected while the peer path
// (magicsock/DERP/WireGuard to the relay target) is still settling, so the
// first dial of a fresh relay can hang until its window expires; a quick
// retry rides out the transient window instead of dropping the engine's
// connection into the 503 io-error refresher ladder.
const firstDialRetryGap = 300 * time.Millisecond

// firstDialWindowByAttempt returns ONE ride-out attempt's window by its
// 1-based attempt number (#1319 window revision): GROWING windows instead
// of fixed — 1.5 / 2 / 3 / 5 s, then all the rest ~7s — shared by the TLS
// handler, the TCP handler and the async test connection. Fixed windows
// broke both ends of the settle race: a hung first attempt burned its whole
// fixed window before the first retry (a 3s attempt + 300ms gap = 3.3s of
// overhead, and a normal start that already takes 3.0-3.6s to registered
// lands at 6.3-6.9s, missing the 6.0s pass mark), while last-attempt-gets-
// rest capped every attempt at ~3.3s so a very slow network needing 4-12s
// TCP+TLS — which used to connect inside the old 12s per-connection window —
// never did (regression). Growing windows keep the first attempts short
// (a hung first attempt costs 1.5s + 300ms = 1.8s of overhead, start stays
// under the pass mark) and let later attempts grow long enough for slow
// legs (5s, then ~7s) inside the same firstDialRideBudget TOTAL; callers
// cap the window by the budget left so the TOTAL never overshoots.
func firstDialWindowByAttempt(attempt int) time.Duration {
	switch attempt {
	case 1:
		return 1500 * time.Millisecond
	case 2:
		return 2 * time.Second
	case 3:
		return 3 * time.Second
	case 4:
		return 5 * time.Second
	default:
		return 7 * time.Second // all the rest
	}
}

// firstDialRideBudget bounds the whole first-dial ride-out (#1209 pass
// mark): while the peer path settles the first dial can hang until its
// window expires again and again; retry until the remote leg answers, a
// final verdict, or this budget expires, so a settle shorter than the
// budget never drops the engine's connection into the 503 io-error
// ladder. Every attempt keeps its own growing dial window
// (firstDialWindowByAttempt, shared by the TLS/TCP handlers and the test
// connection), capped by the budget that is left; final verdicts (fast
// refusal, certificate date/trust) never retry and fail exactly as before.
const firstDialRideBudget = 20 * time.Second

func (s *sipRelayInstance) startSocksTunnel(ctx context.Context) error {
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return fmt.Errorf("listen local sip socks: %w", err)
	}
	s.tcpListen = ln
	s.localPort = ln.Addr().(*net.TCPAddr).Port
	localProxyAddr := fmt.Sprintf("127.0.0.1:%d", s.localPort)

	// Issue #625 Go leg: one eager probe dial so a certificate-date
	// failure on the remote (or proxy) TLS leg surfaces NOW as the
	// Ensure* date code instead of being swallowed per-connection
	// (handleSocksConnection drops dial errors) and rendering as a
	// bare unavailable later. Issue #1116: a certificate-not-trusted
	// failure (-4) fails creation the same way. Non-date, non-cert
	// probe failures (remote unreachable, slow) do NOT fail creation —
	// the lazy per-connection dial with retries keeps today's
	// behavior. A successful probe connection is closed immediately;
	// it carries no frames.
	probeCtx, probeCancel := context.WithTimeout(ctx, relayProbeTimeout)
	probeConn, probeErr := s.dialSocksRemoteOnce(probeCtx)
	probeCancel()
	if probeErr != nil {
		if relayTLSSetupFailureCode(probeErr) != -1 {
			_ = ln.Close()
			return probeErr
		}
		emitLog("SIP relay probe dial failed (continuing lazy): " + s.redactedLogKey() + ": " + probeErr.Error())
	} else {
		_ = probeConn.Close()
	}

	go func() {
		for {
			clientConn, err := ln.Accept()
			if err != nil {
				return
			}
			if !peerIsLoopback(clientConn.RemoteAddr()) {
				emitLog("SIP relay rejected non-loopback peer: " + clientConn.RemoteAddr().String())
				_ = clientConn.Close()
				continue
			}
			// Peer gate (#491 v2), as in startTcp. See peer_cred.go.
			if relayPeerUIDRefused(clientConn) {
				_ = clientConn.Close()
				continue
			}
			go s.handleSocksConnection(ctx, clientConn, localProxyAddr)
		}
	}()

	go func() {
		<-ctx.Done()
		_ = ln.Close()
	}()
	return nil
}

// dialSocksRemote dials the remote SIP leg with bounded retries
// (#500 follow-up from live S20 proof: transient SOCKS CONNECT
// failures during handoff must not kill the session outright).
// Each attempt gets its own 12s dial context; backoff stays inside
// the caller's ctx so cancellation still aborts promptly.
func (s *sipRelayInstance) dialSocksRemote(ctx context.Context) (net.Conn, error) {
	var lastErr error
	for attempt := 0; attempt < 3; attempt++ {
		if attempt > 0 {
			select {
			case <-ctx.Done():
				return nil, ctx.Err()
			case <-time.After(time.Duration(attempt) * 300 * time.Millisecond):
			}
		}
		conn, err := s.dialSocksRemoteOnce(ctx)
		if err == nil {
			return conn, nil
		}
		lastErr = err
	}
	return nil, lastErr
}

func (s *sipRelayInstance) dialSocksRemoteOnce(ctx context.Context) (net.Conn, error) {
	dialCtx, dialCancel := context.WithTimeout(ctx, 12*time.Second)
	defer dialCancel()
	var d net.Dialer
	rawConn, err := d.DialContext(dialCtx, "tcp", s.socksProxy)
	if err != nil {
		emitLog("SIP relay SOCKS dial failed: " + s.redactedLogKey() + ": " + err.Error())
		return nil, err
	}
	var proxyConn net.Conn = rawConn
	if s.socksProxyTls {
		// Verify TLS to the SOCKS5 proxy BEFORE running RFC 1928/1929 handshake.
		proxyConn, err = dialRemoteTLS(dialCtx, rawConn, s.socksProxyHost, s.tlsRootCAs)
		if err != nil {
			emitLog("SIP relay SOCKS TLS handshake failed: " + s.redactedLogKey() + ": " + err.Error())
			return nil, err
		}
	}
	if err := socks5Connect(dialCtx, proxyConn, s.remoteHost, s.remotePort, s.socksUser, s.socksPassword); err != nil {
		emitLog("SIP relay SOCKS handshake failed: " + s.redactedLogKey() + ": " + err.Error())
		_ = proxyConn.Close()
		return nil, err
	}
	tlsConn, err := dialSipRemoteTLS(dialCtx, proxyConn, s.remoteHost, s.tlsRootCAs)
	if err != nil {
		emitLog("SIP relay TLS handshake failed: " + s.redactedLogKey() + ": " + err.Error())
		return nil, err
	}
	return tlsConn, nil
}

// reuseSocksDateCode probes an existing SOCKS-leg relay's remote SIP TLS
// leg once (#598 residual reuse probe, mirroring the eager creation probe
// in startSocksTunnel): a certificate rotated expired — or rotated
// untrusted (#1116) — on a live reused relay must surface as the Ensure*
// setup code instead of being swallowed per-connection. Returns the
// setup failure code (-2/-3 date, -4 certificate not trusted) or -1
// (healthy, or non-cert failure — the lazy per-connection dial is
// unchanged). The probe connection is closed immediately; it carries no
// frames. The TURN leg is deliberately NOT probed here (allocation
// failures already carry their own reasons).
func reuseSocksDateCode(inst *sipRelayInstance) int {
	probeCtx, probeCancel := context.WithTimeout(context.Background(), relayProbeTimeout)
	defer probeCancel()
	probeConn, probeErr := inst.dialSocksRemoteOnce(probeCtx)
	if probeErr == nil {
		_ = probeConn.Close()
	}
	return relayTLSSetupFailureCode(probeErr)
}

func (s *sipRelayInstance) handleSocksConnection(ctx context.Context, clientConn net.Conn, localProxyAddr string) {
	defer func() { _ = recover() }()
	defer clientConn.Close()

	// Peer gate (#491): refuse verified-foreign dialers (socket-
	// inode ownership via netlink/proc; see peer_cred.go) before reading any client
	// byte (the TURN dial path reads the client while dialing) or
	// dialing the SOCKS leg.
	if relayPeerUIDRefused(clientConn) {
		return
	}

	// The engine answers an inbound request on a new loopback connection.
	// RFC 3261 section 18.2.2: "If the "sent-protocol" is a reliable
	// transport protocol such as TCP or SCTP, or TLS over those, the
	// response MUST be sent using the existing connection to the source of
	// the original request that created the transaction, if that connection
	// is still open." So splice such a connection onto the session that
	// delivered the request, as the Tailscale handlers do. Without this the
	// token gate refuses 100, 180 and 487 (they carry no Contact and so no
	// token), the caller hears no ringing and never sends CANCEL (#1020).
	clientReader, firstFrame, err := peekFirstFrame(ctx, clientConn)
	if err != nil {
		return
	}
	if firstFrame != nil {
		if sess := s.lookupAdoptedSession(firstFrame); sess != nil && sess.adoptClient(clientConn) {
			if ifs, ok := sess.(*inboundFramedSession); ok {
				ifs.holdServedAnswer(clientConn)
			}
			emitLog("SIP relay inbound answer adopted onto the request's connection")
			s.serveAdoptedOutbound(ctx, sess, clientConn, clientReader, firstFrame, localProxyAddr)
			return
		}
	}

	if s.turnMode {
		// Hand the peeked bytes on: the dial below reads the engine meanwhile.
		peeked := &replayConn{Conn: &bufferedConn{Conn: clientConn, reader: clientReader}, pre: firstFrame}
		remoteConn, client, err := s.dialSocksRemoteReadingClient(ctx, peeked)
		if err != nil {
			return
		}
		s.serveSocksTurnFramedConnection(ctx, client, remoteConn, localProxyAddr)
		return
	}
	remoteConn, err := s.dialSocksRemote(ctx)
	if err != nil {
		return
	}
	defer remoteConn.Close()
	s.serveFramedConnectionWithFirst(ctx, clientConn, remoteConn, localProxyAddr, clientReader, firstFrame)
}

// bufferedConn reads through the bufio.Reader that already holds bytes of Conn.
type bufferedConn struct {
	net.Conn
	reader *bufio.Reader
}

func (c *bufferedConn) Read(b []byte) (int, error) { return c.reader.Read(b) }

// engineWatcher watches the engine loopback connection while the relay
// rides the remote dial out (#1319 revision): the handler's ctx is the
// relay's lifetime, not the engine connection's, so a caller that hangs
// up must stop the retry at once instead of riding firstDialRideBudget
// and only then delivering the stale first frame (possibly the INVITE the
// caller already cancelled) upstream after the user gave up. Bytes read
// while watching are kept and replayed ahead of the pump stream, so
// nothing already read is lost.
type engineWatcher struct {
	conn     net.Conn
	reader   *bufio.Reader
	gone     chan struct{}
	done     chan struct{}
	stop     chan struct{}
	stopOnce sync.Once
	mu       sync.Mutex
	bytes    []byte
}

func watchEngine(conn net.Conn, reader *bufio.Reader) *engineWatcher {
	w := &engineWatcher{
		conn:   conn,
		reader: reader,
		gone:   make(chan struct{}),
		done:   make(chan struct{}),
		stop:   make(chan struct{}),
	}
	go w.loop()
	return w
}

func (w *engineWatcher) loop() {
	defer close(w.done)
	buf := make([]byte, 4096)
	for {
		n, err := w.reader.Read(buf)
		w.mu.Lock()
		if n > 0 {
			w.bytes = append(w.bytes, buf[:n]...)
		}
		w.mu.Unlock()
		select {
		case <-w.stop:
			return
		default:
		}
		if err != nil {
			close(w.gone)
			return
		}
	}
}

// fired reports whether the engine connection closed while watching.
func (w *engineWatcher) fired() bool {
	select {
	case <-w.gone:
		return true
	default:
		return false
	}
}

// shutdown stops the watcher after the remote leg answered and returns the
// bytes it kept; they replay ahead of the engine stream handed to the pump.
// The read deadline set to unblock the watcher is cleared again.
func (w *engineWatcher) shutdown() []byte {
	w.stopOnce.Do(func() { close(w.stop) })
	_ = w.conn.SetReadDeadline(time.Now())
	<-w.done
	_ = w.conn.SetReadDeadline(time.Time{})
	w.mu.Lock()
	defer w.mu.Unlock()
	return append([]byte(nil), w.bytes...)
}

// engineStillThere tastes the engine connection right before the first
// frame goes upstream (#1319 revision): the engine may hang up exactly
// while the remote leg answered after retries; delivering the stale first
// frame (possibly the INVITE the caller already cancelled) after the user
// gave up must not happen. The taste loses nothing: any byte it takes is
// appended to watched and replayed ahead of the pump stream, and bytes
// already read (firstFrame, buffered) stay in the stream.
func engineStillThere(clientConn net.Conn, clientReader *bufio.Reader, watched *[]byte) bool {
	_ = clientConn.SetReadDeadline(time.Now().Add(10 * time.Millisecond))
	defer func() { _ = clientConn.SetReadDeadline(time.Time{}) }()
	buf := make([]byte, 1)
	n, err := clientReader.Read(buf)
	if n > 0 {
		*watched = append(*watched, buf[:n]...)
	}
	if err != nil {
		if ne, ok := err.(net.Error); ok && ne.Timeout() {
			return true // open, nothing readable right now
		}
		return false // EOF or error: the engine connection is gone
	}
	return true
}

// replayReader wraps the engine stream so the watched bytes (and any byte
// tasted by the right-before-first-frame check) replay ahead of it.
func replayWatched(watched []byte, clientReader *bufio.Reader) *bufio.Reader {
	if len(watched) == 0 {
		return clientReader
	}
	return bufio.NewReader(io.MultiReader(bytes.NewReader(watched), clientReader))
}

// maxDialBacklog bounds what the engine may send while the SOCKS leg is dialled.
const maxDialBacklog = 64 << 10

// replayConn hands out bytes already read from the connection before new ones.
type replayConn struct {
	net.Conn
	pre []byte
}

func (c *replayConn) Read(b []byte) (int, error) {
	if len(c.pre) > 0 {
		n := copy(b, c.pre)
		c.pre = c.pre[n:]
		return n, nil
	}
	return c.Conn.Read(b)
}

// dialSocksRemoteReadingClient dials the SOCKS leg while reading the engine's
// messages. With the proxy down the dial fails and the engine's BYE never gets out;
// it must still end the call's media, or the TURN allocations outlive the call and
// every rebind renews them. The returned conn replays what was read.
func (s *sipRelayInstance) dialSocksRemoteReadingClient(ctx context.Context, client net.Conn) (net.Conn, net.Conn, error) {
	var pre []byte
	done := make(chan struct{})
	go func() {
		defer close(done)
		buf := make([]byte, 4096)
		for len(pre) < maxDialBacklog {
			n, err := client.Read(buf)
			if n > 0 {
				pre = append(pre, buf[:n]...)
				s.releaseMediaEndedIn(pre)
			}
			if err != nil {
				return
			}
		}
	}()
	dialRemote := s.dialSocksRemote
	if s.dialSocksRemoteFn != nil {
		dialRemote = s.dialSocksRemoteFn
	}
	remote, err := dialRemote(ctx)
	if err != nil {
		// #573: the SOCKS dial failed, but the engine may already have sent
		// the call-ending BYE. Stop the dial-time reader and keep draining
		// the client for a bounded grace period so a BYE that arrives after
		// the dial failure is still parsed and the call's media/TURN
		// allocation is released before the connection closes.
		s.drainClientLateBye(client, &pre, done)
		return nil, &replayConn{Conn: client, pre: pre}, err
	}
	_ = client.SetReadDeadline(time.Now())
	<-done
	_ = client.SetReadDeadline(time.Time{})
	return remote, &replayConn{Conn: client, pre: pre}, err
}

// socksDialFailGrace bounds the post-failure drain of the engine connection
// (#573): a BYE that lands after the SOCKS dial failed must still release
// its call's media and TURN allocation before the connection is closed.
const socksDialFailGrace = 750 * time.Millisecond

// drainClientLateBye stops the dial-time reader, then drains the engine
// connection until the grace deadline, parsing every complete SIP frame for
// dialog-ending BYEs. Bytes read before the dial failed stay in pre so a
// frame split across the two readers still parses whole.
func (s *sipRelayInstance) drainClientLateBye(client net.Conn, pre *[]byte, origDone <-chan struct{}) {
	graceEnd := time.Now().Add(socksDialFailGrace)
	_ = client.SetReadDeadline(time.Now())
	<-origDone
	_ = client.SetReadDeadline(graceEnd)
	defer func() { _ = client.SetReadDeadline(time.Time{}) }()
	buf := make([]byte, 4096)
	for {
		n, rerr := client.Read(buf)
		if n > 0 {
			// Keep the same bound as the dial-time backlog: a late BYE
			// is signaling-sized, and a failed dial must not buffer
			// unbounded engine bytes just to look for one.
			if len(*pre) < maxDialBacklog {
				room := maxDialBacklog - len(*pre)
				if n > room {
					n = room
				}
				*pre = append(*pre, buf[:n]...)
			}
			s.releaseMediaEndedIn(*pre)
		}
		if rerr != nil {
			return
		}
		if !time.Now().Before(graceEnd) {
			return
		}
	}
}

// releaseMediaEndedIn releases the media of calls ended by a BYE in raw.
func (s *sipRelayInstance) releaseMediaEndedIn(raw []byte) {
	r := bufio.NewReader(bytes.NewReader(raw))
	for {
		frame, err := readSipTcpFrame(r)
		if err != nil {
			return
		}
		headers, _, _ := splitSipMessage(frame)
		if meta := parseSipMeta(headers); !meta.isResponse && meta.method == "BYE" {
			s.releaseCallMediaIfDialogEnded(meta)
		}
	}
}

// socks5Connect drives an RFC 1928/1929 client handshake on an established
// connection (plain TCP or already wrapped in verified TLS): greeting
// (NO_AUTH, plus USERPASS when credentials are present), optional
// username/password auth, then CONNECT to host:port. Errors are
// category-only (never credentials).
func socks5Connect(ctx context.Context, conn net.Conn, host string, port int, user, pass string) error {
	if deadline, ok := ctx.Deadline(); ok {
		_ = conn.SetDeadline(deadline)
		defer func() { _ = conn.SetDeadline(time.Time{}) }()
	}
	writeAll := func(b []byte) error {
		for len(b) > 0 {
			n, err := conn.Write(b)
			if err != nil {
				return err
			}
			b = b[n:]
		}
		return nil
	}
	readN := func(n int) ([]byte, error) {
		buf := make([]byte, n)
		if _, err := io.ReadFull(conn, buf); err != nil {
			return nil, err
		}
		return buf, nil
	}

	greeting := []byte{0x05, 0x02, 0x00, 0x02}
	if user == "" && pass == "" {
		greeting = []byte{0x05, 0x01, 0x00}
	}
	if err := writeAll(greeting); err != nil {
		return fmt.Errorf("socks greeting write: %w", err)
	}
	sel, err := readN(2)
	if err != nil {
		return fmt.Errorf("socks greeting read: %w", err)
	}
	if sel[0] != 0x05 {
		return errors.New("socks malformed method selection")
	}
	switch sel[1] {
	case 0x00: // NO_AUTH accepted
	case 0x02: // USERPASS
		if user == "" || pass == "" {
			return errors.New("socks auth required but no credentials configured")
		}
		if len(user) > 255 || len(pass) > 255 {
			return errors.New("socks credentials too long")
		}
		req := make([]byte, 0, 3+len(user)+len(pass))
		req = append(req, 0x01, byte(len(user)))
		req = append(req, user...)
		req = append(req, byte(len(pass)))
		req = append(req, pass...)
		if err := writeAll(req); err != nil {
			return fmt.Errorf("socks auth write: %w", err)
		}
		st, err := readN(2)
		if err != nil {
			return fmt.Errorf("socks auth read: %w", err)
		}
		if st[0] != 0x01 || st[1] != 0x00 {
			return errors.New("socks authentication refused")
		}
	case 0xFF:
		return errors.New("socks no acceptable methods")
	default:
		return errors.New("socks malformed method selection")
	}

	addr, err := socks5Address(host, port)
	if err != nil {
		return err
	}
	connectReq := append([]byte{0x05, 0x01, 0x00}, addr...)
	if err := writeAll(connectReq); err != nil {
		return fmt.Errorf("socks connect write: %w", err)
	}
	head, err := readN(4)
	if err != nil {
		return fmt.Errorf("socks connect read: %w", err)
	}
	if head[0] != 0x05 || head[2] != 0x00 {
		return errors.New("socks malformed connect reply")
	}
	rep := head[1]
	var addrLen int
	switch head[3] {
	case 0x01:
		addrLen = 4
	case 0x04:
		addrLen = 16
	case 0x03:
		lb, err := readN(1)
		if err != nil {
			return fmt.Errorf("socks connect read: %w", err)
		}
		if lb[0] == 0 {
			return errors.New("socks malformed connect reply")
		}
		// Length byte already consumed above; remaining is the
		// domain bytes only (issue #53 reconciliation: the extra
		// +1 read one byte past an ATYP=0x03 bound address and
		// hung the handshake until timeout).
		addrLen = int(lb[0])
	default:
		return errors.New("socks malformed connect reply")
	}
	if _, err := readN(addrLen + 2); err != nil {
		return fmt.Errorf("socks connect read: %w", err)
	}
	if rep != 0x00 {
		return fmt.Errorf("socks connect refused rep=0x%02x", rep)
	}
	return nil
}

func socks5Address(host string, port int) ([]byte, error) {
	if port < 1 || port > 65535 {
		return nil, errors.New("socks invalid port")
	}
	portBytes := []byte{byte(port >> 8), byte(port)}
	if ip := net.ParseIP(host); ip != nil {
		if v4 := ip.To4(); v4 != nil {
			return append(append([]byte{0x01}, v4...), portBytes...), nil
		}
		v6 := ip.To16()
		if v6 == nil {
			return nil, errors.New("socks invalid IP host")
		}
		return append(append([]byte{0x04}, v6...), portBytes...), nil
	}
	octets := []byte(host)
	if len(octets) < 1 || len(octets) > 255 {
		return nil, errors.New("socks invalid domain host")
	}
	out := []byte{0x03, byte(len(octets))}
	out = append(out, octets...)
	return append(out, portBytes...), nil
}

// dialRemoteTLS wraps plainConn in a client TLS session to serverName with
// certificate verification (RootCAs may be nil for system roots). On any
// handshake failure it closes plainConn and returns the error — callers
// must never fall back to plaintext or insecure verification.
func dialRemoteTLS(ctx context.Context, plainConn net.Conn, serverName string, roots *x509.CertPool) (net.Conn, error) {
	return dialRemoteTLSLegacy(ctx, plainConn, serverName, roots, false)
}

// isVoipMsHost reports whether host is voip.ms or a subdomain of it
// (exact label match: notvoip.ms / voip.ms.example.com do not match).
// Single known-provider table entry for the legacy RSA key-exchange
// exception (DECISION-voipms-rsa): voip.ms SIP TLS endpoints offer
// only TLS 1.2 RSA key-exchange suites, which modern Go no longer
// sends by default.
func isVoipMsHost(host string) bool {
	h := strings.TrimSuffix(strings.ToLower(strings.TrimSpace(host)), ".")
	return h == "voip.ms" || strings.HasSuffix(h, ".voip.ms")
}

// dialSipRemoteTLS dials the relay-to-SIP-server TLS leg. For known
// voip.ms hosts only, it additionally offers the single legacy suite
// TLS_RSA_WITH_AES_256_GCM_SHA384 after the modern ECDHE suites, so an
// RSA-only voip.ms endpoint can complete the handshake while a
// modern one still negotiates ECDHE/TLS 1.3 without it. Every other
// host keeps Go defaults (RSA-only servers keep failing). Certificate
// and hostname verification are unchanged in both paths; this helper
// is only for the SIP remote leg - never the SOCKS proxy or TURN legs.
func dialSipRemoteTLS(ctx context.Context, plainConn net.Conn, remoteHost string, roots *x509.CertPool) (net.Conn, error) {
	return dialRemoteTLSLegacy(ctx, plainConn, remoteHost, roots, isVoipMsHost(remoteHost))
}

func dialRemoteTLSLegacy(ctx context.Context, plainConn net.Conn, serverName string, roots *x509.CertPool, allowLegacyRsa bool) (net.Conn, error) {
	hsCtx, cancel := context.WithTimeout(ctx, 12*time.Second)
	defer cancel()
	cfg := &tls.Config{
		RootCAs:    roots,
		ServerName: serverName,
		MinVersion: tls.VersionTLS12,
	}
	if allowLegacyRsa {
		cfg.CipherSuites = []uint16{
			tls.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256,
			tls.TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256,
			tls.TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384,
			tls.TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384,
			tls.TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305,
			tls.TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305,
			// Legacy provider path (DECISION-voipms-rsa): offered last,
			// only for voip.ms SIP hosts. AEAD only - no CBC/RC4 RSA.
			tls.TLS_RSA_WITH_AES_256_GCM_SHA384,
		}
	}
	tlsConn := tls.Client(plainConn, cfg)
	if err := tlsConn.HandshakeContext(hsCtx); err != nil {
		_ = plainConn.Close()
		return nil, err
	}
	if allowLegacyRsa && tlsConn.ConnectionState().CipherSuite == tls.TLS_RSA_WITH_AES_256_GCM_SHA384 {
		emitLog("SIP relay TLS legacy RSA key exchange negotiated for " + serverName + " (provider limit, no forward secrecy)")
	}
	return tlsConn, nil
}

func (s *sipRelayInstance) handleTcpConnection(ctx context.Context, clientConn net.Conn, localProxyAddr string) {
	defer func() { _ = recover() }()
	defer clientConn.Close()

	// Peer gate (#491): refuse verified-foreign dialers (socket-
	// inode ownership via netlink/proc; see peer_cred.go) before peeking a frame or
	// dialing upstream (accept loop checks too; direct handler
	// calls get the same gate).
	if relayPeerUIDRefused(clientConn) {
		return
	}

	// Same peek-and-adopt as the TLS-terminating handler (see
	// handleTlsConnection): replies to inbound requests leave on the
	// session that carried the request, never on a fresh remote leg.
	clientReader, firstFrame, err := peekFirstFrame(ctx, clientConn)
	if err != nil {
		return
	}
	if firstFrame != nil {
		if sess := s.lookupAdoptedSession(firstFrame); sess != nil && sess.adoptClient(clientConn) {
			if ifs, ok := sess.(*inboundFramedSession); ok {
				ifs.holdServedAnswer(clientConn)
			}
			emitLog("SIP relay inbound answer adopted onto the request's connection")
			s.serveAdoptedOutbound(ctx, sess, clientConn, clientReader, firstFrame, localProxyAddr)
			return
		}
	}

	remoteTarget := net.JoinHostPort(s.remoteHost, strconv.Itoa(s.remotePort))
	// First real dial retry inside the relay, same transient peer-path
	// settle as the TLS handler (#1209 slow starts): a fresh relay's first
	// plain TCP dial can fail transiently; ride the dial out until the leg
	// answers, a fast refusal, or firstDialRideBudget expires before
	// dropping the engine's connection into the 503 io-error ladder. Fast
	// refusal is final (path up, peer refusing).
	var remoteConn net.Conn
	var lastErr error
	success := false
	// Ride out the settling peer path, same as the TLS handler (#1209 pass
	// mark): keep retrying until the plain leg answers, a fast refusal, or
	// the ride-out budget expires; never drop on a transient first failure.
	// #1319 revision: the engine's loopback connection, not the relay ctx,
	// is the caller's give-up signal — stop the retry as soon as it closes.
	watch := watchEngine(clientConn, clientReader)
	rideEnd := time.Now().Add(firstDialRideBudget)
	attempt := 0
	for !success {
		if watch.fired() {
			return // engine hung up while retrying: nothing goes upstream
		}
		if attempt > 0 {
			select {
			case <-ctx.Done():
				return
			case <-watch.gone:
				return // engine hung up during the retry gap
			case <-time.After(firstDialRetryGap):
			}
		}
		remaining := time.Until(rideEnd)
		if remaining <= 0 {
			break
		}
		window := firstDialWindowByAttempt(attempt + 1)
		if window > remaining {
			window = remaining
		}
		dialCtx, dialCancel := context.WithTimeout(ctx, window)
		rc, derr := s.dialTCPImpl(dialCtx, remoteTarget)
		dialCancel()
		if derr != nil {
			lastErr = derr
			if watch.fired() {
				return // engine hung up while the dial failed: stop retrying
			}
			if ctx.Err() != nil {
				return // relay closed: stop retrying
			}
			if isConnRefused(derr) || errors.Is(derr, context.Canceled) {
				break // final verdict: retrying cannot help
			}
			attempt++
			continue
		}
		remoteConn = rc
		success = true
	}
	if !success {
		if lastErr != nil && ctx.Err() == nil {
			emitLog("SIP relay dial failed after retries: " + s.redactedLogKey() + ": " + lastErr.Error())
		}
		return
	}
	defer remoteConn.Close()
	// #1319 revision: check again right before the first frame goes upstream
	// so a caller that hung up during the retry never reaches the server
	// late; the taste replays anything it takes, nothing already read is lost.
	watched := watch.shutdown()
	if !engineStillThere(clientConn, clientReader, &watched) {
		return
	}

	s.serveFramedConnectionWithFirst(ctx, clientConn, remoteConn, localProxyAddr, replayWatched(watched, clientReader), firstFrame)
}

// resolveTailIP returns the cached tailnet IPv4, fetching it via the
// tsnet status path when the cache is empty (mirrors listenTailnetUdp).
// Outbound SDP rewrite is skipped entirely on empty IP, so a transient
// cache miss at INVITE time silently black-holes return media (#377) —
// the fetch fallback closes that window. Diagnostics are emitLog()ed by
// callers on skip.
func (s *sipRelayInstance) resolveTailIP(ctx context.Context) string {
	if s.getIP != nil {
		if ip := strings.TrimSpace(s.getIP()); ip != "" {
			return ip
		}
	}
	if s.srv == nil {
		return ""
	}
	// Negative-cache the fetch: while the cache is empty, at most one
	// status lookup per 2s window (checker concern: per-frame blocking
	// fetches would stall outbound SIP/RTP forwarding). Positive results
	// are reused for 30s (curIP updates via getIP above take precedence
	// as soon as the status callback repopulates the cache).
	s.resolveMu.Lock()
	now := time.Now()
	if s.lastResolvedIP != "" && now.Sub(s.lastResolveAt) < 30*time.Second {
		ip := s.lastResolvedIP
		s.resolveMu.Unlock()
		return ip
	}
	if s.lastResolveEmpty && now.Sub(s.lastResolveAt) < 2*time.Second {
		s.resolveMu.Unlock()
		return ""
	}
	s.resolveMu.Unlock()

	fetchCtx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	ip := fetchTailscaleIPv4(fetchCtx, s.srv)

	s.resolveMu.Lock()
	s.lastResolveAt = time.Now()
	s.lastResolvedIP = ip
	s.lastResolveEmpty = ip == ""
	s.resolveMu.Unlock()
	return ip
}

// serveFramedConnection pumps framed SIP in both directions with outbound/
// inbound processing (SDP endpoint rewrite + RTP relay creation). Shared by
// plaintext TCP, tsnet TLS-terminating, SOCKS passthrough, and SOCKS+TURN paths.
func (s *sipRelayInstance) serveFramedConnection(ctx context.Context, clientConn, remoteConn net.Conn, localProxyAddr string) {
	if s.socksMode && s.turnMode {
		s.serveSocksTurnFramedConnection(ctx, clientConn, remoteConn, localProxyAddr)
		return
	}
	sess := newInboundFramedSession(clientConn, remoteConn)
	sess.owner = s
	s.stampFlowSeq(sess)
	s.serveFramedSession(ctx, sess, clientConn, bufio.NewReader(clientConn), nil, localProxyAddr)
}

// serveFramedConnectionWithFirst is serveFramedConnection for handlers
// that already peeked the engine's first frame (for adoption lookup);
// the peeked frame is fed to the outbound pump first.
func (s *sipRelayInstance) serveFramedConnectionWithFirst(ctx context.Context, clientConn, remoteConn net.Conn, localProxyAddr string, clientReader *bufio.Reader, firstFrame []byte) {
	// SOCKS+TURN never gets here: handleSocksConnection sends it to
	// serveSocksTurnFramedConnection itself.
	sess := newInboundFramedSession(clientConn, remoteConn)
	sess.owner = s
	s.stampFlowSeq(sess)
	s.serveFramedSession(ctx, sess, clientConn, clientReader, firstFrame, localProxyAddr)
}

// stampFlowSeq assigns the session's remote-leg dial order (#1241
// stale-contact guard): an older flow must never supersede a newer one.
func (s *sipRelayInstance) stampFlowSeq(sess *inboundFramedSession) {
	s.mu.Lock()
	s.flowAlloc++
	sess.flowSeq.Store(s.flowAlloc)
	s.mu.Unlock()
}

func remoteAddrString(conn net.Conn) string {
	if conn == nil || conn.RemoteAddr() == nil {
		return ""
	}
	return conn.RemoteAddr().String()
}

// serveFramedSession runs one inboundFramedSession's two pumps. The
// outbound pump owns the initial client connection; if that connection
// was adopted away to a newer loopback connection, its EOF no longer
// ends the session (the adopted connection's pump ends it instead).
func (s *sipRelayInstance) serveFramedSession(ctx context.Context, sess *inboundFramedSession, initialClient net.Conn, clientReader *bufio.Reader, firstFrame []byte, localProxyAddr string) {
	s.trackInboundSession(sess)
	defer s.untrackInboundSession(sess)
	var wg sync.WaitGroup
	wg.Add(2)

	// Outbound SIP frames (local engine -> remote)
	go func() {
		defer wg.Done()
		pending := firstFrame
		connAuthed := false
		for {
			var frame []byte
			var err error
			if pending != nil {
				frame, pending = pending, nil
			} else {
				frame, err = readSipTcpFrame(clientReader)
				if err != nil {
					if sess.activeClientConn() == initialClient {
						if !s.orphanInboundSession(sess) {
							sess.close()
						}
					}
					return
				}
			}
			// Auth gate (#491): once armed, a connection must present
			// the relay token on its first *armed* frame before any
			// byte is forwarded; connections opened before arming are
			// re-authenticated on their next frame instead of being
			// grandfathered. Refusal closes both legs to unblock the
			// inbound goroutine.
			if tok := s.tokenGate(); tok != "" {
				if !connAuthed {
					if !frameHasRelayToken(frame, tok) {
						emitLog("SIP relay rejected unauthenticated peer " + remoteAddrString(initialClient))
						sess.close()
						return
					}
					connAuthed = true
					sess.learnLineUser(frame)
					s.setCurrentAuthedScoped(initialClient, frame)
				} else if user := sipUserOfFrame(frame); user != "" {
					sess.learnLineUser(frame)
					s.registerCurrentLine(initialClient, user, false)
				}
				frame = stripRelayToken(frame, tok)
			}
			if s.socksMode {
				rewritten := s.processOutboundSocksSignalingSip(frame)
				if err := sess.writeRemote(rewritten); err != nil {
					sess.close()
					return
				}
				continue
			}
			tailIP := s.resolveTailIP(ctx)
			rewritten, refusal, failReason := s.processOutboundSip(frame, remoteAddrString(initialClient), localProxyAddr, sess.tailAddr, tailIP)
			if failReason != "" {
				refuseUnrelayedMedia(refusal, failReason, sess.writeClient)
				continue
			}
			if adopted := s.lookupAdoptedSession(frame); adopted != nil && adopted != adoptableSession(sess) {
				// An answer or in-dialog frame on this conn belongs to a
				// request delivered on another leg (e.g. the orphaned leg):
				// route it by adoption to that leg's remote, never blindly
				// to this conn's fresh remote.
				if ifs, ok := adopted.(*inboundFramedSession); ok {
					if !s.socksMode && (s.transport == "TCP" || s.transport == "TLS") && s.staleRegGuard(ifs, frame) {
						emitLog("SIP relay stale-contact guard dropped adopted-leg late REGISTER remote=" + remoteAddrString(ifs.remoteConn))
						continue
					}
					if err := ifs.writeRemote(rewritten); err != nil {
						// The orphaned leg's remote died mid-write: close only
						// the failed leg (ifs) so the failure branch isolates
						// it; this conn's fresh session (sess, e.g. the fresh
						// REGISTER transport) must survive untouched.
						ifs.close()
						emitLog("SIP relay adopted-leg remote write failed, closed failed leg remote=" + remoteAddrString(ifs.remoteConn))
						continue
					}
					continue
				}
				// Non-inboundFramedSession adoption: no remote-write seam is
				// exposed on the adoptableSession interface for these types,
				// and the blind write to this conn's fresh remote is exactly
				// what the comment above forbids — drop the frame with a log
				// instead of guessing a route.
				emitLog("SIP relay adopted-leg non-framed session frame dropped remote=" + remoteAddrString(sess.remoteConn))
				continue
			}
			s.noteOutboundInviteIfInvite(frame, sess)
			if !s.socksMode && (s.transport == "TCP" || s.transport == "TLS") && s.staleRegGuard(sess, frame) {
				continue
			}
			if err := sess.writeRemote(rewritten); err != nil {
				sess.close()
				return
			}
		}
	}()

	// Inbound SIP frames (remote -> local engine)
	go func() {
		defer wg.Done()
		reader := bufio.NewReader(sess.remoteConn)
		for {
			frame, err := readSipTcpFrame(reader)
			if err != nil {
				sess.mu.Lock()
				sess.remoteDead = true
				orphaned := sess.orphaned
				sess.mu.Unlock()
				if orphaned {
					reason := "remote-error"
					if errors.Is(err, io.EOF) {
						reason = "remote-eof"
					}
					emitLog("SIP relay orphan-closed remote=" + remoteAddrString(sess.remoteConn) + " reason=" + reason)
				}
				sess.close()
				return
			}
			if s.socksMode {
				toClient, toRemote := s.processInboundSocksSignalingSip(frame)
				if len(toRemote) > 0 {
					_ = sess.writeRemote(toRemote)
				}
				if len(toClient) > 0 {
					s.registerInboundAdoption(sess, frame)
					if err := sess.writeClient(toClient); err != nil {
						sess.close()
						return
					}
				}
				continue
			}
			// #1241 F check: a far-end CRLF answering our ping is consumed
			// here (the relay never answers CRLF itself).
			if len(frame) <= 2 && (string(frame) == "\r\n" || string(frame) == "\n") {
				sess.mu.Lock()
				if sess.crlfPending {
					ch := sess.crlfAnswered
					sess.crlfPending = false
					sess.mu.Unlock()
					if ch != nil {
						select {
						case ch <- struct{}{}:
						default:
						}
					}
					continue
				}
				sess.mu.Unlock()
			}
			// Register before delivery so an answer racing in on
			// a new loopback connection finds this session.
			if s.dupSuppress(frame) {
				continue
			}
			s.registerInboundAdoption(sess, frame)
			sess.learnLineUser(frame)
			sess.learnLineUserInbound(frame)
			rewritten := s.processInboundSip(frame)
			if !s.socksMode && (s.transport == "TCP" || s.transport == "TLS") {
				if repl := s.noteRegisterResponse(sess, frame); repl != nil {
					rewritten = repl
				}
			}
			if sess.orphanedFlag() {
				if !s.orphanDeliverable(sess, frame) {
					emitLog("SIP relay orphan-dropped-response remote=" + remoteAddrString(sess.remoteConn))
					continue
				}
				sess.noteInboundCallEnd(frame)
				if !s.orphanDeliverOrHold(sess, rewritten, frame) {
					return
				}
				continue
			}
			if err := sess.writeClient(rewritten); err != nil {
				// #1385-family orphan-transition race: the engine conn ended
				// between the orphaned check above and this write (the orphan
				// mark closed it, or its EOF/RST landed first). The kept remote
				// leg must fall into the orphan window instead of being torn
				// down here: when the mark has not landed yet the outbound pump
				// owns it on the conn's EOF, so wait briefly for it, then re-route
				// the frame through the orphan path below, fail-closed included.
				if !sess.orphanedFlag() && sess.activeClientConn() == sess.initialClient {
					markDeadline := time.Now().Add(100 * time.Millisecond)
					for time.Now().Before(markDeadline) && !sess.orphanedFlag() {
						time.Sleep(2 * time.Millisecond)
					}
				}
				if sess.orphanedFlag() {
					s.rerouteHits.Add(1)
					if !s.orphanDeliverable(sess, frame) {
						emitLog("SIP relay orphan-dropped-response remote=" + remoteAddrString(sess.remoteConn))
						continue
					}
					sess.noteInboundCallEnd(frame)
					if !s.orphanDeliverOrHold(sess, rewritten, frame) {
						return
					}
					continue
				}
				sess.close()
				return
			}
			s.dupNoteRequest(frame)
		}
	}()

	wg.Wait()
}

// serveAdoptedOutbound pumps outbound frames from an adopted loopback
// connection onto the session that carried the inbound request.
//
// Auth on this path (#491/#509): the connection was bound by
// lookupAdoptedSession to an inbound request the relay already received
// over its authenticated remote leg (Via branch for responses, Call-ID
// for in-dialog requests). That binding is the capability that
// authenticates it: the branch/Call-ID is only known to the engine that
// received the request. The engine cannot present the ;xev= token here:
// the app stamps it on outbound request Contacts only, and a SIP response
// to an inbound INVITE carries a liblinphone-built Contact. Requiring it
// rejected the app's own answer and closed the registration transport.
// The fresh-peer token gate in serveFramedSession is unchanged; the token
// is still stripped here when a frame does carry it.
//
// The session's lifetime is owned by its own pumps, not by one adopted
// connection: when this connection ends it is detached (delivery falls
// back to the original engine connection) instead of closing the remote
// leg and registration transport. A failed write to the remote leg still
// ends the session.
func (s *sipRelayInstance) serveAdoptedOutbound(ctx context.Context, adoptedBy adoptableSession, clientConn net.Conn, clientReader *bufio.Reader, firstFrame []byte, localProxyAddr string) {
	defer adoptedBy.detachClient(clientConn)
	if ifs, ok := adoptedBy.(*inboundFramedSession); ok {
		defer ifs.releaseServedAnswer(clientConn)
	}
	if turnSess, ok := adoptedBy.(*framedSession); ok {
		_ = s.pumpSocksTurnOutbound(ctx, turnSess, clientConn, clientReader, firstFrame, localProxyAddr, true)
		return
	}
	sess, ok := adoptedBy.(*inboundFramedSession)
	if !ok {
		return
	}
	pending := firstFrame
	for {
		var frame []byte
		var err error
		if pending != nil {
			frame, pending = pending, nil
		} else {
			frame, err = readSipTcpFrame(clientReader)
			if err != nil {
				return
			}
		}
		// Strip the relay token if the engine included it; possession is
		// not required on the adopted path (see the function comment).
		if tok := s.tokenGate(); tok != "" {
			frame = stripRelayToken(frame, tok)
		}
		if s.socksMode {
			rewritten := s.processOutboundSocksSignalingSip(frame)
			if err := sess.writeRemote(rewritten); err != nil {
				return
			}
			continue
		}
		tailIP := s.resolveTailIP(ctx)
		rewritten, refusal, failReason := s.processOutboundSip(frame, remoteAddrString(clientConn), localProxyAddr, sess.tailAddr, tailIP)
		if failReason != "" {
			refuseUnrelayedMedia(refusal, failReason, sess.writeClient)
			continue
		}
		if !s.socksMode && (s.transport == "TCP" || s.transport == "TLS") && s.staleRegGuard(sess, frame) {
			continue
		}
		if err := sess.writeRemote(rewritten); err != nil {
			// #1618 hangup loss: the adopted leg's own remote is dead, but a
			// call-ending frame (BYE/CANCEL hang-up) must still reach the peer
			// through a live leg before the session ends; without this reroute
			// the hang-up is dropped here and the far end never learns the call
			// ended.
			s.rerouteCallEndViaLiveLeg(sess, rewritten)
			// #1241 round 6: a failed write still ends the session per the
			// function comment, but never reset the just-adopted answering
			// conn within milliseconds of the adoption log: give the orphan
			// mark time to land, close the session (which now leaves the
			// served answering conn to engine EOF), and let the handler's
			// own defer close follow instead of racing it.
			markDeadline := time.Now().Add(100 * time.Millisecond)
			for time.Now().Before(markDeadline) && !sess.orphanedFlag() {
				time.Sleep(2 * time.Millisecond)
			}
			sess.close()
			return
		}
	}
}

// rerouteCallEndViaLiveLeg delivers one call-ending frame (BYE/CANCEL hang-up)
// whose own session's remote write already failed (#1618 servedAnswer hangup
// loss): the dead adopted leg must not swallow the hang-up, the peer still gets
// it through a live leg.
//
// The delivery is BOUND to the original line AND server (#1618 reviewer
// finding): only the confirmed registration flow of the frame's own line — the
// From-URI AOR user@host, line@server — may take the frame. The map key is the
// full AOR, so another account on the same server or another server's line can
// never match; the arbitrary live-session fallback (any inbound session of the
// instance) is gone, which removes every cross-account/cross-server send and
// the false success it reported. Unknown line, unregistered AOR, dead flow or
// a failed write FAILS CLOSED: nothing is sent anywhere and the call returns
// false instead of claiming delivery.
func (s *sipRelayInstance) rerouteCallEndViaLiveLeg(sess *inboundFramedSession, frame []byte) bool {
	headers, _, sep := splitSipMessage(frame)
	if sep == "" {
		return false
	}
	meta := parseSipMeta(headers)
	if meta.isResponse {
		return false
	}
	if meta.method != "BYE" && meta.method != "CANCEL" {
		return false
	}
	// Same-call guard: a dialog recorded against another session never borrows
	// this session's hang-up delivery (reused Call-ID must not splice an
	// unrelated frame onto another session's remote leg, #574 checker find).
	if meta.callID != "" {
		s.adoptMu.Lock()
		owner := s.adoptByCallID[meta.callID]
		s.adoptMu.Unlock()
		if owner != nil {
			if ifs, ok := owner.(*inboundFramedSession); !ok || ifs != sess {
				return false
			}
		}
	}
	// Original line AND server: the dialog owner's AOR user@host (line@server).
	aor := fromAor(headers)
	if aor == "" {
		return false
	}
	s.mu.Lock()
	rs := s.regFlows[aor]
	s.mu.Unlock()
	if rs == nil || rs.sess == nil || rs.sess == sess {
		return false
	}
	if !s.regFlowAlive(rs) {
		return false
	}
	target := rs.sess
	target.mu.Lock()
	remote := target.remoteConn
	closed := target.closed
	target.mu.Unlock()
	if closed || remote == nil {
		return false
	}
	target.remoteWriteMu.Lock()
	_, err := remote.Write(frame)
	target.remoteWriteMu.Unlock()
	if err != nil {
		return false
	}
	emitLog("SIP relay hangup rerouted via live leg remote=" + remoteAddrString(remote) + " method=" + meta.method + " aor=" + aor)
	return true
}

// writeSocksTurnRemote sends one message on the session's remote leg and
// redials that leg once when it is gone.
func (s *sipRelayInstance) writeSocksTurnRemote(ctx context.Context, sess *framedSession, data []byte) error {
	for attempt := 0; attempt < 2; attempt++ {
		rc, gen, _, closed := sess.snapshotRemote()
		if closed || ctx.Err() != nil {
			return net.ErrClosed
		}
		if rc == nil {
			sess.dialMu.Lock()
			rc, gen, _, closed = sess.snapshotRemote()
			if closed || ctx.Err() != nil {
				sess.dialMu.Unlock()
				return net.ErrClosed
			}
			if rc == nil {
				newRC, err := s.dialSocksRemote(ctx)
				if err != nil {
					sess.dialMu.Unlock()
					return err
				}
				old := sess.swapRemote(newRC)
				if old != nil {
					_ = old.Close()
				}
				rc, gen, _, closed = sess.snapshotRemote()
				if closed || rc == nil {
					// Session closed concurrently (swapRemote left
					// remote nil): never dereference a nil conn
					// (#500 review).
					sess.dialMu.Unlock()
					return net.ErrClosed
				}
			}
			sess.dialMu.Unlock()
		}
		if _, err := rc.Write(data); err == nil {
			return nil
		}
		_, curGen, _, closed := sess.snapshotRemote()
		if closed || ctx.Err() != nil {
			return net.ErrClosed
		}
		if curGen != gen && attempt == 0 {
			continue
		}
		return errors.New("remote write failed")
	}
	return errors.New("remote write failed")
}

// pumpSocksTurnOutbound forwards the engine's messages from one loopback
// connection to the session's remote leg, with the TURN addresses in the SDP.
// trusted: the connection already proved itself by answering a request the
// relay delivered (see serveAdoptedOutbound), so it needs no relay token.
func (s *sipRelayInstance) pumpSocksTurnOutbound(ctx context.Context, sess *framedSession, clientConn net.Conn, reader *bufio.Reader, firstFrame []byte, localProxyAddr string, trusted bool) error {
	localClientAddr := remoteAddrString(clientConn)
	pending := firstFrame
	for {
		frame := pending
		pending = nil
		if frame == nil {
			var err error
			if frame, err = readSipTcpFrame(reader); err != nil {
				return err
			}
		}
		// Auth gate (#491): first frame must carry the relay
		// token once armed; token stripped before processing.
		if tok := s.tokenGate(); tok != "" {
			if !trusted && !frameHasRelayToken(frame, tok) {
				emitLog("SIP relay rejected unauthenticated peer " + localClientAddr)
				return errors.New("relay token missing")
			}
			trusted = true
			frame = stripRelayToken(frame, tok)
		}
		rewritten, failResp, failReason := s.processOutboundSocksTurnSip(ctx, sess, frame, localClientAddr, localProxyAddr)
		if failReason != "" {
			// Fail closed: never send unrewritten SDP to the remote SIP server.
			if len(failResp) > 0 {
				_ = sess.writeClient(failResp)
			}
			emitRelayMediaFailed(s.key, failReason)
			continue
		}
		if len(rewritten) > 0 {
			if err := s.writeSocksTurnRemote(ctx, sess, rewritten); err != nil {
				return err
			}
		}
	}
}

func (s *sipRelayInstance) serveSocksTurnFramedConnection(ctx context.Context, clientConn, remoteConn net.Conn, localProxyAddr string) {
	sess := newFramedSession(clientConn, remoteConn)
	s.registerSession(sess)
	defer func() {
		s.unregisterSession(sess)
		sess.close()
		s.unregisterInboundAdoption(sess)
	}()

	var wg sync.WaitGroup
	wg.Add(2)

	// Outbound SIP frames (local engine -> remote via SOCKS+TLS with TURN SDP rewrite)
	go func() {
		defer wg.Done()
		_ = s.pumpSocksTurnOutbound(ctx, sess, clientConn, bufio.NewReader(clientConn), nil, localProxyAddr, false)
		sess.close()
	}()

	// Inbound SIP frames (remote -> local engine with TURN permission/channel bind + SDP rewrite to 127.0.0.1)
	go func() {
		defer wg.Done()
		var lastRC net.Conn
		var lastGen uint64
		var reader *bufio.Reader
		for {
			rc, gen, changedCh, closed := sess.snapshotRemote()
			if closed || ctx.Err() != nil {
				return
			}
			if rc == nil {
				select {
				case <-changedCh:
				case <-ctx.Done():
					return
				case <-time.After(2 * time.Second):
					// Idle outbound side never redials: retry the
					// remote leg periodically while the session lives
					// (overnight §2 Wi-Fi-drop survival).
					sess.dialMu.Lock()
					if cur, _, _, closedNow := sess.snapshotRemote(); !closedNow && cur == nil {
						if newRC, derr := s.dialSocksRemote(ctx); derr == nil {
							if prev := sess.swapRemote(newRC); prev != nil {
								_ = prev.Close()
							}
							emitLog("SOCKS+TURN remote leg re-established")
						}
					}
					sess.dialMu.Unlock()
				}
				continue
			}
			if rc != lastRC || gen != lastGen || reader == nil {
				lastRC = rc
				lastGen = gen
				reader = bufio.NewReader(rc)
			}
			frame, err := readSipTcpFrame(reader)
			if err != nil {
				_, curGen, _, closed := sess.snapshotRemote()
				if closed || ctx.Err() != nil {
					return
				}
				if curGen != gen {
					// Remote socket intentionally replaced by RebindSocksTurnRelays.
					reader = nil
					continue
				}
				// Remote leg died unexpectedly (network drop): redial
				// instead of ending the session (overnight §2 survival),
				// but only while an established dialog needs it - a peer
				// that closed after a final response/BYE ends the
				// session as before. On redial failure the loop waits
				// and retries via the nil branch / writeRemote redial.
				if !s.hasEstablishedPair() {
					sess.close()
					return
				}
				sess.dialMu.Lock()
				if _, g, _, _ := sess.snapshotRemote(); g != gen {
					// A rebind replaced the leg while we waited.
					sess.dialMu.Unlock()
					reader = nil
					continue
				}
				if old := sess.swapRemote(nil); old != nil {
					_ = old.Close()
				}
				newRC, derr := s.dialSocksRemote(ctx)
				if derr == nil {
					if prev := sess.swapRemote(newRC); prev != nil {
						_ = prev.Close()
					}
				}
				sess.dialMu.Unlock()
				if derr == nil {
					emitLog("SOCKS+TURN remote leg re-established")
				} else {
					emitLog("SOCKS+TURN remote redial failed (will retry): " + derr.Error())
				}
				if ctx.Err() != nil {
					return
				}
				reader = nil
				continue
			}
			rewritten, toRemote, failReason := s.processInboundSocksTurnSipRouted(ctx, sess, frame)
			if failReason != "" {
				// Fail closed: never leak raw remote peer media address to local engine.
				if len(toRemote) > 0 {
					_ = s.writeSocksTurnRemote(ctx, sess, toRemote)
				}
				emitRelayMediaFailed(s.key, failReason)
				continue
			}
			if len(toRemote) > 0 {
				_ = s.writeSocksTurnRemote(ctx, sess, toRemote)
			}
			if len(rewritten) > 0 {
				// Before delivery: the engine's answer may come at once,
				// on a new loopback connection.
				s.registerInboundAdoption(sess, frame)
				if err := sess.writeClient(rewritten); err != nil {
					sess.close()
					return
				}
			}
		}
	}()

	wg.Wait()
}

func (s *sipRelayInstance) registerSession(sess *framedSession) {
	s.mu.Lock()
	s.sessions = append(s.sessions, sess)
	s.mu.Unlock()
}

func (s *sipRelayInstance) unregisterSession(sess *framedSession) {
	s.mu.Lock()
	kept := s.sessions[:0]
	for _, cur := range s.sessions {
		if cur != sess {
			kept = append(kept, cur)
		}
	}
	s.sessions = kept
	s.mu.Unlock()
}

// socksTurnHeaderAddr chooses a non-loopback address to place in outbound Via/Contact
// headers on the remote SIP-over-TLS leg. When socksProxyHost is a non-loopback host/IP
// (normal production), it is used because that is the egress endpoint the registrar sees;
// otherwise (e.g. loopback proxy in tests) it falls back to an active TURN relayed IP or
// "relay.invalid" (RFC 7118 style) so raw 127.0.0.1 is never leaked.
func (s *sipRelayInstance) socksTurnHeaderAddr(relayedIP string) string {
	port := s.localPort
	if port <= 0 {
		port = 5061
	}
	if s.socksProxyHost != "" {
		ip := net.ParseIP(s.socksProxyHost)
		if ip == nil || !ip.IsLoopback() {
			return net.JoinHostPort(s.socksProxyHost, strconv.Itoa(port))
		}
	}
	if relayedIP != "" {
		if ip := net.ParseIP(relayedIP); ip == nil || !ip.IsLoopback() {
			return net.JoinHostPort(relayedIP, strconv.Itoa(port))
		}
	}
	return fmt.Sprintf("relay.invalid:%d", port)
}

func (s *sipRelayInstance) activeRelayedIP() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	for i := len(s.audioRelays) - 1; i >= 0; i-- {
		p := s.audioRelays[i]
		if !p.isClosed() && p.rtp != nil {
			p.rtp.mu.Lock()
			ip := p.rtp.relayedIP
			p.rtp.mu.Unlock()
			if ip != "" {
				return ip
			}
		}
	}
	return ""
}

func (s *sipRelayInstance) processOutboundSocksTurnSip(ctx context.Context, sess *framedSession, raw []byte, localClientAddr, localProxyAddr string) (rewritten []byte, failResp []byte, failReason string) {
	if isSipKeepaliveFrame(raw) {
		// RFC 5626 keepalive: forward verbatim, never a media failure.
		return raw, nil, ""
	}
	headers, body, sep := splitSipMessage(raw)
	if sep == "" {
		// TURN mode invariant (#500 review): unparseable frames never
		// pass through untouched - drop fail-closed.
		return nil, nil, "turn-unparsed-message"
	}
	meta := parseSipMeta(headers)
	origViaAddr, origViaProto := extractTopVia(headers)

	newHeaders := headers
	newBody := body
	relayedIPForHeaders := s.activeRelayedIP()

	if isSdpMessage(headers) && len(body) > 0 {
		ep := extractSdpEndpoints(body)
		spec := sdpRewriteSpec{
			StripCandidates:  true,
			ForceRtcpAddress: true,
		}
		var created []*mediaRelayPair
		failSetup := func(reason string) ([]byte, []byte, string) {
			for _, p := range created {
				s.removeAndClosePair(p)
			}
			var resp []byte
			if !meta.isResponse {
				resp = synthesizeLocalSip503(headers, reason)
			}
			return nil, resp, reason
		}

		// Fail-fast (#53 case-5): an active non-audio/video media section
		// (m=application, m=text, ...) nominates an endpoint no TURN
		// allocation covers, so it can never be relayed. Forwarding it
		// (even with audio/video rewritten) hands the remote a
		// non-relay nomination and invites direct-media fallback.
		// Refuse before creating relays, mirroring the plain-tailnet
		// outbound path. Inactive (port 0) sections and all-disabled
		// hold SDP keep forwarding as-is.
		if sdpHasActiveNonAudioVideoMedia(body) {
			if meta.callID != "" && !s.callEstablished(meta.callID) {
				s.releaseCallMediaRelays(meta.callID)
			}
			return failSetup("turn-sdp-no-relayed-endpoint")
		}

		changed := false
		if ep.Audio != nil && ep.Audio.Port > 0 {
			pair, createdNow, err := s.getOrCreateTurnMediaRelay(ctx, meta.callID, false)
			if err != nil {
				emitLog("SOCKS+TURN audio allocate FAILED for " + s.redactedLogKey() + ": " + err.Error())
				return failSetup(turnAllocFailureReason(err, "turn-allocate-failed"))
			}
			if createdNow {
				created = append(created, pair)
			}
			rtpAlloc, rtcpAlloc := pair.turnAllocs()
			if rtpAlloc == nil || rtcpAlloc == nil {
				return failSetup("turn-allocation-unavailable")
			}
			rtpAddr := rtpAlloc.RelayedAddr()
			rtcpAddr := rtcpAlloc.RelayedAddr()
			if rtpAddr == nil || rtcpAddr == nil {
				return failSetup("turn-relayed-addr-missing")
			}
			pair.rtp.setLocalTarget(ep.Audio.Port)
			rtcpPort := ep.Audio.RtcpPort
			if rtcpPort <= 0 {
				rtcpPort = ep.Audio.Port + 1
			}
			pair.rtcp.setLocalTarget(rtcpPort)
			spec.IP = rtpAddr.IP.String()
			spec.Audio = &sdpMediaRewrite{
				IP:       rtpAddr.IP.String(),
				Port:     rtpAddr.Port,
				RtcpIP:   rtcpAddr.IP.String(),
				RtcpPort: rtcpAddr.Port,
			}
			relayedIPForHeaders = rtpAddr.IP.String()
			changed = true
		}

		if ep.Video != nil && ep.Video.Port > 0 {
			pair, createdNow, err := s.getOrCreateTurnMediaRelay(ctx, meta.callID, true)
			if err != nil {
				emitLog("SOCKS+TURN video allocate FAILED for " + s.redactedLogKey() + ": " + err.Error())
				return failSetup(turnAllocFailureReason(err, "turn-allocate-failed"))
			}
			if createdNow {
				created = append(created, pair)
			}
			rtpAlloc, rtcpAlloc := pair.turnAllocs()
			if rtpAlloc == nil || rtcpAlloc == nil {
				return failSetup("turn-allocation-unavailable")
			}
			rtpAddr := rtpAlloc.RelayedAddr()
			rtcpAddr := rtcpAlloc.RelayedAddr()
			if rtpAddr == nil || rtcpAddr == nil {
				return failSetup("turn-relayed-addr-missing")
			}
			pair.rtp.setLocalTarget(ep.Video.Port)
			rtcpPort := ep.Video.RtcpPort
			if rtcpPort <= 0 {
				rtcpPort = ep.Video.Port + 1
			}
			pair.rtcp.setLocalTarget(rtcpPort)
			if spec.IP == "" {
				spec.IP = rtpAddr.IP.String()
				relayedIPForHeaders = rtpAddr.IP.String()
			}
			spec.Video = &sdpMediaRewrite{
				IP:       rtpAddr.IP.String(),
				Port:     rtpAddr.Port,
				RtcpIP:   rtcpAddr.IP.String(),
				RtcpPort: rtcpAddr.Port,
			}
			changed = true
		}

		if changed {
			newBody = rewriteSdpEndpoints(body, spec)
			newHeaders = updateContentLength(newHeaders, len(newBody))
		} else if sdpHasActiveMedia(body) {
			// TURN mode invariant (#500 review): an SDP offer with
			// active media this bridge cannot relay (no qualifying
			// audio/video endpoint) must never leave unrewritten -
			// its candidates/addresses would be forwarded verbatim.
			// Fail closed. All-disabled SDP (hold: every m= port 0)
			// has no receivable endpoint and forwards as-is.
			return failSetup("turn-sdp-no-relayed-endpoint")
		}
	}

	headerAddr := s.socksTurnHeaderAddr(relayedIPForHeaders)
	if !meta.isResponse {
		sess.rememberVia(origViaAddr, origViaProto, headerAddr)
	}
	newHeaders = rewriteSocksTurnOutboundHeaders(newHeaders, localClientAddr, localProxyAddr, headerAddr)
	newHeaders = s.restoreOutboundSocksRoutes(newHeaders, meta)

	// Answering an inbound call establishes its dialog, like a remote 2xx does.
	if meta.isResponse && meta.cseqMethod == "INVITE" && meta.statusCode >= 200 && meta.statusCode < 300 {
		s.markCallEstablished(meta.callID)
	}
	s.releaseCallMediaIfDialogEnded(meta)

	out := make([]byte, 0, len(newHeaders)+len(sep)+len(newBody))
	out = append(out, newHeaders...)
	out = append(out, sep...)
	out = append(out, newBody...)
	return out, nil, ""
}

func (s *sipRelayInstance) processInboundSocksTurnSip(ctx context.Context, sess *framedSession, raw []byte) (rewritten []byte, failResp []byte, failReason string) {
	return s.processInboundSocksTurnSipRouted(ctx, sess, raw)
}

func (s *sipRelayInstance) processInboundSocksTurnSipRouted(ctx context.Context, sess *framedSession, raw []byte) (toClient []byte, toRemote []byte, failReason string) {
	if isSipKeepaliveFrame(raw) {
		// RFC 5626 keepalive: forward verbatim, never a media failure.
		return raw, nil, ""
	}
	headers, body, sep := splitSipMessage(raw)
	if sep == "" {
		// TURN mode invariant (#500 review): never forward unparseable
		// frames untouched toward the engine - drop fail-closed.
		return nil, nil, "turn-unparsed-message"
	}
	meta := parseSipMeta(headers)
	newHeaders := headers
	newBody := body

	if meta.isResponse {
		origAddr, origProto, headerAddr := sess.viaState()
		newHeaders = rewriteSocksTurnInboundVia(newHeaders, origAddr, origProto, headerAddr)
	} else {
		newHeaders = rewriteInboundRequestViaTcp(newHeaders)
	}
	hiddenHeaders, blockToClient, blockToRemote, blockReason := s.hideInboundSocksRoutes(headers, newHeaders, meta, true)
	if blockReason != "" {
		emitLog(fmt.Sprintf("SOCKS+TURN relay blocked inbound %s for %s", blockReason, s.redactedLogKey()))
		if len(blockToClient) > 0 && meta.callID != "" && !s.callEstablished(meta.callID) {
			s.releaseCallMediaRelays(meta.callID)
		}
		return blockToClient, blockToRemote, ""
	}
	newHeaders = hiddenHeaders

	if isSdpMessage(headers) && len(body) > 0 {
		ep := extractSdpEndpoints(body)
		spec := sdpRewriteSpec{
			IP:               "127.0.0.1",
			StripCandidates:  true,
			ForceRtcpAddress: true,
		}
		var created []*mediaRelayPair
		failSetup := func(reason string) ([]byte, []byte, string) {
			for _, p := range created {
				s.removeAndClosePair(p)
			}
			var resp []byte
			if !meta.isResponse {
				resp = synthesizeSip503(headers, reason)
			}
			return nil, resp, reason
		}

		// Fail-fast (#53 case-5): an active non-audio/video media section
		// nominates an endpoint no TURN allocation covers, so the engine
		// must never see it rewritten to loopback (or the remote peer's
		// raw address): that nomination is not the relay's and invites
		// direct-media fallback. Refuse before creating relays. Inactive
		// (port 0) sections and all-disabled hold SDP keep forwarding.
		if sdpHasActiveNonAudioVideoMedia(body) {
			if meta.callID != "" && !s.callEstablished(meta.callID) {
				s.releaseCallMediaRelays(meta.callID)
			}
			return failSetup("turn-sdp-no-relayed-endpoint")
		}

		changed := false
		if ep.Audio != nil && ep.Audio.Port > 0 && ep.Audio.IP != "" {
			pair, createdNow, err := s.getOrCreateTurnMediaRelay(ctx, meta.callID, false)
			if err != nil {
				emitLog("SOCKS+TURN inbound audio allocate FAILED for " + s.redactedLogKey() + ": " + err.Error())
				return failSetup(turnAllocFailureReason(err, "turn-allocate-failed"))
			}
			if createdNow {
				created = append(created, pair)
			}
			if err := s.bindTurnPairRemote(ctx, pair, ep.Audio.IP, ep.Audio.Port, ep.Audio.RtcpPort); err != nil {
				emitLog("SOCKS+TURN audio bindPeer FAILED for " + s.redactedLogKey() + ": " + err.Error())
				return failSetup("turn-bind-failed")
			}
			spec.Audio = &sdpMediaRewrite{
				IP:       "127.0.0.1",
				Port:     pair.rtp.localPort,
				RtcpIP:   "127.0.0.1",
				RtcpPort: pair.rtcp.localPort,
			}
			changed = true
		}

		if ep.Video != nil && ep.Video.Port > 0 && ep.Video.IP != "" {
			pair, createdNow, err := s.getOrCreateTurnMediaRelay(ctx, meta.callID, true)
			if err != nil {
				emitLog("SOCKS+TURN inbound video allocate FAILED for " + s.redactedLogKey() + ": " + err.Error())
				return failSetup(turnAllocFailureReason(err, "turn-allocate-failed"))
			}
			if createdNow {
				created = append(created, pair)
			}
			if err := s.bindTurnPairRemote(ctx, pair, ep.Video.IP, ep.Video.Port, ep.Video.RtcpPort); err != nil {
				emitLog("SOCKS+TURN video bindPeer FAILED for " + s.redactedLogKey() + ": " + err.Error())
				return failSetup("turn-bind-failed")
			}
			spec.Video = &sdpMediaRewrite{
				IP:       "127.0.0.1",
				Port:     pair.rtp.localPort,
				RtcpIP:   "127.0.0.1",
				RtcpPort: pair.rtcp.localPort,
			}
			changed = true
		}

		if changed {
			newBody = rewriteSdpEndpoints(body, spec)
			newHeaders = updateContentLength(newHeaders, len(newBody))
		} else if sdpHasActiveMedia(body) {
			// TURN mode invariant (#500 review): remote SDP with
			// active media this bridge cannot relay/bind must never
			// reach the engine unrewritten (raw peer addresses /
			// candidates). Fail closed. All-disabled SDP (hold)
			// forwards as-is - no receivable endpoint exists.
			return failSetup("turn-sdp-no-relayed-endpoint")
		}
	}

	// A 2xx INVITE response establishes the dialog: later failed
	// re-INVITEs must not release its media (#500 ccpump review).
	if meta.isResponse && meta.cseqMethod == "INVITE" && meta.statusCode >= 200 && meta.statusCode < 300 {
		s.markCallEstablished(meta.callID)
	}
	s.releaseCallMediaIfDialogEnded(meta)

	out := make([]byte, 0, len(newHeaders)+len(sep)+len(newBody))
	out = append(out, newHeaders...)
	out = append(out, sep...)
	out = append(out, newBody...)
	return out, nil, ""
}

func (s *sipRelayInstance) processOutboundSocksSignalingSip(raw []byte) []byte {
	if isSipKeepaliveFrame(raw) {
		return raw
	}
	headers, body, sep := splitSipMessage(raw)
	if sep == "" {
		return raw
	}
	meta := parseSipMeta(headers)
	newHeaders := headers
	if meta.isResponse && meta.topViaBranch != "" && s.consumeInboundTlsViaBranch(meta.topViaBranch, meta.cseqMethod, meta.statusCode >= 200) {
		newHeaders = rewriteOutboundResponseViaTcpToTls(newHeaders)
	}
	newHeaders = s.restoreOutboundSocksRoutes(newHeaders, meta)
	if newHeaders == headers {
		return raw
	}
	out := make([]byte, 0, len(newHeaders)+len(sep)+len(body))
	out = append(out, newHeaders...)
	out = append(out, sep...)
	out = append(out, body...)
	return out
}

func (s *sipRelayInstance) processInboundSocksSignalingSip(raw []byte) (toClient []byte, toRemote []byte) {
	if isSipKeepaliveFrame(raw) {
		return raw, nil
	}
	headers, body, sep := splitSipMessage(raw)
	if sep == "" {
		return raw, nil
	}
	meta := parseSipMeta(headers)
	newHeaders := headers
	viaFlipped := false
	if !meta.isResponse {
		viaHeaders := rewriteInboundRequestViaTcp(newHeaders)
		viaFlipped = viaHeaders != newHeaders
		newHeaders = viaHeaders
	}
	hiddenHeaders, blockToClient, blockToRemote, blockReason := s.hideInboundSocksRoutes(headers, newHeaders, meta, false)
	if blockReason != "" {
		emitLog(fmt.Sprintf("SOCKS relay blocked inbound %s for %s", blockReason, s.redactedLogKey()))
		return blockToClient, blockToRemote
	}
	if viaFlipped && meta.topViaBranch != "" {
		s.rememberInboundTlsViaBranch(meta.topViaBranch, meta.method)
	}
	if hiddenHeaders == headers {
		return raw, nil
	}
	out := make([]byte, 0, len(hiddenHeaders)+len(sep)+len(body))
	out = append(out, hiddenHeaders...)
	out = append(out, sep...)
	out = append(out, body...)
	return out, nil
}

// tlsViaBranch tracks the inbound TLS-leg Via branches whose requests still
// expect a response (#53 follow-up). CANCEL reuses the cancelled INVITE's
// top Via branch (RFC 3261 9.1) and ACK reuses the INVITE branch, so one
// branch can hold several pending methods; the entry dies when its last
// pending method is consumed by a final response.
type tlsViaBranch struct {
	seq     uint64
	methods map[string]bool
}

func (s *sipRelayInstance) rememberInboundTlsViaBranch(branch, method string) {
	if branch == "" || method == "" || method == "ACK" {
		// ACK reuses the INVITE branch but carries no response of its own
		// (RFC 3261 13.2.2.4/17.1.1.3); remembering it would only leak a
		// pending method that no response ever consumes.
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.inboundTlsViaBranches == nil {
		s.inboundTlsViaBranches = make(map[string]*tlsViaBranch)
	}
	entry := s.inboundTlsViaBranches[branch]
	if entry == nil {
		if len(s.inboundTlsViaBranches) >= maxTrackedRouteDialogs {
			var oldestKey string
			var oldestSeq uint64
			for k, e := range s.inboundTlsViaBranches {
				if oldestKey == "" || e.seq < oldestSeq {
					oldestKey = k
					oldestSeq = e.seq
				}
			}
			if oldestKey != "" {
				delete(s.inboundTlsViaBranches, oldestKey)
			}
		}
		entry = &tlsViaBranch{methods: map[string]bool{}}
		s.inboundTlsViaBranches[branch] = entry
	}
	s.inboundTlsViaSeq++
	entry.seq = s.inboundTlsViaSeq
	entry.methods[method] = true
}

func (s *sipRelayInstance) consumeInboundTlsViaBranch(branch, method string, final bool) bool {
	if branch == "" || method == "" {
		return false
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	entry := s.inboundTlsViaBranches[branch]
	if entry == nil {
		return false
	}
	pending := entry.methods[method]
	if final {
		delete(entry.methods, method)
		if len(entry.methods) == 0 {
			delete(s.inboundTlsViaBranches, branch)
		}
	}
	return pending
}

func isTargetRefreshMethod(method string) bool {
	switch method {
	case "INVITE", "SUBSCRIBE", "UPDATE", "NOTIFY":
		return true
	}
	return false
}

func isDialogCreatingMethod(method string) bool {
	return method == "INVITE" || method == "SUBSCRIBE"
}

func dialogRouteKeys(meta sipMeta) (fullKey, partialFromKey, partialToKey, callKey string) {
	if meta.callID == "" {
		return "", "", "", ""
	}
	callKey = meta.callID
	if meta.fromTag != "" {
		partialFromKey = meta.callID + "\x00" + meta.fromTag
	}
	if meta.toTag != "" {
		partialToKey = meta.callID + "\x00" + meta.toTag
	}
	if meta.fromTag != "" && meta.toTag != "" {
		a, b := meta.fromTag, meta.toTag
		if b < a {
			a, b = b, a
		}
		fullKey = meta.callID + "\x00" + a + "\x00" + b
	}
	return fullKey, partialFromKey, partialToKey, callKey
}

func targetDialogSaveKey(meta sipMeta) string {
	fullKey, partialFromKey, _, callKey := dialogRouteKeys(meta)
	if fullKey != "" {
		return fullKey
	}
	if partialFromKey != "" {
		return partialFromKey
	}
	return callKey
}

func (s *sipRelayInstance) lookupDialogRouteLocked(meta sipMeta, promote bool) (string, *dialogRouteEntry) {
	if s.dialogRoutes == nil || meta.callID == "" {
		return "", nil
	}
	fullKey, partialFrom, partialTo, callKey := dialogRouteKeys(meta)
	if fullKey != "" {
		if e := s.dialogRoutes[fullKey]; e != nil {
			return fullKey, e
		}
	}
	if partialFrom != "" {
		if e := s.dialogRoutes[partialFrom]; e != nil {
			if promote && fullKey != "" {
				delete(s.dialogRoutes, partialFrom)
				s.dialogRoutes[fullKey] = e
				return fullKey, e
			}
			return partialFrom, e
		}
	}
	if partialTo != "" {
		if e := s.dialogRoutes[partialTo]; e != nil {
			if promote && fullKey != "" {
				delete(s.dialogRoutes, partialTo)
				s.dialogRoutes[fullKey] = e
				return fullKey, e
			}
			return partialTo, e
		}
	}
	if e := s.dialogRoutes[callKey]; e != nil {
		return callKey, e
	}
	if meta.fromTag == "" && meta.toTag == "" {
		prefix := meta.callID + "\x00"
		var matchKey string
		var matchEntry *dialogRouteEntry
		for k, e := range s.dialogRoutes {
			if strings.HasPrefix(k, prefix) {
				if matchEntry != nil {
					return "", nil
				}
				matchKey = k
				matchEntry = e
			}
		}
		if matchEntry != nil {
			return matchKey, matchEntry
		}
	}
	return "", nil
}

var hiddenInboundRouteHeaders = map[string]bool{
	"record-route":  true,
	"service-route": true,
	"path":          true,
	"route":         true,
}

func (s *sipRelayInstance) hideInboundSocksRoutes(rawHeaders, headers string, meta sipMeta, rewriteRegisterContact bool) (newHeaders string, blockToClient []byte, blockToRemote []byte, blockReason string) {
	if meta.isResponse && meta.statusCode >= 300 && meta.statusCode < 400 {
		s.cleanupDialogRoute(meta)
		return "", synthesizeSipResponse(headers, "SIP/2.0 503 Service Unavailable", "socks-redirect-blocked", false), nil, "socks-redirect-blocked"
	}
	if !meta.isResponse && meta.method == "REFER" {
		return "", nil, synthesizeSipResponse(rawHeaders, "SIP/2.0 501 Not Implemented", "socks-refer-blocked", false), "socks-refer-blocked"
	}

	stripped, extr := extractAndStripHeaders(headers, hiddenInboundRouteHeaders)

	if meta.isResponse && meta.cseqMethod == "REGISTER" && meta.statusCode >= 200 && meta.statusCode < 300 {
		s.mu.Lock()
		if sr := extr["service-route"]; len(sr) > 0 {
			s.serviceRoutes = append([]string(nil), sr...)
		} else {
			s.serviceRoutes = nil
		}
		s.mu.Unlock()
		if rewriteRegisterContact {
			stripped = rewriteInboundContactLoopback(stripped, s.localPort, true)
		}
		return stripped, nil, nil, ""
	}

	rewritten, origContactURI := rewriteInboundContactLoopbackCapture(stripped, s.localPort, true)
	rrUpstream := extr["record-route"]

	if s.localPort > 0 {
		loopRR := fmt.Sprintf("Record-Route: <sip:127.0.0.1:%d;transport=tcp;lr>", s.localPort)
		if !meta.isResponse && (meta.method == "INVITE" || meta.method == "SUBSCRIBE") {
			rewritten = insertHeaderLines(rewritten, []string{loopRR}, true)
		} else if meta.isResponse && meta.cseqMethod != "REGISTER" && meta.statusCode > 100 && meta.statusCode < 300 &&
			(meta.cseqMethod == "INVITE" || meta.cseqMethod == "SUBSCRIBE" || meta.cseqMethod == "UPDATE") {
			rewritten = insertHeaderLines(rewritten, []string{loopRR}, false)
		}
	}

	contactToSave := ""
	if origContactURI != "" {
		if (!meta.isResponse && isTargetRefreshMethod(meta.method)) ||
			(meta.isResponse && meta.statusCode >= 101 && meta.statusCode < 300 && isTargetRefreshMethod(meta.cseqMethod)) {
			contactToSave = origContactURI
		}
	}

	if meta.callID != "" {
		if !meta.isResponse && meta.method == "BYE" {
			s.cleanupDialogRoute(meta)
		} else {
			s.saveDialogRoute(meta, rrUpstream, contactToSave)
			s.cleanupDialogRoute(meta)
		}
	}
	return rewritten, nil, nil, ""
}

func (s *sipRelayInstance) restoreOutboundSocksRoutes(headers string, meta sipMeta) string {
	var entryCopy *dialogRouteEntry
	var serviceRoutesCopy []string
	s.mu.Lock()
	if _, e := s.lookupDialogRouteLocked(meta, true); e != nil {
		cp := *e
		cp.upstreamRecordRoutes = append([]string(nil), e.upstreamRecordRoutes...)
		entryCopy = &cp
	}
	if len(s.serviceRoutes) > 0 {
		serviceRoutesCopy = append([]string(nil), s.serviceRoutes...)
	}
	s.mu.Unlock()

	out := headers
	if meta.isResponse {
		out = stripLoopbackUriHeaderEntries(out, "record-route", s.localPort)
		if entryCopy != nil && entryCopy.isUAS && len(entryCopy.upstreamRecordRoutes) > 0 &&
			(meta.cseqMethod == "INVITE" || meta.cseqMethod == "SUBSCRIBE" || meta.cseqMethod == "UPDATE") {
			rrLines := make([]string, 0, len(entryCopy.upstreamRecordRoutes))
			for _, v := range entryCopy.upstreamRecordRoutes {
				rrLines = append(rrLines, "Record-Route: "+v)
			}
			out = insertHeaderLines(out, rrLines, true)
		}
		if meta.statusCode >= 200 && meta.statusCode < 300 && isDialogCreatingMethod(meta.cseqMethod) && meta.callID != "" {
			s.markRouteEstablished(meta)
		}
		s.cleanupDialogRoute(meta)
		return out
	}

	out = stripLoopbackUriHeaderEntries(out, "route", s.localPort)
	savedURI := ""
	if entryCopy != nil {
		savedURI = entryCopy.remoteContactURI
	}
	out = rewriteOutboundRequestUriTarget(out, s.localPort, savedURI, s.remoteHost, s.remotePort)

	var routeEntries []string
	if entryCopy != nil && len(entryCopy.upstreamRecordRoutes) > 0 {
		if entryCopy.isUAS {
			routeEntries = append([]string(nil), entryCopy.upstreamRecordRoutes...)
		} else {
			routeEntries = make([]string, 0, len(entryCopy.upstreamRecordRoutes))
			for i := len(entryCopy.upstreamRecordRoutes) - 1; i >= 0; i-- {
				routeEntries = append(routeEntries, entryCopy.upstreamRecordRoutes[i])
			}
		}
	} else if len(serviceRoutesCopy) > 0 && (entryCopy == nil || !entryCopy.established) &&
		meta.method != "REGISTER" && meta.method != "BYE" {
		routeEntries = append([]string(nil), serviceRoutesCopy...)
	}

	if len(routeEntries) > 0 {
		var routeLines []string
		if !routeEntryHasLr(routeEntries[0]) {
			strictTarget := extractRouteUri(routeEntries[0])
			var targetForRoute string
			out, targetForRoute = rewriteOutboundRequestUriStrict(out, strictTarget)
			routeLines = make([]string, 0, len(routeEntries))
			for _, v := range routeEntries[1:] {
				routeLines = append(routeLines, "Route: "+v)
			}
			if targetForRoute != "" {
				routeLines = append(routeLines, "Route: <"+targetForRoute+">")
			}
		} else {
			routeLines = make([]string, 0, len(routeEntries))
			for _, v := range routeEntries {
				routeLines = append(routeLines, "Route: "+v)
			}
		}
		out = insertHeaderLines(out, routeLines, true)
	}

	s.cleanupDialogRoute(meta)
	return out
}

func (s *sipRelayInstance) saveDialogRoute(meta sipMeta, rrUpstream []string, contactToSave string) {
	if meta.callID == "" {
		return
	}
	isDiag2xx := meta.isResponse && meta.statusCode >= 200 && meta.statusCode < 300 && isDialogCreatingMethod(meta.cseqMethod)
	isEarly1xx := meta.isResponse && meta.statusCode >= 101 && meta.statusCode < 200 && isDialogCreatingMethod(meta.cseqMethod) && (meta.toTag != "" || meta.fromTag == "")
	if meta.isResponse && ((meta.statusCode < 200 && !isEarly1xx) || meta.statusCode >= 300) {
		return
	}
	if len(rrUpstream) == 0 && contactToSave == "" && !isDiag2xx && !isEarly1xx {
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.dialogRoutes == nil {
		s.dialogRoutes = make(map[string]*dialogRouteEntry)
	}
	_, entry := s.lookupDialogRouteLocked(meta, true)
	if entry == nil {
		if len(s.dialogRoutes) >= maxTrackedRouteDialogs {
			s.evictOldestRouteLocked()
		}
		entry = &dialogRouteEntry{
			isUAS: !meta.isResponse && isDialogCreatingMethod(meta.method),
		}
		s.dialogRoutes[targetDialogSaveKey(meta)] = entry
	}
	s.dialogRouteSeq++
	entry.seq = s.dialogRouteSeq
	if !entry.established {
		if meta.isResponse {
			if isDiag2xx {
				if len(rrUpstream) > 0 {
					entry.upstreamRecordRoutes = append([]string(nil), rrUpstream...)
				} else {
					entry.upstreamRecordRoutes = nil
				}
				entry.established = true
			} else if isEarly1xx {
				if entry.earlyInitialized {
					return
				}
				entry.earlyInitialized = true
				if len(rrUpstream) > 0 {
					entry.upstreamRecordRoutes = append([]string(nil), rrUpstream...)
				} else {
					entry.upstreamRecordRoutes = nil
				}
			}
		} else if isDialogCreatingMethod(meta.method) {
			if len(rrUpstream) > 0 {
				entry.upstreamRecordRoutes = append([]string(nil), rrUpstream...)
			}
			entry.isUAS = true
		}
	} else if meta.isResponse && meta.statusCode < 200 {
		return
	}
	if contactToSave != "" {
		entry.remoteContactURI = contactToSave
	}
}

func (s *sipRelayInstance) evictOldestRouteLocked() {
	var oldestKey string
	var oldestSeq uint64
	for k, v := range s.dialogRoutes {
		if oldestKey == "" || v.seq < oldestSeq {
			oldestKey = k
			oldestSeq = v.seq
		}
	}
	if oldestKey != "" {
		delete(s.dialogRoutes, oldestKey)
	}
}

func (s *sipRelayInstance) markRouteEstablished(meta sipMeta) {
	if meta.callID == "" {
		return
	}
	s.mu.Lock()
	if s.dialogRoutes == nil {
		s.dialogRoutes = make(map[string]*dialogRouteEntry)
	}
	_, entry := s.lookupDialogRouteLocked(meta, true)
	if entry == nil {
		if len(s.dialogRoutes) >= maxTrackedRouteDialogs {
			s.evictOldestRouteLocked()
		}
		entry = &dialogRouteEntry{}
		s.dialogRoutes[targetDialogSaveKey(meta)] = entry
	}
	s.dialogRouteSeq++
	entry.seq = s.dialogRouteSeq
	entry.established = true
	s.mu.Unlock()
}

func (s *sipRelayInstance) cleanupDialogRoute(meta sipMeta) {
	isRouteEnd := isDialogEndMessage(meta) || (meta.isResponse && meta.cseqMethod == "SUBSCRIBE" && meta.statusCode >= 300)
	if meta.callID == "" || !isRouteEnd {
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.dialogRoutes == nil {
		return
	}
	if !meta.isResponse && meta.method == "CANCEL" {
		prefix := meta.callID + "\x00"
		for k, e := range s.dialogRoutes {
			if (k == meta.callID || strings.HasPrefix(k, prefix)) && !e.established {
				delete(s.dialogRoutes, k)
			}
		}
		return
	}
	matchedKey, e := s.lookupDialogRouteLocked(meta, false)
	if e == nil {
		return
	}
	if !meta.isResponse && meta.method == "BYE" {
		delete(s.dialogRoutes, matchedKey)
	} else if !e.established {
		delete(s.dialogRoutes, matchedKey)
	}
}

func (s *sipRelayInstance) bindTurnPairRemote(ctx context.Context, pair *mediaRelayPair, remoteIP string, rtpPort, rtcpPort int) error {
	ip := net.ParseIP(remoteIP)
	if ip == nil {
		return errors.New("invalid remote media IP")
	}
	if rtcpPort <= 0 {
		rtcpPort = rtpPort + 1
	}
	rtpAlloc, rtcpAlloc := pair.turnAllocs()
	if rtpAlloc == nil || rtcpAlloc == nil {
		return errors.New("turn allocation unavailable")
	}
	bindCtx, cancel := context.WithTimeout(ctx, turnTxTimeout*2)
	defer cancel()
	if _, err := rtpAlloc.bindPeer(bindCtx, ip, rtpPort); err != nil {
		return err
	}
	if _, err := rtcpAlloc.bindPeer(bindCtx, ip, rtcpPort); err != nil {
		return err
	}
	// Bind targets on rtpRelay so #475 spoofed-source drop enforces exact peer endpoints.
	pair.rtp.setRemoteTarget(remoteIP, rtpPort)
	pair.rtcp.setRemoteTarget(remoteIP, rtcpPort)
	return nil
}

func (s *sipRelayInstance) getOrCreateTurnMediaRelay(ctx context.Context, callID string, isVideo bool) (*mediaRelayPair, bool, error) {
	s.mu.Lock()
	list := &s.audioRelays
	if isVideo {
		list = &s.videoRelays
	}
	for i := len(*list) - 1; i >= 0; i-- {
		p := (*list)[i]
		if p.isClosed() {
			continue
		}
		if callID != "" && p.callID == callID && !p.isIdle(90*time.Second) {
			s.mu.Unlock()
			return p, false, nil
		}
		if callID == "" && !p.isIdle(90*time.Second) {
			s.mu.Unlock()
			return p, false, nil
		}
	}
	cfg := *s.turnCfg
	s.mu.Unlock()

	pair, err := newTurnMediaRelayPair(ctx, cfg, callID, isVideo, s.onTurnAllocationFailed)
	if err != nil {
		return nil, false, err
	}
	if pair.failed.Load() {
		pair.close()
		return nil, false, errors.New("turn allocation failed during setup")
	}
	s.mu.Lock()
	if s.ctx != nil && s.ctx.Err() != nil {
		s.mu.Unlock()
		pair.close()
		return nil, false, net.ErrClosed
	}
	if isVideo {
		s.videoRelays = append(s.videoRelays, pair)
	} else {
		s.audioRelays = append(s.audioRelays, pair)
	}
	s.mu.Unlock()

	kind := "audio"
	if isVideo {
		kind = "video"
	}
	emitLog(fmt.Sprintf("SOCKS+TURN media pair ready kind=%s rtpLocal=%d rtcpLocal=%d",
		kind, pair.rtp.localPort, pair.rtcp.localPort))
	return pair, true, nil
}

// turnFailGrace is how long an ESTABLISHED pair's allocation loss is
// tolerated before the media-failure event fires (overnight §2 Wi-Fi
// drop survival): a successful rebind within the window cancels the
// failure. Unestablished pairs fail immediately (setup remains
// fail-closed). Var (not const) so tests can shrink it.
var turnFailGrace = 30 * time.Second

// turnRetryEvery paces re-allocation attempts inside the grace window.
var turnRetryEvery = 2 * time.Second

func (s *sipRelayInstance) onTurnAllocationFailed(pair *mediaRelayPair, reason string) {
	// Mark failed even when the pair is not registered yet (#500
	// ccpump review): getOrCreateTurnMediaRelay checks the flag after
	// construction so a pre-registration allocation death can never
	// register a dead pair advertising a stale relayed endpoint.
	pair.failed.Store(true)
	if pair.isEstablished() {
		// Grace path (overnight §2): keep the pair registered so a
		// network-return rebind can replace its allocations; only
		// fire the media-failure event if it is still failed when
		// the grace timer expires.
		s.mu.Lock()
		if s.failTimers == nil {
			s.failTimers = make(map[*mediaRelayPair]*time.Timer)
		}
		// The grace window starts at the FIRST loss (claude-s20
		// fixed-window semantics): repeat failures/rebinds during the
		// outage do not extend it. A successful rebind stops and
		// deletes the timer (rebindPair), so a later fresh loss
		// schedules a fresh window.
		if _, exists := s.failTimers[pair]; !exists {
			s.failTimers[pair] = time.AfterFunc(turnFailGrace, func() {
				s.mu.Lock()
				delete(s.failTimers, pair)
				s.mu.Unlock()
				if pair.failed.Load() && !pair.isClosed() {
					s.removePairIfPresent(pair)
					pair.close()
					emitLog("SOCKS+TURN media allocation failed for " + s.redactedLogKey() + ": " + reason)
					emitRelayMediaFailed(s.key, reason)
				}
			})
			go s.retryFailedPair(pair, turnRetryEvery)
		}
		s.mu.Unlock()
		emitLog("SOCKS+TURN media allocation lost (grace before failure) for " + s.redactedLogKey() + ": " + reason)
		return
	}
	if s.removePairIfPresent(pair) {
		pair.close()
		emitLog("SOCKS+TURN media allocation failed for " + s.redactedLogKey() + ": " + reason)
		emitRelayMediaFailed(s.key, reason)
	}
}

func (s *sipRelayInstance) removePairIfPresent(target *mediaRelayPair) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	found := false
	filter := func(list []*mediaRelayPair) []*mediaRelayPair {
		kept := list[:0]
		for _, p := range list {
			if p == target {
				found = true
				continue
			}
			kept = append(kept, p)
		}
		return kept
	}
	s.audioRelays = filter(s.audioRelays)
	s.videoRelays = filter(s.videoRelays)
	return found
}

func (s *sipRelayInstance) removeAndClosePair(target *mediaRelayPair) {
	s.removePairIfPresent(target)
	target.close()
}

func (s *sipRelayInstance) releaseCallMediaRelays(callID string) {
	var toClose []*mediaRelayPair
	s.mu.Lock()
	drain := func(list []*mediaRelayPair) []*mediaRelayPair {
		kept := list[:0]
		for _, p := range list {
			if callID == "" || p.callID == callID {
				toClose = append(toClose, p)
				continue
			}
			kept = append(kept, p)
		}
		return kept
	}
	s.audioRelays = drain(s.audioRelays)
	s.videoRelays = drain(s.videoRelays)
	s.mu.Unlock()
	for _, p := range toClose {
		p.close()
	}
	s.adoptMu.Lock()
	if callID == "" {
		s.setupInviteSess = nil
	} else {
		s.clearSetupInviteLocked(callID)
	}
	s.adoptMu.Unlock()
}

// releaseCallMediaIfDialogEnded releases a call's TURN media on dialog
// end (#500 ccpump review): BYE always releases; a CANCEL or INVITE
// error response releases only when the dialog was never established
// (initial INVITE failed). A failed re-INVITE glare/706/CANCEL on an
// established dialog leaves the negotiated media untouched.
func (s *sipRelayInstance) releaseCallMediaIfDialogEnded(meta sipMeta) {
	if !isDialogEndMessage(meta) {
		return
	}
	if !meta.isResponse && meta.method == "BYE" {
		s.releaseCallMediaRelays(meta.callID)
		return
	}
	if s.callEstablished(meta.callID) {
		return
	}
	s.releaseCallMediaRelays(meta.callID)
}

func (s *sipRelayInstance) markCallEstablished(callID string) {
	s.mu.Lock()
	pairs := append([]*mediaRelayPair(nil), s.audioRelays...)
	pairs = append(pairs, s.videoRelays...)
	s.mu.Unlock()
	for _, p := range pairs {
		if p.callID == callID {
			p.markEstablished()
		}
	}
	s.adoptMu.Lock()
	s.clearSetupInviteLocked(callID)
	s.adoptMu.Unlock()
}

func (s *sipRelayInstance) hasEstablishedPair() bool {
	s.mu.Lock()
	pairs := append([]*mediaRelayPair(nil), s.audioRelays...)
	pairs = append(pairs, s.videoRelays...)
	s.mu.Unlock()
	for _, p := range pairs {
		if p.isEstablished() {
			return true
		}
	}
	return false
}

// sessIsCallLeg reports whether sess carries an established call dialog of
// this instance (the call's own signaling session) — the per-session in-call
// determination. An instance-level pair guard would skip EVERY session of the
// relay while any call is up, including the registration kept legs that share
// the relay instance (same host:port:transport), silencing their kept-leg
// verdict for the whole call. Registration dialogs register their own
// adoptByCallID entries, so only the established call's dialog session matches.
func (s *sipRelayInstance) sessIsCallLeg(sess *inboundFramedSession) bool {
	s.mu.Lock()
	pairs := append([]*mediaRelayPair(nil), s.audioRelays...)
	pairs = append(pairs, s.videoRelays...)
	s.mu.Unlock()
	s.adoptMu.Lock()
	defer s.adoptMu.Unlock()
	for _, p := range pairs {
		if p.callID == "" || !p.isEstablished() {
			continue
		}
		if as, ok := s.adoptByCallID[p.callID]; ok {
			if ifs, ok2 := as.(*inboundFramedSession); ok2 && ifs == sess {
				return true
			}
		}
	}
	return false
}

// sessHasSetupCallDialog reports whether sess carries a call dialog still in
// setup — INVITE delivered (inbound, or dialed outbound by the engine on this
// session's client conn), no 2xx yet, media pair present but not established.
// A ringing/early-media call's own signaling session must get the same
// check-only treatment as an established call leg: the F kept-leg failure
// branch must never failOrphanListen it under the open INVITE transaction
// (closing the engine conn under setup surfaces as SIP state Error and loses
// the ringing call). Registration dialogs never match: they carry no INVITE
// adoption entry and no non-established call pair.
func (s *sipRelayInstance) sessHasSetupCallDialog(sess *inboundFramedSession) bool {
	s.mu.Lock()
	pairs := append([]*mediaRelayPair(nil), s.audioRelays...)
	pairs = append(pairs, s.videoRelays...)
	s.mu.Unlock()
	s.adoptMu.Lock()
	defer s.adoptMu.Unlock()
	for _, p := range pairs {
		if p.callID == "" || p.isEstablished() || p.isClosed() {
			continue
		}
		if s.setupDialogSessOwns(p.callID, sess) {
			return true
		}
		if as, ok := s.adoptByCallID[p.callID]; ok {
			if ifs, ok2 := as.(*inboundFramedSession); ok2 && ifs == sess && s.inviteAdoptionFor(p.callID, sess) {
				return true
			}
		}
	}
	return false
}

// inviteAdoptionFor reports whether an INVITE request of callID was adopted
// inbound onto sess (adoptOrder keeps the invite flag; adoptByCallID alone
// cannot tell an INVITE dialog from a registration dialog reusing a Call-ID).
func (s *sipRelayInstance) inviteAdoptionFor(callID string, sess *inboundFramedSession) bool {
	for _, e := range s.adoptOrder {
		if e.invite && e.callID == callID && e.sess == adoptableSession(sess) {
			return true
		}
	}
	return false
}

// setupDialogSessOwns reports whether an outbound INVITE of callID was dialed
// on sess's client conn (noteOutboundInviteSession binding) — the outbound
// ringing leg's own signaling session.
func (s *sipRelayInstance) setupDialogSessOwns(callID string, sess *inboundFramedSession) bool {
	if s.setupInviteSess == nil {
		return false
	}
	bound, ok := s.setupInviteSess[callID]
	return ok && bound == sess
}

// noteOutboundInvite binds an outbound INVITE request frame's Call-ID to the
// session carrying it, so the setup-call guard recognizes the dialing leg.
// Caller holds adoptMu.
func (s *sipRelayInstance) noteOutboundInviteLocked(callID string, sess *inboundFramedSession) {
	if callID == "" {
		return
	}
	if s.setupInviteSess == nil {
		s.setupInviteSess = make(map[string]*inboundFramedSession)
	}
	s.setupInviteSess[callID] = sess
}

// clearSetupInvite clears an outbound INVITE binding once its dialog settles
// (2xx confirmed, or dialog end released the media). Caller holds adoptMu.
func (s *sipRelayInstance) clearSetupInviteLocked(callID string) {
	if s.setupInviteSess == nil {
		return
	}
	delete(s.setupInviteSess, callID)
	if len(s.setupInviteSess) == 0 {
		s.setupInviteSess = nil
	}
}

// noteOutboundInviteIfInvite binds an outbound INVITE request to its dialing
// session for the setup-call guard (#1282): the F kept-leg check must treat the
// ringing dialog's own session as check-only even though no far-side request
// registered inbound adoption for an outbound Call-ID.
func (s *sipRelayInstance) noteOutboundInviteIfInvite(raw []byte, sess *inboundFramedSession) {
	headers, _, sep := splitSipMessage(raw)
	if sep == "" {
		return
	}
	meta := parseSipMeta(headers)
	if meta.isResponse || meta.method != "INVITE" {
		return
	}
	s.adoptMu.Lock()
	s.noteOutboundInviteLocked(meta.callID, sess)
	s.adoptMu.Unlock()
}

func (s *sipRelayInstance) callEstablished(callID string) bool {
	s.mu.Lock()
	pairs := append([]*mediaRelayPair(nil), s.audioRelays...)
	pairs = append(pairs, s.videoRelays...)
	s.mu.Unlock()
	for _, p := range pairs {
		if p.callID == callID && p.isEstablished() {
			return true
		}
	}
	return false
}

// rebindSocksTurn tears down stale remote SOCKS/TLS sockets and TURN allocations on
// network handoff, allocates fresh TURN allocations for active calls (preserving local
// loopback ports), rebinds existing remote peer targets, and emits OnRelayRebound(key).
func (s *sipRelayInstance) rebindSocksTurn() {
	s.rebindMu.Lock()
	defer s.rebindMu.Unlock()
	if s.ctx != nil && s.ctx.Err() != nil {
		return
	}
	s.mu.Lock()
	pairs := make([]*mediaRelayPair, 0, len(s.audioRelays)+len(s.videoRelays))
	for _, p := range s.audioRelays {
		if !p.isClosed() {
			pairs = append(pairs, p)
		}
	}
	for _, p := range s.videoRelays {
		if !p.isClosed() {
			pairs = append(pairs, p)
		}
	}
	sessions := append([]*framedSession(nil), s.sessions...)
	cfg := *s.turnCfg
	s.mu.Unlock()

	failed, pending := false, false
	dateReason := ""
	authReason := ""
	for _, p := range pairs {
		if s.ctx != nil && s.ctx.Err() != nil {
			return
		}
		if err := s.rebindPair(p, cfg); err != nil {
			if r := turnAllocFailureReason(err, ""); r == "turn-auth-failed" {
				if authReason == "" {
					authReason = r
				}
			} else if r != "" && dateReason == "" {
				dateReason = r
			}
			if p.isEstablished() && !p.isClosed() {
				// A live call waits out the grace window; the retry
				// loop re-allocates until the network is usable.
				s.onTurnAllocationFailed(p, turnAllocFailureReason(err, "turn-rebind-failed"))
				pending = true
				continue
			}
			failed = true
			s.removeAndClosePair(p)
		}
	}

	for _, sess := range sessions {
		old := sess.swapRemote(nil)
		if old != nil {
			_ = old.Close()
		}
		if s.ctx != nil && s.ctx.Err() != nil {
			return
		}
		sess.dialMu.Lock()
		newRC, err := s.dialSocksRemote(s.ctx)
		if err == nil {
			if prev := sess.swapRemote(newRC); prev != nil {
				_ = prev.Close()
			}
		} else {
			// Redial failure is a rebind failure (#500 ccpump review):
			// mark failed so OnRelayRebound is NOT emitted for a
			// session whose SIP leg was never re-established. With a live
			// call the leg keeps redialling and emitReboundWhenSipUp waits.
			if r := turnAllocFailureReason(err, ""); r == "turn-auth-failed" {
				if authReason == "" {
					authReason = r
				}
			} else if r != "" && dateReason == "" {
				dateReason = r
			}
			if !s.hasEstablishedPair() {
				failed = true
			}
			emitLog("SOCKS+TURN rebind redial failed for " + s.redactedLogKey() + ": " + err.Error())
		}
		sess.dialMu.Unlock()
	}

	if s.ctx != nil && s.ctx.Err() != nil {
		return
	}
	if failed {
		// Aggregate emit keeps the first date-classified cause when
		// one was seen (#625 TURN leg), then the first auth-classified
		// cause (turn-auth-failed), then the generic code: priority
		// date > auth > generic.
		reason := dateReason
		if reason == "" {
			reason = authReason
		}
		if reason == "" {
			reason = "turn-rebind-failed"
		}
		emitRelayMediaFailed(s.key, reason)
		return
	}
	if pending {
		return
	}
	s.emitReboundWhenSipUp()
}

// rebindPair gives one media pair fresh TURN allocations bound to its current
// peers. On error the pair keeps its old (dead) allocations.
func (s *sipRelayInstance) rebindPair(p *mediaRelayPair, cfg turnConfig) error {
	failCb := func(reason string) { s.onTurnAllocationFailed(p, reason) }
	newRtp, err := newTurnAllocation(s.ctx, cfg, failCb)
	if err != nil {
		return err
	}
	newRtcp, err := newTurnAllocation(s.ctx, cfg, failCb)
	if err != nil {
		_ = newRtp.Close()
		return err
	}
	bind := func(a *turnAllocation, target *net.UDPAddr) error {
		if target == nil {
			return nil
		}
		ctx, cancel := context.WithTimeout(s.ctx, turnTxTimeout)
		defer cancel()
		_, err := a.bindPeer(ctx, target.IP, target.Port)
		return err
	}
	err = bind(newRtp, p.rtp.getRemoteTarget())
	if err == nil {
		err = bind(newRtcp, p.rtcp.getRemoteTarget())
	}
	if err != nil {
		_ = newRtp.Close()
		_ = newRtcp.Close()
		return err
	}
	if err := p.replaceTurnAllocs(newRtp, newRtcp); err != nil {
		return err
	}
	s.mu.Lock()
	if t := s.failTimers[p]; t != nil {
		t.Stop()
		delete(s.failTimers, p)
	}
	s.mu.Unlock()
	return nil
}

// retryFailedPair re-allocates a live call's lost TURN media until it works,
// the call ends, or the grace timer ends it.
func (s *sipRelayInstance) retryFailedPair(p *mediaRelayPair, every time.Duration) {
	if s.turnCfg == nil || s.ctx == nil {
		return
	}
	for {
		select {
		case <-s.ctx.Done():
			return
		case <-time.After(every):
		}
		s.rebindMu.Lock()
		if p.isClosed() || !p.failed.Load() {
			s.rebindMu.Unlock()
			return
		}
		s.mu.Lock()
		cfg := *s.turnCfg
		s.mu.Unlock()
		err := s.rebindPair(p, cfg)
		s.rebindMu.Unlock()
		if err == nil {
			emitLog("SOCKS+TURN media re-allocated for a live call")
			s.emitReboundWhenSipUp()
			return
		}
		emitLog("SOCKS+TURN media retry failed: " + err.Error())
	}
}

// emitReboundWhenSipUp asks the app for the re-INVITE once every SIP leg has a
// remote connection. A live call whose SIP leg stays down for the grace window
// ends: the peer still sends media to the old relayed address.
func (s *sipRelayInstance) emitReboundWhenSipUp() {
	ready := func() bool {
		s.mu.Lock()
		sessions := append([]*framedSession(nil), s.sessions...)
		s.mu.Unlock()
		for _, sess := range sessions {
			if c, _, _, closed := sess.snapshotRemote(); !closed && c == nil {
				return false
			}
		}
		return true
	}
	if ready() || s.ctx == nil {
		emitRelayRebound(s.key)
		return
	}
	deadline := time.Now().Add(turnFailGrace)
	go func() {
		for time.Now().Before(deadline) {
			select {
			case <-s.ctx.Done():
				return
			case <-time.After(200 * time.Millisecond):
			}
			if ready() {
				emitRelayRebound(s.key)
				return
			}
		}
		if s.hasEstablishedPair() {
			emitRelayMediaFailed(s.key, "sip-leg-lost")
		}
	}()
}

func readSipTcpFrame(r *bufio.Reader) ([]byte, error) {
	var headerBuf strings.Builder
	for {
		line, err := r.ReadString('\n')
		if err != nil {
			return nil, err
		}
		// Keepalive CRLF ping
		if headerBuf.Len() == 0 && (line == "\r\n" || line == "\n") {
			return []byte(line), nil
		}
		headerBuf.WriteString(line)
		if line == "\r\n" || line == "\n" {
			break
		}
	}
	headers := headerBuf.String()
	contentLen := parseContentLength(headers)
	if contentLen <= 0 {
		return []byte(headers), nil
	}
	if contentLen > 256*1024 {
		return nil, errors.New("sip tcp body too large")
	}
	body := make([]byte, contentLen)
	if _, err := io.ReadFull(r, body); err != nil {
		return nil, err
	}
	out := make([]byte, 0, len(headers)+len(body))
	out = append(out, headers...)
	out = append(out, body...)
	return out, nil
}

// processOutboundSip prepares one message from the engine for the PBX.
//
// The engine only knows its loopback socket, so its SDP says "c=IN IP4
// 127.0.0.1". RFC 8866 section 5.7: "the connection address contains the unicast
// IP address of the expected data source, data relay, or data sink". A PBX that
// obeys it sends the call's audio to itself, and the phone hears nothing (#377).
//
// Active media is therefore either rewritten to this node's Tailscale address,
// or the message is not sent at all: failReason is then set, and refusal is the
// answer for the engine (nil when there is none).
func (s *sipRelayInstance) processOutboundSip(raw []byte, localClientAddr, localProxyAddr, tailAddr, tailIP string) (rewritten, refusal []byte, failReason string) {
	headers, body, sep := splitSipMessage(raw)
	if sep == "" {
		return raw, nil, ""
	}
	meta := parseSipMeta(headers)
	refuse := func(reason string) ([]byte, []byte, string) {
		// Only a request gets an answer, and never an ACK: RFC 3261 section
		// 22.1 counts it among "requests that take no response". Our own held
		// back 2xx is not lost: the engine passes it on "periodically ... until
		// the ACK arrives" (section 13.3.1.4), and each time tries the relay again.
		if meta.isResponse || meta.method == "ACK" {
			return nil, nil, reason
		}
		return nil, synthesizeLocalSip503(headers, reason), reason
	}
	newHeaders := rewriteSipHeadersForOutbound(headers, localClientAddr, localProxyAddr, tailAddr)
	// Restore provider target on ACK/BYE addressed to the rewritten
	// inbound Contact loopback endpoint (see TURN path).
	newHeaders = rewriteOutboundRequestUriRemote(newHeaders, s.localPort, s.remoteHost, s.remotePort)
	newBody := body

	if isSdpMessage(newHeaders) && sdpHasActiveMedia(body) && tailIP == "" {
		return refuse("tailnet-address-unavailable")
	}
	if isSdpMessage(newHeaders) && len(body) > 0 && tailIP != "" {
		// Fail-fast: active non-audio/video media (m=application, m=text, etc.)
		// cannot be relayed via plain-tailnet path. Refuse to avoid leaking
		// 127.0.0.1 addresses (TURN path covers this case differently).
		if sdpHasActiveNonAudioVideoMedia(body) {
			return refuse("tailnet-sdp-no-relayed-endpoint")
		}

		ep := extractSdpEndpoints(body)
		spec := sdpRewriteSpec{IP: tailIP}
		changed := false

		if ep.Audio != nil && ep.Audio.Port > 0 {
			pair := s.getOrCreateActiveMediaRelay(meta.callID, false)
			if pair == nil {
				return refuse("tailnet-media-relay-unavailable")
			}
			pair.rtp.setLocalTarget(ep.Audio.Port)
			rtcpPort := ep.Audio.RtcpPort
			if rtcpPort <= 0 {
				rtcpPort = ep.Audio.Port + 1
			}
			pair.rtcp.setLocalTarget(rtcpPort)
			spec.Audio = &sdpMediaRewrite{
				Port:     pair.rtp.tailPort,
				RtcpPort: pair.rtcp.tailPort,
			}
			changed = true
		}

		if ep.Video != nil && ep.Video.Port > 0 {
			pair := s.getOrCreateActiveMediaRelay(meta.callID, true)
			if pair == nil {
				return refuse("tailnet-media-relay-unavailable")
			}
			pair.rtp.setLocalTarget(ep.Video.Port)
			rtcpPort := ep.Video.RtcpPort
			if rtcpPort <= 0 {
				rtcpPort = ep.Video.Port + 1
			}
			pair.rtcp.setLocalTarget(rtcpPort)
			spec.Video = &sdpMediaRewrite{
				Port:     pair.rtp.tailPort,
				RtcpPort: pair.rtcp.tailPort,
			}
			changed = true
		}

		if changed {
			newBody = rewriteSdpEndpoints(body, spec)
			newHeaders = updateContentLength(newHeaders, len(newBody))
		} else if sdpHasActiveMedia(body) {
			// Audio/video SDP present but port could not be parsed into rewritable
			// endpoint (changed is false). Cannot relay, refuse to avoid leaking
			// 127.0.0.1 addresses.
			return refuse("tailnet-sdp-no-relayed-endpoint")
		}
	}

	s.trackCallMedia(meta)

	out := make([]byte, 0, len(newHeaders)+len(sep)+len(newBody))
	out = append(out, newHeaders...)
	out = append(out, sep...)
	out = append(out, newBody...)
	return out, nil, ""
}

func (s *sipRelayInstance) processInboundSip(raw []byte) []byte {
	headers, body, sep := splitSipMessage(raw)
	if sep == "" {
		return raw
	}
	meta := parseSipMeta(headers)
	newHeaders := headers
	newBody := body

	// #1618/#1241 follow-up challenge/401: a response to the relay-initiated
	// owed REGISTER transaction is re-originated onto the engine's own
	// REGISTER transaction before any other rewriting, so a registrar's 401/407
	// challenge reaches the engine as its transaction's response and the
	// engine retries with re-calculated credentials instead of dropping a
	// stray response no transaction matches.
	if meta.isResponse {
		newHeaders = s.rewireOwedResponse(newHeaders)
	}

	// Same return-path fix as the TURN leg (#53 follow-up): on framed
	// (TCP/TLS) legs, label inbound REQUEST Vias with the loopback
	// leg's TCP transport so engine replies stay on this connection.
	if s.transport != "UDP" && !strings.HasPrefix(headers, "SIP/2.0") {
		newHeaders = rewriteInboundRequestViaTcp(newHeaders)
	}

	if isSdpMessage(headers) && len(body) > 0 {
		ep := extractSdpEndpoints(body)
		spec := sdpRewriteSpec{IP: "127.0.0.1"}
		changed := false

		if ep.Audio != nil && ep.Audio.Port > 0 && ep.Audio.IP != "" {
			if pair := s.getOrCreateActiveMediaRelay(meta.callID, false); pair != nil {
				pair.rtp.setRemoteTarget(ep.Audio.IP, ep.Audio.Port)
				rtcpPort := ep.Audio.RtcpPort
				if rtcpPort <= 0 {
					rtcpPort = ep.Audio.Port + 1
				}
				pair.rtcp.setRemoteTarget(ep.Audio.IP, rtcpPort)
				spec.Audio = &sdpMediaRewrite{
					Port:     pair.rtp.localPort,
					RtcpPort: pair.rtcp.localPort,
				}
				changed = true
			}
		}

		if ep.Video != nil && ep.Video.Port > 0 && ep.Video.IP != "" {
			if pair := s.getOrCreateActiveMediaRelay(meta.callID, true); pair != nil {
				pair.rtp.setRemoteTarget(ep.Video.IP, ep.Video.Port)
				rtcpPort := ep.Video.RtcpPort
				if rtcpPort <= 0 {
					rtcpPort = ep.Video.Port + 1
				}
				pair.rtcp.setRemoteTarget(ep.Video.IP, rtcpPort)
				spec.Video = &sdpMediaRewrite{
					Port:     pair.rtp.localPort,
					RtcpPort: pair.rtcp.localPort,
				}
				changed = true
			}
		}

		if changed {
			newBody = rewriteSdpEndpoints(body, spec)
			newHeaders = updateContentLength(newHeaders, len(newBody))
		}
	}

	// Keep in-dialog requests on the loopback leg (#500 follow-up):
	// rewrite the advertised Contact host:port to this relay's
	// loopback endpoint (transport normalized only on framed legs).
	newHeaders = rewriteInboundContactLoopback(newHeaders, s.localPort, s.transport != "UDP")

	s.trackCallMedia(meta)

	out := make([]byte, 0, len(newHeaders)+len(sep)+len(newBody))
	out = append(out, newHeaders...)
	out = append(out, sep...)
	out = append(out, newBody...)
	return out
}

// trackCallMedia follows a call's dialog so its media relay lives exactly as
// long as the call. RFC 3261 section 13.2.2.4: a 2xx to INVITE confirms the
// dialog. Section 15: BYE ends it. A re-INVITE that fails leaves the call as it
// was: "the session parameters MUST remain unchanged" (section 14.1).
func (s *sipRelayInstance) trackCallMedia(meta sipMeta) {
	if meta.callID == "" {
		return
	}
	if meta.isResponse && meta.cseqMethod == "INVITE" && meta.statusCode >= 200 && meta.statusCode < 300 {
		s.markCallEstablished(meta.callID)
	}
	s.releaseCallMediaIfDialogEnded(meta)
}

// refuseUnrelayedMedia tells the engine that its message was held back because
// the media could not be relayed (see processOutboundSip). The app shows the
// refused call with the reason in the status line.
func refuseUnrelayedMedia(refusal []byte, reason string, toEngine func([]byte) error) {
	emitLog("SIP relay refused SDP that would advertise loopback: " + reason)
	if len(refusal) > 0 {
		_ = toEngine(refusal)
	}
}

// getOrCreateActiveMediaRelay returns the media relay of one call. RFC 3261
// section 8.1.1.4: the Call-ID "acts as a unique identifier to group together a
// series of messages". Two calls must never share a relay: the SDP of a second,
// still ringing call would point the first call's relay at the wrong RTP port
// and the first call would stop receiving (#377).
func (s *sipRelayInstance) getOrCreateActiveMediaRelay(callID string, isVideo bool) *mediaRelayPair {
	s.mu.Lock()
	defer s.mu.Unlock()

	list := &s.audioRelays
	if isVideo {
		list = &s.videoRelays
	}

	// The offer, the answer and every re-INVITE of one call use the same relay.
	for i := len(*list) - 1; i >= 0; i-- {
		p := (*list)[i]
		if p.callID == callID && !p.isClosed() && !p.isIdle(90*time.Second) {
			return p
		}
	}
	pair, err := newMediaRelayPair(s.srv, s.getIP, isVideo)
	kind := "audio"
	if isVideo {
		kind = "video"
	}
	if err != nil {
		// Diagnostics (#377): pair creation previously failed silently,
		// leaving SDP unrewritten with no trace in device logs.
		emitLog("SIP relay media pair FAILED kind=" + kind + ": " + err.Error())
		return nil
	}
	emitLog(fmt.Sprintf("SIP relay media pair ready kind=%s rtpLocal=%d rtpTail=%d rtcpLocal=%d rtcpTail=%d",
		kind, pair.rtp.localPort, pair.rtp.tailPort, pair.rtcp.localPort, pair.rtcp.tailPort))
	pair.callID = callID
	*list = append(*list, pair)
	return pair
}

func (s *sipRelayInstance) resolveRemoteUdp(ctx context.Context) (*net.UDPAddr, error) {
	if ip := net.ParseIP(s.remoteHost); ip != nil {
		return &net.UDPAddr{IP: ip, Port: s.remotePort}, nil
	}

	s.mu.Lock()
	cached := s.cachedRemoteIP
	fresh := cached != nil && time.Since(s.cachedResolveAt) < 30*time.Second
	s.mu.Unlock()
	if fresh {
		return &net.UDPAddr{IP: cached, Port: s.remotePort}, nil
	}

	// Resolve MagicDNS (*.ts.net) via tsnet's own resolver with bounded timeout
	lookupCtx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()

	var lc *tslocal.Client
	var lcErr error
	if s.srv != nil {
		lc, lcErr = s.srv.LocalClient()
	}
	if lcErr == nil && lc != nil {
		if status, err := lc.Status(lookupCtx); err == nil && status != nil {
			needle := strings.ToLower(strings.TrimSuffix(s.remoteHost, "."))
			for _, peer := range status.Peer {
				dnsName := strings.ToLower(strings.TrimSuffix(peer.DNSName, "."))
				hostName := strings.ToLower(peer.HostName)
				if dnsName == needle || hostName == needle {
					for _, addr := range peer.TailscaleIPs {
						if addr.Is4() {
							resolved := net.IP(addr.AsSlice())
							s.mu.Lock()
							s.cachedRemoteIP = resolved
							s.cachedResolveAt = time.Now()
							s.mu.Unlock()
							return &net.UDPAddr{IP: resolved, Port: s.remotePort}, nil
						}
					}
				}
			}
		}
	}
	ips, err := net.DefaultResolver.LookupIP(lookupCtx, "ip4", s.remoteHost)
	if err == nil && len(ips) > 0 {
		s.mu.Lock()
		s.cachedRemoteIP = ips[0]
		s.cachedResolveAt = time.Now()
		s.mu.Unlock()
		return &net.UDPAddr{IP: ips[0], Port: s.remotePort}, nil
	}
	// Fall back to last-known resolved IP during transient resolver hiccups
	if cached != nil {
		return &net.UDPAddr{IP: cached, Port: s.remotePort}, nil
	}
	return nil, fmt.Errorf("cannot resolve %s", s.remoteHost)
}

// resolveUdpWakeAddr resolves the relay remote for the C-rule wake packet
// through the tailnet-aware path (tsnet peer DNSNames / MagicDNS status plus
// the last-known-IP cache), never the system resolver alone: named tailnet
// remotes are invisible to it and would be silently skipped. IP literals
// resolve direct; unresolvable remotes return an error so callers log the
// skip reason.
func (r *sipRelayInstance) resolveUdpWakeAddr() (*net.UDPAddr, error) {
	return r.resolveRemoteUdp(context.Background())
}

func (s *sipRelayInstance) cleanupLoop(ctx context.Context) {
	ticker := time.NewTicker(2 * time.Minute)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			s.pruneIdlePairs()
		}
	}
}

// pruneIdlePairs is one cleanupLoop tick: drain expired pairs under
// the lock, close them after unlocking (#500 ccpump review): TURN
// Close does blocking Refresh(0) network I/O and must not stall
// relay-wide operations behind s.mu.
//
// Established pairs are reaped only when this instance has no live
// framed sessions (engine gone — see pruneRelays). Plain Tailscale
// instances never register in s.sessions, so there idleness alone
// decides: a pair that is needed again is created again by the next
// SDP of its call.
// Residual accepted tradeoff: an established pair whose BYE was lost
// while the engine stays connected (another live session on this
// instance) is not reaped until the last session ends — bounded by
// session lifetime, documented here and in the commit history.
func (s *sipRelayInstance) pruneIdlePairs() {
	s.mu.Lock()
	reapEstablished := !s.turnMode || len(s.sessions) == 0
	expired := pruneRelays(&s.audioRelays, 10*time.Minute, reapEstablished)
	expired = append(expired, pruneRelays(&s.videoRelays, 10*time.Minute, reapEstablished)...)
	s.mu.Unlock()
	for _, p := range expired {
		p.close()
	}
}

// pruneRelays removes idle pairs from the list and returns them for
// closing by the caller (outside any lock). Established pairs are
// normally never pruned: they are released on dialog end
// (releaseCallMediaIfDialogEnded), and a held/silent established
// call must keep its media allocations (issue #53 reconciliation).
// When reapEstablished is set (cleanupLoop passes it only when the
// instance has no live framed sessions — the engine is gone, so no
// dialog can be signaled or held), established idle pairs are
// reaped too: their dialogs were abandoned without BYE/CANCEL ever
// being observed, and the TURN allocations would otherwise refresh
// forever (issue #53 watchdog follow-up).
func pruneRelays(list *[]*mediaRelayPair, maxIdle time.Duration, reapEstablished bool) []*mediaRelayPair {
	var expired []*mediaRelayPair
	kept := (*list)[:0]
	for _, p := range *list {
		if p.isEstablished() && !reapEstablished {
			kept = append(kept, p)
			continue
		}
		if p.isIdle(maxIdle) {
			expired = append(expired, p)
		} else {
			kept = append(kept, p)
		}
	}
	*list = kept
	return expired
}

func (s *sipRelayInstance) close() {
	if s.cancel != nil {
		s.cancel()
	}
	s.mu.Lock()
	s.dialogRoutes = nil
	s.serviceRoutes = nil
	s.inboundTlsViaBranches = nil
	audio := s.audioRelays
	s.audioRelays = nil
	video := s.videoRelays
	s.videoRelays = nil
	sessions := s.sessions
	s.sessions = nil
	inbound := s.inboundSessions
	s.inboundSessions = nil
	orphans := s.orphanSessions
	s.orphanSessions = nil
	ln := s.tcpListen
	s.mu.Unlock()
	if ln != nil {
		_ = ln.Close()
	}
	for _, sess := range sessions {
		sess.close()
	}
	s.adoptMu.Lock()
	seen := make(map[adoptableSession]bool)
	var adopted []adoptableSession
	for _, sess := range s.adoptByBranch {
		if !seen[sess] {
			seen[sess] = true
			adopted = append(adopted, sess)
		}
	}
	for _, sess := range s.adoptByCallID {
		if !seen[sess] {
			seen[sess] = true
			adopted = append(adopted, sess)
		}
	}
	s.adoptByBranch = nil
	s.adoptByCallID = nil
	s.adoptOrder = nil
	s.adoptMu.Unlock()
	for _, sess := range adopted {
		sess.close()
	}
	for _, sess := range inbound {
		sess.close()
	}
	for _, sess := range orphans {
		sess.mu.Lock()
		still := sess.orphaned
		sess.mu.Unlock()
		if still {
			emitLog("SIP relay orphan-closed remote=" + remoteAddrString(sess.remoteConn) + " reason=stop")
		}
		sess.close()
	}
	for _, p := range audio {
		p.close()
	}
	for _, p := range video {
		p.close()
	}
}
