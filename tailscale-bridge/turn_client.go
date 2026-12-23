package tsbridge

import (
	"bufio"
	"context"
	"crypto/hmac"
	"crypto/md5"
	"crypto/rand"
	"crypto/sha1"
	"crypto/x509"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"hash/crc32"
	"io"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const (
	stunMagicCookie uint32 = 0x2112A442
	stunHeaderSize         = 20
	stunMaxMsgSize         = 65535

	// RFC 5389 / 5766 message types.
	stunMsgAllocateRequest    uint16 = 0x0003
	stunMsgAllocateSuccess    uint16 = 0x0103
	stunMsgAllocateError      uint16 = 0x0113
	stunMsgRefreshRequest     uint16 = 0x0004
	stunMsgRefreshSuccess     uint16 = 0x0104
	stunMsgRefreshError       uint16 = 0x0114
	stunMsgSendIndication     uint16 = 0x0016
	stunMsgDataIndication     uint16 = 0x0017
	stunMsgCreatePermRequest  uint16 = 0x0008
	stunMsgCreatePermSuccess  uint16 = 0x0108
	stunMsgCreatePermError    uint16 = 0x0118
	stunMsgChannelBindRequest uint16 = 0x0009
	stunMsgChannelBindSuccess uint16 = 0x0109
	stunMsgChannelBindError   uint16 = 0x0119

	// RFC 5389 / 5766 attribute types.
	stunAttrMappedAddress      uint16 = 0x0001
	stunAttrUsername           uint16 = 0x0006
	stunAttrMessageIntegrity   uint16 = 0x0008
	stunAttrErrorCode          uint16 = 0x0009
	stunAttrChannelNumber      uint16 = 0x000C
	stunAttrLifetime           uint16 = 0x000D
	stunAttrXorPeerAddress     uint16 = 0x0012
	stunAttrData               uint16 = 0x0013
	stunAttrRealm              uint16 = 0x0014
	stunAttrNonce              uint16 = 0x0015
	stunAttrXorRelayedAddress  uint16 = 0x0016
	stunAttrRequestedTransport uint16 = 0x0019
	stunAttrXorMappedAddress   uint16 = 0x0020
	stunAttrFingerprint        uint16 = 0x8028

	stunFingerprintXOR uint32 = 0x5354554E
	turnTransportUDP   byte   = 17

	turnChannelMin uint16 = 0x4000
	turnChannelMax uint16 = 0x7FFE

	turnDefaultLifetimeSec uint32 = 600
	turnPermRefreshEvery          = 240 * time.Second
	turnChanRefreshEvery          = 480 * time.Second
	turnTxTimeout                 = 5 * time.Second
	turnCloseRefreshWait          = 2 * time.Second
)

// Global non-sensitive TURN allocation counters exposed via TurnRelayStats().
var (
	turnAllocationsTotal  atomic.Int64
	turnAllocationsActive atomic.Int64
	turnWithdrawalsTotal  atomic.Int64
	turnFailuresTotal     atomic.Int64
)

type turnStatsSnapshot struct {
	AllocationsTotal  int64 `json:"allocationsTotal"`
	AllocationsActive int64 `json:"allocationsActive"`
	WithdrawalsTotal  int64 `json:"withdrawalsTotal"`
	FailuresTotal     int64 `json:"failuresTotal"`
}

// TurnRelayStats returns JSON with non-sensitive TURN allocation counters.
func TurnRelayStats() string {
	snap := turnStatsSnapshot{
		AllocationsTotal:  turnAllocationsTotal.Load(),
		AllocationsActive: turnAllocationsActive.Load(),
		WithdrawalsTotal:  turnWithdrawalsTotal.Load(),
		FailuresTotal:     turnFailuresTotal.Load(),
	}
	b, _ := json.Marshal(snap)
	return string(b)
}

type turnConfig struct {
	host        string
	port        int
	user        string
	pass        string
	realm       string
	transport   string // "TLS", "TCP", or "UDP"
	rootCAs     *x509.CertPool
	dialContext func(ctx context.Context, network, addr string) (net.Conn, error)
}

func (c *turnConfig) isStream() bool {
	return c.transport == "TLS" || c.transport == "TCP"
}

func normalizeTurnTransport(t string) (string, bool) {
	u := strings.ToUpper(strings.TrimSpace(t))
	if u == "" {
		return "TLS", true
	}
	switch u {
	case "TLS", "TCP", "UDP":
		return u, true
	default:
		return "", false
	}
}

type stunAttr struct {
	typ uint16
	val []byte
}

type stunMessage struct {
	msgType uint16
	txID    [12]byte
	attrs   []stunAttr
	// raw is the exact wire message (header+attrs) and miOffset the
	// offset of the MESSAGE-INTEGRITY attr TLV within it (-1 absent),
	// retained so responses can be integrity-verified (#500 review).
	raw      []byte
	miOffset int
}

func (m *stunMessage) getAttr(typ uint16) ([]byte, bool) {
	for _, a := range m.attrs {
		if a.typ == typ {
			return a.val, true
		}
	}
	return nil, false
}

func (m *stunMessage) errorCode() (int, string, bool) {
	v, ok := m.getAttr(stunAttrErrorCode)
	if !ok || len(v) < 4 {
		return 0, "", false
	}
	code := int(v[2]&0x07)*100 + int(v[3])
	reason := string(v[4:])
	return code, reason, true
}

func newTxID() ([12]byte, error) {
	var id [12]byte
	if _, err := rand.Read(id[:]); err != nil {
		return id, err
	}
	return id, nil
}

func appendStunAttr(dst []byte, typ uint16, val []byte) []byte {
	var hdr [4]byte
	binary.BigEndian.PutUint16(hdr[0:2], typ)
	binary.BigEndian.PutUint16(hdr[2:4], uint16(len(val)))
	dst = append(dst, hdr[:]...)
	dst = append(dst, val...)
	if rem := len(val) % 4; rem != 0 {
		for i := 0; i < 4-rem; i++ {
			dst = append(dst, 0)
		}
	}
	return dst
}

func computeTurnLongTermKey(user, realm, pass string) []byte {
	sum := md5.Sum([]byte(user + ":" + realm + ":" + pass))
	return sum[:]
}

func encodeStunMessage(msgType uint16, txID [12]byte, attrs []stunAttr, authKey []byte, addFingerprint bool) []byte {
	buf := make([]byte, stunHeaderSize, 256)
	binary.BigEndian.PutUint16(buf[0:2], msgType)
	binary.BigEndian.PutUint32(buf[4:8], stunMagicCookie)
	copy(buf[8:20], txID[:])

	for _, a := range attrs {
		buf = appendStunAttr(buf, a.typ, a.val)
	}

	if len(authKey) > 0 {
		// RFC 5389 §15.4: length covers up to and including MESSAGE-INTEGRITY.
		binary.BigEndian.PutUint16(buf[2:4], uint16(len(buf)-stunHeaderSize+24))
		mac := hmac.New(sha1.New, authKey)
		mac.Write(buf)
		buf = appendStunAttr(buf, stunAttrMessageIntegrity, mac.Sum(nil))
	}

	if addFingerprint {
		// RFC 5389 §15.5: length covers up to and including FINGERPRINT.
		binary.BigEndian.PutUint16(buf[2:4], uint16(len(buf)-stunHeaderSize+8))
		fp := crc32.ChecksumIEEE(buf) ^ stunFingerprintXOR
		var fpBytes [4]byte
		binary.BigEndian.PutUint32(fpBytes[:], fp)
		buf = appendStunAttr(buf, stunAttrFingerprint, fpBytes[:])
	}

	binary.BigEndian.PutUint16(buf[2:4], uint16(len(buf)-stunHeaderSize))
	return buf
}

func parseStunMessage(raw []byte) (*stunMessage, error) {
	if len(raw) < stunHeaderSize {
		return nil, errors.New("stun message too short")
	}
	if raw[0]&0xC0 != 0 {
		return nil, errors.New("stun top bits not zero")
	}
	msgLen := int(binary.BigEndian.Uint16(raw[2:4]))
	if msgLen%4 != 0 || stunHeaderSize+msgLen > len(raw) {
		return nil, errors.New("stun invalid length")
	}
	if binary.BigEndian.Uint32(raw[4:8]) != stunMagicCookie {
		return nil, errors.New("stun bad magic cookie")
	}
	msg := &stunMessage{
		msgType:  binary.BigEndian.Uint16(raw[0:2]),
		miOffset: -1,
	}
	copy(msg.txID[:], raw[8:20])

	pos := stunHeaderSize
	end := stunHeaderSize + msgLen
	msg.raw = append([]byte(nil), raw[:end]...)
	for pos < end {
		if pos+4 > end {
			return nil, errors.New("stun truncated attr header")
		}
		typ := binary.BigEndian.Uint16(raw[pos : pos+2])
		if typ == stunAttrMessageIntegrity {
			msg.miOffset = pos
		}
		alen := int(binary.BigEndian.Uint16(raw[pos+2 : pos+4]))
		pos += 4
		if pos+alen > end {
			return nil, errors.New("stun truncated attr value")
		}
		val := make([]byte, alen)
		copy(val, raw[pos:pos+alen])
		msg.attrs = append(msg.attrs, stunAttr{typ: typ, val: val})
		padded := (alen + 3) &^ 3
		pos += padded
	}
	return msg, nil
}

func encodeXorAddr(ip net.IP, port int, txID [12]byte) ([]byte, error) {
	if port < 0 || port > 65535 {
		return nil, errors.New("turn invalid port")
	}
	var cookie [4]byte
	binary.BigEndian.PutUint32(cookie[:], stunMagicCookie)
	xPort := uint16(port) ^ uint16(stunMagicCookie>>16)

	if v4 := ip.To4(); v4 != nil {
		out := make([]byte, 8)
		out[0] = 0
		out[1] = 0x01
		binary.BigEndian.PutUint16(out[2:4], xPort)
		for i := 0; i < 4; i++ {
			out[4+i] = v4[i] ^ cookie[i]
		}
		return out, nil
	}
	v6 := ip.To16()
	if v6 == nil {
		return nil, errors.New("turn invalid IP address")
	}
	out := make([]byte, 20)
	out[0] = 0
	out[1] = 0x02
	binary.BigEndian.PutUint16(out[2:4], xPort)
	for i := 0; i < 4; i++ {
		out[4+i] = v6[i] ^ cookie[i]
	}
	for i := 0; i < 12; i++ {
		out[8+i] = v6[4+i] ^ txID[i]
	}
	return out, nil
}

func decodeXorAddr(val []byte, txID [12]byte) (*net.UDPAddr, error) {
	if len(val) < 8 {
		return nil, errors.New("turn xor-addr too short")
	}
	family := val[1]
	port := int(binary.BigEndian.Uint16(val[2:4]) ^ uint16(stunMagicCookie>>16))
	var cookie [4]byte
	binary.BigEndian.PutUint32(cookie[:], stunMagicCookie)
	switch family {
	case 0x01:
		if len(val) < 8 {
			return nil, errors.New("turn xor-addr ipv4 too short")
		}
		ip := make(net.IP, 4)
		for i := 0; i < 4; i++ {
			ip[i] = val[4+i] ^ cookie[i]
		}
		return &net.UDPAddr{IP: ip, Port: port}, nil
	case 0x02:
		if len(val) < 20 {
			return nil, errors.New("turn xor-addr ipv6 too short")
		}
		ip := make(net.IP, 16)
		for i := 0; i < 4; i++ {
			ip[i] = val[4+i] ^ cookie[i]
		}
		for i := 0; i < 12; i++ {
			ip[4+i] = val[8+i] ^ txID[i]
		}
		return &net.UDPAddr{IP: ip, Port: port}, nil
	default:
		return nil, errors.New("turn xor-addr unknown family")
	}
}

func encodeChannelData(channel uint16, payload []byte, streamPad bool) []byte {
	pad := 0
	if streamPad {
		pad = (4 - (len(payload) % 4)) % 4
	}
	out := make([]byte, 4+len(payload)+pad)
	binary.BigEndian.PutUint16(out[0:2], channel)
	binary.BigEndian.PutUint16(out[2:4], uint16(len(payload)))
	copy(out[4:], payload)
	return out
}

// readTurnStreamFrame reads one RFC 5766 §11.5 framed unit from a TCP/TLS stream:
// either a STUN message (top 2 bits 00) or a ChannelData message (top 2 bits 01,
// padded to a 4-byte boundary).
func readTurnStreamFrame(r io.Reader) (isChannelData bool, channel uint16, payload []byte, err error) {
	var head [4]byte
	if _, err := io.ReadFull(r, head[:]); err != nil {
		return false, 0, nil, err
	}
	topBits := head[0] & 0xC0
	switch topBits {
	case 0x00:
		msgLen := int(binary.BigEndian.Uint16(head[2:4]))
		if msgLen%4 != 0 || stunHeaderSize+msgLen > stunMaxMsgSize {
			return false, 0, nil, errors.New("turn stream invalid stun length")
		}
		msg := make([]byte, stunHeaderSize+msgLen)
		copy(msg[0:4], head[:])
		if _, err := io.ReadFull(r, msg[4:]); err != nil {
			return false, 0, nil, err
		}
		return false, 0, msg, nil
	case 0x40:
		ch := binary.BigEndian.Uint16(head[0:2])
		dataLen := int(binary.BigEndian.Uint16(head[2:4]))
		paddedLen := (dataLen + 3) &^ 3
		buf := make([]byte, paddedLen)
		if paddedLen > 0 {
			if _, err := io.ReadFull(r, buf); err != nil {
				return false, 0, nil, err
			}
		}
		return true, ch, buf[:dataLen], nil
	default:
		return false, 0, nil, errors.New("turn stream invalid framing bits")
	}
}

func writeAllBytes(w io.Writer, b []byte) error {
	for len(b) > 0 {
		n, err := w.Write(b)
		if err != nil {
			return err
		}
		b = b[n:]
	}
	return nil
}

type turnRxPacket struct {
	peer *net.UDPAddr
	data []byte
}

type turnChannelBinding struct {
	channel uint16
	peer    *net.UDPAddr
	boundAt time.Time
}

type turnError struct {
	op   string
	code int
}

func (e *turnError) Error() string {
	if e.code > 0 {
		return fmt.Sprintf("turn %s failed status=%d", e.op, e.code)
	}
	return fmt.Sprintf("turn %s failed", e.op)
}

// isTurnAuthError reports whether err is a TURN credential/nonce rejection
// (RFC 5766 401 Unauthorized or 438 Stale Nonce) rather than transport loss,
// quota, or permission refusal. 403 deliberately stays generic: quota and
// permission failures are indistinguishable here, so they must not masquerade
// as an auth failure in the relay log.
func isTurnAuthError(err error) bool {
	var te *turnError
	if !errors.As(err, &te) {
		return false
	}
	return te.code == 401 || te.code == 438
}

// turnDropReason maps a fatal TURN refresh/renewal failure to the
// transport-drop reason code: credential/nonce rejections name
// turn-auth-failed so the SIP log can distinguish auth failure from
// transport loss; anything else keeps the caller's generic reason.
// Classification only - the drop itself is unchanged.
func turnDropReason(err error, generic string) string {
	if isTurnAuthError(err) {
		return "turn-auth-failed"
	}
	return generic
}

// turnAllocation manages one RFC 5766/8656 TURN allocation over TLS/TCP/UDP,
// background Refresh at lifetime/2, permissions, channel bindings, and clean
// Refresh(lifetime=0) teardown.
type turnAllocation struct {
	cfg       turnConfig
	conn      net.Conn
	stream    bool
	onFailure func(reason string)

	writeMu sync.Mutex

	pendingMu sync.Mutex
	pending   map[[12]byte]chan *stunMessage

	stateMu     sync.Mutex
	realm       string
	nonce       string
	authKey     []byte
	relayedAddr *net.UDPAddr
	lifetime    uint32
	nextChannel uint16
	perms       map[string]time.Time
	peerToChan  map[string]*turnChannelBinding
	chanToPeer  map[uint16]*net.UDPAddr
	closing     bool
	failed      bool
	closed      bool

	rxCh   chan turnRxPacket
	doneCh chan struct{}

	activeTracked bool
	closeOnce     sync.Once
	doneOnce      sync.Once
	failOnce      sync.Once
}

func newTurnAllocation(ctx context.Context, cfg turnConfig, onFailure func(reason string)) (*turnAllocation, error) {
	if strings.TrimSpace(cfg.host) == "" || cfg.port < 1 || cfg.port > 65535 {
		turnFailuresTotal.Add(1)
		return nil, errors.New("turn invalid host or port")
	}
	tt, ok := normalizeTurnTransport(cfg.transport)
	if !ok {
		turnFailuresTotal.Add(1)
		return nil, errors.New("turn invalid transport")
	}
	cfg.transport = tt
	cfg.host = strings.TrimSpace(cfg.host)

	conn, err := dialTurnConn(ctx, cfg)
	if err != nil {
		turnFailuresTotal.Add(1)
		return nil, err
	}

	alloc := &turnAllocation{
		cfg:         cfg,
		conn:        conn,
		stream:      cfg.isStream(),
		onFailure:   onFailure,
		pending:     make(map[[12]byte]chan *stunMessage),
		realm:       cfg.realm,
		nextChannel: turnChannelMin,
		perms:       make(map[string]time.Time),
		peerToChan:  make(map[string]*turnChannelBinding),
		chanToPeer:  make(map[uint16]*net.UDPAddr),
		rxCh:        make(chan turnRxPacket, 256),
		doneCh:      make(chan struct{}),
	}

	go alloc.readLoop()

	if err := alloc.allocate(ctx); err != nil {
		turnFailuresTotal.Add(1)
		alloc.shutdownNoStats()
		return nil, err
	}

	// Tracked flag + counters move together under stateMu so a
	// concurrent transport drop cannot decrement before the increments
	// land (closeInternal reads activeTracked under the same lock;
	// #500 review).
	alloc.stateMu.Lock()
	alloc.activeTracked = true
	turnAllocationsTotal.Add(1)
	turnAllocationsActive.Add(1)
	alloc.stateMu.Unlock()

	go alloc.refreshLoop()
	return alloc, nil
}

func dialTurnConn(ctx context.Context, cfg turnConfig) (net.Conn, error) {
	dialCtx, cancel := context.WithTimeout(ctx, 12*time.Second)
	defer cancel()

	target := net.JoinHostPort(cfg.host, fmt.Sprintf("%d", cfg.port))
	dialer := cfg.dialContext
	if dialer == nil {
		var d net.Dialer
		dialer = d.DialContext
	}
	switch cfg.transport {
	case "UDP":
		conn, err := dialer(dialCtx, "udp", target)
		if err != nil {
			return nil, fmt.Errorf("turn udp dial failed: %w", err)
		}
		return conn, nil
	case "TCP":
		conn, err := dialer(dialCtx, "tcp", target)
		if err != nil {
			return nil, fmt.Errorf("turn tcp dial failed: %w", err)
		}
		return conn, nil
	case "TLS":
		raw, err := dialer(dialCtx, "tcp", target)
		if err != nil {
			return nil, fmt.Errorf("turn tls dial failed: %w", err)
		}
		tlsConn, err := dialRemoteTLS(dialCtx, raw, cfg.host, cfg.rootCAs)
		if err != nil {
			return nil, fmt.Errorf("turn tls handshake failed: %w", err)
		}
		return tlsConn, nil
	default:
		return nil, errors.New("turn unsupported transport")
	}
}

func (a *turnAllocation) RelayedAddr() *net.UDPAddr {
	a.stateMu.Lock()
	defer a.stateMu.Unlock()
	if a.relayedAddr == nil {
		return nil
	}
	cp := *a.relayedAddr
	cp.IP = append(net.IP(nil), a.relayedAddr.IP...)
	return &cp
}

func (a *turnAllocation) readLoop() {
	defer func() { _ = recover() }()
	if a.stream {
		br := bufio.NewReaderSize(a.conn, 16*1024)
		for {
			isChan, ch, payload, err := readTurnStreamFrame(br)
			if err != nil {
				a.handleTransportDrop("turn-connection-lost")
				return
			}
			if isChan {
				a.dispatchChannelData(ch, payload)
				continue
			}
			msg, err := parseStunMessage(payload)
			if err != nil {
				a.handleTransportDrop("turn-framing-error")
				return
			}
			a.dispatchStunMessage(msg)
		}
	}

	buf := make([]byte, 65535)
	for {
		n, err := a.conn.Read(buf)
		if err != nil {
			a.handleTransportDrop("turn-connection-lost")
			return
		}
		if n < 4 {
			continue
		}
		topBits := buf[0] & 0xC0
		if topBits == 0x40 {
			ch := binary.BigEndian.Uint16(buf[0:2])
			dlen := int(binary.BigEndian.Uint16(buf[2:4]))
			if 4+dlen > n {
				continue
			}
			cp := make([]byte, dlen)
			copy(cp, buf[4:4+dlen])
			a.dispatchChannelData(ch, cp)
			continue
		}
		if topBits == 0x00 {
			msg, err := parseStunMessage(buf[:n])
			if err != nil {
				continue
			}
			a.dispatchStunMessage(msg)
		}
	}
}

// verifyStunMessageIntegrity checks MESSAGE-INTEGRITY per RFC 5389
// §15.4: HMAC-SHA1 over the message up to the MI attribute, with the
// header length adjusted to cover through the MI TLV. Mirrors the
// test fake's verifier so client and server agree byte-for-byte.
func verifyStunMessageIntegrity(msg *stunMessage, key []byte) bool {
	if msg == nil || len(key) == 0 || msg.miOffset < stunHeaderSize || msg.miOffset+24 > len(msg.raw) {
		return false
	}
	miVal, ok := msg.getAttr(stunAttrMessageIntegrity)
	if !ok || len(miVal) != sha1.Size {
		return false
	}
	tmp := make([]byte, msg.miOffset)
	copy(tmp, msg.raw[:msg.miOffset])
	binary.BigEndian.PutUint16(tmp[2:4], uint16(msg.miOffset-stunHeaderSize+24))
	mac := hmac.New(sha1.New, key)
	mac.Write(tmp)
	return hmac.Equal(mac.Sum(nil), miVal)
}

func (a *turnAllocation) dispatchStunMessage(msg *stunMessage) {
	if msg.msgType == stunMsgDataIndication {
		peerVal, okP := msg.getAttr(stunAttrXorPeerAddress)
		dataVal, okD := msg.getAttr(stunAttrData)
		if !okP || !okD {
			return
		}
		peer, err := decodeXorAddr(peerVal, msg.txID)
		if err != nil {
			return
		}
		cp := make([]byte, len(dataVal))
		copy(cp, dataVal)
		a.enqueueRx(peer, cp)
		return
	}

	// Integrity gate (#500 review): once a challenge established the
	// long-term key, a response carrying MESSAGE-INTEGRITY must verify,
	// and a success response must carry one. Unsigned error responses
	// (401/438 challenges carrying a fresh nonce) still pass - they are
	// how nonce refresh works, and they grant nothing by themselves.
	// (Indications above are not integrity-protected by design; they
	// ride the server connection.)
	a.stateMu.Lock()
	authKey := a.authKey
	a.stateMu.Unlock()
	if len(authKey) > 0 {
		_, hasMI := msg.getAttr(stunAttrMessageIntegrity)
		isSuccess := msg.msgType&0x0100 != 0 && msg.msgType&0x0010 == 0
		if hasMI && !verifyStunMessageIntegrity(msg, authKey) {
			emitLog("TURN response dropped: MESSAGE-INTEGRITY verification failed")
			return
		}
		if !hasMI && isSuccess {
			emitLog("TURN response dropped: unsigned success response after authentication")
			return
		}
	}

	a.pendingMu.Lock()
	ch := a.pending[msg.txID]
	if ch != nil {
		delete(a.pending, msg.txID)
	}
	a.pendingMu.Unlock()
	if ch != nil {
		select {
		case ch <- msg:
		default:
		}
	}
}

func (a *turnAllocation) dispatchChannelData(ch uint16, data []byte) {
	a.stateMu.Lock()
	peer := a.chanToPeer[ch]
	a.stateMu.Unlock()
	if peer == nil {
		return
	}
	a.enqueueRx(peer, data)
}

func (a *turnAllocation) enqueueRx(peer *net.UDPAddr, data []byte) {
	select {
	case <-a.doneCh:
		return
	case a.rxCh <- turnRxPacket{peer: peer, data: data}:
	default:
		// Drop packet if consumer falls behind rather than blocking the read loop.
	}
}

func (a *turnAllocation) sendRaw(packet []byte) error {
	a.writeMu.Lock()
	defer a.writeMu.Unlock()
	_ = a.conn.SetWriteDeadline(time.Now().Add(turnTxTimeout))
	defer func() { _ = a.conn.SetWriteDeadline(time.Time{}) }()
	return writeAllBytes(a.conn, packet)
}

func (a *turnAllocation) doTransaction(ctx context.Context, msgType uint16, attrs []stunAttr, useAuth bool) (*stunMessage, error) {
	txID, err := newTxID()
	if err != nil {
		return nil, err
	}

	var sendAttrs []stunAttr
	var authKey []byte
	if useAuth {
		a.stateMu.Lock()
		realm := a.realm
		nonce := a.nonce
		authKey = a.authKey
		a.stateMu.Unlock()
		if a.cfg.user == "" || a.cfg.pass == "" || realm == "" || nonce == "" {
			return nil, &turnError{op: "auth-missing"}
		}
		if len(authKey) == 0 {
			authKey = computeTurnLongTermKey(a.cfg.user, realm, a.cfg.pass)
			a.stateMu.Lock()
			a.authKey = authKey
			a.stateMu.Unlock()
		}
		sendAttrs = append(sendAttrs, attrs...)
		sendAttrs = append(sendAttrs,
			stunAttr{typ: stunAttrUsername, val: []byte(a.cfg.user)},
			stunAttr{typ: stunAttrRealm, val: []byte(realm)},
			stunAttr{typ: stunAttrNonce, val: []byte(nonce)},
		)
	} else {
		sendAttrs = append(sendAttrs, attrs...)
	}

	wire := encodeStunMessage(msgType, txID, sendAttrs, authKey, true)

	ch := make(chan *stunMessage, 1)
	a.pendingMu.Lock()
	select {
	case <-a.doneCh:
		a.pendingMu.Unlock()
		return nil, net.ErrClosed
	default:
	}
	a.pending[txID] = ch
	a.pendingMu.Unlock()
	defer func() {
		a.pendingMu.Lock()
		delete(a.pending, txID)
		a.pendingMu.Unlock()
	}()

	txCtx, cancel := context.WithTimeout(ctx, turnTxTimeout)
	defer cancel()

	if err := a.sendRaw(wire); err != nil {
		return nil, err
	}

	if a.stream {
		select {
		case resp := <-ch:
			if resp == nil {
				return nil, net.ErrClosed
			}
			return resp, nil
		case <-a.doneCh:
			return nil, net.ErrClosed
		case <-txCtx.Done():
			return nil, txCtx.Err()
		}
	}

	// UDP retransmission schedule: 500ms, 1s, 2s.
	wait := 500 * time.Millisecond
	for {
		timer := time.NewTimer(wait)
		select {
		case resp := <-ch:
			timer.Stop()
			if resp == nil {
				return nil, net.ErrClosed
			}
			return resp, nil
		case <-a.doneCh:
			timer.Stop()
			return nil, net.ErrClosed
		case <-txCtx.Done():
			timer.Stop()
			return nil, txCtx.Err()
		case <-timer.C:
			if err := a.sendRaw(wire); err != nil {
				return nil, err
			}
			if wait < 2*time.Second {
				wait *= 2
			}
		}
	}
}

func (a *turnAllocation) updateChallenge(resp *stunMessage) {
	realmVal, hasRealm := resp.getAttr(stunAttrRealm)
	nonceVal, hasNonce := resp.getAttr(stunAttrNonce)
	a.stateMu.Lock()
	defer a.stateMu.Unlock()
	if hasRealm && len(realmVal) > 0 {
		newRealm := string(realmVal)
		if newRealm != a.realm {
			a.realm = newRealm
			a.authKey = nil
		}
	}
	if hasNonce && len(nonceVal) > 0 {
		a.nonce = string(nonceVal)
	}
}

func (a *turnAllocation) allocate(ctx context.Context) error {
	baseAttrs := []stunAttr{
		{typ: stunAttrRequestedTransport, val: []byte{turnTransportUDP, 0, 0, 0}},
	}
	resp, err := a.doTransaction(ctx, stunMsgAllocateRequest, baseAttrs, false)
	if err != nil {
		return err
	}
	if resp.msgType == stunMsgAllocateError {
		code, _, _ := resp.errorCode()
		if code == 401 || code == 438 {
			a.updateChallenge(resp)
			// Fail closed if credentials are absent or server gave no nonce/realm.
			a.stateMu.Lock()
			hasRealm := a.realm != ""
			hasNonce := a.nonce != ""
			a.stateMu.Unlock()
			if a.cfg.user == "" || a.cfg.pass == "" || !hasRealm || !hasNonce {
				return &turnError{op: "allocate", code: code}
			}
			// Retry authenticated; allow up to 2 stale-nonce refreshes.
			for attempt := 0; attempt < 3; attempt++ {
				resp, err = a.doTransaction(ctx, stunMsgAllocateRequest, baseAttrs, true)
				if err != nil {
					return err
				}
				if resp.msgType == stunMsgAllocateSuccess {
					break
				}
				code, _, _ = resp.errorCode()
				if code == 438 && attempt < 2 {
					a.updateChallenge(resp)
					continue
				}
				return &turnError{op: "allocate", code: code}
			}
		} else {
			return &turnError{op: "allocate", code: code}
		}
	}
	if resp.msgType != stunMsgAllocateSuccess {
		return &turnError{op: "allocate"}
	}
	relayedVal, ok := resp.getAttr(stunAttrXorRelayedAddress)
	if !ok {
		return errors.New("turn allocate missing XOR-RELAYED-ADDRESS")
	}
	relayed, err := decodeXorAddr(relayedVal, resp.txID)
	if err != nil || relayed.IP == nil || relayed.Port <= 0 {
		return errors.New("turn allocate invalid XOR-RELAYED-ADDRESS")
	}
	lifetime := turnDefaultLifetimeSec
	if lv, ok := resp.getAttr(stunAttrLifetime); ok && len(lv) >= 4 {
		lifetime = binary.BigEndian.Uint32(lv[0:4])
	}
	if lifetime == 0 {
		return errors.New("turn allocate returned zero lifetime")
	}

	a.stateMu.Lock()
	a.relayedAddr = relayed
	a.lifetime = lifetime
	a.stateMu.Unlock()
	return nil
}

func (a *turnAllocation) doAuthedWithStaleNonce(ctx context.Context, op string, reqType, okType uint16, buildAttrs func() ([]stunAttr, error)) (*stunMessage, error) {
	for attempt := 0; attempt < 3; attempt++ {
		attrs, err := buildAttrs()
		if err != nil {
			return nil, err
		}
		resp, err := a.doTransaction(ctx, reqType, attrs, true)
		if err != nil {
			return nil, err
		}
		if resp.msgType == okType {
			return resp, nil
		}
		code, _, _ := resp.errorCode()
		if code == 438 && attempt < 2 {
			a.updateChallenge(resp)
			continue
		}
		return nil, &turnError{op: op, code: code}
	}
	return nil, &turnError{op: op, code: 438}
}

func (a *turnAllocation) refresh(ctx context.Context, lifetimeSec uint32) (uint32, error) {
	var lv [4]byte
	binary.BigEndian.PutUint32(lv[:], lifetimeSec)
	resp, err := a.doAuthedWithStaleNonce(ctx, "refresh", stunMsgRefreshRequest, stunMsgRefreshSuccess, func() ([]stunAttr, error) {
		return []stunAttr{{typ: stunAttrLifetime, val: lv[:]}}, nil
	})
	if err != nil {
		return 0, err
	}
	out := lifetimeSec
	if rv, ok := resp.getAttr(stunAttrLifetime); ok && len(rv) >= 4 {
		out = binary.BigEndian.Uint32(rv[0:4])
	}
	if lifetimeSec > 0 && out == 0 {
		return 0, errors.New("turn refresh returned zero lifetime")
	}
	if lifetimeSec > 0 {
		a.stateMu.Lock()
		a.lifetime = out
		a.stateMu.Unlock()
	}
	return out, nil
}

func (a *turnAllocation) createPermission(ctx context.Context, peerIP net.IP) error {
	if peerIP == nil {
		return errors.New("turn create-permission nil IP")
	}
	return a.createPermissionWithTxID(ctx, peerIP, peerIP.String())
}

func (a *turnAllocation) createPermissionWithTxID(ctx context.Context, peerIP net.IP, ipKey string) error {
	for attempt := 0; attempt < 3; attempt++ {
		resp, err := a.doAuthedTxWithBuilder(ctx, stunMsgCreatePermRequest, func(txID [12]byte) ([]stunAttr, error) {
			xp, err := encodeXorAddr(peerIP, 0, txID)
			if err != nil {
				return nil, err
			}
			return []stunAttr{{typ: stunAttrXorPeerAddress, val: xp}}, nil
		})
		if err != nil {
			return err
		}
		if resp.msgType == stunMsgCreatePermSuccess {
			a.stateMu.Lock()
			a.perms[ipKey] = time.Now()
			a.stateMu.Unlock()
			return nil
		}
		code, _, _ := resp.errorCode()
		if code == 438 && attempt < 2 {
			a.updateChallenge(resp)
			continue
		}
		return &turnError{op: "create-permission", code: code}
	}
	return &turnError{op: "create-permission", code: 438}
}

func (a *turnAllocation) doAuthedTxWithBuilder(ctx context.Context, msgType uint16, build func(txID [12]byte) ([]stunAttr, error)) (*stunMessage, error) {
	txID, err := newTxID()
	if err != nil {
		return nil, err
	}
	attrs, err := build(txID)
	if err != nil {
		return nil, err
	}
	a.stateMu.Lock()
	realm := a.realm
	nonce := a.nonce
	authKey := a.authKey
	a.stateMu.Unlock()
	if a.cfg.user == "" || a.cfg.pass == "" || realm == "" || nonce == "" {
		return nil, &turnError{op: "auth-missing"}
	}
	if len(authKey) == 0 {
		authKey = computeTurnLongTermKey(a.cfg.user, realm, a.cfg.pass)
		a.stateMu.Lock()
		a.authKey = authKey
		a.stateMu.Unlock()
	}
	attrs = append(attrs,
		stunAttr{typ: stunAttrUsername, val: []byte(a.cfg.user)},
		stunAttr{typ: stunAttrRealm, val: []byte(realm)},
		stunAttr{typ: stunAttrNonce, val: []byte(nonce)},
	)
	wire := encodeStunMessage(msgType, txID, attrs, authKey, true)

	ch := make(chan *stunMessage, 1)
	a.pendingMu.Lock()
	select {
	case <-a.doneCh:
		a.pendingMu.Unlock()
		return nil, net.ErrClosed
	default:
	}
	a.pending[txID] = ch
	a.pendingMu.Unlock()
	defer func() {
		a.pendingMu.Lock()
		delete(a.pending, txID)
		a.pendingMu.Unlock()
	}()

	txCtx, cancel := context.WithTimeout(ctx, turnTxTimeout)
	defer cancel()
	if err := a.sendRaw(wire); err != nil {
		return nil, err
	}
	if a.stream {
		select {
		case resp := <-ch:
			if resp == nil {
				return nil, net.ErrClosed
			}
			return resp, nil
		case <-a.doneCh:
			return nil, net.ErrClosed
		case <-txCtx.Done():
			return nil, txCtx.Err()
		}
	}
	wait := 500 * time.Millisecond
	for {
		timer := time.NewTimer(wait)
		select {
		case resp := <-ch:
			timer.Stop()
			if resp == nil {
				return nil, net.ErrClosed
			}
			return resp, nil
		case <-a.doneCh:
			timer.Stop()
			return nil, net.ErrClosed
		case <-txCtx.Done():
			timer.Stop()
			return nil, txCtx.Err()
		case <-timer.C:
			if err := a.sendRaw(wire); err != nil {
				return nil, err
			}
			if wait < 2*time.Second {
				wait *= 2
			}
		}
	}
}

func (a *turnAllocation) bindPeer(ctx context.Context, peerIP net.IP, peerPort int) (uint16, error) {
	if peerIP == nil || peerPort < 1 || peerPort > 65535 {
		return 0, errors.New("turn invalid peer endpoint")
	}
	ipKey := peerIP.String()
	peerKey := net.JoinHostPort(ipKey, fmt.Sprintf("%d", peerPort))

	a.stateMu.Lock()
	permAt, hasPerm := a.perms[ipKey]
	existing := a.peerToChan[peerKey]
	a.stateMu.Unlock()

	if !hasPerm || time.Since(permAt) >= turnPermRefreshEvery {
		if err := a.createPermissionWithTxID(ctx, peerIP, ipKey); err != nil {
			return 0, err
		}
	}

	if existing != nil && time.Since(existing.boundAt) < turnChanRefreshEvery {
		return existing.channel, nil
	}

	var chNum uint16
	a.stateMu.Lock()
	if existing != nil {
		chNum = existing.channel
	} else {
		if a.nextChannel > turnChannelMax {
			a.stateMu.Unlock()
			return 0, errors.New("turn channel space exhausted")
		}
		chNum = a.nextChannel
		a.nextChannel++
	}
	a.stateMu.Unlock()

	for attempt := 0; attempt < 3; attempt++ {
		resp, err := a.doAuthedTxWithBuilder(ctx, stunMsgChannelBindRequest, func(txID [12]byte) ([]stunAttr, error) {
			xp, err := encodeXorAddr(peerIP, peerPort, txID)
			if err != nil {
				return nil, err
			}
			var cb [4]byte
			binary.BigEndian.PutUint16(cb[0:2], chNum)
			return []stunAttr{
				{typ: stunAttrChannelNumber, val: cb[:]},
				{typ: stunAttrXorPeerAddress, val: xp},
			}, nil
		})
		if err != nil {
			return 0, err
		}
		if resp.msgType == stunMsgChannelBindSuccess {
			peerCopy := &net.UDPAddr{IP: append(net.IP(nil), peerIP...), Port: peerPort}
			a.stateMu.Lock()
			a.peerToChan[peerKey] = &turnChannelBinding{
				channel: chNum,
				peer:    peerCopy,
				boundAt: time.Now(),
			}
			a.chanToPeer[chNum] = peerCopy
			a.stateMu.Unlock()
			return chNum, nil
		}
		code, _, _ := resp.errorCode()
		if code == 438 && attempt < 2 {
			a.updateChallenge(resp)
			continue
		}
		return 0, &turnError{op: "channel-bind", code: code}
	}
	return 0, &turnError{op: "channel-bind", code: 438}
}

func (a *turnAllocation) sendTo(addr net.Addr, payload []byte) (int, error) {
	uaddr := addrToUDPAddr(addr)
	if uaddr == nil || uaddr.IP == nil || uaddr.Port < 1 || uaddr.Port > 65535 {
		return 0, errors.New("turn send invalid peer address")
	}
	peerKey := net.JoinHostPort(uaddr.IP.String(), fmt.Sprintf("%d", uaddr.Port))
	a.stateMu.Lock()
	if a.closed {
		a.stateMu.Unlock()
		return 0, net.ErrClosed
	}
	binding := a.peerToChan[peerKey]
	permAt, hasPerm := a.perms[uaddr.IP.String()]
	a.stateMu.Unlock()

	// Never send on a stale binding and never fall back to a
	// permission-less Send Indication (#500 review): a conforming TURN
	// server drops those. Missing/stale permission or channel state is
	// (re)bound synchronously first (bindPeer refreshes whichever is
	// stale); a bind failure drops this packet fail-closed.
	fresh := binding != nil &&
		time.Since(binding.boundAt) < turnChanRefreshEvery &&
		hasPerm && time.Since(permAt) < turnPermRefreshEvery
	if !fresh {
		ctx, cancel := context.WithTimeout(context.Background(), turnTxTimeout)
		_, bindErr := a.bindPeer(ctx, uaddr.IP, uaddr.Port)
		cancel()
		if bindErr != nil {
			return 0, bindErr
		}
		a.stateMu.Lock()
		binding = a.peerToChan[peerKey]
		a.stateMu.Unlock()
		if binding == nil {
			return 0, errors.New("turn channel binding unavailable after bind")
		}
	}

	frame := encodeChannelData(binding.channel, payload, a.stream)
	if err := a.sendRaw(frame); err != nil {
		return 0, err
	}
	return len(payload), nil
}

func (a *turnAllocation) refreshInterval() time.Duration {
	a.stateMu.Lock()
	lt := a.lifetime
	a.stateMu.Unlock()
	if lt == 0 {
		lt = turnDefaultLifetimeSec
	}
	d := time.Duration(lt) * time.Second / 2
	// Permissions expire at turnPermRefreshEvery (240s) and channels at
	// turnChanRefreshEvery (480s) regardless of allocation lifetime, so
	// the wake interval must stay well under the permission threshold
	// (#500 review): lifetime/2 alone (300s at the 600s default) would
	// renew only after permissions already lapsed.
	if maxWake := turnPermRefreshEvery / 2; d > maxWake {
		d = maxWake
	}
	if d < 100*time.Millisecond {
		d = 100 * time.Millisecond
	}
	return d
}

func (a *turnAllocation) refreshLoop() {
	defer func() { _ = recover() }()
	for {
		timer := time.NewTimer(a.refreshInterval())
		select {
		case <-a.doneCh:
			timer.Stop()
			return
		case <-timer.C:
		}

		ctx, cancel := context.WithTimeout(context.Background(), turnTxTimeout)
		_, err := a.refresh(ctx, turnDefaultLifetimeSec)
		cancel()
		if err != nil {
			a.handleTransportDrop(turnDropReason(err, "turn-refresh-failed"))
			return
		}

		// Periodically refresh active permissions and channel bindings.
		a.stateMu.Lock()
		var stalePerms []string
		for ipKey, at := range a.perms {
			if time.Since(at) >= turnPermRefreshEvery {
				stalePerms = append(stalePerms, ipKey)
			}
		}
		var staleChans []*turnChannelBinding
		for _, b := range a.peerToChan {
			if time.Since(b.boundAt) >= turnChanRefreshEvery {
				staleChans = append(staleChans, b)
			}
		}
		a.stateMu.Unlock()

		// Renewal failures are fatal to the allocation (#500 review):
		// silently continuing would blackhole media behind expired
		// permissions/bindings. Fail closed via the transport-drop path
		// so the failure callback fires and callers tear down.
		for _, ipKey := range stalePerms {
			pctx, pcancel := context.WithTimeout(context.Background(), turnTxTimeout)
			err := a.createPermissionWithTxID(pctx, net.ParseIP(ipKey), ipKey)
			pcancel()
			if err != nil {
				a.handleTransportDrop(turnDropReason(err, "turn-permission-refresh-failed"))
				return
			}
		}
		for _, b := range staleChans {
			bctx, bcancel := context.WithTimeout(context.Background(), turnTxTimeout)
			_, err := a.bindPeer(bctx, b.peer.IP, b.peer.Port)
			bcancel()
			if err != nil {
				a.handleTransportDrop(turnDropReason(err, "turn-channel-refresh-failed"))
				return
			}
		}
	}
}

func (a *turnAllocation) handleTransportDrop(reason string) {
	a.stateMu.Lock()
	intentional := a.closing || a.closed
	a.stateMu.Unlock()
	if intentional {
		return
	}
	var triggerCb func(string)
	a.failOnce.Do(func() {
		a.stateMu.Lock()
		a.failed = true
		triggerCb = a.onFailure
		a.stateMu.Unlock()
		turnFailuresTotal.Add(1)
	})
	a.closeInternal(false)
	if triggerCb != nil {
		triggerCb(reason)
	}
}

func (a *turnAllocation) shutdownNoStats() {
	a.stateMu.Lock()
	a.closing = true
	a.closed = true
	a.stateMu.Unlock()
	a.closeDoneAndConn()
}

func (a *turnAllocation) closeDoneAndConn() {
	// doneOnce makes concurrent close paths (closeInternal vs the
	// allocation-failure shutdownNoStats) safe: exactly one closes
	// doneCh / drains pending / closes the conn (#500 review).
	a.doneOnce.Do(func() {
		close(a.doneCh)
		a.pendingMu.Lock()
		for id, ch := range a.pending {
			delete(a.pending, id)
			close(ch)
		}
		a.pendingMu.Unlock()
		_ = a.conn.Close()
	})
}

func (a *turnAllocation) closeInternal(sendZeroRefresh bool) {
	a.closeOnce.Do(func() {
		a.stateMu.Lock()
		a.closing = true
		tracked := a.activeTracked
		failed := a.failed
		a.stateMu.Unlock()

		// Explicit Refresh(lifetime=0) release before closing socket.
		if sendZeroRefresh && !failed {
			ctx, cancel := context.WithTimeout(context.Background(), turnCloseRefreshWait)
			_, _ = a.refresh(ctx, 0)
			cancel()
		}

		a.stateMu.Lock()
		a.closed = true
		a.stateMu.Unlock()
		a.closeDoneAndConn()

		if tracked {
			turnAllocationsActive.Add(-1)
			turnWithdrawalsTotal.Add(1)
		}
	})
}

// Close sends an explicit Refresh(lifetime=0) release, closes the transport
// connection, and decrements allocationsActive / increments withdrawalsTotal
// exactly once.
func (a *turnAllocation) Close() error {
	a.closeInternal(true)
	return nil
}

// turnPacketConn adapts a turnAllocation to net.PacketConn for rtpRelay.
type turnPacketConn struct {
	alloc *turnAllocation
}

func (c *turnPacketConn) ReadFrom(p []byte) (int, net.Addr, error) {
	select {
	case pkt := <-c.alloc.rxCh:
		n := copy(p, pkt.data)
		return n, pkt.peer, nil
	case <-c.alloc.doneCh:
		return 0, nil, net.ErrClosed
	}
}

func (c *turnPacketConn) WriteTo(p []byte, addr net.Addr) (int, error) {
	return c.alloc.sendTo(addr, p)
}

func (c *turnPacketConn) Close() error {
	return c.alloc.Close()
}

func (c *turnPacketConn) LocalAddr() net.Addr {
	if a := c.alloc.RelayedAddr(); a != nil {
		return a
	}
	return &net.UDPAddr{IP: net.IPv4zero, Port: 0}
}

func (c *turnPacketConn) SetDeadline(t time.Time) error      { return nil }
func (c *turnPacketConn) SetReadDeadline(t time.Time) error  { return nil }
func (c *turnPacketConn) SetWriteDeadline(t time.Time) error { return nil }
