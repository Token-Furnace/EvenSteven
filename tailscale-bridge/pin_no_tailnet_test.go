package tsbridge

import "testing"

// TestPinSocksPathsWorkWithoutTailnet pins what the split must keep: with the
// embedded tailnet stopped, the tailnet SIP relay refuses (never a direct
// dial), while the SOCKS relay is still created.
func TestPinSocksPathsWorkWithoutTailnet(t *testing.T) {
	Stop()
	defer StopAllRelays()

	for _, transport := range []string{"UDP", "TCP", "TLS"} {
		if port := EnsureSipRelay("127.0.0.1", 5060, transport, ""); port != -1 {
			t.Fatalf("EnsureSipRelay(%s) without tailnet = %d, want -1", transport, port)
		}
	}
	if port := EnsureSocksRelay("127.0.0.1", 19083, "u", "p", false, "127.0.0.1", 5061, ""); port <= 0 {
		t.Fatalf("EnsureSocksRelay without tailnet = %d, want > 0", port)
	}
}
