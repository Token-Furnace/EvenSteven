# Foreground service types by call state (issue #2)

This matrix documents which foreground-service type mask each
`SipForegroundService` state passes to `startForeground`, which manifest
prerequisites gate it, and where the machine-checked proof lives. The doc
is pinned to the code by `scripts/test_fgs_type_docs.py`; the masks
themselves are audited against the manifest by
`scripts/check_foreground_service_types.py` (CI). If a row below stops
matching the code, the pinning test fails.

## Manifest declaration

`SipForegroundService` is declared with
`android:foregroundServiceType="phoneCall|dataSync|camera"` and the
permissions `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_PHONE_CALL`,
`FOREGROUND_SERVICE_MICROPHONE`, `FOREGROUND_SERVICE_CAMERA`, and
`FOREGROUND_SERVICE_DATA_SYNC`.

- `FOREGROUND_SERVICE_TYPE_PHONE_CALL` — used by every ongoing-call and
  idle/registration path below.
- `FOREGROUND_SERVICE_TYPE_DATA_SYNC` — fallback only, when the
  registration/idle `phoneCall` start is refused (see `onCreate`).
- `FOREGROUND_SERVICE_TYPE_CAMERA` — added only for video calls whose
  `CAMERA` permission is granted (see `showOngoingCallNotification`).
- `FOREGROUND_SERVICE_TYPE_MICROPHONE` — intentionally never passed:
  no call site in `SipForegroundService.kt` uses the microphone type
  token. Audio capture runs under the declared call types; the
  `FOREGROUND_SERVICE_MICROPHONE` permission stays declared, but the
  type mask is never asserted.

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
| Registration / idle (service start) | `onCreate` | `STATUS_NOTIFICATION_ID` | `phoneCall`, retry `dataSync` on failure | type `0` (allowlisted) | both fail → `stopSelf()` (no did-not-start crash) |
| Ongoing active call (incl. active audio) | `showOngoingCallNotification` | `ONGOING_FOREGROUND_NOTIFICATION_ID` | `phoneCall\|camera` iff video call **and** `CAMERA` permission granted, else `phoneCall` | type `0` (allowlisted) | retry `phoneCall`-only, then plain notification (no FGS promotion) |
| Recording while on a call | (none — no service call) | unchanged ongoing-call notification | unchanged: `microphone` type is never asserted (see below) | same | — |
| Incoming ringing | `showIncomingCallNotification` | incoming-call notification | no `startForeground` call — posts on the already-running service | same | — |
| Call ended → idle restore | `clearCallNotification` | `STATUS_NOTIFICATION_ID` | `phoneCall` | type `0` (allowlisted) | log only; status notification not restored |
| Teardown | `onDestroy`, `onTaskRemoved`, `stopSelf()` paths | none posted | no `startForeground` call; `onDestroy` stops push/Tailscale/SIP and cancels the scope, `onTaskRemoved` keeps the service alive (re-`start()`) only while an account/Tailscale/push feature is enabled | — | — |

API gates in code are `Build.VERSION.SDK_INT >=
Build.VERSION_CODES.UPSIDE_DOWN_CAKE` (API 34). Foreground service types
do not exist below Android 14, so the pre-34 branches pass the literal
type `0`; each such site is allowlisted with a mandatory reason in the
checker's `ZERO_TYPE_ALLOWLIST`
(`scripts/check_foreground_service_types.py`), which is the source of
truth for the zero-type suppressions. The checker also accepts the
legacy manifest-inheriting overloads; no site in `SipForegroundService`
relies on them for its typed paths.

## Prerequisites per state

- **Registration / idle:** service declared in the manifest with the
  type union above; the `startForeground` call inside `onCreate` is
  wrapped so a failure stops the service instead of crashing. The
  caller-side `start()` wrapper (which calls `startForegroundService`)
  only logs a refusal and returns `Unit` — callers do not learn whether
  the start succeeded, and if `startForegroundService` itself is refused
  `onCreate` never runs.
- **Ongoing call:** attempted only when `SDK_INT >= S` (API 31) and a
  service instance is live (`activeInstance != null`); otherwise no
  `startForeground` is attempted and a plain notification is posted.
  For the `camera` bit only — runtime `CAMERA` permission granted
  *and* the call is a video call; both are checked at notification
  time. A refusal downgrades to `phoneCall`-only, then to a plain
  notification for that update. Active call audio runs under this same
  `phoneCall` mask; there is no separate audio state and no
  `RECORD_AUDIO`-gated type promotion in the service.
- **Recording:** starting/stopping a call recording makes no
  `SipForegroundService` call and asserts no `microphone` type. This is
  an open decision, not a settled one: `docs/RECORDING.md` states the
  enabling change must add the `microphone` type while recording plus a
  permission-loss stop hook, and `PLAY-READINESS.md` leaves the
  microphone service type unchecked. Until that decision lands, the
  accurate statement is only that no call site passes the token.
- **Incoming ringing:** `showIncomingCallNotification` itself makes no
  `startForeground` call and posts on the already-running service. The
  ringing *flow* first calls the log-only `start()` wrapper
  (`UnifiedCallCoordinator` incoming path, before the incoming UI), so
  if the service was not already running, ringing may rely on a fresh
  background start — including the `onCreate` `dataSync` fallback type
  — and neither outcome is checked by the caller. The full-screen path
  is gated by `canUseFullScreenIntentCompat`.
- **Idle restore:** same `phoneCall` type as registration; the ongoing
  notification is cancelled only after the status start succeeds. If no
  service instance is live, the ongoing notification is cancelled and
  no `startForeground` is attempted at all.
- **Teardown:** `onDestroy` stops push/Tailscale/SIP and cancels the
  scope without posting anything; `onTaskRemoved` re-starts the service
  (keep-alive) only when an enabled SIP account, embedded Tailscale, or
  direct push is configured; the `stopSelf()` paths are the `onCreate`
  double-failure exit above and the no-feature-configured exit after
  account sync. No teardown path switches to an unrelated type.
- **Denied starts generally:** every failure path is `runCatching` plus
  a log line; no site distinguishes `SecurityException` (e.g. revoked
  permission) from a background-start refusal, and no caller branches on
  a failed start. Revoking `CAMERA` takes effect for the mask at the
  next ongoing-notification update (downgrade to `phoneCall`-only).
  The `dataSync` fallback exists only in `onCreate`; a service that
  lands on `dataSync` keeps that type until a later ongoing/idle
  `startForeground` re-promotes it to `phoneCall` — including while
  ringing. Whether that fallback and the declared-but-unused
  `FOREGROUND_SERVICE_MICROPHONE` permission satisfy Play's
  foreground-service declarations is the open `PLAY-READINESS.md`
  gate; this doc records code behaviour only and decides neither.

## Verification

- `python3 scripts/check_foreground_service_types.py` — exit 0 with no
  unallowlisted findings (also run in CI).
- `python3 -m unittest scripts.test_fgs_type_docs` — pins this matrix
  to the type constants, entry points, and manifest declaration above.
- `python3 scripts/test_fg_service_types.py` — pins the failure-logging
  sites (start wrapper, `onCreate` retries, ongoing retry/downgrade).
  Run it directly or via `python3 -m unittest`; both must execute the
  tests (a direct run that executes zero tests is a false green).
- On-device exercise of API 34+ type enforcement (invalid-type
  refusal paths) remains the device-side complement to this static
  proof.
