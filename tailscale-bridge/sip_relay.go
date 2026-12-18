package tsbridge

import (
	"bufio"
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"fmt"
	"io"
	"net"
	"strconv"
	"strings"
	"sync"
	"time"

	"tailscale.com/tsnet"
)

// rtpRelay bridges bidirectional UDP RTP/RTCP packets (audio or video, including SRTP/ZRTP/DTLS)
// between local liblinphone (127.0.0.1) and a remote peer inside Tailscale's userspace network (tsnet).
type rtpRelay struct {
	mu           sync.Mutex
	localConn    *net.UDPConn
	tailConn     net.PacketConn
	localPort    int
	tailPort     int
	localTarget  *net.UDPAddr
	remoteTarget net.Addr
	lastActive   time.Time
	closed       bool
	// kind labels pump diagnostics (e.g. "audio-rtp"); loggedRx/loggedTx
	// make first-packet and first-drop logs one-shot per relay (#377).
	kind     string
	loggedRx bool
	loggedTx bool
	// SDP-bound target flags (loopback hardening): once SDP processing
	// sets a target, pumps only accept packets from that exact source
	// and drop+log (one-shot) mismatches instead of blindly (re)learning
	// return addresses from packet sources.
	localBound  bool
	remoteBound bool
	loggedSpoofTx bool
	loggedSpoofRx bool
}

// peerIsLoopback reports whether addr is a loopback peer. Loopback
// listeners only ever serve the in-process engine leg, so every
// accepted connection and every local-leg packet source must be
// loopback; anything else is rejected before handling.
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
	return srv.ListenPacket("udp4", bindAddr)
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

	go r.pumpLocalToTailnet()
	go r.pumpTailnetToLocal()
	return r, nil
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
		// Loopback hardening: the local leg only ever carries the
		// in-process engine. Non-loopback sources drop; once SDP bound
		// the local target, only that exact source is accepted (no
		// blind re-learning from packet sources).
		if !peerIsLoopback(src) ||
			(r.localBound && !udpAddrEqual(src, r.localTarget)) {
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
		if !r.localBound {
			r.localTarget = src
		}
		dst := r.remoteTarget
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
		if logLine != "" {
			emitLog(logLine)
		}
		if dst != nil && n > 0 {
			_, _ = r.tailConn.WriteTo(buf[:n], dst)
		}
	}
}

func (r *rtpRelay) pumpTailnetToLocal() {
	defer func() { _ = recover() }()
	buf := make([]byte, 8192)
	for {
		n, src, err := r.tailConn.ReadFrom(buf)
		if err != nil {
			return
		}
		r.mu.Lock()
		// Loopback hardening: once SDP bound the remote target, only
		// packets from that exact source are forwarded; mismatches
		// drop+log (one-shot) and never overwrite the bound target.
		// Unbound relays keep first-packet learning (needed where SDP
		// processing sets no remote target, e.g. outbound calls).
		if r.remoteBound && r.remoteTarget != nil &&
			!udpAddrEqual(addrToUDPAddr(src), addrToUDPAddr(r.remoteTarget)) {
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
		if logLine != "" {
			emitLog(logLine)
		}
		if dst != nil && n > 0 {
			_, _ = r.localConn.WriteToUDP(buf[:n], dst)
		}
	}
}

func (r *rtpRelay) isIdle(maxIdle time.Duration) bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	return time.Since(r.lastActive) > maxIdle
}

func (r *rtpRelay) close() {
	r.mu.Lock()
	if r.closed {
		r.mu.Unlock()
		return
	}
	r.closed = true
	r.mu.Unlock()
	_ = r.localConn.Close()
	_ = r.tailConn.Close()
}

// mediaRelayPair groups an RTP relay and its companion RTCP relay for one media stream (audio or video).
type mediaRelayPair struct {
	rtp  *rtpRelay
	rtcp *rtpRelay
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
	return &mediaRelayPair{rtp: rtp, rtcp: rtcp}, nil
}

func (p *mediaRelayPair) isIdle(maxIdle time.Duration) bool {
	return p.rtp.isIdle(maxIdle) && (p.rtcp == nil || p.rtcp.isIdle(maxIdle))
}

func (p *mediaRelayPair) close() {
	if p.rtp != nil {
		p.rtp.close()
	}
	if p.rtcp != nil {
		p.rtcp.close()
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
	cancel context.CancelFunc

	// tlsRootCAs verifies the remote TLS leg for TLS relays (issue #377).
	// Nil means system roots. Never insecure: a configured-but-unreadable
	// CA file fails relay creation in EnsureSipRelay instead of falling back.
	tlsRootCAs *x509.CertPool

	// dialTCP establishes the plain connection to the remote (tsnet leg).
	// Nil means srv.Dial; tests inject loopback dials to exercise the full
	// TLS-terminating handler without a tsnet server.
	dialTCP func(ctx context.Context, remoteTarget string) (net.Conn, error)

	// resolveTailIP memoizes fetch results briefly so an empty cache does
	// not turn every outbound frame into a blocking status lookup
	// (checker concern on #420). Guarded by resolveMu.
	resolveMu        sync.Mutex
	lastResolvedIP   string
	lastResolveAt    time.Time
	lastResolveEmpty bool

	// SOCKS mode (issue #52 Slice A): signaling leg dials the remote via
	// an authenticated SOCKS5 proxy + verified TLS instead of tsnet.
	// No SDP/media rewrite in this mode (headers passed through, media
	// stays direct) until the TURN slice lands; RELAY_ONLY accounts are
	// refused at the Kotlin layer meanwhile (fail-closed).
	socksMode     bool
	socksProxy    string
	socksUser     string
	socksPassword string
	// Hash of user+password+CA path (#52): reuse is allowed only on an
	// exact fingerprint match, so credential rotation rebuilds the relay.
	socksCredHash string

	mu              sync.Mutex
	udpLocal        *net.UDPConn
	udpTail         net.PacketConn
	udpTailPort     string
	tcpListen       net.Listener
	lastClient      *net.UDPAddr
	audioRelays     []*mediaRelayPair
	videoRelays     []*mediaRelayPair
	cachedRemoteIP  net.IP
	cachedResolveAt time.Time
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
		cancel:     cancel,
		tlsRootCAs: tlsRootCAs,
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

			outPacket := s.processOutboundSip(buf[:n], src.String(), localProxyAddr, tailAddr, tailIP)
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
			go s.handleTcpConnection(ctx, clientConn, localProxyAddr)
		}
	}()

	go func() {
		<-ctx.Done()
		_ = ln.Close()
	}()
	return nil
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

	remoteTarget := net.JoinHostPort(s.remoteHost, strconv.Itoa(s.remotePort))
	// dialCtx must outlive the TLS handshake below (dialRemoteTLS derives
	// its handshake context from it): cancelling after Dial but before the
	// handshake fails every connection with context.Canceled (review find).
	dialCtx, dialCancel := context.WithTimeout(ctx, 12*time.Second)
	defer dialCancel()
	plainConn, err := s.dialTCPImpl(dialCtx, remoteTarget)
	if err != nil {
		return
	}
	tlsConn, err := dialRemoteTLS(dialCtx, plainConn, s.remoteHost, s.tlsRootCAs)
	if err != nil {
		if ctx.Err() == nil {
			emitLog("SIP relay TLS handshake failed: " + s.key + ": " + err.Error())
		}
		return
	}
	defer tlsConn.Close()

	s.serveFramedConnection(ctx, clientConn, tlsConn, localProxyAddr)
}

// startSocksTunnel accepts the plaintext loopback leg and dials the
// remote through the configured SOCKS5 proxy, then verified TLS
// (issue #52 Slice A, owner decision: SOCKS5+TURN is our network plugin
// below both engines). Framed SIP then flows via serveFramedConnection
// in passthrough mode (no SDP/media rewrite until the TURN slice).
func (s *sipRelayInstance) startSocksTunnel(ctx context.Context) error {
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return fmt.Errorf("listen local sip socks: %w", err)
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
			// Same loopback peer gate as the other relay listeners (#475).
			if !peerIsLoopback(clientConn.RemoteAddr()) {
				emitLog("SIP relay rejected non-loopback peer: " + clientConn.RemoteAddr().String())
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

func (s *sipRelayInstance) handleSocksConnection(ctx context.Context, clientConn net.Conn, localProxyAddr string) {
	defer func() { _ = recover() }()
	defer clientConn.Close()

	dialCtx, dialCancel := context.WithTimeout(ctx, 12*time.Second)
	defer dialCancel()
	var d net.Dialer
	plainConn, err := d.DialContext(dialCtx, "tcp", s.socksProxy)
	if err != nil {
		emitLog("SIP relay SOCKS dial failed: " + s.key + ": " + err.Error())
		return
	}
	if err := socks5Connect(dialCtx, plainConn, s.remoteHost, s.remotePort, s.socksUser, s.socksPassword); err != nil {
		emitLog("SIP relay SOCKS handshake failed: " + s.key + ": " + err.Error())
		_ = plainConn.Close()
		return
	}
	tlsConn, err := dialRemoteTLS(dialCtx, plainConn, s.remoteHost, s.tlsRootCAs)
	if err != nil {
		emitLog("SIP relay TLS handshake failed: " + s.key + ": " + err.Error())
		return
	}
	defer tlsConn.Close()

	s.serveFramedConnection(ctx, clientConn, tlsConn, localProxyAddr)
}

// socks5Connect drives an RFC 1928/1929 client handshake on an established
// plain connection: greeting (NO_AUTH, plus USERPASS when credentials are
// present), optional username/password auth, then CONNECT to host:port.
// Errors are category-only (no credentials, no target logging beyond what
// callers already log via relay keys).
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
		addrLen = 1 + int(lb[0])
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
	hsCtx, cancel := context.WithTimeout(ctx, 12*time.Second)
	defer cancel()
	tlsConn := tls.Client(plainConn, &tls.Config{
		RootCAs:    roots,
		ServerName: serverName,
		MinVersion: tls.VersionTLS12,
	})
	if err := tlsConn.HandshakeContext(hsCtx); err != nil {
		_ = plainConn.Close()
		return nil, err
	}
	return tlsConn, nil
}

func (s *sipRelayInstance) handleTcpConnection(ctx context.Context, clientConn net.Conn, localProxyAddr string) {
	defer func() { _ = recover() }()
	defer clientConn.Close()
	remoteTarget := net.JoinHostPort(s.remoteHost, strconv.Itoa(s.remotePort))
	dialCtx, dialCancel := context.WithTimeout(ctx, 12*time.Second)
	remoteConn, err := s.srv.Dial(dialCtx, "tcp", remoteTarget)
	dialCancel()
	if err != nil {
		return
	}
	defer remoteConn.Close()

	s.serveFramedConnection(ctx, clientConn, remoteConn, localProxyAddr)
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
// the plaintext TCP path and the TLS-terminating path so media handling is
// identical regardless of the remote leg's encryption.
func (s *sipRelayInstance) serveFramedConnection(ctx context.Context, clientConn, remoteConn net.Conn, localProxyAddr string) {
	var wg sync.WaitGroup
	wg.Add(2)

	// Outbound SIP frames (local liblinphone -> remote)
	go func() {
		defer wg.Done()
		reader := bufio.NewReader(clientConn)
		tailAddr := remoteConn.LocalAddr().String()
		for {
			frame, err := readSipTcpFrame(reader)
			if err != nil {
				return
			}
			if s.socksMode {
				// SOCKS slice A: true signaling-only passthrough.
				// Headers/SDP stay byte-identical to what the engine
				// emitted (media direct) until the TURN slice lands;
				// relay-only accounts are refused above us. (Running
				// processOutboundSip with empty tail values would
				// still rewrite headers - bypass it entirely.)
				if _, err := remoteConn.Write(frame); err != nil {
					return
				}
				continue
			}
			tailIP := s.resolveTailIP(ctx)
			rewritten := s.processOutboundSip(frame, clientConn.RemoteAddr().String(), localProxyAddr, tailAddr, tailIP)
			if _, err := remoteConn.Write(rewritten); err != nil {
				return
			}
		}
	}()

	// Inbound SIP frames (remote -> local liblinphone)
	go func() {
		defer wg.Done()
		reader := bufio.NewReader(remoteConn)
		for {
			frame, err := readSipTcpFrame(reader)
			if err != nil {
				return
			}
			rewritten := frame
			if !s.socksMode {
				rewritten = s.processInboundSip(frame)
			}
			if _, err := clientConn.Write(rewritten); err != nil {
				return
			}
		}
	}()

	wg.Wait()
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

func (s *sipRelayInstance) processOutboundSip(raw []byte, localClientAddr, localProxyAddr, tailAddr, tailIP string) []byte {
	headers, body, sep := splitSipMessage(raw)
	if sep == "" {
		return raw
	}
	newHeaders := rewriteSipHeadersForOutbound(headers, localClientAddr, localProxyAddr, tailAddr)
	newBody := body

	if isSdpMessage(newHeaders) && len(body) > 0 && tailIP == "" {
		// Diagnostics (#377): SDP left unrewritten advertises loopback and
		// black-holes return media; make the skip visible in device logs.
		emitLog("SIP relay SDP rewrite skipped: no tailIP")
	}
	if isSdpMessage(newHeaders) && len(body) > 0 && tailIP != "" {
		ep := extractSdpEndpoints(body)
		spec := sdpRewriteSpec{IP: tailIP}
		changed := false

		if ep.Audio != nil && ep.Audio.Port > 0 {
			if pair := s.getOrCreateActiveMediaRelay(false); pair != nil {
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
		}

		if ep.Video != nil && ep.Video.Port > 0 {
			if pair := s.getOrCreateActiveMediaRelay(true); pair != nil {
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
		}

		if changed {
			newBody = rewriteSdpEndpoints(body, spec)
			newHeaders = updateContentLength(newHeaders, len(newBody))
		}
	}

	out := make([]byte, 0, len(newHeaders)+len(sep)+len(newBody))
	out = append(out, newHeaders...)
	out = append(out, sep...)
	out = append(out, newBody...)
	return out
}

func (s *sipRelayInstance) processInboundSip(raw []byte) []byte {
	headers, body, sep := splitSipMessage(raw)
	if sep == "" {
		return raw
	}
	newHeaders := headers
	newBody := body

	if isSdpMessage(headers) && len(body) > 0 {
		ep := extractSdpEndpoints(body)
		spec := sdpRewriteSpec{IP: "127.0.0.1"}
		changed := false

		if ep.Audio != nil && ep.Audio.Port > 0 && ep.Audio.IP != "" {
			if pair := s.getOrCreateActiveMediaRelay(false); pair != nil {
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
			if pair := s.getOrCreateActiveMediaRelay(true); pair != nil {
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
			newHeaders = updateContentLength(headers, len(newBody))
		}
	}

	out := make([]byte, 0, len(newHeaders)+len(sep)+len(newBody))
	out = append(out, newHeaders...)
	out = append(out, sep...)
	out = append(out, newBody...)
	return out
}

func (s *sipRelayInstance) getOrCreateActiveMediaRelay(isVideo bool) *mediaRelayPair {
	s.mu.Lock()
	defer s.mu.Unlock()

	list := &s.audioRelays
	if isVideo {
		list = &s.videoRelays
	}

	// Reuse latest active media relay if recent (handles INVITE + 200 OK + re-INVITE cleanly)
	if len(*list) > 0 {
		last := (*list)[len(*list)-1]
		if !last.isIdle(90 * time.Second) {
			return last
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

	lc, err := s.srv.LocalClient()
	if err == nil {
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

func (s *sipRelayInstance) cleanupLoop(ctx context.Context) {
	ticker := time.NewTicker(2 * time.Minute)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			s.mu.Lock()
			pruneRelays(&s.audioRelays, 10*time.Minute)
			pruneRelays(&s.videoRelays, 10*time.Minute)
			s.mu.Unlock()
		}
	}
}

func pruneRelays(list *[]*mediaRelayPair, maxIdle time.Duration) {
	kept := (*list)[:0]
	for _, p := range *list {
		if p.isIdle(maxIdle) {
			p.close()
		} else {
			kept = append(kept, p)
		}
	}
	*list = kept
}

func (s *sipRelayInstance) close() {
	s.cancel()
	s.mu.Lock()
	for _, p := range s.audioRelays {
		p.close()
	}
	s.audioRelays = nil
	for _, p := range s.videoRelays {
		p.close()
	}
	s.videoRelays = nil
	s.mu.Unlock()
}
