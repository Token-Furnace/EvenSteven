package tsbridge

import (
	"net"
	"strconv"
	"testing"
	"time"
)

// TestPinEnsureSocksTurnRelayAcceptsTurnTransports pins that EnsureSocksTurnRelay
// accepts TURN transports UDP/TCP/TLS and creates a loopback relay (> 0) for
// each. TLS is already covered end-to-end; UDP and TCP are the behaviour GAP
// before the relay moves to a module without Tailscale.
//
// Behaviour level: drives the exported EnsureSocksTurnRelay and
// SocksTurnRelayToken, observes the SOCKS CONNECT bytes on the wire via the
// existing fakeSocksServer + testTlsRegistrar helpers, and touches no private
// struct fields, so it survives a move to another package/module.
func TestPinEnsureSocksTurnRelayAcceptsTurnTransports(t *testing.T) {
	installTestCallbacks(t)
	defer StopAllRelays()

	cert, _, caPath := writeTestCAFile(t)
	regAddr, _, regStop := testTlsRegistrar(t, "127.0.0.1:0", cert)
	defer regStop()

	_, regPortStr, err := net.SplitHostPort(regAddr)
	if err != nil {
		t.Fatal(err)
	}
	regPort, err := strconv.Atoi(regPortStr)
	if err != nil {
		t.Fatal(err)
	}

	// UDP and TCP are the uncovered transports; TLS is included to pin the
	// full truth table in one place.
	for _, tt := range []string{"UDP", "TCP", "TLS"} {
		t.Run(tt, func(t *testing.T) {
			socksLn, err := net.Listen("tcp", "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			defer socksLn.Close()
			socks, addr := serveFakeSocksListener(t, socksLn, regAddr, "accept")
			proxyHost, proxyPortStr, err := net.SplitHostPort(addr)
			if err != nil {
				t.Fatal(err)
			}
			proxyPort, err := strconv.Atoi(proxyPortStr)
			if err != nil {
				t.Fatal(err)
			}

			port := EnsureSocksTurnRelay(
				proxyHost, proxyPort, "socks-user", "socks-pass", false,
				"127.0.0.1", regPort,
				"127.0.0.1", 19444, "turn-user", "turn-pass", "lab.realm",
				tt, caPath,
			)
			if port <= 0 {
				t.Fatalf("EnsureSocksTurnRelay(%s) = %d, want > 0", tt, port)
			}

			// Observe bytes on the wire: the SOCKS CONNECT targeted the
			// registrar host:port (the signaling leg).
			select {
			case target := <-socks.gotTarget:
				if target != "127.0.0.1:"+strconv.Itoa(regPort) {
					t.Fatalf("SOCKS CONNECT target(%s) = %q, want 127.0.0.1:%d", tt, target, regPort)
				}
			case <-time.After(5 * time.Second):
				t.Fatalf("no SOCKS CONNECT recorded for transport %s", tt)
			}

			// The relay is observable through the exported token API (no
			// private struct fields).
			keyTransport := tt
			if got := SocksTurnRelayToken(
				proxyHost, proxyPort, "socks-user", false,
				"127.0.0.1", regPort, "127.0.0.1", 19444, keyTransport,
			); got == "" {
				t.Fatalf("SocksTurnRelayToken(%s) empty, want a non-empty token", tt)
			}
		})
	}
}
