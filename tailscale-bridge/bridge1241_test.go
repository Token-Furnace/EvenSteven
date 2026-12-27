package tsbridge

import (
	"strings"
	"sync"
	"testing"
	"time"

	"tailscale.com/health"
	"tailscale.com/ipn"
	"tailscale.com/tsconst"
)

// #1241: a rejected login surfaces only as ipn.Notify.ErrMessage while
// ipn.State stays Starting (the controlclient retries in the background), which
// left the card stuck on "Connecting to Tailnet...". loginFailureNotify must
// gate exactly that failure shape: never a connected node (transient), never
// the other ErrMessage carriers, and never the watcher's own fell-behind
// notice.

func TestLoginFailureNotify_gates(t *testing.T) {
	secret := "register failed: SECRET-provider-detail"
	fellBehind := "IPN bus consumer fell behind; closing watch"
	empty := ""
	inUse := ipn.InUseOtherUser
	cases := []struct {
		name string
		cur  string
		n    *ipn.Notify
		want bool
	}{
		{"login failure while starting", "STARTING", &ipn.Notify{ErrMessage: &secret}, true},
		{"login failure while needs login", "NEEDS_LOGIN", &ipn.Notify{ErrMessage: &secret}, true},
		{"connected node keeps its card", "RUNNING", &ipn.Notify{ErrMessage: &secret}, false},
		{"empty message ignored", "STARTING", &ipn.Notify{ErrMessage: &empty}, false},
		{"nil message ignored", "STARTING", &ipn.Notify{}, false},
		{"prefs-save failure is not login", "STARTING", &ipn.Notify{ErrMessage: &secret, Prefs: &ipn.PrefsView{}}, false},
		{"in-use-other-user is non-critical", "STARTING", &ipn.Notify{ErrMessage: &secret, State: &inUse}, false},
		{"fell-behind watcher notice", "STARTING", &ipn.Notify{ErrMessage: &fellBehind}, false},
	}
	for _, c := range cases {
		got := loginFailureNotify(c.cur, c.n, false)
		if got != c.want {
			t.Errorf("%s: loginFailureNotify(%q) = %v, want %v", c.name, c.cur, got, c.want)
		}
	}
	// A brief re-handshake right after RUNNING is transient: suppressed.
	if loginFailureNotify("STARTING", &ipn.Notify{ErrMessage: &secret}, true) {
		t.Errorf("transient re-handshake must not surface the login failure")
	}
	if loginFailureNotify("NEEDS_LOGIN", &ipn.Notify{ErrMessage: &secret}, true) {
		t.Errorf("transient needs-login must not surface the login failure")
	}
}

type captureCallback struct {
	mu      sync.Mutex
	states  []string
	details []string
	logs    []string
}

func (c *captureCallback) OnStateChanged(state, ip, loginURL, detail string) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.states = append(c.states, state)
	c.details = append(c.details, detail)
}

func (c *captureCallback) OnLog(line string) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.logs = append(c.logs, line)
}

func (c *captureCallback) blob() string {
	c.mu.Lock()
	defer c.mu.Unlock()
	var b strings.Builder
	for _, s := range c.states {
		b.WriteString(s)
		b.WriteString("|")
	}
	for _, d := range c.details {
		b.WriteString(d)
		b.WriteString("|")
	}
	for _, l := range c.logs {
		b.WriteString(l)
		b.WriteString("|")
	}
	return b.String()
}

// #1241: plain register HTTP errors never notify ErrMessage; they surface as
// the login-state health warning instead. The warnable's presence flips the
// card to NEEDS_LOGIN, but its text (provider error wording) never leaks.
func TestSurfaceLoginFailure_healthWarningSurfacesWithoutProviderText(t *testing.T) {
	cb := &captureCallback{}
	mu.Lock()
	callback = cb
	runGen = 1
	curState = "STARTING"
	curLoginURL = ""
	curDetail = ""
	loginFailureLast = time.Time{}
	lastRunningAt = time.Time{}
	mu.Unlock()
	defer func() {
		mu.Lock()
		callback = nil
		runGen = 0
		mu.Unlock()
	}()

	secret := "register failed: SECRET-provider-detail"
	st := &health.State{Warnings: map[health.WarnableCode]health.UnhealthyState{
		tsconst.HealthWarnableLoginState: {WarnableCode: tsconst.HealthWarnableLoginState, Text: secret},
	}}
	if !loginHealthWarned(st) {
		t.Fatalf("login-state warning not detected")
	}
	surfaceLoginFailure(1, nil, nil, true)

	mu.Lock()
	state := curState
	detail := curDetail
	mu.Unlock()
	if state != "NEEDS_LOGIN" {
		t.Fatalf("state = %q, want NEEDS_LOGIN", state)
	}
	if detail != "Sign in required" {
		t.Fatalf("detail = %q, want generic", detail)
	}
	blob := cb.blob()
	if strings.Contains(blob, "SECRET") {
		t.Fatalf("provider error text leaked via health warning: %s", blob)
	}
}

// #1241: the surfaced state is the generic NEEDS_LOGIN guided sign-in; the
// provider's error text (and anything secret-shaped inside it) never reaches
// the card detail or the log panel.
func TestSurfaceLoginFailure_surfacesGenericNeedLoginWithoutProviderText(t *testing.T) {
	cb := &captureCallback{}
	mu.Lock()
	callback = cb
	runGen = 1
	curState = "STARTING"
	curLoginURL = ""
	curDetail = ""
	loginFailureLast = time.Time{}
	lastRunningAt = time.Time{}
	mu.Unlock()
	defer func() {
		mu.Lock()
		callback = nil
		runGen = 0
		mu.Unlock()
	}()

	secret := "register failed: SECRET-provider-detail node=evensteven"
	n := &ipn.Notify{ErrMessage: &secret}
	surfaceLoginFailure(1, nil, n, false)

	mu.Lock()
	state := curState
	detail := curDetail
	mu.Unlock()
	if state != "NEEDS_LOGIN" {
		t.Fatalf("state = %q, want NEEDS_LOGIN", state)
	}
	if detail != "Sign in required" {
		t.Fatalf("detail = %q, want generic Sign in required", detail)
	}
	blob := cb.blob()
	if strings.Contains(blob, "SECRET") {
		t.Fatalf("provider error text leaked: %s", blob)
	}
	if strings.Contains(blob, "evensteven") {
		t.Fatalf("notify payload leaked: %s", blob)
	}
	if !strings.Contains(blob, "NEEDS_LOGIN") {
		t.Fatalf("no NEEDS_LOGIN surfaced: %s", blob)
	}
	if !strings.Contains(blob, "login failed") {
		t.Fatalf("no generic log line: %s", blob)
	}
}

// #1241: a control error inside a brief re-handshake right after RUNNING is
// transient: the card must stay on STARTING until the window passes.
func TestSurfaceLoginFailure_transientRehandshakeSuppressed(t *testing.T) {
	cb := &captureCallback{}
	mu.Lock()
	callback = cb
	runGen = 1
	curState = "STARTING"
	lastRunningAt = time.Now()
	mu.Unlock()
	defer func() {
		mu.Lock()
		callback = nil
		runGen = 0
		mu.Unlock()
	}()

	secret := "register failed: SECRET-provider-detail"
	n := &ipn.Notify{ErrMessage: &secret}
	surfaceLoginFailure(1, nil, n, false)

	mu.Lock()
	state := curState
	mu.Unlock()
	if state != "STARTING" {
		t.Fatalf("transient re-handshake flipped card to %q, want STARTING kept", state)
	}
	if strings.Contains(cb.blob(), "NEEDS_LOGIN") {
		t.Fatalf("transient error surfaced as login failure")
	}
}
