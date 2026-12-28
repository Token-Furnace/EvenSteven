package tsbridge

import (
	"bufio"
	"context"
	"crypto/hmac"
	"crypto/sha1"
	"crypto/tls"
	"crypto/x509"
	"encoding/binary"
	"encoding/json"
	"errors"
	"hash/crc32"
	"net"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

// fakeTurnServer implements an RFC 5766 TURN server over TLS (or TCP) with
// long-term credential auth, stale-nonce challenges, permissions, channel
// bindings, Data Indication / ChannelData forwarding backed by real loopback
// UDP relay sockets.
type fakeTurnServer struct {
	t    *testing.T
	ln   net.Listener
	addr string
	host string
	port int

	mu                   sync.Mutex
	user                 string
	pass                 string
	realm                string
	nonce                string
	lifetimeSec          uint32
	allocateErrCode      int // if >0, return this error even with valid auth
	refreshErrCode       int // if >0, fail Refresh(lifetime>0) with this error
	refreshErrAfter      int // fail Refresh only once refreshCount > refreshErrAfter
	staleNonceOnRefresh  bool
	staleNonceOnBind     bool
	staleNonceOnPerm     bool
	dropOnZeroRefresh    bool   // close conn without replying to Refresh(0)
	rxMode               string // "channel" (default) or "indication"
	advertisedIP         string // optional fake relayed IP placed in XOR-RELAYED-ADDRESS
	nextAdvertisedIPIdx  int
	advertisedIPSequence []string
	conns                map[net.Conn]struct{}
	allocCount           int64
	allocDenyCount       int64 // knob denials counted only AFTER checkAuth passed (harness recording)
	refreshCount         int64
	zeroRefreshCount     int64
	createPermCount      int64
	channelBindCount     int64
	channelDataTxCount   int64
	channelDataRxCount   int64
	dataIndRxCount       int64
	staleNonceCount      int64
	seenUser             string // last successfully authenticated USERNAME (harness recording)
}

func startFakeTurnServer(t *testing.T, cert tls.Certificate, user, pass, realm string) *fakeTurnServer {
	t.Helper()
	ln, err := tls.Listen("tcp", "127.0.0.1:0", &tls.Config{
		Certificates: []tls.Certificate{cert},
		MinVersion:   tls.VersionTLS12,
	})
	if err != nil {
		t.Fatal(err)
	}
	tcpAddr := ln.Addr().(*net.TCPAddr)
	s := &fakeTurnServer{
		t:           t,
		ln:          ln,
		addr:        ln.Addr().String(),
		host:        tcpAddr.IP.String(),
		port:        tcpAddr.Port,
		user:        user,
		pass:        pass,
		realm:       realm,
		nonce:       "nonce-1",
		lifetimeSec: 600,
		rxMode:      "channel",
		conns:       make(map[net.Conn]struct{}),
	}
	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			s.mu.Lock()
			s.conns[conn] = struct{}{}
			s.mu.Unlock()
			go s.serveConn(conn)
		}
	}()
	t.Cleanup(func() {
		_ = ln.Close()
		s.closeAllClients()
	})
	return s
}

func (s *fakeTurnServer) closeAllClients() {
	s.mu.Lock()
	list := make([]net.Conn, 0, len(s.conns))
	for c := range s.conns {
		list = append(list, c)
	}
	s.conns = make(map[net.Conn]struct{})
	s.mu.Unlock()
	for _, c := range list {
		_ = c.Close()
	}
}

// setTurnCreds rotates the credentials the fake server expects; checkAuth
// re-reads them under s.mu per message, so a mid-test rotation lands on the
// next authenticated request (#598 rotation tests).
func (s *fakeTurnServer) setTurnCreds(user, pass, realm string) {
	s.mu.Lock()
	s.user = user
	s.pass = pass
	s.realm = realm
	s.mu.Unlock()
}

// lastSeenUser returns the last USERNAME attr checkAuth saw (harness recording).
func (s *fakeTurnServer) lastSeenUser() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.seenUser
}

func (s *fakeTurnServer) nextRelayedIP() net.IP {
	s.mu.Lock()
	defer s.mu.Unlock()
	if len(s.advertisedIPSequence) > 0 {
		idx := s.nextAdvertisedIPIdx
		if idx >= len(s.advertisedIPSequence) {
			idx = len(s.advertisedIPSequence) - 1
		}
		s.nextAdvertisedIPIdx++
		if ip := net.ParseIP(s.advertisedIPSequence[idx]); ip != nil {
			return ip.To4()
		}
	}
	if s.advertisedIP != "" {
		if ip := net.ParseIP(s.advertisedIP); ip != nil {
			return ip.To4()
		}
	}
	return net.IPv4(127, 0, 0, 1)
}

func verifyStunIntegrityAndFingerprint(raw []byte, key []byte) bool {
	if len(raw) < stunHeaderSize+12 {
		return false
	}
	msgLen := int(binary.BigEndian.Uint16(raw[2:4]))
	if stunHeaderSize+msgLen != len(raw) {
		return false
	}
	// Check FINGERPRINT (must be last 8 bytes).
	fpAttrStart := len(raw) - 8
	if binary.BigEndian.Uint16(raw[fpAttrStart:fpAttrStart+2]) != stunAttrFingerprint ||
		binary.BigEndian.Uint16(raw[fpAttrStart+2:fpAttrStart+4]) != 4 {
		return false
	}
	gotFP := binary.BigEndian.Uint32(raw[fpAttrStart+4 : fpAttrStart+8])
	wantFP := crc32.ChecksumIEEE(raw[:fpAttrStart]) ^ stunFingerprintXOR
	if gotFP != wantFP {
		return false
	}
	// Check MESSAGE-INTEGRITY (must immediately precede FINGERPRINT).
	miAttrStart := fpAttrStart - 24
	if miAttrStart < stunHeaderSize {
		return false
	}
	if binary.BigEndian.Uint16(raw[miAttrStart:miAttrStart+2]) != stunAttrMessageIntegrity ||
		binary.BigEndian.Uint16(raw[miAttrStart+2:miAttrStart+4]) != 20 {
		return false
	}
	tmp := make([]byte, miAttrStart)
	copy(tmp, raw[:miAttrStart])
	binary.BigEndian.PutUint16(tmp[2:4], uint16(miAttrStart-stunHeaderSize+24))
	mac := hmac.New(sha1.New, key)
	mac.Write(tmp)
	return hmac.Equal(mac.Sum(nil), raw[miAttrStart+4:miAttrStart+24])
}

func makeErrorCodeAttr(code int, reason string) stunAttr {
	v := make([]byte, 4+len(reason))
	v[2] = byte(code / 100)
	v[3] = byte(code % 100)
	copy(v[4:], reason)
	return stunAttr{typ: stunAttrErrorCode, val: v}
}

func (s *fakeTurnServer) serveConn(conn net.Conn) {
	defer func() {
		s.mu.Lock()
		delete(s.conns, conn)
		s.mu.Unlock()
		_ = conn.Close()
	}()

	var writeMu sync.Mutex
	writePacket := func(b []byte) error {
		writeMu.Lock()
		defer writeMu.Unlock()
		return writeAllBytes(conn, b)
	}

	var relayUDP *net.UDPConn
	defer func() {
		if relayUDP != nil {
			_ = relayUDP.Close()
		}
	}()

	var stMu sync.Mutex
	perms := make(map[string]bool)
	peerToChan := make(map[string]uint16)
	chanToPeer := make(map[uint16]*net.UDPAddr)
	relayStop := make(chan struct{})
	defer close(relayStop)

	startRelayReader := func(udp *net.UDPConn) {
		go func() {
			buf := make([]byte, 4096)
			for {
				n, src, err := udp.ReadFromUDP(buf)
				if err != nil {
					return
				}
				stMu.Lock()
				allowed := perms[src.IP.String()]
				ch := peerToChan[src.String()]
				stMu.Unlock()
				if !allowed {
					continue
				}
				s.mu.Lock()
				mode := s.rxMode
				s.mu.Unlock()
				if mode == "indication" || ch == 0 {
					txID, _ := newTxID()
					xp, _ := encodeXorAddr(src.IP, src.Port, txID)
					wire := encodeStunMessage(stunMsgDataIndication, txID, []stunAttr{
						{typ: stunAttrXorPeerAddress, val: xp},
						{typ: stunAttrData, val: buf[:n]},
					}, nil, false)
					if err := writePacket(wire); err != nil {
						return
					}
					atomic.AddInt64(&s.dataIndRxCount, 1)
				} else {
					frame := encodeChannelData(ch, buf[:n], true)
					if err := writePacket(frame); err != nil {
						return
					}
					atomic.AddInt64(&s.channelDataRxCount, 1)
				}
			}
		}()
	}

	checkAuth := func(raw []byte, msg *stunMessage, reqType uint16) ([]byte, bool) {
		s.mu.Lock()
		realm := s.realm
		nonce := s.nonce
		user := s.user
		pass := s.pass
		s.mu.Unlock()

		u, hasU := msg.getAttr(stunAttrUsername)
		r, hasR := msg.getAttr(stunAttrRealm)
		n, hasN := msg.getAttr(stunAttrNonce)
		if !hasU || !hasR || !hasN {
			resp := encodeStunMessage(reqType|0x0110, msg.txID, []stunAttr{
				makeErrorCodeAttr(401, "Unauthorized"),
				{typ: stunAttrRealm, val: []byte(realm)},
				{typ: stunAttrNonce, val: []byte(nonce)},
			}, nil, true)
			_ = writePacket(resp)
			return nil, false
		}
		if string(n) != nonce {
			atomic.AddInt64(&s.staleNonceCount, 1)
			resp := encodeStunMessage(reqType|0x0110, msg.txID, []stunAttr{
				makeErrorCodeAttr(438, "Stale Nonce"),
				{typ: stunAttrRealm, val: []byte(realm)},
				{typ: stunAttrNonce, val: []byte(nonce)},
			}, nil, true)
			_ = writePacket(resp)
			return nil, false
		}
		key := computeTurnLongTermKey(user, realm, pass)
		if string(u) != user || string(r) != realm || !verifyStunIntegrityAndFingerprint(raw, key) {
			resp := encodeStunMessage(reqType|0x0110, msg.txID, []stunAttr{
				makeErrorCodeAttr(401, "Unauthorized"),
				{typ: stunAttrRealm, val: []byte(realm)},
				{typ: stunAttrNonce, val: []byte(nonce)},
			}, nil, true)
			_ = writePacket(resp)
			return nil, false
		}
		// Record only successfully authenticated usernames: stale-cred
		// attempts (e.g. pre-rotation allocations refreshing after a
		// server-side credential rotation) must not overwrite the last
		// good recording.
		s.mu.Lock()
		s.seenUser = string(u)
		s.mu.Unlock()
		return key, true
	}

	br := bufio.NewReaderSize(conn, 16*1024)
	for {
		isChan, ch, payload, err := readTurnStreamFrame(br)
		if err != nil {
			return
		}
		if isChan {
			stMu.Lock()
			peer := chanToPeer[ch]
			stMu.Unlock()
			if peer != nil && relayUDP != nil {
				_, _ = relayUDP.WriteToUDP(payload, peer)
				atomic.AddInt64(&s.channelDataTxCount, 1)
			}
			continue
		}
		msg, err := parseStunMessage(payload)
		if err != nil {
			return
		}
		switch msg.msgType {
		case stunMsgAllocateRequest:
			key, ok := checkAuth(payload, msg, stunMsgAllocateRequest)
			if !ok {
				continue
			}
			s.mu.Lock()
			errCode := s.allocateErrCode
			lt := s.lifetimeSec
			s.mu.Unlock()
			if errCode > 0 {
				atomic.AddInt64(&s.allocDenyCount, 1)
				resp := encodeStunMessage(stunMsgAllocateError, msg.txID, []stunAttr{
					makeErrorCodeAttr(errCode, "Denied"),
				}, key, true)
				_ = writePacket(resp)
				continue
			}
			udp, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
			if err != nil {
				return
			}
			relayUDP = udp
			startRelayReader(udp)
			relayedIP := s.nextRelayedIP()
			relayedPort := udp.LocalAddr().(*net.UDPAddr).Port
			xr, _ := encodeXorAddr(relayedIP, relayedPort, msg.txID)
			var lv [4]byte
			binary.BigEndian.PutUint32(lv[:], lt)
			atomic.AddInt64(&s.allocCount, 1)
			resp := encodeStunMessage(stunMsgAllocateSuccess, msg.txID, []stunAttr{
				{typ: stunAttrXorRelayedAddress, val: xr},
				{typ: stunAttrLifetime, val: lv[:]},
			}, key, true)
			_ = writePacket(resp)

		case stunMsgRefreshRequest:
			s.mu.Lock()
			if s.staleNonceOnRefresh {
				s.staleNonceOnRefresh = false
				s.nonce = "nonce-refresh-2"
			}
			s.mu.Unlock()
			key, ok := checkAuth(payload, msg, stunMsgRefreshRequest)
			if !ok {
				continue
			}
			var reqLt uint32 = 600
			if lv, ok := msg.getAttr(stunAttrLifetime); ok && len(lv) >= 4 {
				reqLt = binary.BigEndian.Uint32(lv[0:4])
			}
			if reqLt == 0 {
				atomic.AddInt64(&s.zeroRefreshCount, 1)
				if s.dropOnZeroRefresh {
					_ = conn.Close()
					return
				}
				var lv [4]byte
				resp := encodeStunMessage(stunMsgRefreshSuccess, msg.txID, []stunAttr{
					{typ: stunAttrLifetime, val: lv[:]},
				}, key, true)
				_ = writePacket(resp)
				if relayUDP != nil {
					_ = relayUDP.Close()
					relayUDP = nil
				}
				continue
			}
			cnt := atomic.AddInt64(&s.refreshCount, 1)
			s.mu.Lock()
			errCode := s.refreshErrCode
			errAfter := s.refreshErrAfter
			lt := s.lifetimeSec
			s.mu.Unlock()
			if errCode > 0 && int(cnt) > errAfter {
				resp := encodeStunMessage(stunMsgRefreshError, msg.txID, []stunAttr{
					makeErrorCodeAttr(errCode, "Refresh Denied"),
				}, key, true)
				_ = writePacket(resp)
				continue
			}
			var lv [4]byte
			binary.BigEndian.PutUint32(lv[:], lt)
			resp := encodeStunMessage(stunMsgRefreshSuccess, msg.txID, []stunAttr{
				{typ: stunAttrLifetime, val: lv[:]},
			}, key, true)
			_ = writePacket(resp)

		case stunMsgCreatePermRequest:
			s.mu.Lock()
			if s.staleNonceOnPerm {
				s.staleNonceOnPerm = false
				s.nonce = "nonce-perm-2"
			}
			s.mu.Unlock()
			key, ok := checkAuth(payload, msg, stunMsgCreatePermRequest)
			if !ok {
				continue
			}
			xp, hasXP := msg.getAttr(stunAttrXorPeerAddress)
			if !hasXP {
				continue
			}
			peer, err := decodeXorAddr(xp, msg.txID)
			if err != nil {
				continue
			}
			stMu.Lock()
			perms[peer.IP.String()] = true
			stMu.Unlock()
			atomic.AddInt64(&s.createPermCount, 1)
			resp := encodeStunMessage(stunMsgCreatePermSuccess, msg.txID, nil, key, true)
			_ = writePacket(resp)

		case stunMsgChannelBindRequest:
			s.mu.Lock()
			if s.staleNonceOnBind {
				s.staleNonceOnBind = false
				s.nonce = "nonce-bind-2"
			}
			s.mu.Unlock()
			key, ok := checkAuth(payload, msg, stunMsgChannelBindRequest)
			if !ok {
				continue
			}
			cnVal, hasCN := msg.getAttr(stunAttrChannelNumber)
			xpVal, hasXP := msg.getAttr(stunAttrXorPeerAddress)
			if !hasCN || len(cnVal) < 2 || !hasXP {
				continue
			}
			chNum := binary.BigEndian.Uint16(cnVal[0:2])
			peer, err := decodeXorAddr(xpVal, msg.txID)
			if err != nil {
				continue
			}
			stMu.Lock()
			perms[peer.IP.String()] = true
			peerToChan[peer.String()] = chNum
			chanToPeer[chNum] = peer
			stMu.Unlock()
			atomic.AddInt64(&s.channelBindCount, 1)
			resp := encodeStunMessage(stunMsgChannelBindSuccess, msg.txID, nil, key, true)
			_ = writePacket(resp)

		case stunMsgSendIndication:
			xpVal, hasXP := msg.getAttr(stunAttrXorPeerAddress)
			dVal, hasD := msg.getAttr(stunAttrData)
			if !hasXP || !hasD || relayUDP == nil {
				continue
			}
			peer, err := decodeXorAddr(xpVal, msg.txID)
			if err != nil {
				continue
			}
			_, _ = relayUDP.WriteToUDP(dVal, peer)
		}
	}
}

func readStats(t *testing.T) turnStatsSnapshot {
	t.Helper()
	var s turnStatsSnapshot
	if err := json.Unmarshal([]byte(TurnRelayStats()), &s); err != nil {
		t.Fatalf("TurnRelayStats invalid JSON: %v (%s)", err, TurnRelayStats())
	}
	return s
}

func TestTurnStreamFramingPadding(t *testing.T) {
	// ChannelData with length 5 must pad to 8 bytes (+ 4 header = 12 bytes).
	frame := encodeChannelData(0x4000, []byte{1, 2, 3, 4, 5}, true)
	if len(frame) != 12 {
		t.Fatalf("padded frame len = %d, want 12", len(frame))
	}
	isChan, ch, payload, err := readTurnStreamFrame(strings.NewReader(string(frame)))
	if err != nil {
		t.Fatalf("readTurnStreamFrame: %v", err)
	}
	if !isChan || ch != 0x4000 || len(payload) != 5 {
		t.Fatalf("got isChan=%v ch=0x%x len=%d, want true 0x4000 5", isChan, ch, len(payload))
	}
}

func TestTurnClientTwoWayChannelDataAndDataIndication(t *testing.T) {
	for _, rxMode := range []string{"channel", "indication"} {
		t.Run("rx="+rxMode, func(t *testing.T) {
			cert, pool := testCAAndLeaf(t)
			srv := startFakeTurnServer(t, cert, "turn-user", "turn-pass-secret", "lab.realm")
			srv.rxMode = rxMode
			srv.staleNonceOnPerm = true
			srv.staleNonceOnBind = true
			srv.staleNonceOnRefresh = true
			srv.lifetimeSec = 1

			before := readStats(t)
			ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
			defer cancel()
			alloc, err := newTurnAllocation(ctx, turnConfig{
				host:      srv.host,
				port:      srv.port,
				user:      "turn-user",
				pass:      "turn-pass-secret",
				realm:     "lab.realm",
				transport: "TLS",
				rootCAs:   pool,
			}, nil)
			if err != nil {
				t.Fatalf("newTurnAllocation: %v", err)
			}

			peerSock, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
			if err != nil {
				t.Fatal(err)
			}
			defer func() { _ = peerSock.Close() }()
			peerAddr := peerSock.LocalAddr().(*net.UDPAddr)

			if _, err := alloc.bindPeer(ctx, peerAddr.IP, peerAddr.Port); err != nil {
				t.Fatalf("bindPeer: %v", err)
			}

			// TX over ChannelData (odd length exercises 4-byte stream padding!).
			txPayload := []byte("rtp-tx-odd1")
			if _, err := alloc.sendTo(peerAddr, txPayload); err != nil {
				t.Fatalf("sendTo: %v", err)
			}
			buf := make([]byte, 128)
			_ = peerSock.SetReadDeadline(time.Now().Add(3 * time.Second))
			n, fromRelay, err := peerSock.ReadFromUDP(buf)
			if err != nil {
				t.Fatalf("peer did not receive TX: %v", err)
			}
			if string(buf[:n]) != string(txPayload) {
				t.Fatalf("TX mismatch: got %q want %q", string(buf[:n]), string(txPayload))
			}

			// RX back from peer via ChannelData or Data Indication.
			rxPayload := []byte("rtp-rx-2")
			if _, err := peerSock.WriteToUDP(rxPayload, fromRelay); err != nil {
				t.Fatal(err)
			}
			pc := &turnPacketConn{alloc: alloc}
			select {
			case pkt := <-alloc.rxCh:
				if string(pkt.data) != string(rxPayload) {
					t.Fatalf("RX mismatch: got %q want %q", string(pkt.data), string(rxPayload))
				}
				if !udpAddrEqual(pkt.peer, peerAddr) {
					t.Fatalf("RX peer mismatch: got %v want %v", pkt.peer, peerAddr)
				}
			case <-time.After(3 * time.Second):
				t.Fatal("timeout waiting for RX packet")
			}
			_ = pc

			// Wait for at least one background Refresh(lifetime/2=500ms) with stale nonce retry.
			deadline := time.Now().Add(2 * time.Second)
			for time.Now().Before(deadline) && atomic.LoadInt64(&srv.refreshCount) == 0 {
				time.Sleep(25 * time.Millisecond)
			}
			if atomic.LoadInt64(&srv.refreshCount) < 1 {
				t.Fatalf("expected background refresh >= 1, got %d", atomic.LoadInt64(&srv.refreshCount))
			}
			if atomic.LoadInt64(&srv.staleNonceCount) < 3 {
				t.Fatalf("expected stale nonce retries for perm+bind+refresh (>=3), got %d", atomic.LoadInt64(&srv.staleNonceCount))
			}
			if rxMode == "channel" && atomic.LoadInt64(&srv.channelDataRxCount) == 0 {
				t.Fatal("expected ChannelData RX > 0")
			}
			if rxMode == "indication" && atomic.LoadInt64(&srv.dataIndRxCount) == 0 {
				t.Fatal("expected Data Indication RX > 0")
			}

			_ = alloc.Close()
			// Second Close must be idempotent for stats.
			_ = alloc.Close()

			after := readStats(t)
			if after.AllocationsTotal-before.AllocationsTotal != 1 {
				t.Fatalf("allocationsTotal delta = %d, want 1", after.AllocationsTotal-before.AllocationsTotal)
			}
			if after.WithdrawalsTotal-before.WithdrawalsTotal != 1 {
				t.Fatalf("withdrawalsTotal delta = %d, want 1", after.WithdrawalsTotal-before.WithdrawalsTotal)
			}
			if after.AllocationsActive != before.AllocationsActive {
				t.Fatalf("allocationsActive leaked: before=%d after=%d", before.AllocationsActive, after.AllocationsActive)
			}
			if atomic.LoadInt64(&srv.zeroRefreshCount) != 1 {
				t.Fatalf("expected exactly 1 Refresh(0) release, got %d", atomic.LoadInt64(&srv.zeroRefreshCount))
			}
		})
	}
}

func TestTurnClientAllocationDeniedFailClosed(t *testing.T) {
	for _, tc := range []struct {
		name string
		code int
		pass string
	}{
		{"401-bad-creds", 0, "wrong-turn-pass"},
		{"403-forbidden", 403, "turn-pass"},
		{"508-insufficient-capacity", 508, "turn-pass"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			cert, pool := testCAAndLeaf(t)
			srv := startFakeTurnServer(t, cert, "turn-user", "turn-pass", "lab.realm")
			srv.allocateErrCode = tc.code
			before := readStats(t)

			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			alloc, err := newTurnAllocation(ctx, turnConfig{
				host:      srv.host,
				port:      srv.port,
				user:      "turn-user",
				pass:      tc.pass,
				realm:     "lab.realm",
				transport: "TLS",
				rootCAs:   pool,
			}, nil)
			if err == nil {
				_ = alloc.Close()
				t.Fatalf("expected error for %s", tc.name)
			}
			if strings.Contains(err.Error(), tc.pass) || strings.Contains(err.Error(), "turn-pass") {
				t.Fatalf("error leaked secret: %v", err)
			}
			after := readStats(t)
			if after.FailuresTotal-before.FailuresTotal != 1 {
				t.Fatalf("failuresTotal delta = %d, want 1", after.FailuresTotal-before.FailuresTotal)
			}
			if after.AllocationsTotal-before.AllocationsTotal != 0 {
				t.Fatalf("refused allocation incremented allocationsTotal: %d -> %d", before.AllocationsTotal, after.AllocationsTotal)
			}
			if after.WithdrawalsTotal-before.WithdrawalsTotal != 0 {
				t.Fatalf("refused allocation incremented withdrawalsTotal: %d -> %d", before.WithdrawalsTotal, after.WithdrawalsTotal)
			}
			if after.AllocationsActive != before.AllocationsActive {
				t.Fatalf("allocationsActive changed on failure: %d -> %d", before.AllocationsActive, after.AllocationsActive)
			}
		})
	}
}

func TestTurnClientRefreshFailureTriggersCallbackAndCleanup(t *testing.T) {
	cert, pool := testCAAndLeaf(t)
	srv := startFakeTurnServer(t, cert, "turn-user", "turn-pass", "lab.realm")
	srv.lifetimeSec = 1
	srv.refreshErrCode = 403
	srv.refreshErrAfter = 0

	before := readStats(t)
	failedCh := make(chan string, 1)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	alloc, err := newTurnAllocation(ctx, turnConfig{
		host:      srv.host,
		port:      srv.port,
		user:      "turn-user",
		pass:      "turn-pass",
		realm:     "lab.realm",
		transport: "TLS",
		rootCAs:   pool,
	}, func(reason string) {
		failedCh <- reason
	})
	if err != nil {
		t.Fatalf("newTurnAllocation: %v", err)
	}
	defer func() { _ = alloc.Close() }()

	select {
	case reason := <-failedCh:
		if reason == "" {
			t.Fatal("expected non-empty failure reason")
		}
	case <-time.After(3 * time.Second):
		t.Fatal("timeout waiting for refresh failure callback")
	}

	after := readStats(t)
	if after.FailuresTotal-before.FailuresTotal != 1 {
		t.Fatalf("failuresTotal delta = %d, want 1", after.FailuresTotal-before.FailuresTotal)
	}
	if after.AllocationsTotal-before.AllocationsTotal != 1 {
		t.Fatalf("allocationsTotal delta = %d, want 1", after.AllocationsTotal-before.AllocationsTotal)
	}
	if after.WithdrawalsTotal-before.WithdrawalsTotal != 1 {
		t.Fatalf("withdrawalsTotal delta = %d, want 1", after.WithdrawalsTotal-before.WithdrawalsTotal)
	}
	if after.AllocationsActive != before.AllocationsActive {
		t.Fatalf("allocationsActive leaked: before=%d after=%d", before.AllocationsActive, after.AllocationsActive)
	}
	_ = strconv.Itoa(srv.port)
}

// TestTurnClientCloseTransportDropDuringRefresh pins close-under-drop
// (issue #53 reconciliation): if the transport drops while Close()'s
// Refresh(lifetime=0) is in flight, Close must still complete within
// its bounded wait (turnCloseRefreshWait — the drop is not noticed
// until the deadline, by design), release counters exactly once, and
// stay idempotent — never hang unbounded on the dead transport.
func TestTurnClientCloseTransportDropDuringRefresh(t *testing.T) {
	cert, pool := testCAAndLeaf(t)
	srv := startFakeTurnServer(t, cert, "turn-user", "turn-pass-secret", "lab.realm")
	srv.dropOnZeroRefresh = true

	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	before := readStats(t)
	alloc, err := newTurnAllocation(ctx, turnConfig{
		host:      srv.host,
		port:      srv.port,
		user:      "turn-user",
		pass:      "turn-pass-secret",
		realm:     "lab.realm",
		transport: "TLS",
		rootCAs:   pool,
	}, nil)
	if err != nil {
		t.Fatalf("newTurnAllocation: %v", err)
	}

	start := time.Now()
	done := make(chan struct{})
	go func() {
		_ = alloc.Close()
		close(done)
	}()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("Close hung on dropped transport during Refresh(0)")
	}
	if elapsed := time.Since(start); elapsed >= turnCloseRefreshWait+time.Second {
		t.Fatalf("Close took %v with dropped transport, want bounded by %v (+slack)", elapsed, turnCloseRefreshWait)
	}
	after := readStats(t)
	if after.AllocationsActive != before.AllocationsActive {
		t.Fatalf("allocationsActive leaked: before=%d after=%d", before.AllocationsActive, after.AllocationsActive)
	}
	if after.WithdrawalsTotal != before.WithdrawalsTotal+1 {
		t.Fatalf("withdrawals = %d, want %d (exactly one release)", after.WithdrawalsTotal, before.WithdrawalsTotal+1)
	}

	// Idempotent: a second Close releases nothing further.
	_ = alloc.Close()
	if again := readStats(t); again.WithdrawalsTotal != after.WithdrawalsTotal || again.AllocationsActive != after.AllocationsActive {
		t.Fatalf("second Close changed counters: %+v -> %+v", after, again)
	}
}

// TestTurnRelayStatsFailureCounters pins the #53 acceptance case-6 counters
// through the in-process fake TURN server. A refused allocation must move
// only failuresTotal; a refresh loss must move failuresTotal,
// allocationsTotal and withdrawalsTotal and leave allocationsActive
// unchanged; a clean cancel and repeated Close must release exactly what
// they took and be idempotent; repeated allocations must balance exactly.
// TurnRelayStats() carries counters only (no credentials).
func TestTurnRelayStatsFailureCounters(t *testing.T) {
	cfgFor := func(srv *fakeTurnServer, pass string, pool *x509.CertPool) turnConfig {
		return turnConfig{
			host:      srv.host,
			port:      srv.port,
			user:      "turn-user",
			pass:      pass,
			realm:     "lab.realm",
			transport: "TLS",
			rootCAs:   pool,
		}
	}

	t.Run("refused-allocations", func(t *testing.T) {
		for _, tc := range []struct {
			name string
			code int
			pass string
		}{
			{"403-forbidden", 403, "turn-pass"},
			{"508-insufficient-capacity", 508, "turn-pass"},
			{"401-bad-credentials", 0, "wrong-turn-pass"},
		} {
			t.Run(tc.name, func(t *testing.T) {
				cert, pool := testCAAndLeaf(t)
				srv := startFakeTurnServer(t, cert, "turn-user", "turn-pass", "lab.realm")
				srv.allocateErrCode = tc.code
				before := readStats(t)

				ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
				defer cancel()
				alloc, err := newTurnAllocation(ctx, cfgFor(srv, tc.pass, pool), nil)
				if err == nil {
					_ = alloc.Close()
					t.Fatalf("expected refused allocation (%s)", tc.name)
				}
				after := readStats(t)
				if got := after.FailuresTotal - before.FailuresTotal; got != 1 {
					t.Fatalf("failuresTotal delta = %d, want 1 (%s)", got, tc.name)
				}
				if got := after.AllocationsTotal - before.AllocationsTotal; got != 0 {
					t.Fatalf("allocationsTotal delta = %d, want 0 for refused allocation (%s)", got, tc.name)
				}
				if got := after.AllocationsActive - before.AllocationsActive; got != 0 {
					t.Fatalf("allocationsActive delta = %d, want 0 for refused allocation (%s)", got, tc.name)
				}
				if got := after.WithdrawalsTotal - before.WithdrawalsTotal; got != 0 {
					t.Fatalf("withdrawalsTotal delta = %d, want 0 for refused allocation (%s)", got, tc.name)
				}
			})
		}
	})

	t.Run("refresh-loss", func(t *testing.T) {
		cert, pool := testCAAndLeaf(t)
		srv := startFakeTurnServer(t, cert, "turn-user", "turn-pass", "lab.realm")
		srv.lifetimeSec = 1
		srv.refreshErrCode = 403
		srv.refreshErrAfter = 0

		before := readStats(t)
		failedCh := make(chan string, 1)
		ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
		defer cancel()
		alloc, err := newTurnAllocation(ctx, cfgFor(srv, "turn-pass", pool), func(reason string) {
			failedCh <- reason
		})
		if err != nil {
			t.Fatalf("newTurnAllocation: %v", err)
		}
		defer func() { _ = alloc.Close() }()

		select {
		case reason := <-failedCh:
			if reason == "" {
				t.Fatal("expected non-empty failure reason")
			}
		case <-time.After(4 * time.Second):
			t.Fatal("timeout waiting for refresh failure callback")
		}
		after := readStats(t)
		if got := after.FailuresTotal - before.FailuresTotal; got != 1 {
			t.Fatalf("failuresTotal delta = %d, want 1 (refresh loss)", got)
		}
		if got := after.AllocationsTotal - before.AllocationsTotal; got != 1 {
			t.Fatalf("allocationsTotal delta = %d, want 1 (allocated then dropped)", got)
		}
		if got := after.WithdrawalsTotal - before.WithdrawalsTotal; got != 1 {
			t.Fatalf("withdrawalsTotal delta = %d, want 1 (drop releases allocation)", got)
		}
		if got := after.AllocationsActive - before.AllocationsActive; got != 0 {
			t.Fatalf("allocationsActive delta = %d, want 0 after refresh-loss cleanup", got)
		}
	})

	t.Run("cancel-and-repeated-close", func(t *testing.T) {
		cert, pool := testCAAndLeaf(t)
		srv := startFakeTurnServer(t, cert, "turn-user", "turn-pass", "lab.realm")
		before := readStats(t)

		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		alloc, err := newTurnAllocation(ctx, cfgFor(srv, "turn-pass", pool), nil)
		if err != nil {
			t.Fatalf("newTurnAllocation: %v", err)
		}
		created := readStats(t)
		if got := created.AllocationsTotal - before.AllocationsTotal; got != 1 {
			t.Fatalf("allocationsTotal delta after create = %d, want 1", got)
		}
		if got := created.AllocationsActive - before.AllocationsActive; got != 1 {
			t.Fatalf("allocationsActive delta after create = %d, want 1", got)
		}
		if got := created.WithdrawalsTotal - before.WithdrawalsTotal; got != 0 {
			t.Fatalf("withdrawalsTotal delta after create = %d, want 0", got)
		}

		if err := alloc.Close(); err != nil {
			t.Fatalf("first Close: %v", err)
		}
		afterClose := readStats(t)
		if got := afterClose.AllocationsTotal - before.AllocationsTotal; got != 1 {
			t.Fatalf("allocationsTotal delta after Close = %d, want 1", got)
		}
		if got := afterClose.AllocationsActive - before.AllocationsActive; got != 0 {
			t.Fatalf("allocationsActive delta after Close = %d, want 0", got)
		}
		if got := afterClose.WithdrawalsTotal - before.WithdrawalsTotal; got != 1 {
			t.Fatalf("withdrawalsTotal delta after Close = %d, want 1", got)
		}

		if err := alloc.Close(); err != nil {
			t.Fatalf("second Close: %v", err)
		}
		cancel()
		again := readStats(t)
		if again != afterClose {
			t.Fatalf("second Close changed counters: %+v -> %+v", afterClose, again)
		}
	})

	t.Run("repeated-allocations", func(t *testing.T) {
		cert, pool := testCAAndLeaf(t)
		srv := startFakeTurnServer(t, cert, "turn-user", "turn-pass", "lab.realm")
		before := readStats(t)

		ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
		defer cancel()
		allocs := make([]*turnAllocation, 0, 2)
		for i := 0; i < 2; i++ {
			alloc, err := newTurnAllocation(ctx, cfgFor(srv, "turn-pass", pool), nil)
			if err != nil {
				t.Fatalf("newTurnAllocation #%d: %v", i+1, err)
			}
			allocs = append(allocs, alloc)
		}
		afterTwo := readStats(t)
		if got := afterTwo.AllocationsTotal - before.AllocationsTotal; got != 2 {
			t.Fatalf("allocationsTotal delta after 2 creates = %d, want 2", got)
		}
		if got := afterTwo.AllocationsActive - before.AllocationsActive; got != 2 {
			t.Fatalf("allocationsActive delta after 2 creates = %d, want 2", got)
		}
		if got := afterTwo.WithdrawalsTotal - before.WithdrawalsTotal; got != 0 {
			t.Fatalf("withdrawalsTotal delta after 2 creates = %d, want 0", got)
		}
		for i, alloc := range allocs {
			if err := alloc.Close(); err != nil {
				t.Fatalf("Close #%d: %v", i+1, err)
			}
		}
		afterClosed := readStats(t)
		if got := afterClosed.AllocationsTotal - before.AllocationsTotal; got != 2 {
			t.Fatalf("allocationsTotal delta after 2 closes = %d, want 2", got)
		}
		if got := afterClosed.AllocationsActive - before.AllocationsActive; got != 0 {
			t.Fatalf("allocationsActive delta after 2 closes = %d, want 0", got)
		}
		if got := afterClosed.WithdrawalsTotal - before.WithdrawalsTotal; got != 2 {
			t.Fatalf("withdrawalsTotal delta after 2 closes = %d, want 2", got)
		}
	})

	t.Run("stats-json-non-sensitive", func(t *testing.T) {
		const sentinel = "STATS_SENTINEL_SECRET"
		cert, pool := testCAAndLeaf(t)
		srv := startFakeTurnServer(t, cert, "turn-user", sentinel, "lab.realm")
		before := readStats(t)

		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		alloc, err := newTurnAllocation(ctx, cfgFor(srv, sentinel, pool), nil)
		if err != nil {
			t.Fatalf("newTurnAllocation: %v", err)
		}
		defer func() { _ = alloc.Close() }()

		raw := TurnRelayStats()
		if strings.Contains(raw, sentinel) {
			t.Fatalf("TurnRelayStats leaked a credential: %s", raw)
		}
		var fields map[string]json.RawMessage
		if err := json.Unmarshal([]byte(raw), &fields); err != nil {
			t.Fatalf("TurnRelayStats invalid JSON: %v (%s)", err, raw)
		}
		if len(fields) != 4 {
			t.Fatalf("TurnRelayStats exposed %d fields, want 4: %s", len(fields), raw)
		}
		for _, key := range []string{"allocationsTotal", "allocationsActive", "withdrawalsTotal", "failuresTotal"} {
			if _, ok := fields[key]; !ok {
				t.Fatalf("TurnRelayStats missing %q: %s", key, raw)
			}
		}
		after := readStats(t)
		if got := after.AllocationsTotal - before.AllocationsTotal; got != 1 {
			t.Fatalf("allocationsTotal delta = %d, want 1", got)
		}
	})
}

// TestVerifyStunMessageIntegrityRoundTrip pins the client-side
// MESSAGE-INTEGRITY verification added after the #500 review: a
// correctly signed message verifies, a tampered one does not, and an
// unsigned message never verifies.
func TestVerifyStunMessageIntegrityRoundTrip(t *testing.T) {
	key := computeTurnLongTermKey("turn-user", "lab.realm", "turn-pass-secret")
	txID, err := newTxID()
	if err != nil {
		t.Fatal(err)
	}
	wire := encodeStunMessage(stunMsgCreatePermSuccess, txID, nil, key, true)
	msg, err := parseStunMessage(wire)
	if err != nil {
		t.Fatal(err)
	}
	if !verifyStunMessageIntegrity(msg, key) {
		t.Fatal("valid signed message failed verification")
	}

	tampered := append([]byte(nil), wire...)
	tampered[10] ^= 0xFF // inside txID: covered by the HMAC
	msg2, err := parseStunMessage(tampered)
	if err != nil {
		t.Fatal(err)
	}
	if verifyStunMessageIntegrity(msg2, key) {
		t.Fatal("tampered message verified")
	}

	unsigned := encodeStunMessage(stunMsgCreatePermSuccess, txID, nil, nil, true)
	msg3, err := parseStunMessage(unsigned)
	if err != nil {
		t.Fatal(err)
	}
	if verifyStunMessageIntegrity(msg3, key) {
		t.Fatal("unsigned message verified")
	}
	if verifyStunMessageIntegrity(msg, nil) {
		t.Fatal("verification with empty key succeeded")
	}
}

// TestRefreshIntervalCappedBelowPermissionExpiry pins the wake cap
// from the #500 review: with the default 600s lifetime the loop must
// wake at 120s (half the 240s permission threshold), not 300s.
func TestRefreshIntervalCappedBelowPermissionExpiry(t *testing.T) {
	a := &turnAllocation{lifetime: 600}
	if got := a.refreshInterval(); got != turnPermRefreshEvery/2 {
		t.Fatalf("600s lifetime wake = %v, want %v", got, turnPermRefreshEvery/2)
	}
	b := &turnAllocation{lifetime: 60}
	if got := b.refreshInterval(); got != 30*time.Second {
		t.Fatalf("60s lifetime wake = %v, want 30s", got)
	}
	c := &turnAllocation{}
	if got := c.refreshInterval(); got != turnPermRefreshEvery/2 {
		t.Fatalf("default lifetime wake = %v, want %v", got, turnPermRefreshEvery/2)
	}
}

// TestTurnClientRepeatedDeniedCalls (case 4) verifies that N repeated denied
// allocations leave statistics consistent: failuresTotal = N, no leak on
// allocationsTotal/allocationsActive, and withdrawalsTotal unchanged. The
// server denies with the distinctive TURN 403 Forbidden knob after
// authentication, so neither the normal 401 challenge nor a wrong-auth 401
// denial can satisfy the per-iteration checks; a denied allocation must
// return (nil, err), so zero Close calls run on this path.
func TestTurnClientRepeatedDeniedCalls(t *testing.T) {
	N := 5
	before := readStats(t)

	for i := 0; i < N; i++ {
		t.Run("denied-"+strconv.Itoa(i), func(t *testing.T) {
			cert, pool := testCAAndLeaf(t)
			srv := startFakeTurnServer(t, cert, "turn-user", "turn-pass-secret", "lab.realm")
			srv.allocateErrCode = 403 // server knob: deny every allocation, after auth, with TURN 403 Forbidden (TURN error code, not HTTP)

			// Per-iteration context with margin: the denial comes back in
			// milliseconds, so this timeout fires only on a real hang and can
			// never satisfy the denied-error checks below silently.
			ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
			defer cancel()

			alloc, err := newTurnAllocation(ctx, turnConfig{
				host:      srv.host,
				port:      srv.port,
				user:      "turn-user",
				pass:      "turn-pass-secret",
				realm:     "lab.realm",
				transport: "TLS",
				rootCAs:   pool,
			}, nil)

			// Per-iteration server-denial verification, recorded via the
			// fakeTurnServer knobs: the deny knob srv.allocateErrCode is still
			// armed at 403 and srv.allocCount (granted allocations) is still 0,
			// so the server denied instead of granting; the client-visible
			// denial is the TURN 403 Forbidden error code below.
			if srv.allocateErrCode != 403 {
				t.Fatalf("server deny knob changed to %d, want 403", srv.allocateErrCode)
			}
			if granted := atomic.LoadInt64(&srv.allocCount); granted != 0 {
				t.Fatalf("server granted %d allocations despite deny knob, want 0", granted)
			}

			// Authenticated denial actually happened AFTER auth: the fake
			// server counts knob denials (srv.allocDenyCount) only past
			// checkAuth, so the normal 401 challenge and a wrong-auth 401
			// denial never reach it. Exactly one authenticated Allocate retry
			// runs, so the counter must be 1: 0 means the knob denial never
			// fired after the authenticated flow, and anything else means an
			// unexpected repeat — both fail here.
			if denied := atomic.LoadInt64(&srv.allocDenyCount); denied != 1 {
				t.Fatalf("server denied %d allocations after auth, want 1 (knob denial after authenticated flow never fired)", denied)
			}

			// err must be the exact typed TURN denial, not merely nonnil and
			// not a generic 401 silence: turnError op=allocate code=403 (TURN
			// 403 Forbidden — a TURN error code, not HTTP). The normal 401
			// challenge and a wrong-auth 401 denial surface as code 401 and
			// fail here, as do timeouts and any other nonnil error.
			if err == nil {
				t.Fatal("expected denied error, got nil")
			}
			var te *turnError
			if !errors.As(err, &te) || te.op != "allocate" || te.code != 403 {
				t.Fatalf("newTurnAllocation err = %v, want typed turnError op=allocate code=403 (TURN 403 Forbidden denial)", err)
			}
			if strings.Contains(err.Error(), "context deadline exceeded") {
				t.Fatalf("newTurnAllocation err is a timeout, want server denial: %v", err)
			}

			// Denied allocations must return nil: under the denial knob a
			// nonnil allocation is unexpected and fails the iteration
			// outright (the idempotent-Close bonus applies only when a nonnil
			// allocation is legitimate, which never happens under the denial
			// knob), so zero Close calls run on this path.
			if alloc != nil {
				t.Fatalf("denial knob returned nonnil allocation %v, want nil", alloc)
			}
		})
	}

	after := readStats(t)
	if after.FailuresTotal-before.FailuresTotal != int64(N) {
		t.Fatalf("failuresTotal delta = %d, want %d", after.FailuresTotal-before.FailuresTotal, N)
	}
	if after.AllocationsTotal != before.AllocationsTotal {
		t.Fatalf("allocationsTotal leaked: before=%d after=%d", before.AllocationsTotal, after.AllocationsTotal)
	}
	if after.AllocationsActive != before.AllocationsActive {
		t.Fatalf("allocationsActive leaked: before=%d after=%d", before.AllocationsActive, after.AllocationsActive)
	}
	if after.WithdrawalsTotal != before.WithdrawalsTotal {
		t.Fatalf("withdrawalsTotal changed though denied allocs never close: before=%d after=%d", before.WithdrawalsTotal, after.WithdrawalsTotal)
	}
}
