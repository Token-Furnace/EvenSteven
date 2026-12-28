# Foreground service types by call state (issue #2)

This matrix documents which foreground-service type mask each
`SipForegroundService` state passes to `startForeground`, which manifest
prerequisites gate it, and where the machine-checked proof lives. The doc
is pinned to the code by `scripts/test_fgs_type_docs.py`; the masks
themselves are audited against the manifest by
`scripts/check_foreground_service_types.py` (CI). If a row below stops
matching the code, the pinning test fails.

Every mask is decided upfront by the pure `FgsTypePolicy.stateMask`
policy (`service/FgsTypePolicy.kt`, pinned by `FgsTypePolicyTest`); no
call site invents a mask, and no failure ever switches to a different
type (see Failure semantics).

## Manifest declaration

`SipForegroundService` is declared with
`android:foregroundServiceType="phoneCall|specialUse|camera|microphone"` and the
permissions `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_PHONE_CALL`,
`FOREGROUND_SERVICE_CAMERA`, `FOREGROUND_SERVICE_MICROPHONE`, and
`FOREGROUND_SERVICE_SPECIAL_USE`.

- `FOREGROUND_SERVICE_TYPE_PHONE_CALL` — used by every ongoing-call path
  below.
- `FOREGROUND_SERVICE_TYPE_SPECIAL_USE` — idle registration (start and
  restore after a call): keeps the SIP account registered so incoming
  calls ring. The idle start can be boot-originated (`BootReceiver`
  starts the service from `BOOT_COMPLETED` when auto-start on boot is
  enabled and an enabled SIP account, embedded Tailscale, or direct
  push needs it), and apps targeting Android 15+ may not launch a
  `dataSync`, `phoneCall`, or `camera` foreground service from a
  `BOOT_COMPLETED` broadcast receiver ("Changes to foreground service
  types for Android 15", sections Data sync, Phone call, Camera),
  which makes those types incompatible with a boot-originated start.
  `specialUse` is not on that restricted list, but no explicit exemption
  or time limit for it is stated on either page checked (the Android 15
  changes page and the Android 14 foreground-service-type pages); the
  follow-up page to check is "Restrictions on BOOT_COMPLETED broadcast
  receivers launching foreground services". For apps targeting Android 15+,
  background `dataSync` and `mediaProcessing` foreground services each have
  a separate 6 h in 24 h timeout budget
  (https://developer.android.com/develop/background-work/services/fgs/timeout),
  which rules `dataSync` out for a long-lived idle start as well. The reason is
  declared in the service's `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` and must
  be repeated in the Play Console declaration.
- `FOREGROUND_SERVICE_TYPE_CAMERA` — added only for video calls whose
  `CAMERA` permission is granted (see `showOngoingCallNotification`).
- `FOREGROUND_SERVICE_TYPE_MICROPHONE` — added for every active call
  whose `RECORD_AUDIO` permission is granted. The microphone is a
  "while in use" permission: under `phoneCall` alone Android 16 silenced
  the call's recorder as soon as the screen went off (seen on an
  emulator, 23 December 2026). Never used while idle.

Every type token actually passed is a subset of the manifest union
above. Enforcement is split: the checker enforces it
(`fgs-type-undeclared`) for the literal-type sites, while the two
conditional-mask sites (`showOngoingCallNotification`,
`clearCallNotification`) are allowlisted in the checker as zero-branch
sites and their masks are pinned by
`scripts/test_fg_service_types.py` (`test_runtime_types_subset_of_declared`
scans every `FOREGROUND_SERVICE_TYPE_*` token in the file against the
manifest union). A mutation experiment confirms the split: swapping
the ongoing mask's `PHONE_CALL` token for `MICROPHONE` passes the
checker alone (allowlisted wholesale) but fails that test. Checker
guard-dominance for zero sites remains a recorded hardening idea, not
current behaviour.

## State matrix

| State | Entry point | Notification | API 34+ mask | Pre-34 | Fallback |
|---|---|---|---|---|---|
| Registration / idle (service start) | `onCreate` | `STATUS_NOTIFICATION_ID` | `specialUse` | type `0` (allowlisted) | failure → `fgs_start_failed` log + `stopSelf()` (no did-not-start crash, no type retry) |
| Ongoing active call (incl. active audio) | `showOngoingCallNotification` | `ONGOING_FOREGROUND_NOTIFICATION_ID` | `phoneCall`, `\|camera` iff video call **and** `CAMERA` permission granted, `\|microphone` iff `RECORD_AUDIO` granted | the same mask | microphone refused → `microphone_type_refused` log + same mask without `microphone`; camera refused likewise → `camera_type_refused` log + same mask without `camera`; other failure → `fgs_start_failed` log + plain notification (no FGS promotion) |
| Recording while on a call | (none — no service call) | unchanged ongoing-call notification | unchanged: the call already carries `microphone` | same | — |
| Incoming ringing | `showIncomingCallNotification` | incoming-call notification | no `startForeground` call — posts on the already-running service; `FgsTypePolicy` `RINGING` mask is `null` (no-op) | same | — |
| Call ended → idle restore | `clearCallNotification` | `STATUS_NOTIFICATION_ID` | `specialUse` | type `0` (allowlisted) | `fgs_start_failed` log only; status notification not restored, but the call banner (id 1004) is cancelled and the stuck type is logged |
| Teardown | `onDestroy`, `onTaskRemoved`, `stopSelf()` paths | none posted | no `startForeground` call; `onDestroy` stops the #489 remote-control loopback server first (switch-on lab builds only; switch-off builds have none, see docs/REMOTE-CONTROL.md), then push/Tailscale/SIP and cancels the scope, `onTaskRemoved` keeps the service alive (re-`start()`) only while an account/Tailscale/push feature is enabled or remote control is enabled | — | — |

API gates in code are `Build.VERSION.SDK_INT >=
Build.VERSION_CODES.UPSIDE_DOWN_CAKE` (API 34). Foreground service types
are not enforced below Android 14, so the idle pre-34 branches pass the
literal type `0` (the ongoing-call site passes its real mask, because the
camera and microphone types count since Android 11); each such site is allowlisted with a mandatory reason in the
checker's `ZERO_TYPE_ALLOWLIST`
(`scripts/check_foreground_service_types.py`), which is the source of
truth for the zero-type suppressions. The checker also accepts the
legacy manifest-inheriting overloads; no site in `SipForegroundService`
relies on them for its typed paths.

## Failure semantics (no silent type switching)

- **Intended mask only.** Each transition asks `FgsTypePolicy.stateMask`
  for exactly one mask and passes that mask to `startForeground`. If
  that call fails, no code path retries with a different mask — neither
  the former `onCreate` `dataSync` fallback nor the former
  phoneCall-only retry after a camera-mask failure exists any more; the
  only mask change after a failure is dropping a refused while-in-use
  bit (next bullet).
- **Refused while-in-use types: microphone and camera.** Android 14+ throws a
  `SecurityException` for the `microphone` type when the app is off
  screen, for example a call answered with the screen off, and likewise
  for `camera` on a video call off screen. On API 36 the platform routes
  the same refusal as `ForegroundServiceStartNotAllowedException`
  instead (issue #2 emulator evidence); both are treated as type
  refusals (`FgsTypePolicy.isStartRefused`). Losing the call's service
  would be worse, so the service logs `microphone_type_refused state=<state>
  mask=<decimal>` (or `camera_type_refused` for the camera bit) and asserts
  the same mask without that bit. `onAppVisible` (called when the main or
  the call screen resumes, also while dialing) asks for the full mask again
  — including the camera bit on a video call once `CAMERA` is re-granted,
  so a re-granted permission takes effect without waiting for a marker
  update. If the running service already has the refused type, a refused
  update changes only the notification and keeps the type.
- **Structured failure log.** A failed intended mask logs one line,
  `fgs_start_failed state=<state> mask=<decimal> cause=<ExceptionSimpleName>`,
  and records the same `state=`/`mask=`/`cause=` triple in
  `lastFgsFailure` on the service. Only the exception category is
  logged — never its message or payload.
- **Degrade, don't switch.** Registration failure stops the service
  (`stopSelf()`, avoiding a did-not-start crash); ongoing-call failure
  falls back to the plain call notification for that update; idle
  restore failure logs, cancels the call banner (id 1004) so it cannot
  outlive the call, records the stuck type, and leaves the status
  notification unrestored. Demotion from foreground is stopForeground-free:
  the system removes the notification when the service stops while
  foreground, and no `stopForeground` call exists.
- **Camera permission absent is not a failure.** For a video call
  without the `CAMERA` permission the policy excludes the `camera` bit
  upfront, and the service logs the info line
  `camera_type_not_asserted state=ACTIVE_VIDEO mask=<decimal>`. No
  `fgs_start_failed` line is emitted for that case.
- **Successful transitions are recorded.** Each successful
  `startForeground` stores the asserted mask in `activeFgsType` and
  logs one line, `fgs_type state=<state> mask=<decimal>`, which is the
  greppable logcat complement to `dumpsys` (which shows e.g.
  `types=0x40000000` at idle on API 34+ — the `specialUse` mask; the
  allowlisted pre-34 idle sites pass literal `0`, so `types=0` there).
- **Denied service starts.** The `start()` wrapper now returns
  `Boolean` (true iff `startForegroundService` dispatched without an
  exception) and logs `fgs_start_denied state=service_start` itself on
  failure. The boot caller logs `fgs_start_denied state=boot` and the
  incoming-SIP caller logs `fgs_start_denied state=incoming` when the
  returned value is false; other callers may ignore the return value.

## Prerequisites per state

- **Registration / idle:** service declared in the manifest with the
  type union above; the `startForeground` call inside `onCreate` is
  wrapped so a failure stops the service instead of crashing. The
  caller-side `start()` wrapper (which calls `startForegroundService`)
  returns whether the dispatch succeeded; if `startForegroundService`
  itself is refused `onCreate` never runs, and the wrapper plus the
  boot/incoming callers log `fgs_start_denied` (see above).
- **Ongoing call:** attempted only when a service instance is live
  (`activeInstance != null`; minSdk 33, so no `SDK_INT >= S` gate exists
  any more); otherwise no
  `startForeground` is attempted and a plain notification is posted.
  For the `camera` bit only — runtime `CAMERA` permission granted
  *and* the call is a video call; both are checked at notification
  time and decided by `FgsTypePolicy`. A missing `CAMERA` permission
  excludes the bit upfront (with a `camera_type_not_asserted` info
  line); an actual `startForeground` failure is recorded and falls
  back to a plain notification for that update, with no mask retry
  except the refused while-in-use bits (see Failure semantics).
  `RECORD_AUDIO` is checked at the same time and gates the `microphone`
  bit.
- **Recording:** starting/stopping a call recording makes no
  `SipForegroundService` call of its own; it runs under the call's mask.
  A permission-loss stop hook is still open (`docs/RECORDING.md`), and the
  Play Console declaration for the microphone type is still to be filed
  (`PLAY-READINESS.md`).
- **Incoming ringing:** `showIncomingCallNotification` itself makes no
  `startForeground` call and posts on the already-running service;
  `FgsTypePolicy.stateMask(RINGING, ...)` returns `null` to document
  that no-op. The ringing *flow* first calls the `start()` wrapper
  (`UnifiedCallCoordinator` incoming path, before the incoming UI), so
  if the service was not already running, ringing may rely on a fresh
  background start, and the caller now learns via the returned
  `Boolean` whether that dispatch succeeded (logging
  `fgs_start_denied state=incoming` on false). The full-screen path
  is gated by `canUseFullScreenIntentCompat`.
- **Idle restore:** same `specialUse` type as registration; the ongoing
  notification is cancelled after the status start succeeds, and on a
  failed restore as cleanup so the call banner cannot outlive the call
  (the stuck type is logged). If no service instance is live, the ongoing
  notification is cancelled and no `startForeground` is attempted at all.
- **Teardown:** `onDestroy` stops the #489 remote-control loopback
  server first, then push/Tailscale/SIP and cancels the scope without
  posting anything; `onTaskRemoved` re-starts the service
  (keep-alive) only when an enabled SIP account, embedded Tailscale,
  direct push, or (in switch-on builds) the #489 remote-control enabled marker is present;
  the `stopSelf()` paths are the `onCreate`
  failure exit above and the no-feature-configured exit after
  account sync. No teardown path switches to an unrelated type.
- **Denied starts generally:** every failure path is `runCatching` plus
  a structured log line (exception simple name only); no site attempts
  a substitute type, and no caller branches on a failed start beyond
  the `fgs_start_denied` lines above. Revoking `CAMERA` takes effect
  for the mask at the next ongoing-notification update (the policy
  then returns `phoneCall`-only).

## When incoming calls cannot be received

If the service cannot start in the foreground (start refused, or retries
exhausted) or Android ends a time-limited type (`onTimeout`, which stops
the service at once), `IncomingUnavailableNotice` posts a notification
saying why; tapping it opens the app. It is cleared by the next
successful start.

## Verification

- `python3 scripts/check_foreground_service_types.py` — exit 0 with no
  unallowlisted findings (also run in CI).
- `python3 -m unittest scripts.test_fgs_type_docs` — pins this matrix
  to the type constants, entry points, and manifest declaration above.
- `python3 scripts/test_fg_service_types.py` — pins the failure-logging
  sites (start wrapper, `onCreate`, ongoing downgrade). Run it directly
  or via `python3 -m unittest`; both must execute the tests (a direct
  run that executes zero tests is a false green).
- `FgsTypePolicyTest` (unit tests) — pins the mask matrix, including
  camera granted/denied, video off, and the ringing no-op.
- On-device exercise of API 34+ type enforcement (invalid-type
  refusal paths) remains the device-side complement to this static
  proof.
