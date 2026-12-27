package tsbridge

import (
	"context"
	"crypto/sha256"
	"crypto/x509"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"tailscale.com/client/local"
	"tailscale.com/health"
	"tailscale.com/ipn"
	"tailscale.com/net/netmon"
	"tailscale.com/tsconst"
	"tailscale.com/tsnet"
)

// redactSocksUsername returns key with the SOCKS username field replaced by
// "<redacted>" for logging (issue #52 diagnostics scrubbing): Slice-A
// signaling-only relay keys carry the raw username (per-account profile
// binding), but logs must never expose it. Keys without the
// socks:host:port:user->remote:port shape (e.g. hashed socksturn: keys) pass
// through unchanged.
func redactSocksUsername(key string) string {
	const prefix = "socks:"
	if !strings.HasPrefix(key, prefix) {
		return key
	}
	rest := strings.TrimPrefix(key, prefix)
	// Split at the LAST "->": a username may itself contain "->" or ":".
	arrow := strings.LastIndex(rest, "->")
	if arrow < 0 {
		return key
	}
	left, right := rest[:arrow], rest[arrow:]
	// left = host:port:user... — the username starts after the port colon:
	// second colon for bare hosts, colon after "]:" + port for bracketed.
	userColon := -1
	if strings.HasPrefix(left, "[") {
		if cb := strings.Index(left, "]"); cb >= 0 {
			// left[cb+1:] is ":port:user..."; the user colon follows the
			// port digits after the leading colon.
			rest2 := left[cb+1:]
			if strings.HasPrefix(rest2, ":") {
				if c := strings.Index(rest2[1:], ":"); c >= 0 {
					userColon = cb + 1 + 1 + c
				}
			}
		}
	} else if first := strings.Index(left, ":"); first >= 0 {
		if second := strings.Index(left[first+1:], ":"); second >= 0 {
			userColon = first + 1 + second
		}
	}
	if userColon < 0 {
		return key
	}
	return prefix + left[:userColon+1] + "<redacted>" + right
}

// StatusCallback is implemented on the Android/Kotlin side to receive live Tailscale state updates.
type StatusCallback interface {
	OnStateChanged(state string, ip string, loginURL string, detail string)
	OnLog(line string)
}

// RelayEventCallback receives SOCKS+TURN plugin lifecycle events so the app layer
// can trigger re-INVITE after network handoff or terminate calls fail-closed on
// TURN allocation/refresh loss.
type RelayEventCallback interface {
	OnRelayRebound(key string)
	OnRelayMediaFailed(key string, reason string)
}

// RelayDateFailureCallback receives the async relay-setup TLS certificate-date
// verdict (#1209): the test connection runs off the Ensure* caller's thread, so
// a wrong-date certificate surfaces here as the dedicated clock-skew refusal
// reason (issue #598 semantics) instead of being swallowed until the next
// synchronous probe. code is -2 expired / -3 not yet valid.
type RelayDateFailureCallback interface {
	OnRelaySetupDateFailure(key string, code int)
}

// RelayReadyCallback receives the remote-leg readiness warm-dial success
// (#1209 first-dial follow-up): tsnet can report connected while the peer path
// is still coming up; the warm dial reports here when the relay's remote leg
// answers. Consumers must NOT blindly re-register on it (the first loopback
// connection is already queued on readiness inside the bridge); it exists for
// diagnostics and for a guarded wake if a ladder rung is already pending.
type RelayReadyCallback interface {
	OnRelayReady(key string)
}

type androidIfaceDTO struct {
	Name      string   `json:"name"`
	Index     int      `json:"index"`
	MTU       int      `json:"mtu"`
	Up        bool     `json:"up"`
	Loopback  bool     `json:"loopback"`
	IsDefault bool     `json:"isDefault"`
	Addrs     []string `json:"addrs"`
}

var (
	mu                 sync.Mutex
	ifaceMu            sync.RWMutex
	cachedIfacesJSON   string
	registerNetmonOnce sync.Once
	dateFailureCb      RelayDateFailureCallback
	relayReadyCb       RelayReadyCallback

	server *tsnet.Server
	// Closed when the current server's Start has returned.
	serverStarted chan struct{}
	runCancel     context.CancelFunc
	runGen        uint64
	// relayStopGen increments on every StopAllRelays; Ensure*
	// creations capturing it before probing abort insertion when it
	// changes mid-creation (full teardown raced the probe).
	relayStopGen uint64
	callback     StatusCallback
	relayEventCb RelayEventCallback
	curState     = "STOPPED"
	curIP        = ""
	curLoginURL  = ""
	curDetail    = ""
	relays       = make(map[string]*sipRelayInstance)

	// #366: login-link freshness. loginURLShown is the URL last emitted with
	// NEEDS_LOGIN, loginURLPendingSince when it was first shown this server
	// generation (zeroed again by RUNNING), sawRunningSincePending whether the
	// node reached RUNNING in between, loginURLRefreshedAt the last refresh.
	loginURLShown          string
	loginURLPendingSince   time.Time
	sawRunningSincePending bool
	loginURLRefreshedAt    time.Time
	loginFailureLast       time.Time
	lastRunningAt          time.Time
)

// #1241: set true when tsnet transitions into RUNNING from another state (the
// tunnel itself was rebuilt); gates UDP socket reopening in RebindRelays.
var tunnelRebuilt atomic.Bool

// crlfPingWindow bounds the F kept-leg CRLF ping answer wait (tests override).
var crlfPingWindow = 2 * time.Second

// lossSeenSinceRunning tracks a loss state entered after the last RUNNING
// (guarded by mu; see setStateIfGen saw-loss semantics).
var lossSeenSinceRunning bool

// noteLossLocked records saw-loss bookkeeping under mu (caller holds mu):
// a loss state entered after the last RUNNING arms the next RUNNING entry,
// even across STARTING. Boot-time loss before the first RUNNING does not arm.
func noteLossLocked(prev, state string) {
	loss := state == "ERROR" || state == "STOPPED" || state == "NEEDS_LOGIN"
	if loss && prev == "RUNNING" {
		lossSeenSinceRunning = true
	}
}

// UpdateInterfaces caches the current Android network interfaces JSON pushed from ConnectivityManager
// and injects a netmon link-change event when interfaces change so MagicSock/DERP rebind cleanly.
// Keeping this pushed from Android avoids any Go->Java JNI re-entry from background netmon goroutines.
func UpdateInterfaces(jsonStr string) {
	trimmed := strings.TrimSpace(jsonStr)
	ifaceMu.Lock()
	changed := trimmed != cachedIfacesJSON
	cachedIfacesJSON = trimmed
	ifaceMu.Unlock()

	if changed {
		NotifyNetworkChanged()
	}
}

// NotifyNetworkChanged tells tsnet's internal netmon.Monitor to re-poll interfaces and rebind
// WireGuard/DERP sockets (critical on Android where SELinux blocks netlink route notifications).
func NotifyNetworkChanged() {
	mu.Lock()
	srv := server
	mu.Unlock()
	if srv == nil {
		return
	}
	if sys := srv.Sys(); sys != nil {
		if nm, ok := sys.NetMon.GetOK(); ok && nm != nil {
			nm.InjectEvent()
		}
	}
	// #1241 F overlay: right after a network change, send something small
	// through the tunnel on every kept line immediately (not behind any
	// debounce) so outer-address caches learn the phone moved.
	kickKeptLegPings()
	kickUdpWake()
}

func registerAndroidInterfaceGetter() {
	registerNetmonOnce.Do(func() {
		netmon.RegisterInterfaceGetter(func() ([]netmon.Interface, error) {
			ifaceMu.RLock()
			raw := cachedIfacesJSON
			ifaceMu.RUnlock()

			var dtos []androidIfaceDTO
			if raw != "" {
				_ = json.Unmarshal([]byte(raw), &dtos)
			}

			out := make([]netmon.Interface, 0, len(dtos)+1)
			for i, d := range dtos {
				name := strings.TrimSpace(d.Name)
				if name == "" {
					continue
				}
				idx := d.Index
				if idx <= 0 {
					idx = i + 1
				}
				mtu := d.MTU
				if mtu <= 0 {
					mtu = 1500
				}
				flags := net.FlagMulticast | net.FlagBroadcast
				if d.Up {
					flags |= net.FlagUp | net.FlagRunning
				}
				if d.Loopback {
					flags |= net.FlagLoopback
				}
				// IMPORTANT: Always allocate a non-nil slice so netmon.Interface.Addrs()
				// NEVER falls back to net.Interface.Addrs() (which fails with netlinkrib on Android 11+).
				addrs := make([]net.Addr, 0, len(d.Addrs))
				for _, cidr := range d.Addrs {
					trimmed := strings.TrimSpace(cidr)
					if trimmed == "" {
						continue
					}
					ip, ipNet, err := net.ParseCIDR(trimmed)
					if err != nil {
						if parsed := net.ParseIP(trimmed); parsed != nil {
							bits := 32
							if parsed.To4() == nil {
								bits = 128
							}
							addrs = append(addrs, &net.IPNet{IP: parsed, Mask: net.CIDRMask(bits, bits)})
						}
						continue
					}
					addrs = append(addrs, &net.IPNet{IP: ip, Mask: ipNet.Mask})
				}
				if d.IsDefault {
					setAndroidDefaultRouteInterface(name)
				}
				out = append(out, netmon.Interface{
					Interface: &net.Interface{
						Index: idx,
						MTU:   mtu,
						Name:  name,
						Flags: flags,
					},
					AltAddrs: addrs,
				})
			}

			// Always ensure loopback exists so netmon never sees an empty table
			hasLoopback := false
			for _, iface := range out {
				if iface.IsLoopback() {
					hasLoopback = true
					break
				}
			}
			if !hasLoopback {
				out = append(out, netmon.Interface{
					Interface: &net.Interface{
						Index: len(out) + 1,
						MTU:   65536,
						Name:  "lo",
						Flags: net.FlagUp | net.FlagLoopback | net.FlagRunning,
					},
					AltAddrs: []net.Addr{
						&net.IPNet{IP: net.IPv4(127, 0, 0, 1), Mask: net.CIDRMask(8, 32)},
					},
				})
			}

			return out, nil
		})
	})
}

// Start boots an embedded userspace Tailscale node (tsnet) without touching Android's VpnService.
// authKey and controlURL are optional (leave controlURL empty for official Tailscale, or pass Headscale URL).
func Start(stateDir, hostname, authKey, controlURL string, cb StatusCallback) error {
	registerAndroidInterfaceGetter()

	mu.Lock()
	if server != nil {
		callback = cb
		mu.Unlock()
		emitState()
		return nil
	}
	runGen++
	myGen := runGen
	loginURLShown = ""
	loginURLPendingSince = time.Time{}
	sawRunningSincePending = false
	loginURLRefreshedAt = time.Time{}
	loginFailureLast = time.Time{}
	lastRunningAt = time.Time{}
	callback = cb
	curState = "STARTING"
	curIP = ""
	curLoginURL = ""
	curDetail = ""

	h := strings.TrimSpace(hostname)
	if h == "" {
		h = "evensteven"
	}

	srv := &tsnet.Server{
		Hostname:   h,
		Dir:        stateDir,
		AuthKey:    strings.TrimSpace(authKey),
		ControlURL: strings.TrimSpace(controlURL),
		Logf: func(format string, args ...any) {
			// Silence verbose internal tsnet logs
		},
		UserLogf: func(format string, args ...any) {
			// Silence stdout prints on Android
		},
	}

	ctx, cancel := context.WithCancel(context.Background())
	server = srv
	started := make(chan struct{})
	serverStarted = started
	runCancel = cancel
	mu.Unlock()

	// #366: with the callback current, quarantine an unreadable node state so
	// this start reaches a fresh NEEDS_LOGIN guided sign-in instead of a
	// permanent ERROR retry loop (Tailscale FileStore fails Start on it).
	quarantineUnreadableNodeState(stateDir)

	emitState()
	emitLog("Starting embedded userspace Tailscale (tsnet)...")

	go runServerLoop(ctx, srv, myGen, started)
	return nil
}

// nodeStateFileName is Tailscale's FileStore state file inside the state dir
// (tsnet writes <stateDir>/tailscaled.state).
const nodeStateFileName = "tailscaled.state"

// #366 login-link freshness windows: how often the pending-URL refresh loop
// wakes, how long a login URL may sit uncompleted before it is refreshed, and
// the minimum gap between refreshes (control re-issues an expired link as
// BrowseToURL; a still-valid one is simply re-notified).
const (
	loginURLRefreshTick   = 15 * time.Second
	loginURLRefreshMinAge = 45 * time.Second
	loginURLRefreshMinGap = 45 * time.Second
)

// quarantineUnreadableNodeState moves an unreadable node state aside before a
// start (#366): Tailscale's FileStore fails the whole tsnet.Server.Start on a
// state file it cannot load, which left switching built-in Tailscale on in a
// permanent ERROR retry loop - no guided sign-in until a logout cleared the
// directory by hand. A file the node cannot load is useless to it anyway;
// renaming it aside (never deleting it, never logging its content) lets the
// start proceed as a fresh node and reach the NEEDS_LOGIN guided sign-in.
//
// A 0-byte file is quarantined too, not left alone: at pinned tailscale.com
// v1.106.3 store.New runs its TPM-migration probe (ipn/store/stores.go
// maybeMigrateLocalStateFile) before NewFileStore's empty-file handling, and
// the probe unmarshals the file and fails on empty JSON ("unexpected end of
// JSON input"), dead-ending Start in ERROR exactly like corrupt JSON. Only a
// file that is absent is left alone; the empty-JSON probe against the module
// cache confirmed store.New's error before and after this quarantine.
func quarantineUnreadableNodeState(stateDir string) {
	if stateDir == "" {
		return
	}
	f := filepath.Join(stateDir, nodeStateFileName)
	bs, err := os.ReadFile(f)
	if err != nil {
		if os.IsNotExist(err) {
			return
		}
		renameNodeStateAside(f)
		return
	}
	if len(bs) == 0 {
		// #366 E1: not "missing" to Tailscale at v1.106.3 - store.New's
		// TPM-migration probe fails on empty JSON before NewFileStore would
		// treat the file as absent, so this start must not hand it over.
		renameNodeStateAside(f)
		return
	}
	var object map[string]any
	if err := json.Unmarshal(bs, &object); err != nil {
		renameNodeStateAside(f)
		return
	}
	var cache map[ipn.StateKey][]byte
	if err := json.Unmarshal(bs, &cache); err != nil {
		renameNodeStateAside(f)
	}
}

// renameNodeStateAside renames [f] to a .corrupt-<timestamp> sibling so the
// operator can still find it; the content is never logged or read back.
func renameNodeStateAside(f string) {
	aside := f + ".corrupt-" + strconv.FormatInt(time.Now().UnixNano(), 10)
	_ = os.Rename(f, aside)
	emitLog("node state unreadable, moved aside before start")
}

func runServerLoop(ctx context.Context, srv *tsnet.Server, myGen uint64, started chan struct{}) {
	defer func() {
		if r := recover(); r != nil {
			failServer(srv, myGen, fmt.Sprintf("internal panic: %v", r))
		}
	}()

	err := srv.Start()
	close(started)
	if err != nil {
		failServer(srv, myGen, err.Error())
		return
	}

	lc, err := srv.LocalClient()
	if err != nil {
		failServer(srv, myGen, err.Error())
		return
	}

	// Watch Tailscale IPN bus for interactive BrowseToURL login & Running IPv4 state.
	// Retry transient WatchIPNBus disconnects (e.g. Doze suspend / local pipe hiccup) instead of
	// tearing down the whole tsnet.Server on the first error.
	const maxConsecutiveWatchErrors = 5
	consecutiveErrors := 0
	backoff := time.Second

	// #366: while the node sits in NEEDS_LOGIN with a pending login URL, keep
	// asking control for a fresh one so an expired link is replaced in the
	// guided sign-in without leaving the screen or restarting the node.
	refreshStop := make(chan struct{})
	defer close(refreshStop)
	go loginURLRefreshLoop(ctx, lc, myGen, refreshStop)

	for {
		if ctx.Err() != nil || !isCurrentGen(myGen) {
			return
		}

		watcher, err := lc.WatchIPNBus(ctx, ipn.NotifyInitialState)
		if err != nil {
			if ctx.Err() != nil || !isCurrentGen(myGen) {
				return
			}
			consecutiveErrors++
			emitLog(fmt.Sprintf("WatchIPNBus error (%d/%d): %v", consecutiveErrors, maxConsecutiveWatchErrors, err))
			if consecutiveErrors >= maxConsecutiveWatchErrors {
				failServer(srv, myGen, err.Error())
				return
			}
			select {
			case <-ctx.Done():
				return
			case <-time.After(backoff):
			}
			if backoff < 15*time.Second {
				backoff *= 2
			}
			continue
		}

		watchErr := func() error {
			defer watcher.Close()
			for {
				n, err := watcher.Next()
				if err != nil {
					return err
				}
				if !isCurrentGen(myGen) {
					return context.Canceled
				}
				consecutiveErrors = 0
				backoff = time.Second

				if n.BrowseToURL != nil && *n.BrowseToURL != "" {
					url := *n.BrowseToURL
					setStateIfGen(myGen, "NEEDS_LOGIN", "", url, "Sign in to Tailscale in browser")
					recordShownLoginURL(url)
					emitLog("Tailscale login required")
				}

				if n.State != nil {
					switch *n.State {
					case ipn.NeedsLogin:
						mu.Lock()
						loginURL := curLoginURL
						mu.Unlock()
						if loginURL == "" {
							if st, err := lc.Status(ctx); err == nil && st != nil && st.AuthURL != "" {
								loginURL = st.AuthURL
							}
						}
						if loginURL != "" {
							recordShownLoginURL(loginURL)
						}
						// #366: a NeedsLogin without a usable URL must still reach the
						// guided sign-in. Ask for one whatever auth key is configured:
						// an expired or spent key already failed its own login, so
						// interactive is the recovery, not a second dead end (tsnet's
						// own startup does the same regardless of AuthKey). #783: a
						// node removed from the tailnet lands here without a URL; ask
						// for one, it arrives as BrowseToURL. A URL that has sat
						// uncompleted is refreshed (debounced) so an expired login
						// link is replaced while the screen is open.
						if loginURL == "" || needsLoginURLRefresh() {
							_ = lc.StartLoginInteractive(ctx)
						}
						setStateIfGen(myGen, "NEEDS_LOGIN", "", loginURL, "Sign in required")
					case ipn.NeedsMachineAuth:
						// #366: surface device approval pending instead of leaving the UI
						// stuck on a stale STARTING spinner: the node registered but the
						// admin must approve the device; browser sign-in cannot finish it.
						mu.Lock()
						curLoginURL = ""
						mu.Unlock()
						setStateIfGen(myGen, "NEEDS_LOGIN", "", "", "Device approval pending")
						emitLog("Tailscale device approval pending")
					case ipn.Starting:
						// #1241: a watcher re-establishment re-delivers the initial
						// Starting state over a surfaced login failure; keep the
						// NEEDS_LOGIN card (and its recovery doors) instead of
						// regressing to the stuck spinner.
						if !surfacedLoginFailure() {
							setStateIfGen(myGen, "STARTING", "", "", "Connecting to Tailnet...")
						}
					case ipn.Running:
						ip := fetchTailscaleIPv4(ctx, srv)
						setStateIfGen(myGen, "RUNNING", ip, "", "Connected (userspace, no VPN slot)")
						noteLoginURLProgress()
						emitLog("Tailscale userspace connected: " + ip)
					case ipn.Stopped:
						setStateIfGen(myGen, "STOPPED", "", "", "")
					}
				}

				// #1241: a rejected login never moves ipn.State (the controlclient
				// keeps retrying in the background) and reaches us only as
				// ipn.Notify.ErrMessage (vizerror control errors) or as the
				// login-state health warning (plain register HTTP errors), which
				// left the card stuck on STARTING ("Connecting to Tailnet...")
				// forever. Surface either as the NEEDS_LOGIN guided sign-in
				// instead. The provider's error text is never echoed anywhere
				// user-visible (card detail, log panel); only the generic
				// recovery state reaches the UI.
				if n.ErrMessage != nil && *n.ErrMessage != "" {
					surfaceLoginFailure(myGen, lc, &n, false)
				}
				if n.Health != nil && loginHealthWarned(n.Health) {
					surfaceLoginFailure(myGen, lc, nil, true)
				}
			}
		}()

		if watchErr != nil {
			if ctx.Err() != nil || !isCurrentGen(myGen) {
				return
			}
			consecutiveErrors++
			emitLog(fmt.Sprintf("IPN bus stream interrupted (%d/%d): %v", consecutiveErrors, maxConsecutiveWatchErrors, watchErr))
			if consecutiveErrors >= maxConsecutiveWatchErrors {
				failServer(srv, myGen, watchErr.Error())
				return
			}
			select {
			case <-ctx.Done():
				return
			case <-time.After(backoff):
			}
			if backoff < 15*time.Second {
				backoff *= 2
			}
		}
	}
}

// surfacedLoginFailure reports whether this server generation already surfaced
// a login failure as NEEDS_LOGIN (#1241): a watcher re-establishment re-delivers
// the initial Starting state right after a reconnect; the card must keep the
// NEEDS_LOGIN recovery doors instead of regressing to the stuck spinner.
func surfacedLoginFailure() bool {
	mu.Lock()
	defer mu.Unlock()
	return curState == "NEEDS_LOGIN" && !loginFailureLast.IsZero()
}

// loginHealthWarned reports whether the health state carries the login-state
// warning: the last login attempt errored (plain register HTTP errors never
// notify ErrMessage). Only the warnable's presence is read; its text (provider
// error wording) is never passed on.
func loginHealthWarned(st *health.State) bool {
	if st == nil || st.Warnings == nil {
		return false
	}
	_, ok := st.Warnings[tsconst.HealthWarnableLoginState]
	return ok
}

// loginFailureNotify reports whether n is a control-plane login failure that
// must surface as NEEDS_LOGIN instead of leaving the card stuck on STARTING.
//
// A controlclient status error arrives exactly as ipn.Notify{ErrMessage} with
// every other field zero (ipnlocal.setControlClientStatusLocked); ipn.State
// stays Starting while the client retries. Other ErrMessage carriers must not
// flip the card: Prefs-save failures carry Prefs, InUseOtherUser is documented
// non-critical ("just contains the details"), and a lagging watcher is closed
// right after its fell-behind notice. A node already RUNNING keeps its card:
// an error there is transient or advisory, not a failed login — and so is one
// inside a brief re-handshake right after RUNNING (roam/Doze wake), which the
// app already debounces for TRANSIENT_GRACE; only a failure that outlives that
// window (or a boot that never reached RUNNING) is a failed connection.
func loginFailureNotify(curState string, n *ipn.Notify, transientWindow bool) bool {
	if n.ErrMessage == nil || *n.ErrMessage == "" {
		return false
	}
	if curState == "RUNNING" {
		return false
	}
	if curState == "ERROR" || curState == "STOPPED" {
		// ERROR arms the auto-reconnect ladder and STOPPED is shut down:
		// neither is a stuck-Connecting card to recover.
		return false
	}
	if transientWindow {
		return false
	}
	if n.Prefs != nil {
		return false
	}
	if n.State != nil && *n.State == ipn.InUseOtherUser {
		return false
	}
	if *n.ErrMessage == "IPN bus consumer fell behind; closing watch" {
		return false
	}
	return true
}

// transientRehandshake reports whether the node left RUNNING only moments ago:
// a roam or Doze wake re-handshake whose control error is transient, not a
// failed login. The window mirrors the app's TRANSIENT_GRACE_MS debounce so a
// brief STARTING blip never fails the card.
func transientRehandshake(curState string) bool {
	if curState != "STARTING" && curState != "NEEDS_LOGIN" {
		return false
	}
	mu.Lock()
	defer mu.Unlock()
	return time.Since(lastRunningAt) < 8*time.Second
}

// surfaceLoginFailure turns a rejected login into the NEEDS_LOGIN guided
// sign-in (#1241): the same recovery the ipn.NeedsLogin watch case performs
// (recover or re-ask for the login URL, then the generic "Sign in required"
// state), so Logout, the guided Sign in and Ask-new-sign-in-address are all
// reachable while the client retries. The provider's error text is never
// passed on: [detail] stays generic and the log line names the failure class
// only, so no provider error text or credential can leak into the UI.
//
// Repeated retries re-notify ErrMessage on every backoff rung; once the card
// already shows NEEDS_LOGIN the re-notify is swallowed inside the refresh gap
// so the UI (and the log panel) is not spammed.
func surfaceLoginFailure(myGen uint64, lc *local.Client, n *ipn.Notify, healthWarn bool) {
	mu.Lock()
	cur := curState
	loginURL := curLoginURL
	repeat := cur == "NEEDS_LOGIN" && time.Since(loginFailureLast) < loginURLRefreshMinGap
	mu.Unlock()
	if healthWarn {
		if cur == "RUNNING" || cur == "ERROR" || cur == "STOPPED" || transientRehandshake(cur) || repeat {
			return
		}
	} else if !loginFailureNotify(cur, n, transientRehandshake(cur)) {
		return
	}
	if repeat {
		return
	}
	if loginURL == "" && lc != nil {
		if st, err := lc.Status(context.Background()); err == nil && st != nil && st.AuthURL != "" {
			loginURL = st.AuthURL
		}
	}
	if loginURL != "" {
		recordShownLoginURL(loginURL)
	}
	// Interactive is the recovery whatever auth key is configured (#366):
	// the key already failed its own login, and re-asking is debounced by
	// loginURLRefreshMinGap so repeated retries do not spam control.
	if loginURL == "" || needsLoginURLRefresh() {
		if lc != nil {
			_ = lc.StartLoginInteractive(context.Background())
		}
	}
	setStateIfGen(myGen, "NEEDS_LOGIN", "", loginURL, "Sign in required")
	emitLog("Tailscale login failed; sign in to continue")
	mu.Lock()
	loginFailureLast = time.Now()
	mu.Unlock()
}

func isCurrentGen(gen uint64) bool {
	mu.Lock()
	defer mu.Unlock()
	return runGen == gen
}

// stopHooksLocked run (with mu held) whenever the server stops or fails.
// Optional, build-tagged files add to it from init.
var stopHooksLocked []func()

func runStopHooksLocked() {
	for _, stop := range stopHooksLocked {
		stop()
	}
}

// recordShownLoginURL tracks the login URL last emitted with NEEDS_LOGIN (#366):
// a fresh URL (different from the one already shown) restarts the freshness
// window so the guided sign-in is not refreshed the moment it appears; the
// same URL re-notified keeps the original issue time so an expired link is
// still replaced while the screen stays open.
func recordShownLoginURL(url string) {
	mu.Lock()
	defer mu.Unlock()
	if url == loginURLShown {
		return
	}
	loginURLShown = url
	loginURLPendingSince = time.Now()
	sawRunningSincePending = false
	loginURLRefreshedAt = time.Now()
}

// noteLoginURLProgress marks the node reaching RUNNING while a login URL is
// pending (#366): the URL did its job or the node re-authenticated, so the
// freshness window closes until a new URL is shown.
func noteLoginURLProgress() {
	mu.Lock()
	defer mu.Unlock()
	sawRunningSincePending = true
	loginURLPendingSince = time.Time{}
}

// needsLoginURLRefresh reports whether the pending login URL has sat uncompleted
// long enough (and long enough since the last refresh) to ask control for a
// fresh one (#366): an expired login link must not dead-end the guided sign-in.
// The caller holds no mu; the refresh stamp is consumed here, once per window.
func needsLoginURLRefresh() bool {
	mu.Lock()
	defer mu.Unlock()
	if loginURLPendingSince.IsZero() || sawRunningSincePending {
		return false
	}
	if time.Since(loginURLPendingSince) < loginURLRefreshMinAge {
		return false
	}
	if time.Since(loginURLRefreshedAt) < loginURLRefreshMinGap {
		return false
	}
	loginURLRefreshedAt = time.Now()
	return true
}

// loginURLRefreshLoop asks control for a fresh login URL while the node sits in
// NEEDS_LOGIN with a pending URL (#366): control re-issues an expired link as
// BrowseToURL, which replaces the stale link in the guided sign-in without
// leaving the screen or restarting anything.
func loginURLRefreshLoop(ctx context.Context, lc *local.Client, myGen uint64, stop <-chan struct{}) {
	t := time.NewTicker(loginURLRefreshTick)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-stop:
			return
		case <-t.C:
		}
		if !isCurrentGen(myGen) {
			return
		}
		mu.Lock()
		stale := curState == "NEEDS_LOGIN" && curLoginURL != "" &&
			!loginURLPendingSince.IsZero() && !sawRunningSincePending &&
			time.Since(loginURLPendingSince) > loginURLRefreshMinAge
		mu.Unlock()
		if stale && needsLoginURLRefresh() {
			_ = lc.StartLoginInteractive(ctx)
		}
	}
}
func failServer(srv *tsnet.Server, myGen uint64, errMsg string) {
	mu.Lock()
	if runGen != myGen {
		mu.Unlock()
		return
	}
	if server == srv {
		server = nil
		if runCancel != nil {
			runCancel()
			runCancel = nil
		}
	}
	for k, r := range relays {
		r.close()
		delete(relays, k)
	}
	runStopHooksLocked()
	prev := curState
	noteLossLocked(prev, "ERROR")
	curState = "ERROR"
	curIP = ""
	curLoginURL = ""
	curDetail = errMsg
	cb := callback
	mu.Unlock()

	_ = srv.Close()
	if cb != nil {
		cb.OnStateChanged("ERROR", "", "", errMsg)
		cb.OnLog("tsnet error: " + errMsg)
	}
}

func fetchTailscaleIPv4(ctx context.Context, srv *tsnet.Server) string {
	lc, err := srv.LocalClient()
	if err != nil {
		return ""
	}
	st, err := lc.Status(ctx)
	if err != nil || st == nil {
		return ""
	}
	for _, addr := range st.TailscaleIPs {
		if addr.Is4() {
			return addr.String()
		}
	}
	return ""
}

// Stop shuts down the embedded tsnet node and its tailnet relays.
// SOCKS5+TURN relays are preserved (independent of tsnet); use
// StopAllRelays for a full teardown including TURN relays.
func Stop() {
	mu.Lock()
	runGen++
	cancel := runCancel
	srv := server
	started := serverStarted
	runCancel = nil
	server = nil
	for k, r := range relays {
		// SOCKS5+TURN relays are independent of the tsnet node
		// (#501 review): stopping/logging out the embedded tailnet
		// must not destroy active TURN calls. They close only via
		// StopAllRelays (explicit full teardown) or relay resume.
		if r.transport == "SOCKS5TURN" {
			continue
		}
		r.close()
		delete(relays, k)
	}
	runStopHooksLocked()
	prev := curState
	noteLossLocked(prev, "STOPPED")
	curState = "STOPPED"
	curIP = ""
	curLoginURL = ""
	curDetail = ""
	mu.Unlock()

	if cancel != nil {
		cancel()
	}
	if srv != nil {
		// A node closed while it is still starting would live on and could write its
		// state file later, over a state restored from a backup (#783).
		select {
		case <-started:
		case <-time.After(15 * time.Second):
			emitLog("Embedded Tailscale was still starting when stopped")
		}
		_ = srv.Close()
	}
	emitState()
	emitLog("Embedded Tailscale stopped")
}

// Logout logs out the current Tailscale node and stops tsnet.
func Logout() {
	mu.Lock()
	srv := server
	mu.Unlock()

	if srv != nil {
		if lc, err := srv.LocalClient(); err == nil {
			_ = lc.Logout(context.Background())
		}
	}
	Stop()
}

// EnsureSipRelay opens (or reuses) a local loopback SIP+RTP relay on 127.0.0.1:<port>
// forwarding traffic to remoteHost:remotePort inside the embedded Tailnet.
// Returns the local port (> 0), -2/-3 when the remote TLS setup failed
// on a certificate date error (expired / not yet valid — see
// relayTLSDateFailureCode; issue #598 parity with the SOCKS legs,
// #625), -4 when the remote certificate is not trusted (#1116, see
// relayTLSSetupFailureCode), or -1 if Tailscale is not running or relay
// creation fails otherwise (fail-closed: callers must refuse
// registration).
//
// #1209: the caller (main thread) NEVER waits for network here. The TLS
// test connection (certificate probe) runs off-thread; this call
// returns the port immediately so registration proceeds without waiting
// for the test. A wrong-date verdict still surfaces fail-closed: once
// the async test completes it is cached on the relay, a later EnsureSipRelay
// returns -2/-3 without waiting (no network), and RelayDateFailureCallback
// fires so the app renders the dedicated clock-skew refusal (issue #598
// semantics preserved). A certificate-not-trusted verdict (-4, #1116)
// rides the same cached-code + callback path. A test still in flight
// returns the port tentatively; non-cert test failures stay lazy
// exactly as before.
//
// For TLS transport the bridge terminates TLS: liblinphone speaks plaintext
// to the loopback leg and the bridge dials the remote with verified TLS
// (issue #377). caCertPath, when non-empty, is a PEM CA bundle used as the
// root pool for that leg (e.g. the staged lab CA); an unreadable or
// unparsable file fails relay creation closed — never insecure fallback.
// Empty means system roots.
func EnsureSipRelay(remoteHost string, remotePort int, transport string, caCertPath string) int {
	mu.Lock()
	srv := server
	state := curState
	mu.Unlock()

	if srv == nil || (state != "RUNNING" && state != "STARTING") {
		return -1
	}

	t := strings.ToUpper(strings.TrimSpace(transport))
	if t != "TCP" && t != "TLS" {
		t = "UDP"
	}
	key := fmt.Sprintf("%s:%d:%s", strings.ToLower(strings.TrimSpace(remoteHost)), remotePort, t)

	// Double-checked insertion, mirroring EnsureSocksRelay: capture
	// the run/stop generations before creation and re-check them under
	// mu at insertion below. The TLS test connection (#1209) never runs
	// on this thread: it is kicked off-thread, coalesced single-flight,
	// and its completion is discarded when the captured generations moved
	// (stop/start/StopAllRelays raced the test).
	mu.Lock()
	capturedRunGen, capturedStopGen := runGen, relayStopGen
	if existing, ok := relays[key]; ok {
		port := existing.localPort
		mu.Unlock()
		dateBad := false
		var cachedCode int
		if t == "TLS" {
			// #598 residual reuse test: creation-time probes classify
			// cert-date failures at relay creation, but this fast path
			// returns the existing port unconditionally — a certificate
			// rotated expired on a live reused relay must still surface.
			// The test connection runs OFF this thread (#1209): the
			// verdict already cached by an earlier async test is read
			// first so THIS call returns fail-closed without any network
			// wait, exactly like the synchronous probe did; the async
			// retest (coalesced while one is in flight) is kicked after,
			// preserving retest-on-each-call off the caller's thread.
			// Issue #1116: a certificate-not-trusted verdict (-4) is
			// cached and surfaced exactly like the date codes (-2/-3).
			existing.dateMu.Lock()
			done, code := existing.dateProbeDone, existing.dateCode
			existing.dateMu.Unlock()
			dateBad = done && (code == -2 || code == -3 || code == -4)
			cachedCode = code
			kickAsyncDateProbe(existing, capturedRunGen, capturedStopGen)
		}
		mu.Lock()
		if relays[key] != existing {
			// StopAllRelays raced the fast path: fail closed.
			mu.Unlock()
			return -1
		}
		mu.Unlock()
		if dateBad {
			return cachedCode
		}
		return port
	}
	mu.Unlock()

	if state != "RUNNING" {
		return -1
	}

	tlsRootCAs, err := loadSipRelayCAPool(caCertPath, t == "TLS", key)
	if err != nil {
		return -1
	}

	inst, err := startSipRelay(context.Background(), srv, GetTailscaleIP, strings.TrimSpace(remoteHost), remotePort, t, tlsRootCAs)
	if err != nil {
		emitLog("SIP relay error for " + key + ": " + err.Error())
		// Creation still fails closed on listen/setup errors; the TLS
		// certificate test connection (#1209) is async and never
		// reaches here — its verdict arrives via RelayDateFailureCallback
		// and the cached code on later Ensure calls. The setup
		// classifier keeps the date codes (-2/-3) and also maps a
		// certificate-not-trusted failure to -4 (issue #1116) if one
		// ever reaches creation — same contract as EnsureSocks*.
		return relayTLSSetupFailureCode(err)
	}

	mu.Lock()
	if runGen != capturedRunGen || relayStopGen != capturedStopGen || server == nil {
		// Stop/StopAllRelays raced creation: do not resurrect.
		mu.Unlock()
		inst.close()
		return -1
	}
	if existing, ok := relays[key]; ok {
		port := existing.localPort
		mu.Unlock()
		inst.close()
		dateBad := false
		var cachedCode int
		if t == "TLS" {
			// Reuse test of the winner (same as the fast path above):
			// cached verdict read first (fail-closed without waiting),
			// async retest kicked after, off-thread and coalesced.
			// A trust-bad verdict (-4, issue #1116) surfaces exactly
			// like the date codes (-2/-3).
			existing.dateMu.Lock()
			done, code := existing.dateProbeDone, existing.dateCode
			existing.dateMu.Unlock()
			dateBad = done && (code == -2 || code == -3 || code == -4)
			cachedCode = code
			kickAsyncDateProbe(existing, capturedRunGen, capturedStopGen)
		}
		mu.Lock()
		if relays[key] != existing {
			// StopAllRelays raced the reuse test: fail closed.
			mu.Unlock()
			return -1
		}
		mu.Unlock()
		if dateBad {
			return cachedCode
		}
		return port
	}
	relays[key] = inst
	port := inst.localPort
	mu.Unlock()

	if t == "TLS" {
		// #1209 creation test connection: off-thread, never on the caller's
		// thread; wrong-date verdict cached + emitted when it completes.
		kickAsyncDateProbe(inst, capturedRunGen, capturedStopGen)
	}

	emitLog(fmt.Sprintf("Tailnet SIP relay ready: 127.0.0.1:%d -> %s (%s)", port, remoteHost, t))
	return port
}

// SipRelayToken returns the auth token for a tailnet SIP relay and
// arms its first-frame gate (issue #491). Empty when no such relay
// exists. The token is a credential: callers must not log it.
func SipRelayToken(remoteHost string, remotePort int, transport string) string {
	t := strings.ToUpper(strings.TrimSpace(transport))
	if t != "TCP" && t != "TLS" {
		t = "UDP"
	}
	key := fmt.Sprintf("%s:%d:%s", strings.ToLower(strings.TrimSpace(remoteHost)), remotePort, t)
	mu.Lock()
	inst, ok := relays[key]
	mu.Unlock()
	if !ok {
		return ""
	}
	return inst.relayToken()
}

// SocksRelayToken returns the auth token for a SOCKS SIP relay and
// arms its first-frame gate (issue #491). Empty when no such relay
// exists. The token is a credential: callers must not log it.
func SocksRelayToken(proxyHost string, proxyPort int, proxyUser string, proxyTls bool, remoteHost string, remotePort int) string {
	key := fmt.Sprintf("socks:%s:%d:%s->%s:%d", strings.TrimSpace(proxyHost), proxyPort, proxyUser, strings.TrimSpace(remoteHost), remotePort)
	if proxyTls {
		// Mirror EnsureSocksRelay: TLS-wrapped legs are distinct relays.
		key += "+tls"
	}
	mu.Lock()
	inst, ok := relays[key]
	mu.Unlock()
	if !ok {
		return ""
	}
	return inst.relayToken()
}

// SocksTurnRelayToken returns the auth token for a SOCKS+TURN relay and
// arms its first-frame gate (issue #491). Empty when no such relay
// exists. The token is a credential: callers must not log it.
func SocksTurnRelayToken(proxyHost string, proxyPort int, proxyUser string, proxyTls bool, remoteHost string, remotePort int, turnHost string, turnPort int, turnTransport string) string {
	tt, ok := normalizeTurnTransport(turnTransport)
	if !ok {
		return ""
	}
	userTag := "anon"
	if proxyUser != "" {
		uh := sha256.Sum256([]byte(proxyUser))
		userTag = hex.EncodeToString(uh[:4])
	}
	key := fmt.Sprintf("socksturn:%s:%d:%t:%s->%s:%d/turn:%s:%d:%s",
		strings.TrimSpace(proxyHost), proxyPort, proxyTls, userTag, strings.TrimSpace(remoteHost), remotePort, strings.TrimSpace(turnHost), turnPort, tt)
	mu.Lock()
	inst, ok := relays[key]
	mu.Unlock()
	if !ok {
		return ""
	}
	return inst.relayToken()
}

// loadSipRelayCAPool builds the root pool for a TLS relay leg from an
// optional PEM CA bundle layered on top of the platform system roots so
// staging sip-lab-ca.pem never breaks verification of public TLS servers
// (voip.ms, Cloudflare/Metered TURN, Let's Encrypt). Empty path (or
// non-TLS transport) yields nil (system roots). Unreadable/unparsable
// files fail closed with a log and a non-nil error — never insecure fallback.
func loadSipRelayCAPool(caCertPath string, tlsTransport bool, key string) (*x509.CertPool, error) {
	if !tlsTransport || strings.TrimSpace(caCertPath) == "" {
		return nil, nil
	}
	pem, err := os.ReadFile(strings.TrimSpace(caCertPath))
	if err != nil {
		emitLog("SIP relay CA file unreadable for " + redactSocksUsername(key) + ": " + err.Error())
		return nil, err
	}
	pool, err := x509.SystemCertPool()
	if err != nil || pool == nil {
		pool = x509.NewCertPool()
	}
	if !pool.AppendCertsFromPEM(pem) {
		emitLog("SIP relay CA file contains no certificates for " + redactSocksUsername(key))
		return nil, fmt.Errorf("CA file contains no certificates")
	}
	return pool, nil
}

// SetRelayEventCallback installs the callback notified when a SOCKS+TURN relay
// rebinds after a network change or fails mid-call. Passing nil clears it.
func SetRelayEventCallback(cb RelayEventCallback) {
	mu.Lock()
	relayEventCb = cb
	mu.Unlock()
}

func emitRelayRebound(key string) {
	mu.Lock()
	cb := relayEventCb
	mu.Unlock()
	if cb != nil {
		cb.OnRelayRebound(key)
	}
}

func emitRelayMediaFailed(key, reason string) {
	mu.Lock()
	cb := relayEventCb
	mu.Unlock()
	if cb != nil {
		cb.OnRelayMediaFailed(key, reason)
	}
}

// SetRelayDateFailureCallback installs the callback notified when an async
// relay-setup TLS certificate-date test connection (#1209) completes with a
// wrong-date verdict. Passing nil clears it.
func SetRelayDateFailureCallback(cb RelayDateFailureCallback) {
	mu.Lock()
	dateFailureCb = cb
	mu.Unlock()
}

func emitRelayDateFailure(key string, code int) {
	mu.Lock()
	cb := dateFailureCb
	mu.Unlock()
	if cb != nil {
		cb.OnRelaySetupDateFailure(key, code)
	}
}

// SetRelayReadyCallback installs the callback notified when a relay's remote
// leg warm dial succeeds. Passing nil clears it.
func SetRelayReadyCallback(cb RelayReadyCallback) {
	mu.Lock()
	relayReadyCb = cb
	mu.Unlock()
}

func emitRelayReady(key string) {
	mu.Lock()
	cb := relayReadyCb
	mu.Unlock()
	if cb != nil {
		cb.OnRelayReady(key)
	}
}

// relayTLSDateFailureCode maps a relay-setup TLS dial failure to the
// Ensure* return code (issue #625 Go leg): -2 = peer certificate
// expired, -3 = peer certificate not yet valid, -1 = anything else —
// including a mixed expired+not-yet-valid marker verdict with no time
// discriminator, mirror-Kotlin contract (classifyText returns null
// there: stay generic rather than guessing the skew side).
// Classification only — verification is unchanged and still fails
// closed; the codes let Kotlin render the dedicated clock-skew reason
// (CertDateClockSkew) instead of a bare unavailable error. The typed
// x509 error is preferred; text fallback mirrors classifyText marker
// shapes, with the discriminating "is after"/"is before" phrases
// checked before the generic expired/not-yet-valid markers (Go's
// combined verdict carries both phrases).
func relayTLSDateFailureCode(err error) int {
	if err == nil {
		return -1
	}
	var certErr x509.CertificateInvalidError
	if errors.As(err, &certErr) {
		// Portable across Go versions (no Expired field dependency):
		// the Detail phrase discriminates expired vs not-yet-valid.
		switch {
		case strings.Contains(certErr.Detail, "is after"):
			return -2
		case strings.Contains(certErr.Detail, "is before"):
			return -3
		}
	}
	msg := strings.ToLower(err.Error())
	switch {
	case strings.Contains(msg, "is after"):
		return -2
	case strings.Contains(msg, "is before"):
		return -3
	}
	// Bare "has expired"/"expired" without a certificate word is not a
	// clock-skew hint (#598): non-certificate texts ("password has
	// expired", "subscription expired") must stay generic. Real x509
	// verdicts carry the "is after" phrase above or the typed Detail,
	// so requiring the certificate word here loses no true positive.
	expiredMarker := strings.Contains(msg, "certificate") &&
		(strings.Contains(msg, "has expired") || strings.Contains(msg, "expired"))
	notYetMarker := strings.Contains(msg, "is not yet valid") || strings.Contains(msg, "not valid until")
	switch {
	case expiredMarker && notYetMarker:
		// Mixed expired+not-yet-valid verdict without a time
		// discriminator: stay generic (Kotlin classifyText null) —
		// do not guess which side the clock skew is on.
		return -1
	case expiredMarker:
		return -2
	case notYetMarker:
		return -3
	}
	return -1
}

// relayTLSCertTrustFailureCode reports whether err is a certificate-trust
// failure of the relay setup legs: the peer certificate chain does not
// verify against the configured roots (issue #1116). Trust verdicts are
// the typed x509 errors x509.UnknownAuthorityError (self-signed leaf,
// untrusted or missing CA — no chain reaches a trusted root) and
// x509.CertificateInvalidError{Reason: NoValidChains} (candidate chains
// all rejected: distrusted SPKI, policy/key-usage, too many constraints),
// unwrapped through tls.CertificateVerificationError by errors.As.
// HostnameError, SystemRootsError and other verify failures (including
// the zero-Reason NotAuthorizedToSign shape) stay -1 generic; a
// defensive text fallback keeps wrapped/legacy shapes that lose the
// typed error. Callers must run date classification FIRST
// (relayTLSDateFailureCode): date markers never map to trust.
func relayTLSCertTrustFailureCode(err error) int {
	if err == nil {
		return -1
	}
	var unknown x509.UnknownAuthorityError
	if errors.As(err, &unknown) {
		return -4
	}
	var invalid x509.CertificateInvalidError
	if errors.As(err, &invalid) && invalid.Reason == x509.NoValidChains {
		return -4
	}
	msg := strings.ToLower(err.Error())
	switch {
	case strings.Contains(msg, "signed by unknown authority"),
		strings.Contains(msg, "no valid chains"):
		return -4
	}
	return -1
}

// relayTLSSetupFailureCode maps a relay-setup TLS dial failure to the
// Ensure* return code (issue #1116): date classification first — the
// -2/-3 clock-skew codes win, so an expired-root + untrusted-leaf shape
// (the unknown-authority text embeds the root's date verdict) keeps
// the date code and date markers never map to trust — then
// certificate-trust failures map to -4 (SETUP_TLS_CERT_UNTRUSTED),
// mirroring how -2/-3 already surface; everything else (healthy, or a
// non-cert failure) stays -1 so lazy per-connection behavior is
// unchanged. Classification only — verification is unchanged and
// still fails closed; the codes let Kotlin render the dedicated
// trust refusal instead of a bare unavailable error.
func relayTLSSetupFailureCode(err error) int {
	if code := relayTLSDateFailureCode(err); code != -1 {
		return code
	}
	return relayTLSCertTrustFailureCode(err)
}

// turnAllocFailureReason maps a TURN allocation failure to the relay
// media-failure reason code (issue #625 TURN leg): certificate-date
// dial failures name the date cause so the app log can distinguish a
// skewed device clock from a dead TURN server; credential/nonce
// rejections (401 Unauthorized / 438 Stale Nonce) name turn-auth-failed
// so auth failure is distinguishable from transport loss; anything else
// keeps the caller's generic reason. 403 quota/permission refusals
// deliberately stay generic. Classification only.
func turnAllocFailureReason(err error, generic string) string {
	switch relayTLSDateFailureCode(err) {
	case -2:
		return "tls-cert-date-expired"
	case -3:
		return "tls-cert-date-not-yet-valid"
	}
	if isTurnAuthError(err) {
		return "turn-auth-failed"
	}
	return generic
}

// EnsureSocksRelay opens (or reuses) a loopback SIP relay whose remote
// leg dials remoteHost:remotePort through an authenticated SOCKS5 proxy
// and then verified TLS (issue #52 Slice A; owner decision: SOCKS5+TURN
// is our network plugin below both engines). The engine talks plaintext
// to the loopback leg; framed SIP then flows with no SDP/media rewrite
// in this mode (media relaying arrives with the TURN slice). Returns
// the local port (> 0), -2/-3 when the remote TLS setup failed on a
// certificate date error (expired / not yet valid — see
// relayTLSDateFailureCode), -4 when the remote certificate is not
// trusted (#1116, see relayTLSSetupFailureCode), or -1 on any other
// failure (fail-closed: callers must refuse registration rather than
// fall back to direct). The proxy password is never logged.
func EnsureSocksRelay(proxyHost string, proxyPort int, proxyUser string, proxyPass string, proxyTls bool, remoteHost string, remotePort int, caCertPath string) int {
	proxyHost = strings.TrimSpace(proxyHost)
	remoteHost = strings.TrimSpace(remoteHost)
	if proxyHost == "" || remoteHost == "" || proxyPort < 1 || proxyPort > 65535 || remotePort < 1 || remotePort > 65535 {
		return -1
	}
	// Username is part of the key (never the password): two accounts
	// sharing proxy+remote but with different credentials get distinct
	// relays, matching per-account profile binding (#52). A cred
	// fingerprint (hash only, never logged) additionally makes password
	// or CA rotation replace the relay instead of silently reusing the
	// old credentials.
	key := fmt.Sprintf("socks:%s:%d:%s->%s:%d", proxyHost, proxyPort, proxyUser, remoteHost, remotePort)
	if proxyTls {
		// TLS-wrapped and plaintext SOCKS legs to the same proxy are
		// distinct relays (different dial behavior + creds exposure).
		key += "+tls"
	}
	sum := sha256.Sum256([]byte(proxyUser + "\x00" + proxyPass + "\x00" + strings.TrimSpace(caCertPath) + "\x00" + strconv.FormatBool(proxyTls)))
	credHash := hex.EncodeToString(sum[:8])

	// CA pool load may emitLog (takes mu), so it runs before locking.
	tlsRootCAs, err := loadSipRelayCAPool(caCertPath, true, key)
	if err != nil {
		return -1
	}

	// Double-checked insertion: the fast path returns an existing
	// relay under mu; creation (including the startSocksTunnel probe
	// dial, whose failure paths emitLog and therefore take mu) runs
	// WITHOUT mu held, and insertion re-checks under mu — a concurrent
	// creator that loses the race closes its duplicate and returns
	// the winner's port. A concurrent StopAllRelays either runs
	// entirely before creation or closes the inserted relay. The
	// hash-match hit additionally re-probes the reused relay's SIP
	// TLS leg WITHOUT mu held (reuseSocksDateCode) and re-checks
	// relays[key] under mu before returning, so a StopAllRelays race
	// during the probe fails closed instead of handing out a dead port.
	mu.Lock()
	capturedRunGen, capturedStopGen := runGen, relayStopGen
	if existing, ok := relays[key]; ok {
		if existing.socksCredHash == credHash {
			port := existing.localPort
			mu.Unlock()
			// #598 residual reuse probe (parity with the creation probe
			// in startSocksTunnel via reuseSocksDateCode): a certificate
			// rotated expired — or rotated untrusted (#1116) — on a live
			// reused relay must surface as the setup code (-2/-3/-4)
			// instead of the port, WITHOUT closing or deleting the
			// relay — every subsequent Ensure re-probes consistently,
			// closing mid-call stays deferred aggression. Non-cert probe
			// failure returns the port; the lazy per-connection dial is
			// unchanged.
			dateCode := reuseSocksDateCode(existing)
			mu.Lock()
			if relays[key] != existing {
				// StopAllRelays raced the probe: fail closed.
				mu.Unlock()
				return -1
			}
			port = existing.localPort
			mu.Unlock()
			if dateCode != -1 {
				return dateCode
			}
			return port
		}
		existing.close()
		delete(relays, key)
	}
	mu.Unlock()

	ctx, cancel := context.WithCancel(context.Background())
	inst := &sipRelayInstance{
		key:            key,
		transport:      "SOCKS5TLS",
		remoteHost:     remoteHost,
		remotePort:     remotePort,
		ctx:            ctx,
		cancel:         cancel,
		tlsRootCAs:     tlsRootCAs,
		socksMode:      true,
		socksProxyHost: proxyHost,
		socksProxy:     net.JoinHostPort(proxyHost, fmt.Sprintf("%d", proxyPort)),
		socksUser:      proxyUser,
		socksPassword:  proxyPass,
		socksCredHash:  credHash,
		socksProxyTls:  proxyTls,
		authToken:      newRelayToken(),
	}
	if err := inst.startSocksTunnel(ctx); err != nil {
		cancel()
		emitLog("SOCKS SIP relay error for " + redactSocksUsername(key) + ": " + err.Error())
		return relayTLSSetupFailureCode(err)
	}
	go inst.cleanupLoop(ctx)
	mu.Lock()
	if runGen != capturedRunGen || relayStopGen != capturedStopGen {
		// Stop/StopAllRelays raced creation: do not resurrect.
		mu.Unlock()
		inst.close()
		return -1
	}
	if existing, ok := relays[key]; ok {
		if existing.socksCredHash == credHash {
			port := existing.localPort
			mu.Unlock()
			inst.close()
			// Reuse probe of the winner (same as the fast path above):
			// a date-bad or trust-bad SIP leg surfaces -2/-3/-4 instead
			// of the port.
			dateCode := reuseSocksDateCode(existing)
			mu.Lock()
			if relays[key] != existing {
				// StopAllRelays raced the probe: fail closed.
				mu.Unlock()
				return -1
			}
			port = existing.localPort
			mu.Unlock()
			if dateCode != -1 {
				return dateCode
			}
			return port
		}
		existing.close()
		delete(relays, key)
	}
	relays[key] = inst
	port := inst.localPort
	mu.Unlock()

	emitLog(fmt.Sprintf("SOCKS SIP relay ready: 127.0.0.1:%d -> %s:%d via %s (auth=%t)", port, remoteHost, remotePort, inst.socksProxy, proxyUser != ""))
	return port
}

// EnsureSocksTurnRelay opens (or reuses) a loopback SIP+media relay whose
// signaling dials remoteHost:remotePort through SOCKS5 (optionally wrapped
// in verified TLS when proxyTls is true) plus verified SIP-over-TLS, and
// whose SDP/RTP/RTCP media is strictly relayed through an RFC 5766/8656
// TURN allocation (default TLS, or TCP/UDP). Returns the local loopback
// port (> 0), -2/-3 on remote TLS certificate date failures (see
// relayTLSDateFailureCode), -4 when the remote certificate is not
// trusted (#1116, see relayTLSSetupFailureCode), or -1 on any other
// validation/setup error (fail-closed).
// Credentials are never logged.
//
// Reuse normally requires an exact credHash match. A mismatch whose
// SOCKS-only fingerprint still matches (same proxy creds, CA path and TLS
// flag; only TURN user/pass/realm rotated, #598) refreshes the existing
// relay in place instead of close+recreate: rotation reaches future
// allocations — rebindPair/retryFailedPair and new pairs all copy
// *s.turnCfg under s.mu, and the pointer itself is stable — without the
// port churn (new ephemeral loopback port, every session/pair torn down)
// a recreate would cause; live allocations keep their frozen cfg copies
// until rebind/retry success replaces them. The SIP leg never reads
// turnCfg, so it is unaffected. Anything else (SOCKS creds, CA path)
// still closes and recreates exactly as before.
func EnsureSocksTurnRelay(
	proxyHost string, proxyPort int, proxyUser string, proxyPass string, proxyTls bool,
	remoteHost string, remotePort int,
	turnHost string, turnPort int, turnUser string, turnPass string, turnRealm string,
	turnTransport string, caCertPath string,
) int {
	proxyHost = strings.TrimSpace(proxyHost)
	remoteHost = strings.TrimSpace(remoteHost)
	turnHost = strings.TrimSpace(turnHost)
	if proxyHost == "" || remoteHost == "" || turnHost == "" {
		return -1
	}
	if proxyPort < 1 || proxyPort > 65535 || remotePort < 1 || remotePort > 65535 || turnPort < 1 || turnPort > 65535 {
		return -1
	}
	tt, ok := normalizeTurnTransport(turnTransport)
	if !ok {
		return -1
	}

	userTag := "anon"
	if proxyUser != "" {
		uh := sha256.Sum256([]byte(proxyUser))
		userTag = hex.EncodeToString(uh[:4])
	}
	key := fmt.Sprintf("socksturn:%s:%d:%t:%s->%s:%d/turn:%s:%d:%s",
		proxyHost, proxyPort, proxyTls, userTag, remoteHost, remotePort, turnHost, turnPort, tt)
	sum := sha256.Sum256([]byte(
		proxyUser + "\x00" + proxyPass + "\x00" +
			fmt.Sprintf("%t", proxyTls) + "\x00" +
			turnHost + "\x00" + fmt.Sprintf("%d", turnPort) + "\x00" +
			turnUser + "\x00" + turnPass + "\x00" + turnRealm + "\x00" +
			tt + "\x00" + strings.TrimSpace(caCertPath),
	))
	credHash := hex.EncodeToString(sum[:8])

	// Socks-only fingerprint: the exact EnsureSocksRelay credHash
	// construction (proxyUser \x00 proxyPass \x00 TrimSpace(caCertPath)
	// \x00 FormatBool(proxyTls)), deliberately WITHOUT the TURN fields.
	// Two relays with the same socks-only fingerprint share proxy creds,
	// CA path and TLS flag, so a TURN-only credential rotation can
	// refresh the existing relay in place instead of close+recreate.
	socksSum := sha256.Sum256([]byte(proxyUser + "\x00" + proxyPass + "\x00" + strings.TrimSpace(caCertPath) + "\x00" + strconv.FormatBool(proxyTls)))
	socksOnlyHash := hex.EncodeToString(socksSum[:8])

	tlsRootCAs, err := loadSipRelayCAPool(caCertPath, true, key)
	if err != nil {
		return -1
	}

	mu.Lock()
	capturedRunGen, capturedStopGen := runGen, relayStopGen
	if existing, ok := relays[key]; ok {
		if existing.socksCredHash == credHash {
			port := existing.localPort
			mu.Unlock()
			// #598 residual reuse probe (parity with the creation probe
			// in startSocksTunnel via reuseSocksDateCode): probe only the
			// SIP leg — TURN-leg certificate failures already surface
			// via allocation reasons and are deliberately NOT probed
			// here. A date (-2/-3) or trust (-4) failure is returned
			// instead of the port WITHOUT closing or deleting the
			// relay; non-cert probe failure returns the port (lazy
			// unchanged).
			dateCode := reuseSocksDateCode(existing)
			mu.Lock()
			if relays[key] != existing {
				// StopAllRelays raced the probe: fail closed.
				mu.Unlock()
				return -1
			}
			port = existing.localPort
			mu.Unlock()
			if dateCode != -1 {
				return dateCode
			}
			return port
		}
		if existing.socksOnlyHash == socksOnlyHash && existing.turnCfg != nil {
			// TURN credentials rotated but the SOCKS leg, CA path and TLS
			// flag are unchanged (#598): refresh in place so future
			// allocations (rebind/retry/new pairs copy *s.turnCfg under
			// s.mu) pick the new creds without closing the relay — a
			// close+recreate would churn the loopback port and tear down
			// every session/pair on it. host/port/transport/rootCAs stay
			// as constructed: they are pinned by the relay key (or CA-pool
			// refresh scope), never by this branch.
			existing.socksCredHash = credHash
			refreshTurnCredsInPlace(existing, turnUser, turnPass, turnRealm)
			port := existing.localPort
			mu.Unlock()
			// #598 residual reuse probe, same as the hash-match arm
			// above: a SIP-leg certificate rotated date-bad — or
			// trust-bad (#1116) — must surface -2/-3/-4 on this
			// refreshed relay too instead of swallowing per-connection.
			// The credential refresh and
			// hash stamp above stand either way.
			dateCode := reuseSocksDateCode(existing)
			mu.Lock()
			if relays[key] != existing {
				// StopAllRelays raced the probe: fail closed.
				mu.Unlock()
				return -1
			}
			port = existing.localPort
			mu.Unlock()
			if dateCode != -1 {
				return dateCode
			}
			return port
		}
		existing.close()
		delete(relays, key)
	}
	// Creation/probe runs without mu held (see EnsureSocksRelay);
	// insertion below re-checks under mu.
	mu.Unlock()

	ctx, cancel := context.WithCancel(context.Background())
	inst := &sipRelayInstance{
		key:            key,
		transport:      "SOCKS5TURN",
		remoteHost:     remoteHost,
		remotePort:     remotePort,
		ctx:            ctx,
		cancel:         cancel,
		tlsRootCAs:     tlsRootCAs,
		socksMode:      true,
		socksProxyTls:  proxyTls,
		socksProxyHost: proxyHost,
		socksProxy:     net.JoinHostPort(proxyHost, fmt.Sprintf("%d", proxyPort)),
		socksUser:      proxyUser,
		socksPassword:  proxyPass,
		socksCredHash:  credHash,
		socksOnlyHash:  socksOnlyHash,
		authToken:      newRelayToken(),
		turnMode:       true,
		turnCfg: &turnConfig{
			host:      turnHost,
			port:      turnPort,
			user:      turnUser,
			pass:      turnPass,
			realm:     turnRealm,
			transport: tt,
			rootCAs:   tlsRootCAs,
		},
	}
	if err := inst.startSocksTunnel(ctx); err != nil {
		cancel()
		emitLog("SOCKS+TURN relay error for " + redactSocksUsername(key) + ": " + err.Error())
		return relayTLSSetupFailureCode(err)
	}
	go inst.cleanupLoop(ctx)
	mu.Lock()
	if runGen != capturedRunGen || relayStopGen != capturedStopGen {
		// Stop/StopAllRelays raced creation: do not resurrect.
		mu.Unlock()
		inst.close()
		return -1
	}
	if existing, ok := relays[key]; ok {
		if existing.socksCredHash == credHash {
			port := existing.localPort
			mu.Unlock()
			inst.close()
			// Reuse probe of the winner (same as the fast path above):
			// a date-bad or trust-bad SIP leg surfaces -2/-3/-4 instead
			// of the port.
			dateCode := reuseSocksDateCode(existing)
			mu.Lock()
			if relays[key] != existing {
				// StopAllRelays raced the probe: fail closed.
				mu.Unlock()
				return -1
			}
			port = existing.localPort
			mu.Unlock()
			if dateCode != -1 {
				return dateCode
			}
			return port
		}
		if existing.socksOnlyHash == socksOnlyHash && existing.turnCfg != nil {
			// Same in-place refresh as above, for the insertion race: the
			// winner relay keeps its port and credentials; this duplicate
			// creation is closed instead of replacing it.
			existing.socksCredHash = credHash
			refreshTurnCredsInPlace(existing, turnUser, turnPass, turnRealm)
			port := existing.localPort
			mu.Unlock()
			inst.close()
			// Reuse probe of the winner (same as the fast-path arms):
			// a date-bad or trust-bad SIP leg surfaces -2/-3/-4 instead
			// of the port.
			dateCode := reuseSocksDateCode(existing)
			mu.Lock()
			if relays[key] != existing {
				// StopAllRelays raced the probe: fail closed.
				mu.Unlock()
				return -1
			}
			port = existing.localPort
			mu.Unlock()
			if dateCode != -1 {
				return dateCode
			}
			return port
		}
		existing.close()
		delete(relays, key)
	}
	relays[key] = inst
	port := inst.localPort
	mu.Unlock()

	emitLog(fmt.Sprintf("SOCKS+TURN relay ready: 127.0.0.1:%d -> %s:%d via %s (proxyTls=%t auth=%t turn=%s:%d/%s)",
		port, remoteHost, remotePort, inst.socksProxy, proxyTls, proxyUser != "", turnHost, turnPort, tt))
	return port
}

// refreshTurnCredsInPlace re-points an existing relay's TURN credentials to
// turnUser/turnPass/turnRealm without recreating the relay (#598). The caller
// holds the bridge mu and has already stamped existing.socksCredHash with the
// new full credHash. The instance mu serializes against TURN readers that copy
// *s.turnCfg under s.mu (rebindPair/retryFailedPair/getOrCreateTurnMediaRelay),
// so they observe old or new credentials atomically, while the *turnConfig
// POINTER stays stable for unlocked nil checks (retryFailedPair). Only the
// credential fields move: host/port/transport are pinned by the relay key and
// rootCAs by CA-pool refresh scope, so they keep their construction-time values.
func refreshTurnCredsInPlace(existing *sipRelayInstance, turnUser, turnPass, turnRealm string) {
	existing.mu.Lock()
	existing.turnCfg.user = turnUser
	existing.turnCfg.pass = turnPass
	existing.turnCfg.realm = turnRealm
	existing.mu.Unlock()
}

// RebindSocksTurnRelays tears down stale SOCKS/TURN sockets on network change,
// allocates fresh TURN allocations for active calls, and invokes
// RelayEventCallback.OnRelayRebound(key) so the app layer triggers re-INVITE.
func RebindSocksTurnRelays() {
	mu.Lock()
	list := make([]*sipRelayInstance, 0, len(relays))
	for _, r := range relays {
		if r.socksMode && r.turnMode {
			list = append(list, r)
		}
	}
	mu.Unlock()
	for _, r := range list {
		r.rebindSocksTurn()
	}
}

// StopAllRelays closes all active loopback SIP/RTP relays without stopping tsnet.
func StopAllRelays() {
	mu.Lock()
	relayStopGen++
	for k, r := range relays {
		r.close()
		delete(relays, k)
	}
	mu.Unlock()
}

// RebindRelays forces a netmon link refresh and rebinds tailnet UDP sockets on all active relays
// without changing the local loopback ports used by liblinphone.
func RebindRelays() {
	NotifyNetworkChanged()
	mu.Lock()
	list := make([]*sipRelayInstance, 0, len(relays))
	for _, r := range relays {
		list = append(list, r)
	}
	mu.Unlock()
	// #1241: reopen the UDP socket only when the tunnel itself was rebuilt
	// (RUNNING again after a loss: ERROR/STOPPED/NEEDS_LOGIN was seen while
	// RUNNING; a fresh STARTING->RUNNING with no prior loss must not arm it);
	// a working tunnel line must keep its source port on a plain network
	// switch. NotifyNetworkChanged() above stays unconditional. The verdict is
	// captured once, before the loop: the flag is global to one tsnet rebuild,
	// and every UDP relay of this pass must reopen together — a per-relay
	// CompareAndSwap would consume it on the first UDP relay and skip the rest.
	rebindUDP := tunnelRebuilt.CompareAndSwap(true, false)
	for _, r := range list {
		if r.transport == "UDP" && rebindUDP {
			r.rebindTailUdp()
		}
	}
}

// KeptLegsHealthy evaluates the #1241 F kept-connection check kicked at the
// NotifyNetworkChanged point (kickKeptLegPings sends the far-end CRLF ping
// immediately). Answered legs are untouched; unanswered legs take the failure
// branch (orphan-listen + fresh registration traffic). Returns false when any
// non-in-call leg failed.
//
// Scope note: UDP-transport tunnel legs produce no kept-leg verdict by design
// (F is TCP/TLS-only; a UDP leg's survival relies on the C-rule socket
// reopen gate plus the wake packet, not on a far-end CRLF answer), so a
// UDP-only tunnel phone is vacuously healthy here and refreshes only through
// the other gates (G4 fixture-blocked).
func KeptLegsHealthy() bool {
	mu.Lock()
	list := make([]*sipRelayInstance, 0, len(relays))
	for _, r := range relays {
		list = append(list, r)
	}
	mu.Unlock()
	healthy := true
	for _, r := range list {
		if r.socksMode {
			continue
		}
		if r.transport != "TCP" && r.transport != "TLS" {
			continue
		}
		r.mu.Lock()
		sessions := append([]*inboundFramedSession(nil), r.inboundSessions...)
		r.mu.Unlock()
		for _, sess := range sessions {
			if sess.isClosed() || sess.remoteConn == nil {
				continue
			}
			if r.sessIsCallLeg(sess) || r.sessHasSetupCallDialog(sess) {
				// The call's own signaling session (established or still in
				// setup/ringing): check-only (its kick was logged
				// checkOnly=true); never failOrphanListen a live call leg,
				// setup included — closing the engine conn under an open
				// INVITE transaction loses the ringing call. Do not wait on
				// its verdict.
				continue
			}
			res := r.crlfEvaluate(sess)
			if !res {
				healthy = false
				r.failOrphanListen(sess)
			}
		}
	}
	return healthy
}

// crlfEvaluate waits for the kicked ping's verdict until the per-kick
// deadline (remaining window, not a fresh 2s from evaluate time). No kick in
// flight -> healthy true (correct no-op).
func (r *sipRelayInstance) crlfEvaluate(sess *inboundFramedSession) bool {
	sess.mu.Lock()
	ch := sess.kickCh
	deadline := sess.kickDeadline
	sess.mu.Unlock()
	if ch == nil {
		return true
	}
	wait := time.Until(deadline)
	if wait < 0 {
		wait = 0
	}
	// Late-evaluate corner: a verdict already buffered wins even past the
	// deadline instead of racing time.After(0).
	select {
	case res := <-ch:
		clearKickChannel(sess, ch)
		return res
	default:
	}
	select {
	case res := <-ch:
		clearKickChannel(sess, ch)
		return res
	case <-time.After(wait):
		clearKickChannel(sess, ch)
		emitLog("SIP relay kept-leg check UNANSWERED remote=" + remoteAddrString(sess.remoteConn))
		return false
	}
}

// clearKickChannel clears the kick channel only if it is still this kick's
// (a newer kick may have replaced it — never clear a newer kick's).
func clearKickChannel(sess *inboundFramedSession, ch chan bool) {
	sess.mu.Lock()
	if sess.kickCh == ch {
		sess.kickCh = nil
		sess.kickDeadline = time.Time{}
	}
	sess.mu.Unlock()
}

// kickKeptLegPings sends the far-end CRLF ping on every kept plain-TCP/TLS leg
// immediately at the network-change point (overlay: outer-address caches learn
// the phone moved; the 2s window is only the answer wait for the decision).
// The verdict channel is published at kick start (per-kick, captured by the
// ping goroutine) so early evaluates never see nil and stale verdicts cannot
// be reused across kicks.
func kickKeptLegPings() {
	mu.Lock()
	list := make([]*sipRelayInstance, 0, len(relays))
	for _, r := range relays {
		list = append(list, r)
	}
	mu.Unlock()
	for _, r := range list {
		if r.socksMode {
			continue
		}
		if r.transport != "TCP" && r.transport != "TLS" {
			continue
		}
		r.mu.Lock()
		sessions := append([]*inboundFramedSession(nil), r.inboundSessions...)
		r.mu.Unlock()
		for _, sess := range sessions {
			if sess.isClosed() || sess.remoteConn == nil {
				continue
			}
			checkOnly := r.sessIsCallLeg(sess) || r.sessHasSetupCallDialog(sess)
			ch := make(chan bool, 1)
			// deadline margin: window + 600ms covers the 500ms send-retry sleep
			// inside crlfPingLeg before its answer wait starts.
			deadline := time.Now().Add(crlfPingWindow + 600*time.Millisecond)
			sess.mu.Lock()
			sess.kickCh = ch
			sess.kickDeadline = deadline
			sess.mu.Unlock()
			go func(sess *inboundFramedSession, ch chan bool, checkOnly bool) {
				ok := r.crlfPingLeg(sess, checkOnly)
				// Non-blocking send (cap-1) so this goroutine can never block.
				// Channel clearing is crlfEvaluate's clear-on-consume (primary);
				// an abandoned channel here stays non-blocking and is replaced
				// by the next kick's fresh channel.
				select {
				case ch <- ok:
				default:
				}
			}(sess, ch, checkOnly)
		}
	}
}

// crlfPingLeg sends one far-end CRLF ping and awaits the answer within 2s.
// A send error is retried once after 500ms; a second failure is INCONCLUSIVE.
// Consecutive INCONCLUSIVE verdicts on the same leg (>=2, E2) count as FAIL
// (false): a socket broken while tsnet reports RUNNING must not silence a
// dead leg forever. Any definitive verdict (answered or unanswered-fail)
// resets the counter. The answer registration is generation-tagged (E1): a
// stale ping's exit defer clears only its own generation's registration, so
// a newer kick published mid-flight keeps its answer channel.
func (r *sipRelayInstance) crlfPingLeg(sess *inboundFramedSession, checkOnly bool) bool {
	ch := make(chan struct{}, 1)
	sess.mu.Lock()
	sess.crlfGen++
	myGen := sess.crlfGen
	sess.crlfPending = true
	sess.crlfAnswered = ch
	sess.mu.Unlock()
	defer func() {
		sess.mu.Lock()
		if sess.crlfGen == myGen {
			sess.crlfPending = false
			sess.crlfAnswered = nil
		}
		sess.mu.Unlock()
	}()
	sendOK := func() bool {
		if err := sess.writeRemote([]byte("\r\n")); err != nil {
			return false
		}
		return true
	}
	if !sendOK() {
		time.Sleep(500 * time.Millisecond)
		if !sendOK() {
			emitLog("SIP relay kept-leg check INCONCLUSIVE remote=" + remoteAddrString(sess.remoteConn))
			sess.mu.Lock()
			sess.inconclusive++
			n := sess.inconclusive
			sess.mu.Unlock()
			if n >= 2 {
				emitLog("SIP relay kept-leg check INCONCLUSIVE-TWICE remote=" + remoteAddrString(sess.remoteConn) + " failing leg")
				return false
			}
			return true
		}
	}
	select {
	case <-ch:
		emitLog("SIP relay kept-leg check PASS remote=" + remoteAddrString(sess.remoteConn))
		sess.mu.Lock()
		sess.inconclusive = 0
		sess.mu.Unlock()
		return true
	case <-time.After(crlfPingWindow):
		emitLog("SIP relay kept-leg check FAIL remote=" + remoteAddrString(sess.remoteConn) + " checkOnly=" + fmt.Sprintf("%t", checkOnly))
		sess.mu.Lock()
		sess.inconclusive = 0
		sess.mu.Unlock()
		return false
	}
}

// kickUdpWake sends one small keepalive-style packet through each kept UDP
// tunnel socket at change time (double-CRLF bytes; the relay never fabricates
// SIP requests). No socket reopen (C rule intact).
func kickUdpWake() {
	mu.Lock()
	list := make([]*sipRelayInstance, 0, len(relays))
	for _, r := range relays {
		list = append(list, r)
	}
	mu.Unlock()
	for _, r := range list {
		if r.transport != "UDP" {
			continue
		}
		r.mu.Lock()
		tail := r.udpTail
		host := r.remoteHost
		r.mu.Unlock()
		if tail == nil {
			continue
		}
		// #1241 D8: named tailnet remotes (MagicDNS *.ts.net, peer DNSNames)
		// are invisible to the system resolver, so resolve through the
		// tailnet-aware path (tsnet peer status / cachedRemoteIP) the relay
		// already keeps, never net.ResolveUDPAddr alone; log the skip reason
		// instead of a silent continue.
		remoteAddr, err := r.resolveUdpWakeAddr()
		if err != nil {
			emitLog("SIP relay UDP wake skipped remote=" + host + " reason=" + err.Error())
			continue
		}
		// Keepalive-style double-CRLF bytes; the relay never fabricates SIP
		// requests. Write errors are ignored: no socket reopen (C rule).
		_, _ = tail.WriteTo([]byte("\r\n\r\n"), remoteAddr)
	}
}

// failOrphanListen marks an unanswered kept leg ORPHANED-LISTEN (failure
// branch): the old leg keeps reading with bounded hold, deliveries go to the
// engine's current loopback conn; registration traffic dials fresh as today.
func (r *sipRelayInstance) failOrphanListen(sess *inboundFramedSession) {
	if r.socksMode {
		return
	}
	if r.sessIsCallLeg(sess) || r.sessHasSetupCallDialog(sess) {
		// Live call dialog on this session (established or still in setup):
		// the failure branch never orphans it — check-only leg, its verdict
		// is not consumed and it must keep its engine conn under the open
		// INVITE transaction (#1282 ringing contract).
		return
	}
	r.orphanInboundSession(sess)
}

func GetState() string {
	mu.Lock()
	defer mu.Unlock()
	return curState
}

func GetTailscaleIP() string {
	mu.Lock()
	defer mu.Unlock()
	return curIP
}

func GetLoginURL() string {
	mu.Lock()
	defer mu.Unlock()
	return curLoginURL
}

func setStateIfGen(myGen uint64, state, ip, loginURL, detail string) {
	mu.Lock()
	if runGen != myGen {
		mu.Unlock()
		return
	}
	prev := curState
	noteLossLocked(prev, state)
	curState = state
	if state == "RUNNING" {
		if lossSeenSinceRunning {
			// #1241 tunnel-rebuilt signal: the tunnel itself was rebuilt after a
			// loss; only then may UDP sockets reopen. A fresh-start
			// STARTING->RUNNING with no prior loss must NOT set the flag.
			tunnelRebuilt.Store(true)
		}
		lossSeenSinceRunning = false
		lastRunningAt = time.Now()
	}
	if state == "STOPPED" {
		// An explicit stop (logout, toggle off) ends the connection: a restart
		// right after must not be mistaken for a transient re-handshake.
		lastRunningAt = time.Time{}
	}
	if ip != "" || state != "RUNNING" {
		curIP = ip
	}
	if loginURL != "" || state != "NEEDS_LOGIN" {
		curLoginURL = loginURL
	}
	curDetail = detail
	cb := callback
	mu.Unlock()

	if cb != nil {
		cb.OnStateChanged(state, curIP, curLoginURL, detail)
	}
}

func emitState() {
	mu.Lock()
	state, ip, url, detail, cb := curState, curIP, curLoginURL, curDetail, callback
	mu.Unlock()
	if cb != nil {
		cb.OnStateChanged(state, ip, url, detail)
	}
}

func emitLog(line string) {
	mu.Lock()
	cb := callback
	mu.Unlock()
	if cb != nil {
		cb.OnLog(line)
	}
}
