# Call recording — design and staged implementation (issue #60)

Status: **wired, opt-in, default off (issue #60).** The persisted Settings
opt-in has a UI producer, starting goes through an explicit in-call consent
dialog, recording state is published into the call snapshot, writes are
atomic-publish (`.partial.wav` → `.wav` on confirmed non-empty stop) with a
free-space preflight, and recording stops on confirmed hold, call end,
permission loss, and conference merge. Linphone is the only engine claiming
support (`canRecordCall()`), gated on a device proof that still-pending
items at the end of this document must close; baresip fails closed. The
sections below describe the original staging design and remain the
reference for the gate/consent contract.

## Eligibility v1

A recording may start only when every gate holds at once:

| Gate | Rule | Citation |
|---|---|---|
| Identity | The call is the current call for the given call id; null/mismatched fails closed | `app/src/main/java/org/evensteven/phone/service/SipCallTransitions.kt:121-128` |
| Transport | SIP only; cellular excluded in v1 | `app/src/main/java/org/evensteven/phone/service/SipCallTransitions.kt:129` |
| Phase | `ACTIVE` only — not ringing, connecting, on hold, or ended | `app/src/main/java/org/evensteven/phone/service/SipCallTransitions.kt:130` |
| Conference | Conference/merged calls excluded in v1 | `app/src/main/java/org/evensteven/phone/service/SipCallTransitions.kt:131` |
| Consent | Per-call consent for this call (see consent contract below) | `app/src/main/java/org/evensteven/phone/service/SipCallTransitions.kt:132` |
| Engine | The active engine reports recording support | `app/src/main/java/org/evensteven/phone/service/SipCallTransitions.kt:132` |
| Permission | `RECORD_AUDIO` granted at start time (revoked permission disables recording) | `app/src/main/java/org/evensteven/phone/service/SipCallTransitions.kt:132` |

The same gate set is mirrored for the future in-call tile without any UI
state, as a primitive predicate plus a `UnifiedCallInfo` overload
(`app/src/main/java/org/evensteven/phone/ui/incall/InCallLogic.kt:264-295`).
Call state carries the outcome, not the request: `recordState` defaults
to `OFF` and `canRecord` defaults to `false`
(`core-model/src/main/kotlin/org/evensteven/phone/model/UnifiedCallInfo.kt:54-55`),
with `RecordState { OFF, RECORDING, FAILED }` beside `CallPhase`
(`core-model/src/main/kotlin/org/evensteven/phone/model/CallEnums.kt:30-34`).
Pure copy helpers move only that state on an identity match —
`recordingStarted` / `recordingStopped` / `recordingFailed`
(`app/src/main/java/org/evensteven/phone/service/SipCallTransitions.kt:135-148`) —
mirroring the neighbouring `hold`/`toggleMute` shape
(`app/src/main/java/org/evensteven/phone/service/SipCallTransitions.kt:97-110`).
Stopping an active recording when the call leaves `ACTIVE` (hold, end)
is the future caller's job; the predicate itself stops nothing.

Explicitly out of v1 eligibility: cellular calls (transport gate,
`app/src/main/java/org/evensteven/phone/service/SipCallTransitions.kt:129`),
conference calls
(`app/src/main/java/org/evensteven/phone/service/SipCallTransitions.kt:131`),
video-call-specific behaviour, and any engine without confirmed support
(engine gate,
`app/src/main/java/org/evensteven/phone/service/SipCallTransitions.kt:132`).

## Consent contract (placeholder — maintainer decision pending)

Recommended contract, not yet implemented anywhere:

- **Per-call dialog every start.** Each recording start asks explicitly
  for that call; a remembered "always" choice is a separate maintainer
  decision. A future settings master toggle, if one is added, would only
  enable the option — it must never substitute for per-call consent.
  The default-off settings precedent is the custom-ringback flag
  (`app/src/main/java/org/evensteven/phone/data/SettingsRepository.kt:35`).
- **Pending decisions:** local-user consent only vs. a remote-party
  announcement/beep (no SIP precedent exists in this tree), and the
  exact wording/timing of the dialog. Both are maintainer decisions.
- **No legal determination.** This document makes no claim about the
  lawfulness of recording in any jurisdiction; consent UX and
  disclosure wording require a maintainer decision before any enabling
  PR, consistent with the Play review gate on recordings and consent
  (`PLAY-READINESS.md:21-25`).
- In this change there is no dialog, no tile, and no consent state: the
  `consentGiven` input to the predicate
  (`app/src/main/java/org/evensteven/phone/service/SipCallTransitions.kt:124`)
  has no producer yet, so the predicate can only return false in
  practice.

## Engine honesty

- The shared contract fails closed by default:
  `canRecordCall`/`startRecording`/`stopRecording` all default to
  `false` (`sip-api/src/main/kotlin/org/evensteven/phone/sip/SipEngine.kt:97-103`),
  mirroring the `reconcileEnd` fail-closed default
  (`sip-api/src/main/kotlin/org/evensteven/phone/sip/SipEngine.kt:84`).
- Any future persistent indicator **must follow engine-confirmed
  state**, never the button tap: implementations return true only after
  the native engine confirms recording
  (`sip-api/src/main/kotlin/org/evensteven/phone/sip/SipEngine.kt:90-96`).
  The Linphone implementation follows the `setHold` honest-acceptance
  precedent — true only if the native call was accepted and the call
  identity still matches, with category-only (exception simple name)
  failure logging
  (`engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt:1049-1058`,
  `engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt:1069-1102`).
- Linphone staging: `canRecordCall()` is true because the pinned SDK
  (5.4.129; `gradle/libs.versions.toml:11`) exposes recording —
  javap-verified on the cached AAR (read-only, outside this tree):
  `Call.startRecording(): void`, `Call.stopRecording(): void`,
  `Call.isRecording(): boolean`, `CallParams.get/setRecordFile(String)`,
  `Core.get/setRecordFile(String)`. The implementation sets the record
  file on fresh call params from `core.createCallParams(call)` and
  applies them via `call.params`, mirroring the existing
  create-params-then-apply pattern used for video toggles
  (`engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt:829-847`);
  it then returns true only if `call.isRecording` confirms after start
  (`engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt:1069-1088`).
  **Unverified on device:** which record-file setting actually controls
  `Call.startRecording`, whether the mix contains both directions, and
  hold/mute/video interplay. A void-API start gives no failure return,
  so confirming `isRecording` is the start-time honesty check; a
  file-nonempty check at start time was deliberately not added because
  a just-started file may legitimately still be header-only — nonempty
  verification belongs to stop/store verification in the enabling PR.
- Call termination stops a live recording best-effort before the ended
  event is emitted, only when `call.isRecording` is actually true (no
  new tracking map):
  `engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt:1337-1353`.
- Baresip is explicitly unsupported: `Capabilities.recording` defaults
  to false (`engine-baresip/src/main/kotlin/org/evensteven/phone/sip/baresip/BaresipNativePort.kt:39`),
  `Feature.RECORDING` exists for honest unsupported reporting
  (`engine-baresip/src/main/kotlin/org/evensteven/phone/sip/baresip/BaresipNativePort.kt:107`),
  and the adapter gates pre-port, logs
  `recording unsupported …: RECORDING`, and returns false for all three
  operations — including when a build claims `recording = true`,
  because no port recording operation exists yet (staged until a real
  native port exists; never default-true)
  (`engine-baresip/src/main/kotlin/org/evensteven/phone/sip/baresip/BaresipSipEngine.kt:547-579`).
  The test fake needs no recording surface because the adapter never
  reaches the port
  (`app/src/engineFullTest/java/org/evensteven/phone/sip/baresip/FakeBaresipPort.kt:8-14`).

## Storage design (design only — no store code in this change)

- **Location:** app-private `filesDir/call_recordings/`, following the
  `filesDir` precedent of `custom_ringback`
  (`app/src/main/java/org/evensteven/phone/service/CustomRingbackManager.kt:28`).
- **Naming:** `<uuid>.partial` while recording; **no** remote number,
  name, or account in the filename (log-leak surface risk noted in
  `PRIVACY.md:16`).
- **Atomic publish:** rename `<uuid>.partial` to `<uuid>.wav` only on a
  verified stop (engine confirms not-recording; file nonempty). An
  interrupted or failed write never publishes: the `.partial` file is
  discarded, not promoted. This deliberately does **not** copy the
  ringback manager's direct-overwrite copy
  (`app/src/main/java/org/evensteven/phone/service/CustomRingbackManager.kt:31-39`).
- **Deletion path:** explicit per-recording delete and delete-all,
  covering both final `.wav` files and orphaned `.partial` files.
- **Exhaustion preflight:** check free space before start and fail the
  recording (never the call) when insufficient; mid-write exhaustion
  discards the partial. Exact threshold is an enabling-PR decision.
- **Retention/encryption:** open maintainer decisions (plaintext vs.
  encrypted at rest; TTL/cap vs. the no-automatic-expiry precedent for
  local records in `PRIVACY.md:24`). Until decided, no retention code.
- Backups already inherit app-wide exclusion:
  `android:allowBackup="false"`
  (`app/src/main/AndroidManifest.xml:60`,
  `PRIVACY.md:20`).

## Format

WAV only for v1: the store-chosen path ends `.partial.wav` while
recording and `.wav` after publish. Container/format proof (both
directions audible, no truncation) is a device-test obligation in the
enabling PR using the lab WAV graders; nothing in this change proves
on-device format or content.

## Foreground-service microphone type (follow-up S4, deferred)

`RECORD_AUDIO` is declared (`app/src/main/AndroidManifest.xml:9`) and
requested at startup (`app/src/main/java/org/evensteven/phone/ui/MainPermissionDecisions.kt:7`),
and the `FOREGROUND_SERVICE_MICROPHONE` permission is declared
(`app/src/main/AndroidManifest.xml:33`), but the service type list is
`phoneCall|dataSync|camera` with no `microphone`
(`app/src/main/AndroidManifest.xml:184`), and both `startForeground`
sites compute only phoneCall/camera types
(`app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt:430-436`,
`app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt:537-540`).
The enabling PR must add the `microphone` FGS type while recording
(manifest + runtime type), plus a permission-loss stop hook (none
exists today — the only `RECORD_AUDIO` request is the startup one at
`app/src/main/java/org/evensteven/phone/ui/MainPermissionDecisions.kt:7`),
and prove it on Android 14+ devices. This change makes **no** manifest
or FGS changes.

## Documentation updates required in the enabling PR (not now)

Because this change captures nothing, `docs/DATA-FLOW.md` and
`PRIVACY.md` are intentionally **not** edited here: the "no
call-recording feature was found" inventory remains accurate because
the predicate and engine ops are unconsumed
(`docs/DATA-FLOW.md:156-159`, microphone row
`docs/DATA-FLOW.md:43`). The PR that actually enables recording must,
in the same change:

- inventory the `call_recordings` file flow in `docs/DATA-FLOW.md`
  (storage rows near `docs/DATA-FLOW.md:113`, permission row
  `docs/DATA-FLOW.md:150`, and the unknown-variant row
  `docs/DATA-FLOW.md:220`);
- add a recording bullet to `PRIVACY.md` (the voice bullet today covers
  only audio supplied to the peer, `PRIVACY.md:11`);
- re-run the Play review for recordings, disclosures and Data safety
  (`PLAY-READINESS.md:21-25`) against the exact build that enables it.

Until that PR, any text claiming recording exists would be false.

## Deferred (out of scope for this change)

- Recording store code (partial publish, deletion, exhaustion
  preflight) — design above only.
- UI: consent dialog, recording tile, persistent indicator,
  notification stop action, settings master toggle.
- Coordinator wiring: nothing consumes `canRecord`,
  `recordingTileEnabled`, or the engine recording ops yet.
- FGS `microphone` type (S4 above) and permission-loss stop.
- `docs/DATA-FLOW.md` / `PRIVACY.md` edits (required in the enabling
  PR, wrong to make while the feature captures nothing).
- Actual recording enablement and on-device proof (synthetic
  both-direction audio, declined consent, unsupported engines, storage
  exhaustion, mid-call stop/teardown).
