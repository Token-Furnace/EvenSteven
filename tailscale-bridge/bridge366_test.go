package tsbridge

import (
	"os"
	"path/filepath"
	"testing"
	"time"
)

// #366 stale-sign-in cases: an unreadable saved node state must be quarantined
// before a start so switching built-in Tailscale on reaches the guided sign-in
// instead of a permanent ERROR retry loop.

func writeState(t *testing.T, dir, name, content string) string {
	t.Helper()
	f := filepath.Join(dir, name)
	if err := os.WriteFile(f, []byte(content), 0o600); err != nil {
		t.Fatalf("write %s: %v", f, err)
	}
	return f
}

func stateFiles(dir string) map[string]bool {
	out := map[string]bool{}
	entries, err := os.ReadDir(dir)
	if err != nil {
		return out
	}
	for _, e := range entries {
		out[e.Name()] = true
	}
	return out
}

func TestQuarantineUnreadableNodeState_corruptJSONMovedAside(t *testing.T) {
	dir := t.TempDir()
	writeState(t, dir, nodeStateFileName, `{"_machinekey": "aGk=",`) // truncated JSON
	quarantineUnreadableNodeState(dir)
	files := stateFiles(dir)
	if files[nodeStateFileName] {
		t.Fatalf("corrupt state file still in place")
	}
	aside := 0
	for name := range files {
		if len(name) > len(nodeStateFileName)+len(".corrupt-") && name[:len(nodeStateFileName)] == nodeStateFileName {
			aside++
		}
	}
	if aside != 1 {
		t.Fatalf("want exactly one .corrupt-* aside, got %d in %v", aside, files)
	}
}

func TestQuarantineUnreadableNodeState_nonStringValueMovedAside(t *testing.T) {
	dir := t.TempDir()
	// FileStore unmarshals into map[StateKey][]byte: a numeric value fails there
	// even though the object itself parses.
	writeState(t, dir, nodeStateFileName, `{"_machinekey": 12345}`)
	quarantineUnreadableNodeState(dir)
	if _, err := os.Stat(filepath.Join(dir, nodeStateFileName)); !os.IsNotExist(err) {
		t.Fatalf("non-string value state file still in place: %v", err)
	}
}

func TestQuarantineUnreadableNodeState_emptyFileQuarantined(t *testing.T) {
	dir := t.TempDir()
	writeState(t, dir, nodeStateFileName, "")
	quarantineUnreadableNodeState(dir)
	if _, err := os.Stat(filepath.Join(dir, nodeStateFileName)); !os.IsNotExist(err) {
		t.Fatalf("empty state file must be quarantined (store.New fails on empty JSON at tailscale.com v1.106.3): %v", err)
	}
	files := stateFiles(dir)
	aside := 0
	for name := range files {
		if len(name) > len(nodeStateFileName)+len(".corrupt-") && name[:len(nodeStateFileName)] == nodeStateFileName {
			aside++
		}
	}
	if aside != 1 {
		t.Fatalf("want exactly one .corrupt-* aside for the empty file, got %d in %v", aside, files)
	}
}

func TestQuarantineUnreadableNodeState_validFileStays(t *testing.T) {
	dir := t.TempDir()
	writeState(t, dir, nodeStateFileName, `{"_machinekey": "aGk="}`)
	quarantineUnreadableNodeState(dir)
	if _, err := os.Stat(filepath.Join(dir, nodeStateFileName)); err != nil {
		t.Fatalf("valid state file must stay: %v", err)
	}
}

func TestQuarantineUnreadableNodeState_missingFileNoop(t *testing.T) {
	dir := t.TempDir()
	quarantineUnreadableNodeState(dir)
	files := stateFiles(dir)
	if len(files) != 0 {
		t.Fatalf("missing state file must be a no-op, got %v", files)
	}
}

// #366 login-link freshness: the refresh window opens when a URL is shown and
// closes on RUNNING; a refresh is granted once per gap.

func TestLoginURLRefreshWindow(t *testing.T) {
	mu.Lock()
	loginURLShown = ""
	loginURLPendingSince = time.Time{}
	sawRunningSincePending = false
	loginURLRefreshedAt = time.Time{}
	mu.Unlock()

	recordShownLoginURL("https://login.example/abc")
	mu.Lock()
	pending := loginURLPendingSince
	mu.Unlock()
	if pending.IsZero() {
		t.Fatalf("shown URL must open the freshness window")
	}
	if needsLoginURLRefresh() {
		t.Fatalf("freshly shown URL must not refresh immediately")
	}
	// Same URL re-notified keeps the original issue time.
	mu.Lock()
	loginURLPendingSince = pending.Add(-3 * time.Minute)
	mu.Unlock()
	recordShownLoginURL("https://login.example/abc")
	mu.Lock()
	kept := loginURLPendingSince
	mu.Unlock()
	if !kept.Equal(pending.Add(-3 * time.Minute)) {
		t.Fatalf("same-URL re-notify must keep issue time")
	}
	mu.Lock()
	loginURLRefreshedAt = loginURLPendingSince
	mu.Unlock()
	if !needsLoginURLRefresh() {
		t.Fatalf("stale pending URL must refresh after the window")
	}
	if needsLoginURLRefresh() {
		t.Fatalf("refresh stamp consumed: second call must wait for the gap")
	}
	noteLoginURLProgress()
	if needsLoginURLRefresh() {
		t.Fatalf("RUNNING progress must close the window")
	}
	recordShownLoginURL("https://login.example/def")
	if needsLoginURLRefresh() {
		t.Fatalf("fresh URL must open a new window, not refresh")
	}
}
