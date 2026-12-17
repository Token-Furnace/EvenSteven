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
above; the checker enforces this (`fgs-type-undeclared`).

## State matrix

| State | Entry point | Notification | API 34+ mask | Pre-34 | Fallback |
|---|---|---|---|---|---|
| Registration / idle (service start) | `onCreate` | `STATUS_NOTIFICATION_ID` | `phoneCall`, retry `dataSync` on failure | type `0` (allowlisted) | both fail → `stopSelf()` (no did-not-start crash) |
| Ongoing active call | `showOngoingCallNotification` | `ONGOING_FOREGROUND_NOTIFICATION_ID` | `phoneCall\|camera` iff video call **and** `CAMERA` permission granted, else `phoneCall` | type `0` (allowlisted) | retry `phoneCall`-only, then plain notification (no FGS promotion) |
| Incoming ringing | `showIncomingCallNotification` | incoming-call notification | no `startForeground` call — posts on the already-running service | same | — |
| Call ended → idle restore | `clearCallNotification` | `STATUS_NOTIFICATION_ID` | `phoneCall` | type `0` (allowlisted) | log only; status notification not restored |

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
  type union above; `startForegroundService` is wrapped so a failure
  stops the service instead of crashing.
- **Ongoing call:** for the `camera` bit only — runtime `CAMERA`
  permission granted *and* the call is a video call; both are checked
  at notification time. A refusal downgrades to `phoneCall`-only, then
  to a plain notification for that update.
- **Incoming ringing:** relies on the already-running foreground
  service from registration (no per-state type change) and on the
  full-screen-intent path in `showIncomingCallNotification`.
- **Idle restore:** same `phoneCall` type as registration; the ongoing
  notification is cancelled only after the status start succeeds.

## Verification

- `python3 scripts/check_foreground_service_types.py` — exit 0 with no
  unallowlisted findings (also run in CI).
- `python3 -m unittest scripts.test_fgs_type_docs` — pins this matrix
  to the type constants, entry points, and manifest declaration above.
- On-device exercise of API 34+ type enforcement (invalid-type
  refusal paths) remains the device-side complement to this static
  proof.
