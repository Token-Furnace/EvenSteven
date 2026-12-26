# Issue #1227 — can RFC 4028 session timers be switched on in Linphone 5.5.52?

Status: **analysis only; no source change made.** This answers “can it be
switched on, with the exact API and file:line, and what could go wrong” for
the Linphone version used by the repo. It does not enable timers or change
the fix being written by someone else.

## Version and dependency

- `gradle/libs.versions.toml:13` pins `linphone = "5.5.52"`.
- `gradle/libs.versions.toml:40` declares `linphone-sdk = org.linphone:linphone-sdk-android:5.5.52`.
- `engine-linphone/build.gradle.kts:29-38` adds that AAR as `api` (Firebase/GMS excluded) when not building engine-free.
- The repo’s docs mention an older 5.4.129 in places (`docs/ENGINE-LINPHONE.md` comments, `LinphoneEngine.kt` comments), but the pinned dependency is 5.5.52. Verify the actual AAR/version in the build cache if it matters.

## Exact API

Linphone’s public C API (liblinphone) for RFC 4028 session timers is:

```c
linphone_core_set_session_expires_enabled(const LinphoneCore *core, bool_t enabled);
linphone_core_get_session_expires_enabled(const LinphoneCore *core);
linphone_core_set_session_expires_min_value(const LinphoneCore *core, unsigned int min);
linphone_core_get_session_expires_min_value(const LinphoneCore *core);
```

The Java/Kotlin Android binding used by `:engine-linphone` exposes the same
operations on `org.linphone.core.Core`:

```kotlin
core.setSessionExpiresEnabled(true)      // enable RFC 4028 session timers
core.isSessionExpiresEnabled()           // read the current setting
core.setSessionExpiresMinValue(90)       // Min-SE floor; SDK forces a minimum of 90
core.getSessionExpiresMinValue()         // default 90 per the public docs
```

The public 5.4 and 5.5 Java docs list `setSessionExpiresEnabled(boolean)`,
`isSessionExpiresEnabled()`, `setSessionExpiresMinValue(int)` and
`getSessionExpiresMinValue()` (the C names above). The pinned 5.5.52 is in
the 5.5 series, so the API should be present; **the 5.5.52 AAR was not
available in this environment to `javap`/inspect**, so this is a docs-based
answer, not a byte-level verification of the pinned artifact. The exact
verification command, when the AAR is available, is:

```sh
# unzip the AAR and inspect the Java binder
unzip -l linphone-sdk-android-5.5.52.aar | grep -E 'classes.jar|libs/'
rm -rf <job>/tmp/linphone-aar
unzip -o linphone-sdk-android-5.5.52.aar classes.jar -d <job>/tmp/linphone-aar
javap -classpath <job>/tmp/linphone-aar/classes.jar org.linphone.core.Core | grep -i SessionExpires
```

(Use this job's `tmp/` directory, not `/tmp`, per the job rules.)

## Current repo: not enabled, and what it uses instead

There is no `setSessionExpiresEnabled`/`session-timers` configuration in the
repo. `grep` for `SessionExpires|session-timers|Session-Expires|MinSE|min-se`
finds no production call.

What the repo does use:

- `engine-linphone/.../LinphoneEngine.kt:497` — `core.setKeepAliveEnabled(true)`;
  this enables liblinphone’s CRLF-level keepalive, not RFC 4028 session timers.
- `engine-linphone/.../LinphoneEngine.kt:522` —
  `core.config.setInt("sip", "keepalive_period", 15000)` (15 s CRLF keepalive).
- `engine-linphone/.../LinphoneEngine.kt:1256` —
  `params.expires = acc.registerExpirySec.coerceIn(60, 120)` — this is the
  **REGISTER expiry** (60–120 s), not a per-dialog session timer.
- `sip-api/.../SignalingRoute.kt:211-228` — for Linphone, per-account
  `keepAliveIntervalSec` is always dropped and `registerExpirySec` is clamped
  to 60–120; the global 15 s CRLF keepalive is used instead.
- `sip-api/.../TransportLivenessPolicy.kt` — app-level 30 s liveness probes,
  120 s registration expiry, and a re-register ladder. These are transport/
  registration liveness, not RFC 4028 dialog refreshes.

Insertion point if the fix/owner decides to enable timers: immediately after
`core.setKeepAliveEnabled(true)` at `LinphoneEngine.kt:497`, e.g.
`core.setSessionExpiresEnabled(true)` (and optionally
`core.setSessionExpiresMinValue(90)`, which is the default floor). Keep this
separate from the account registration `expires` at `:1256`. The exact
“file:line” of the SDK API itself is inside the binary AAR/`Core` class; the
repo has no call site yet. The line above is the repo line where the call
would be added.

## What could go wrong

1. **Remote/PBXY support.** RFC 4028 refreshes are in-dialog requests
   (UPDATE or re-INVITE) carrying `Session-Expires`/`Session-Refresher`.
   If the PBX/proxy/far end does not support or correctly answer them, the
   refresh can be rejected (488/481/500), ignored, or cause a dialog teardown.
   Enable as an optional/refreshable behavior first; do not assume “required”
   semantics unless the pinned SDK/API explicitly supports a required mode and
   the lab PBX is known to support it.
2. **Media watchdog false positives.** The app’s `MediaHealthMonitor` treats
   RTP/RTCP absence as interruption (12 s) and confirmed loss (18 s), with a
   separate 180 s RTP-only bound. A session-timer re-INVITE/UPDATE that does
   not carry RTP, or a PBX that pauses media while answering the refresh,
   could look like media loss. The refresh interval is normally >= 90 s
   (Min-SE), much longer than 18 s, so a single refresh should recover before
   confirmation if media resumes; but a refresh that stalls media for >18 s
   could end a healthy call. Test with the real PBX and the app’s watchdog.
3. **Min-SE / interval negotiation.** RFC 4028 §5 requires Min-SE >= 90 s;
   the SDK forces a minimum of 90. A PBX that requests a lower value or has a
   different timer can produce 488/500 or an unexpected refresh interval. The
   tracker’s 90 s window is a separate bounded retry window; do not conflate
   the two. A 90 s session timer does not fix a 6-minute app/network outage
   (the app cannot receive refreshes while offline), and the current 90 s
   BYE retry window would still expire before a 6-minute reconnect.
4. **Remote end/BYE interaction.** If the far end’s timer expires or a refresh
   fails, it may send BYE/terminate. The app may then see a remote end and
   must not retry its own stale BYE (the “call recovered before the BYE”
   scenario). Enabling timers changes the timing of remote ends and interacts
   with the pending-BYE cancellation/persistence logic. Conversely, if the app
   owes a BYE and the tracker expires, a session-timer-held dialog on the PBX
   could keep the far leg alive past the retry window; the retry window and
   the PBX timer must be coordinated/observed.
5. **Re-INVITE side effects.** In-dialog re-INVITEs can disturb hold, resume,
   media renegotiation, video updates, merge/second-leg routing, or TLS/DTLS/
   SRTP fingerprints/ICE state. Some PBXs/proxies handle in-INVITEs poorly;
   a broken refresh could tear down the dialog or affect the wrong leg. Test
   hold, second call, merge/conference, and RTP/RTCP changes with timers on.
6. **Redundancy/NAT/load.** The app already has 15 s CRLF keepalive, a 30 s
   app liveness probe, and a 120 s registration expiry. Session timers add
   in-dialog traffic and may be redundant; some PBXs/proxies rate-limit or
   handle many refreshes poorly. They can also change NAT/firewall behavior
   (though CRLF keepalive already keeps the transport warm). Measure PBX load
   and message rates in the lab.
7. **Registration vs session.** `params.expires` (60–120 s) is REGISTER
   expiry; session timers are per-dialog. Changing one does not change the
   other. The app’s re-registration ladder is separate. Do not “fix” the 6
   minute BYE outage by changing registration expiry alone.
8. **Default/actual state.** `isSessionExpiresEnabled()` tells you the actual
   state; the repo does not call it. The SDK default (on/off) must be verified
   on the pinned 5.5.52/AAR and device. If it is already on, enabling it again
   may be idempotent but the effective timer/interval still needs measurement.
   If it is off, the current build relies on CRLF keepalive/registration, not
   RFC 4028.

## Verification plan (not run here)

- Inspect the pinned 5.5.52 AAR with `javap` for `setSessionExpiresEnabled`/
  `setSessionExpiresMinValue` (command above).
- In a lab/debug build, call `core.setSessionExpiresEnabled(true)` (and log
  `isSessionExpiresEnabled()`/min value), make one call, and capture SIP
  signalling (`Session-Expires`, `Session-Refresher`, UPDATE/re-INVITE) with
  the PBX/tcpdump. Confirm the refresh interval and Min-SE.
- Run the 45 s and 6 min emulator cases with a PBX that supports timers and
  one that does not; verify the call/media watchdog behavior and that the
  far leg/BYE attribution is correct.
- Test hold, resume, second call, merge/conference, video, and RTP/RTCP-only
  scenarios with timers on; check for false `CONFIRMED_CONNECTION_LOSS` and
  spurious ends.
- Check that a remote BYE/end cancels the app’s pending BYE (no stale retry)
  and that the 6-minute outage still uses the app’s retry window, not the
  session timer, as the cleanup mechanism.

No source change was made for this analysis. Enabling timers would be a
separate behavior change/fix, not part of the #1227 BYE-retry tests.