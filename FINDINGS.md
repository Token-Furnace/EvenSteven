# Issue #47 — runtime SIP engine selection: findings

Branch: `fix/issue47-runtime-engine-selection` (off `origin/main` e19cb56).
No device/emulator used. Implements #47; relates to #13.

## What was already there (verified on this base)

- Pure selection logic already existed: `EngineSelection.resolve/decideSwitch`,
  `EngineChoiceParser`, `SipEngineKind { LINPHONE, BARESIP }`, and the persisted
  raw choice `sip_engine_choice` (`SettingsRepository.sipEngineChoiceRaw`,
  decoded verbatim by `SettingsSnapshotMapper`, absent = null).
- `UnifiedCallCoordinator.ensureEngine()` already deferred switches while a
  call/outgoing request was pending and disposed only at the #46 boundary —
  but availability was hardcoded to `setOf(EngineSelection.currentKind)`
  (Linphone) and construction went through a single `createSipEngine` lambda
  that constructs `LinphoneEngine` directly in `EvenStevenApp`. A second
  engine therefore had no selection path, and no counting-factory regression
  proof existed. **That is the gap this change closes.**

## Implemented

- New pure-JVM `sip/SipEngineFactoryRegistry.kt`: holds the injected
  `Map<SipEngineKind, (VoipEngineListener) -> SipEngine>`; map keys are the
  availability set. `createSelected()` resolves the persisted choice first:
  unavailable → `Unavailable` with **zero factory calls**; selected factory
  throws → `Failed(kind, throwableSimpleName)` with **no other factory
  called** (message text never carried). Absent choice → Linphone default
  (`EngineSelection.currentKind`), so existing installs are unchanged.
- `UnifiedCallCoordinator`: constructor seam changed from
  `createSipEngine: ((VoipEngineListener) -> SipEngine)?` to
  `sipEngineFactories: Map<...> = emptyMap()`. `ensureEngine()` now derives
  availability from the registry, delegates switch decisions and creation to
  it, keeps the #46 `EngineBinding` + `@Synchronized` dispose-before-install
  sequence, and on `Unavailable` sets `engineInitError` and
  `_lastStrictError` (existing user-visible strict-error surface) to the new
  localized string. Failed init now surfaces only the exception simple name
  (previously `SimpleName: message` could put throwable text into account
  status detail).
- `EvenStevenApp`: passes `mapOf(LINPHONE to { LinphoneEngine(...) })`.
  **No BARESIP entry**: `BaresipSipEngine` exists but there is no concrete
  `BaresipNativePort` implementation in this build (interface only), so
  claiming BARESIP availability would be false. A persisted `BARESIP`
  choice in production today therefore yields the unavailable message with
  no fallback — exactly the fail-closed behavior; it becomes constructible
  the moment a real port + factory joins the map.
- New string `route_err_sip_engine_unavailable` in English and every
  supported locale (18: ar, be, de, es, et, fa, fi, iw, ja, lt, lv, ru, ug,
  uk, zh-rCN, zh-rHK, zh-rSG, zh-rTW). **Translations are machine-translated**
  by the author and were not reviewed by native speakers.
- Switching choice (documented): **deferred, not rejected**. While a SIP call
  is active/ringing or an outgoing request is pending, `ensureEngine()` keeps
  the instance the call is bound to and constructs nothing; the persisted
  choice is left untouched and applies on a later `ensureEngine()` once idle
  (then only after the old instance's #46 disposal succeeds). An unavailable
  selection while an engine is running likewise keeps the running instance;
  at startup it constructs nothing and shows the unavailable message.

## Evidence run (host, offline Gradle 8.11.1 cached dist, SDK /tmp/android-sdk)

Note: this checkout has no `gradlew` and `app/libs/tailscale-bridge.aar` is
gitignored/absent locally. For local compilation only, a stub AAR was built
in the ignored `app/libs/` (org.evensteven.tsbridge signatures + copied jni
libs); it is **not** part of the commit and CI must use the real gomobile AAR
(`scripts/build-tailscale-bridge.sh`).

- Narrow:
  `gradle --offline :app:testDebugUnitTest --tests "...SipEngineFactoryRegistryTest" --tests "...EngineSelectionTest" --tests "...EngineSwitchSynchronizationTest"`
  → BUILD SUCCESSFUL; 38 tests, 0 failures (Registry 9, Selection 24, Sync 5).
- Full affected suite: `gradle --offline :app:testDebugUnitTest`
  → BUILD SUCCESSFUL; 101 suites, 1708 tests, 0 failures/errors/skipped.
- `python3 scripts/check_locale_parity.py` → failures=0 (24 pre-existing
  warnings); `python3 -m unittest scripts.test_check_locale_parity scripts.test_language_policy`
  → 39 tests OK.

Regression coverage added (`SipEngineFactoryRegistryTest`, two counting
factories): startup default uses Linphone only; persisted BARESIP honored
after restart (fresh registry over `SettingsSnapshotMapper`-decoded persisted
map); absent implementation → Unavailable with zero calls to the other
factory; unknown value → Unavailable, zero calls; empty map → Unavailable;
failed selected factory → `Failed`, **zero calls to unselected factory** and
no instance exists to register accounts; switch while ringing → DEFERRED with
zero BARESIP constructions and call bound to original instance, then applies
once idle; unavailable-while-running keeps current; created engine receives
exactly the listener passed for that instance. Coordinator wiring (registry
delegation, unavailable string surface, no leftover `createSipEngine`, app
map) is pinned by source assertions in `EngineSwitchSynchronizationTest`
because `UnifiedCallCoordinator` needs an Android runtime and this module
ships host JUnit only (existing precedent).

## Unsure / not verified

- No on-device verification (per instructions): Linphone construction through
  the map, the strict-error UI surfacing of the new string, and real
  persisted-choice switching on a running coordinator are unverified on
  device.
- The switch-while-ringing regression test exercises the registry gate the
  coordinator applies, not a constructed coordinator; a Robolectric/instrumented
  coordinator test would be stronger.
- Machine translations need native-speaker review before release.
- Policy/data-flow impact (per AGENTS.md/PLAY-READINESS.md): no new
  permission, SDK, endpoint, store copy, or data flow — the factory map only
  re-routes which already-bundled engine may construct; default behavior for
  existing installs is unchanged. No Play submission is implied.

## How a reviewer can check differently

- Re-run the narrow Gradle command above and inspect
  `app/build/test-results/testDebugUnitTest/TEST-*.xml` counts.
- Delete the BARESIP counting factory expectation manually: flip a test's
  persisted value to `LINPHONE` and confirm counts invert.
- On a device build: set `sip_engine_choice` to `BARESIP` (debug settings
  store), restart, and confirm SIP is unavailable with the new localized
  message and no Linphone registration attempt in the SIP log; set it absent
  and confirm normal Linphone startup.
---

# Issue #45 — Serialize baresip callbacks and isolate recycled native handles

Worktree: `~/development/tmp/evensteven-handset-goal-20261217/wt45`
Branch: `fix/issue45-baresip-callback-serialization`
Base SHA: `e19cb560c173de5b0ba90586ef5c8ee82c9b8cab` (origin/main at fetch)
Commit SHA: implementation commit recorded in the return to the lead; this
file is amended into that commit, so `git log -1` on the branch is canonical.

## What I did

Audited every #45 acceptance bullet against `origin/main`, then added a
queueing-poster regression harness (`CallbackSerializationTest`, 8 tests) and
fixed the one proven residual production gap it exposed:

- **Prod fix (red-first): off-thread attribution erased by a queueing poster.**
  `logOffThreadEvent` sampled `Thread.currentThread()` at *delivery*. With the
  production-style queueing poster, delivery runs on the engine thread, so an
  event emitted off-thread produced no F1 category log at all (and under the
  direct test poster it only worked because delivery happened inline on the
  emitter thread). Fix in `BaresipSipEngine.kt`: the port-listener wrapper now
  captures `emittedOffThread` (thread identity only, no map access off the
  engine thread) alongside the existing `engineEpoch` capture and passes it to
  `onNativeEvent`; the present/absent lookup still runs at delivery on the
  engine thread, and is now epoch-aware for recycled ids. Format unchanged:
  `evensteven: off-thread <Event> call=present|absent`.

Everything else tested was already correct on main and is now pinned under a
queueing poster (see audit table). No change to the deliberate no-locks poster
confinement, to the constructor's inline default poster, or to
`BaresipNativePort.kt` (no contract gap proven). No production construction
sites for `BaresipSipEngine` exist yet (verified by grep across app/core
modules: only the class declaration matches), so the inline-default decision
stays with the lead/#43 wiring as instructed — not changed here.

## Evidence I ran

Gradle: cached 8.11.1 (`~/.gradle/wrapper/dists/gradle-8.11.1-bin/*/gradle-8.11.1/bin/gradle`;
repo has no `gradlew`), `ANDROID_HOME=/tmp/android-sdk`. Gitignored
`app/libs/tailscale-bridge.aar` copied from sibling worktree `wt178/app/libs`
(local build only; verified `git check-ignore` matches and it is not committed).

Red run (base prod code + new tests only):

```
gradle :app:testDebugUnitTest --tests "org.evensteven.phone.sip.baresip.CallbackSerializationTest"
=> 8 tests, 1 failed: offThreadEmissionDeliveredOnlyAtDrainWithCategoryOnlyLog
   (NoSuchElementException — no off-thread log line)
```

Green run (after the fix), targeted suites — XML counts
(`app/build/test-results/testDebugUnitTest/`):

```
gradle :app:testDebugUnitTest \
  --tests "org.evensteven.phone.sip.baresip.CallbackSerializationTest" \
  --tests "org.evensteven.phone.sip.baresip.BaresipSipEngineTest" \
  --tests "org.evensteven.phone.sip.baresip.EpochRecycleTest" \
  --tests "org.evensteven.phone.sip.baresip.LateEventTest" \
  --tests "org.evensteven.phone.sip.baresip.LateEventExtensionTest"
=> BaresipSipEngineTest 119, CallbackSerializationTest 8, EpochRecycleTest 20,
   LateEventExtensionTest 15, LateEventTest 3 — 165 tests, 0 failures/errors.
```

Full baresip package regression:

```
gradle :app:testDebugUnitTest --tests "org.evensteven.phone.sip.baresip.*"
=> 240 tests (11 suites incl. DiagnosticPrivacyTest 17,
   PerCallMandatoryEncryptionTest 37), 0 failures, 0 errors, 0 skipped.
```

## Already-on-main audit table

Line numbers are on base `e19cb56` (`BaresipSipEngine.kt` unless noted).
"New pin" = covered by `CallbackSerializationTest` under a queueing poster.

| Acceptance bullet | Already on main (evidence) | Residual gap / new pin |
|---|---|---|
| Capture immutable event data + fresh logical key while native objects valid; never derive delayed identity by lookup of reused pointer | Events are immutable `data class`es carrying `callId`+`epoch` captured by the port (`BaresipNativePort.kt` Event, L190-245; epoch contract L22-29, `mintCallEpoch` L42). Engine freezes `(nativeId, epoch)` in `nativeBindings` (L155, `bind` L211-214, `logicalKeyFor` L208-209 → `nativeId#epoch` on reuse). Delivery resolves via captured epoch: `translatedLiveEntry` L221-225 rejects epoch mismatch. Registration carries captured `attemptId` checked at delivery (L1196-1197). | None found. New pins: delayed old-epoch terminal queued across reuse does not end new incarnation; its own terminal still ends it once under `call-1#<epoch>`. |
| Deliver on engine main thread after initiating call returns | Port listener wrapped through `eventPoster` with `engineEpoch` capture (L181-188); header L35-48 documents the contract and the deadlock rationale for no locks. Port contract requires queue-until-return (`BaresipNativePort.kt` L16-20). Existing queue-poster tests: `BaresipSipEngineTest.queuedEventDuringMakeCallIsDeliveredAfterEntryInsert`, `synchronousRingingDuringDialIsDeliveredUnderFreshLogicalKey`. | None for call events. New pins: sync ringing+connected during `makeCall` delivered after return, step-by-step order; same with mandatory-encryption gate (ringing → held connect → encryption confirms → one connect); registration event poster-confined + superseded attempt dropped at drain. |
| Invalidate pending callbacks on close; release native references exactly once | `close()` bumps `engineEpoch` first, sets `closed`, detaches listener, then `removeAll()` hangups (L551-568); double-close guarded by `closed` (L552), `shutdown()` idempotent (L580-592). Existing: `closeInvalidatesQueuedEvent`. | None found. New pin: close with 2 queued events drops all at drain; hangupRequests exactly `[call-2 to epoch2]` (already-ended call not re-hung), one `removeAccount`, one `port.shutdown()`; repeat `close()`+`shutdown()` change no counts; post-close emissions go to detached listener. |
| Recycled handle isolation / no resurrection | `endedNativeIds` tombstones (L146-148), same-epoch late-incoming suppression (L1222-1226), recycled-while-live refusal (L1216-1221), `makeCall` rebind refusal (L746-749), remove-first teardown (L252-288). Suites: `EpochRecycleTest` (20), `LateEventTest`, `LateEventExtensionTest`. | None found. New pins: queued connected after local hangup does not resurrect; queued ended after hangup = exactly one end, one port hangup. |
| Off-thread emission: delivered only via poster drain; category-only log, no ids/numbers | F1 logging existed (`logIfOffThread` L308-313, `logOffThreadEvent` L315-332) but sampled the thread at delivery. Direct-poster test `offThreadEventLogsMismatchAndStillDelivers` passed only because delivery was inline on the emitter thread. | **Fixed (red-first).** Capture-time thread sample at the port listener; delivery-time epoch-aware present/absent. New pin: off-thread emission under queue poster delivers nothing before drain, then delivers at drain with one category-only log containing no call id. |
| Release/hangup exactly-once counts | Fake port records `hangupRequests`/`hungUp`/`staleHangups` (`FakeBaresipPort.kt` L38-44); epoch-mismatched port teardown is a no-op in the fake, mirroring the port contract (`BaresipNativePort.kt` L281-283). | None found. New pins assert counts in close-with-pending, queued-after-hangup, and reuse tests above. Fake needed no extension. |
| Constructor inline default poster (`{ it.run() }`, L89) | Header L39-43 already restricts it to JVM tests/staging and requires a main-looper poster from the #43 factory. No production construction sites exist (grep: class declaration only). | Left unchanged per instructions. Removing the default is a lead/#43 wiring decision, not proven necessary here — see "unsure". |
| Native harness regression proof (sync callback during dialing, handle reuse, delayed terminal, close with pending) | Fake port already had `makeCallHook`, `dialEmitsRingingSynchronously`, `recycleCallId`/`mintCallEpoch`, `queue`/`flushQueued` (`FakeBaresipPort.kt` L163-180, L366-399). | New `CallbackSerializationTest` combines all four in one queue-poster harness as the issue asks. Real libbaresip harness remains #43/native work — no native code exists in this seam. |

## What I am unsure of

- The inline default poster: I did not prove a concrete prod-safety bug
  requiring its removal (no production construction sites exist today), so I
  left it. If the lead wants it removed, that is a deliberate churn decision
  at #43 wiring time, not a #45 fix.
- Present/absent in the off-thread log is sampled at delivery (engine thread).
  For an event queued during `makeCall` from another thread it will read
  `present` (entry inserted by drain time) rather than the capture-time
  `absent`. Category-only diagnostics; no acceptance bullet pins the timing.
- Delivery-time lookups for non-call events (registration attempt, message
  account) intentionally re-validate at delivery — fail-closed if state moved
  on while queued. I treated that as correct, not as "identity by lookup",
  because the captured attempt/epoch is what is compared.
- Thread-safety beyond the poster contract (e.g. a port emitting concurrently
  from multiple native threads into the `LinkedHashMap`s before posting) is
  the port's queue-until-return obligation; the engine deliberately adds no
  locks (header rationale). Not changed.

## How to check it differently

- Red/green independently: `git stash` the `BaresipSipEngine.kt` change only
  (keep `CallbackSerializationTest.kt`), re-run the new suite — expect exactly
  one failure (`offThreadEmissionDeliveredOnlyAtDrainWithCategoryOnlyLog`);
  restore and expect 8/8.
- Read the wrapper at `BaresipSipEngine.kt` init block: confirm the runnable
  captures epoch + emittedOffThread, and that no `nativeBindings` access
  happens on the emitting thread in the fix.
- Drive the fake differently: patch a scratch copy of the test to drain the
  poster on a separate thread, or emit the delayed terminal *before* the
  reuse `makeCall` (instead of while queued across it) — outcomes should be
  identical (old epoch never touches the new logical key).
- Check release counts without my tests: reuse `FakeBaresipPort.hangupRequests`
  / `shutdownCount` in `EpochRecycleTest.recycledIdReuseBindsNewIncarnation...`
  style setups under the direct poster.
- Confirm scope: `git diff --stat origin/main...HEAD` should list only
  `BaresipSipEngine.kt`, `CallbackSerializationTest.kt`, and this file;
  `app/libs/tailscale-bridge.aar` must not appear.

## Teammate verification

**VERDICT: AGREE** — independent verifier on a different free model
(`opencode-go/beam-contributor`, session `ses_d79634ae0ffeOio2a6OJWkn5m3`),
verifying a different way than the implementer (full-package green):

- **Independent red:** reverted `BaresipSipEngine.kt` to base `e19cb56` contents
  (the file matched HEAD, so literal `git stash` had nothing to save; equivalent
  base-checkout + restore used — procedural note), cleared test results, ran only
  `CallbackSerializationTest`: **8 tests, exactly 1 failed** —
  `offThreadEmissionDeliveredOnlyAtDrainWithCategoryOnlyLog`
  (`NoSuchElementException` at `CallbackSerializationTest.kt:323`, no off-thread
  log line). Restored fixed file; **8/8 green**; tree clean.
- **Invariants (line-cited):** listener captures thread identity before posting
  with no map access (`BaresipSipEngine.kt` init L185–196); queued runnable
  rechecks `engineEpoch` + `closedFlag` before delivery (L194, getter L179–180);
  `logOffThreadEvent` epoch-aware present/absent (L341–342) and its emitted
  string (L344) contains no call id/number/name; diff scope is exactly the 3
  files (`git diff --name-only e19cb56 HEAD`), `tailscale-bridge.aar`
  gitignored and uncommitted.
- **Hand-traces (queue poster):** sync-during-`makeCall` delivery after entry
  insert (makeCall L738 → bind/insert L764–769 → `translatedLiveEntry` L230–234);
  recycled id + delayed old-epoch terminal suppressed, new incarnation intact
  (epoch mismatch L231–233, end handling L1279–1307); `close()` with queued
  events drops all (epoch bump L567, detach L570–573, `removeAll` hangups,
  single `shutdown()` L578, idempotent repeats).
- **Residual doubt:** none beyond "unsure" above; no break found in the fix.

Lead verification (Muse Ember): read FINDINGS + full diff; forced rerun of the
full baresip package — **240/240 pass, 0 failures** (11 suites, XML-verified).
