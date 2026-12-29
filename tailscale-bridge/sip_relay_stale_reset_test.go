package tsbridge

import (
	"context"
	"net"
	"testing"
	"time"
)

// #1241 second cause: once a line is registered on a new connection, the old
// flow that carried its registration must be reset at once so nothing more is
// sent for the line on the old connection, including bytes still waiting there.
// RED on base (old flow left open); green with supersede-old-flows reset.

func TestSupersedeOldFlowResetOnConfirm(t *testing.T) {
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
	go func() { _, _ = oldClient.Write([]byte(staleRegMsg("1", "lineC@pbx.example"))) }()
	select {
	case <-r1.frames:
	case <-time.After(6 * time.Second):
		t.Fatal("timeout old flow REGISTER")
	}
	_, _ = r1conn.Write([]byte(staleRegOk("1", "lineC@pbx.example")))

	newClient, newRelay := net.Pipe()
	defer newClient.Close()
	go inst.handleTlsConnection(ctx, newRelay, "127.0.0.1:5060")
	r2conn, err := accept()
	if err != nil {
		t.Fatalf("accept r2: %v", err)
	}
	r2 := watchStaleFlow(r2conn)
	go func() { _, _ = newClient.Write([]byte(staleRegMsg("2", "lineC@pbx.example"))) }()
	select {
	case <-r2.frames:
	case <-time.After(6 * time.Second):
		t.Fatal("timeout new flow REGISTER")
	}
	_, _ = r2conn.Write([]byte(staleRegOk("2", "lineC@pbx.example")))

	select {
	case <-r1.dead:
	case <-time.After(5 * time.Second):
		t.Fatalf("old flow remote leg not reset after newer registration confirmed (RED on base)")
	}
}
