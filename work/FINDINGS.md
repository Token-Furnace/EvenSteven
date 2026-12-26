# #1355 / PR #1406 shape-B park delta — FINDINGS

Lane g1355, head b0c6bb0162ee2efdf6b768221bd80e2862b101df (detached), worktree
/var/tmp/opencode/wt1406 (disposable). Base = b0c6bb0162 (PR #1406 head = Steve's
honor+rollback). Delta = work/1355-delta.patch = `git diff HEAD` (base..tree).

## What changed (replaced Steve's honor+rollback with shape-B park)

Steve's mechanism (removed):
- `ScreenedIncoming.kt`: `telecomHoldIsAnswerInFlight(telecomRequested, hold)` seam
  (= `telecomRequested && hold`) honoring the ring-time hold.
- `UnifiedCallCoordinator.kt`: `telecomHoldWhileSimRinging && !telecomHoldIsAnswerInFlight(...)`
  refusal bypass → honor + `armTelecomHoldRollback(callId, ringingCellIdOf(snap))`
  with `TELECOM_HOLD_ROLLBACK_GRACE_MS = 1500L` single-shot grace, `rollbackTelecomHonoredHold`
  (engine resume `setSipHold(sipCallId, false)`), `telecomHoldRollbackTick` snapshot-tick
  rollback. Fields `telecomHoldRollbackCallId/CellularId/Job`, helpers
  `ringingCellIdOf`/`cellularLegs`/`clearTelecomHoldRollback`. Const `TELECOM_HOLD_ROLLBACK_GRACE_MS`.

Shape-B park (added):
- `ScreenedIncoming.kt`: kept `isTelecomHoldWhileSimRinging` refusal predicate (telecomRequested &&
  hold && phase INCOMING/RINGING) consulted at all times; doc updated to describe the park.
- `UnifiedCallCoordinator.kt` `setSipHold`: when `isTelecomHoldWhileSimRinging` → park:
  `connection?.setOnHold()` (STATE_HELD lie to Telecom), `return true`, engine NOT held,
  record `ParkedTelecomHold(sipCallId, ringingSimCallId, token)`, schedule watchdog.
  Already-parked same-leg branch re-schedules watchdog + `setOnHold` + `return true`.
  Real (non-ringing) Telecom hold clears stale park; `!hold` unhold while parked clears park +
  `connection?.setActive()` + `return true` (no engine resume).
- SIM answer transition (`pauseActiveSipCallIfAny`, reached from snapshot `ringing->ACTIVE`)
  applies the real engine hold via `applyParkedTelecomHoldIfAnswered(sipCallId)` with
  `source = connection` (#844 `sipParkedByApp` untouched), only once SIM no longer
  INCOMING/RINGING, idempotent (park cleared before `setSipHold(sipCallId, true, source=connection)`).
- SIM ends unanswered / replaced: collector `parkedSimGone` → `resumeParkedTelecomHoldIfUnanswered(previousId)`:
  clears park + `connection?.setActive()`, no engine touch.
- `clearSipActiveCall`: `clearParkedTelecomHold(callKey)` before `crossTransportHolds.onSipCallEnded(callKey)`.
- Helpers: `clearParkedTelecomHold`, `hasParkedTelecomHold`, `applyParkedTelecomHoldIfAnswered`,
  `resumeParkedTelecomHoldIfUnanswered`, `scheduleParkedTelecomHoldTimeout`, field
  `parkedTelecomHoldWatchdogJob`, const `PARKED_TELECOM_HOLD_TIMEOUT_MS = 30_000L`.

## E3 re-arm loop — file:line proof (checker requirement)

`UnifiedCallCoordinator.kt`:
- `scheduleParkedTelecomHoldTimeout(callId, token)` at :4393.
- Watchdog job cancel + re-schedule (already-parked branch re-schedules) at :4397-4398.
- `while (true)` re-arm loop at :4399; `delay(PARKED_TELECOM_HOLD_TIMEOUT_MS)` at :4400.
- Re-arm while still ringing: `if (parkedRinging) { ... if (overall bound reached) expire; continue }`
  at :4405-4424 (`continue` = re-arm, no engine call; #827 engine never held).
- Overall bound so park cannot stick forever while ringing: `PARKED_TELECOM_HOLD_MAX_MS =
  5 * PARKED_TELECOM_HOLD_TIMEOUT_MS` at :463, `parkedTelecomHoldStartedAtMs` set at park mint
  :4068, bound checked at :4414-4416.
- Already-parked branch re-schedules the watchdog at :4063 (`scheduleParkedTelecomHoldTimeout(callId, parked.token)`).
- Park mint schedules watchdog at :4078.

No `scheduleHoldTimeout` engine loop, no `runHoldIssue`, no `pendingHolds.begin` inside the park
branch — engine untouched (#827 continuous both-ways audio).

## Test results (es-ship run -- ./gradlew --offline -PwithoutEmbeddedTailscale=true :app:testDebugUnitTest)

Targeted run (my classes + regression pins): 57 tests, 0 failures.
Full :app:testDebugUnitTest suite: **4030 tests, 0 failures, 0 errors, 1 skipped** (BUILD SUCCESSFUL,
exit 0, ~8m33s on builder VM132/VM19400 — never the leads VM).

Green classes include:
- SipHoldHeadsetAnswer1355Test (shape-B failing-first pins, replaces Steve's honor-seam pins)
- SipConnectionActiveWhileSimRingsWiringTest (refusal → park pin)
- TelecomHoldWhileSimRingingParkWiringTest (new; E1/E2 marker fixes: `rebuildSipCallInfo(` end for
  unansweredRingingSimEnd..., `val secondary = _sipSecondaryLeg.value` end for sipCallEndDropsParkedHold)
- ScreenedIncomingTest, IncomingRingWiringTest (refusal-order pins still hold), QuietSimAnswerParkResumeWiringTest,
  SipAutoResumeAfterSimEndWiringTest.

## Patch

work/1355-delta.patch — 5 files, 583 insertions(+), 210 deletions(-). `git apply --check` reports
"patch does not apply" only because changes are already in the working tree (patch content is the
exact base→tree diff; verified by git diff --stat). Not pushed; worktree disposable.

## Grading

Delta built: yes. Tests green: 4030/4030 (0 failures). E3 re-arm proof: UnifiedCallCoordinator.kt:4393-4424
(while(true) re-arm with `continue` while parked SIM still INCOMING/RINGING, :4063 already-parked re-schedule,
:463 overall 150s bound). No GitHub writes, no push.
