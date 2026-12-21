// Command peerprobe is the on-device diagnostic for the #491
// Android peer-check fix. It reuses the production ownership
// lookup (tsbridge.PeerOwnershipProbe, which is exactly the
// gate's netlink -> /proc/net -> /proc/self/net lookup) against a
// loopback socketpair the probe itself creates, and prints which
// result/path it got. Run as the app UID (e.g. via
// `run-as org.evensteven.phone`) it answers the question the fix
// depends on: does inet_diag over NETLINK_INET_DIAG work for an
// untrusted_app process on Android, or is it denied like /proc?
//
// Usage:
//
//	peerprobe selftest
//
// Output (one pair of lines per address family attempted):
//
//	uid=10234 ...
//	selftest tcp4: result=verified-own source=netlink inet_diag detail=...
//	proc ... (raw readability of the /proc tables, for context)
package main

import (
	"fmt"
	"net"
	"os"
	"runtime"
	"time"

	tsbridge "org.evensteven/tsbridge"
)

func main() {
	if len(os.Args) != 2 || os.Args[1] != "selftest" {
		fmt.Fprintf(os.Stderr, "usage: %s selftest\n", os.Args[0])
		os.Exit(2)
	}
	fmt.Printf("peerprobe uid=%d goos=%s goarch=%s\n", os.Getuid(), runtime.GOOS, runtime.GOARCH)
	for _, p := range []string{"/proc/net/tcp", "/proc/net/tcp6", "/proc/self/net/tcp", "/proc/self/net/tcp6"} {
		data, err := os.ReadFile(p)
		if err != nil {
			fmt.Printf("proc %s: err=%v\n", p, err)
		} else {
			fmt.Printf("proc %s: ok bytes=%d\n", p, len(data))
		}
	}
	if entries, err := os.ReadDir("/proc/self/fd"); err != nil {
		fmt.Printf("proc /proc/self/fd: err=%v\n", err)
	} else {
		fmt.Printf("proc /proc/self/fd: ok entries=%d\n", len(entries))
	}
	failures := 0
	for _, tc := range []struct{ network, addr string }{
		{"tcp4", "127.0.0.1:0"},
		{"tcp6", "[::1]:0"},
	} {
		result, source, detail, ok := selftest(tc.network, tc.addr)
		if !ok {
			failures++
			fmt.Printf("selftest %s: setup-failed result=%s source=%q detail=%s\n", tc.network, result, source, detail)
			continue
		}
		fmt.Printf("selftest %s: result=%s source=%q detail=%s\n", tc.network, result, source, detail)
	}
	if failures > 0 {
		os.Exit(1)
	}
}

func selftest(network, addr string) (result, source, detail string, ok bool) {
	ln, err := net.Listen(network, addr)
	if err != nil {
		return "setup-error", "", err.Error(), false
	}
	defer func() { _ = ln.Close() }()
	accepted := make(chan net.Conn, 1)
	go func() {
		c, err := ln.Accept()
		if err == nil {
			accepted <- c
		}
	}()
	client, err := net.DialTimeout(network, ln.Addr().String(), 5*time.Second)
	if err != nil {
		return "setup-error", "", err.Error(), false
	}
	defer func() { _ = client.Close() }()
	select {
	case server := <-accepted:
		defer func() { _ = server.Close() }()
		probe := tsbridge.PeerOwnershipProbe(server)
		return probe.Result, probe.Source, probe.Detail, true
	case <-time.After(5 * time.Second):
		return "setup-error", "", "accept timed out", false
	}
}
