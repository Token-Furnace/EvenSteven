package tsbridge

import (
	"context"
	"net"
	"strings"
	"testing"
	"time"
)

// #1241 second cause: legitimate recovery must keep working — once the newer
// registration flow dies, a fresh re-registration (here on a third connection)
// must flow upstream untouched; the stale-contact guard may only hold while
// the newer confirmed flow is live.

func TestStaleContactGuardLegitimateRecoveryFreshFlow(t *testing.T) {
	cert, pool := testCAAndLeaf(t)
	addr, accept, closeFn := startTestTlsServer(t, cert)
	defer closeFn()

	inst := staleRegInst(t, addr, pool)
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	oldClient, oldRelay := net.Pipe()
	defer oldClient.Close()
	go inst.handleTlsConnection(ctx, oldRelay, "127.0.0.1:5060")
	r1conn, err := accept()
	if err != nil {
		t.Fatalf("accept r1: %v", err)
	}
	r1 := watchStaleFlow(r1conn)
	go func() { _, _ = oldClient.Write([]byte(staleRegMsg("1", "lineB@pbx.example"))) }()
	select {
	case <-r1.frames:
	case <-time.After(6 * time.Second):
		t.Fatal("timeout old flow REGISTER")
	}
	_, _ = r1conn.Write([]byte(staleRegOk("1", "lineB@pbx.example")))

	newClient, newRelay := net.Pipe()
	defer newClient.Close()
	go inst.handleTlsConnection(ctx, newRelay, "127.0.0.1:5060")
	r2conn, err := accept()
	if err != nil {
		t.Fatalf("accept r2: %v", err)
	}
	r2 := watchStaleFlow(r2conn)
	go func() { _, _ = newClient.Write([]byte(staleRegMsg("2", "lineB@pbx.example"))) }()
	select {
	case <-r2.frames:
	case <-time.After(6 * time.Second):
		t.Fatal("timeout new flow REGISTER")
	}
	_, _ = r2conn.Write([]byte(staleRegOk("2", "lineB@pbx.example")))

	// newer flow dies
	_ = r2conn.Close()

	// fresh re-registration on a third connection must flow upstream.
	freshClient, freshRelay := net.Pipe()
	defer freshClient.Close()
	go inst.handleTlsConnection(ctx, freshRelay, "127.0.0.1:5060")
	r3conn, err := accept()
	if err != nil {
		t.Fatalf("accept r3: %v", err)
	}
	r3 := watchStaleFlow(r3conn)
	go func() { _, _ = freshClient.Write([]byte(staleRegMsg("3", "lineB@pbx.example"))) }()
	select {
	case got := <-r3.frames:
		if !strings.Contains(got, "REGISTER") {
			t.Fatalf("fresh flow frame odd: %s", got)
		}
	case <-time.After(6 * time.Second):
		t.Fatal("legitimate recovery REGISTER dropped by stale-contact guard")
	}
}
