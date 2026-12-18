# FINDINGS — issue #44 (baresip native dialogs, host-side slice)

Base: `origin/main@e19cb560c173de5b0ba90586ef5c8ee82c9b8cab` (fetched
2026-12-17). Branch: `fix/issue44-baresip-dialogs`.

## Dependency status: PR #298 / issue #43 NOT merged

`gh pr view 298` does not resolve on `noizemind/NovaDialer`, and
`origin/main` does not contain the #43 native-port adapter. The adapter
exists only on branch `fix/issue43-baresip-native-port`
(`e76ab50` + docs `461d9ce`): `NativeBaresipPort.kt` implements the
account/registration lifecycle over a guarded JNI bridge, and **stubs
every dialog operation** (`makeCall`/`answer`/`decline`/`hangup` →
`Result.Unsupported(AUDIO_CALL/VIDEO_CALL)`, `dialogState` → `Unknown`).

Because #298 is not merged, this change is stacked by construction, not
by base branch: it branches off `origin/main` and adds the dialog seam
in a **new file** (`BaresipDialogPort.kt`) that references only the
`BaresipNativePort` interface already on main. It does not modify
`NativeBaresipPort.kt`, so after #43 merges the two compose with no
file conflict: production wiring is
`NativeBaresipDialogPort(NativeBaresipPort(...), JniBaresipDialogBridge())`
— registration side from #43, dialog side from here. **Refs #44, Refs
#43; do not merge before #298/#43 lands and the composition is wired.**
This PR is based on `main`, but its dialog operations only become real
once composed over the #43 adapter and a pinned native build exists.

## Done

- Inventory (main): `BaresipSipEngine.makeCall/answer/decline/hangup`
  already routed through `BaresipNativePort` with selected-account +
  `SipTarget`-resolved destination, incoming bound to the event's
  originating `accountId` (unknown account → port hangup, never
  announced), progress (`CallRinging(false)`), early media
  (`CallRinging(true)`), connected (`CallConnected`), and terminal
  (`CallEnded(reason)`) mapping mirroring `LinphoneEngine` event kinds;
  one-terminal-per-call already guaranteed by entry removal +
  tombstones + teardown stash, including synchronous-end-during-hangup.
  No production `BaresipNativePort` dialog implementation existed.
- New `BaresipDialogPort.kt`:
  - `BaresipDialogBridge` — bridge seam for dialog ops with fail-closed
    Kotlin defaults (null = no native entry point → explicit
    `Unsupported` at the port layer).
  - `JniBaresipDialogBridge` — guarded lazy `System.loadLibrary("baresip")`
    plus the exact JNI externals a pinned shim must export
    (`nativeMakeCallOp(accountId,target,video,epoch)`,
    `nativeAnswerOp`, `nativeDeclineOp(callId,epoch,busy)`,
    `nativeHangupOp(callId,epoch)`, `nativeDialogStateOp`); absent
    library/symbols → null/`Unknown`, never a crash, never a fabricated
    success. Same library name and `-43xx`-style error numbering family
    as the #43 adapter (dialog codes `-4401/-4402`).
  - `NativeBaresipDialogPort` — a `BaresipNativePort by delegate`
    delegating port overriding only dialog ops: capability gates first
    (`audio`/`video` → explicit `Unsupported(Feature)`, bridge
    untouched), epoch minted via `BaresipNativePort.mintCallEpoch()` and
    handed to the bridge before dialog creation, native refusal →
    `Result.Error(code)` (code only), busy flag forwarded on decline,
    stale-epoch safety delegated to the bridge per the interface
    contract. **No engine switching, no transport fallback, no silent
    downgrade anywhere in this seam.**
- `BaresipSipEngine.answer`: no-dialog paths are now explicit —
  unknown/ended/cancelled call logs `answer refused: unknown call`,
  answered-or-connected call logs `answer refused: call not awaiting
  answer`; both remain port-free no-ops (previously silent).
- Tests: new `BaresipDialogPortTest` (16 cases) listed under Evidence.

## Evidence

Host JVM only (gradle 8.11.1 from the wrapper dist, SDK
`cursor-20261206T175939Z-5494dc4b3e7b/sdk`):

- `gradle :app:testDebugUnitTest --tests "*BaresipDialogPortTest" --tests "*BaresipSipEngineTest"`
  → **135 tests, 0 failures** (16 new + 119 existing engine).
- `gradle :app:testDebugUnitTest` (full) → **1713 tests, 0 failures,
  0 errors, 0 skipped** (101 classes).

New coverage, through the real engine over a counting fake bridge:
outgoing happy path (progress → early media → connected → hangup ack →
exactly one `local hangup` terminal, late duplicate end suppressed);
remote busy (`SIP 486 Busy Here`, once); local cancel-before-answer
ack; synchronous native end during hangup keeps native reason, once;
incoming bound to originating account, answer → connected → remote
disconnect once; incoming for unknown account hung up at bridge, never
announced; remote cancel-before-answer (`487`) then answer is an
explicit no-dialog no-op; decline(busy=true) forwards flag+epoch;
unsupported media (link missing, video-capability false, audio-capability
false) → explicit `Unsupported`/log, bridge untouched where gated, and
the same engine proceeds once the bridge exists (no engine switch);
no-dialog answer/hangup/decline → explicit errors, zero bridge calls;
native refusal (503/500) → `Error`, call survives; `dialogState`
0/1/other → Alive/Ended/Unknown; non-dialog ops delegate unchanged.

## Unmet — native peer proof (same known blocker, not re-escalated)

**UNMET pending a pinned libbaresip build**, per
`~/development/tmp/issue43-completion-findings.md` and PR #298 FINDINGS:
no pinnable build staged; VM132 busy/95% full/no NDK; VM123 unreachable
from VM132; historical `.so` JNI exports (`Java_com_tutpro_baresip_*`)
do not match either the #43 externals or the dialog externals declared
here. Therefore NOT proven: inbound/outbound answer against a real SIP
peer, bidirectional audio, acknowledged hangup on the wire, busy/
cancel/remote-disconnect on the wire. The regression proof above is
the honest host-side slice only. No native library is vendored, loaded
in production wiring, or added to any payload by this change.

## Play / policy impact

None: no SDK, permission, manifest, role, store-copy, data-flow, or
delivery change; no new native payload in the base or any split.
`JniBaresipDialogBridge` only declares externals and loads lazily if a
future wiring constructs it; nothing constructs it in production code
yet. baresip attribution/GPL-source duties remain with the #43 pinned
build when it is staged (unchanged by this PR).

## Unsure

- The exact native reason strings a pinned shim will emit for
  busy/cancel/remote-disconnect (engine forwards `CallEnded.reason`
  verbatim, mirroring Linphone's `SIP <code> <phrase>` forwarding; the
  shim owns the wording). UI display of those strings is unverified
  against a real dialog.
- Whether the #43 adapter's capability mask will report `audio=true`
  only once its bridge gains dialog entry points; until then the
  composed port correctly stays fail-closed (`Unsupported`), but the
  exact flag-ownership split between the two adapters is a wiring
  decision for whoever lands the composition.
- Production composition point: no factory currently constructs
  `BaresipSipEngine` at all on main, so where
  `NativeBaresipDialogPort` gets composed (engine-selection wiring) is
  out of scope here and should be done with/after #43 + #47.
- JNI signature choices (`nativeMakeCallOp` returning call-id-or-null)
  are proposals for the future shim; a native refusal and a missing
  entry point both surface as unsupported at that seam, distinguished
  only by the port-level `Error` path when a code is returned.

## How to check differently

- Against a pinned build: run the same `BaresipDialogPortTest`
  scenarios with `JniBaresipDialogBridge` backed by the staged shim on
  a device/emulator against VM123 `sip-test-pbx` (or an isolated local
  registrar), asserting one terminal event and bidirectional audio —
  that is the acceptance proof this PR explicitly does not claim.
- Replay: point the fake bridge at scripted `CallEnded` reason strings
  (`486`, `487`, `200 OK`, transport error) and confirm the listener
  sees exactly one terminal per call id across reciprocal teardown.
