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

---

# Issue #43 — bind libbaresip startup/account lifecycle: findings

Branch: `fix/issue43-baresip-native-port` off `origin/main`
`e19cb560c173de5b0ba90586ef5c8ee82c9b8cab` (fetched this session; PR #296
for #47 was still open, so it is not in this base). No phone used. No APK
built (per instructions APKs belong on VM132; host JVM tests only here).

**Honest summary: PARTIAL.** The adapter/capability/error layer against
`BaresipNativePort` is implemented and proven on the host JVM. A real
native registration against an isolated registrar was **not** run and is
**not** claimed: no pinned, attributed libbaresip build matching this
adapter exists in this repo or in a staged, verified form locally (see
Inventory). Acceptance bullets are split met/unmet at the end.

## Inventory (verified before coding)

- `BaresipNativePort.kt`: interface + `Capabilities`/`Config`/`Account`/
  `Result`/`Event` contract. Before this change the only implementation
  was the test fake `FakeBaresipPort.kt`. `BaresipSipEngine` (1491 lines)
  already implements the full `SipEngine` contract over the port,
  including account validation against `port.capabilities()`, and cached
  the first initialization failure for the engine's lifetime
  (`initFailure`), which made "repeated startup after failed init"
  impossible.
- No `jniLibs` baresip payload, CMake, or NDK build in the repo:
  `app/src/main/jniLibs/*/libmsamr.so` only. Nothing in
  `app/build.gradle.kts`, the version catalog, or `scripts/` pins a
  libbaresip revision; `scripts/check_packaged_classes.py` treats
  `libbaresip*` as a forbidden base-payload family (ceiling 0), which this
  change does not alter (no `.so` added anywhere).
- Outside the repo, scratch builds exist under `~/development/tmp/`
  (e.g. `fleet-glm-muse-handoff-8sSIDBwD/baresip-vm132-jni/`:
  arm64/x86_64 `libbaresip.so`, sha256 `ae425818…` / `48eac747…`). Their
  JNI exports are for `com.tutpro.baresip.Api` (the upstream baresip
  Android app), **not** for any EvenSteven class, and no exact upstream
  source revision is recorded with them — so they are neither pinned nor
  attributable to a revision, and cannot back this adapter without a new
  JNI shim build. A host `baresip v1.0.0` (distro package) also exists,
  which is a desktop CLI, not an Android JNI build.
- Registrar infrastructure: VM123 `sip-test-pbx` (Asterisk 22.12,
  lab TLS listener `10.203.63.1:5061`, extensions 600/6011–6013) is
  documented in `~/development/android-worker-lab/SIP-TEST-PLAN-20261216.md`,
  and `verify-sip-echo.py` proves the PBX side with the desktop baresip
  CLI. That proves a registrar exists; it does not prove this Android
  adapter, which has no staged native build to run against it. VM132
  build route is documented in `android-worker-lab/compiler/README.md`
  (pinned inputs staged separately; guest signing outside repo).

## Implemented

- `NativeBaresipPort.kt` (new): the first concrete `BaresipNativePort`.
  - Guarded lazy loading: `System.loadLibrary("baresip")` runs only inside
    `initialize()` (injectable loader for tests). Missing library or
    `SecurityException` → explicit
    `Result.Error(ERROR_LIBRARY_UNAVAILABLE=-4301)`; all-false
    capabilities; null revision; no crash; account ops return explicit
    errors. Missing JNI entry points in a staged `.so` →
    `ERROR_NATIVE_LINK_MISSING=-4305`, also no crash.
  - Lifecycle over the new internal `BaresipNativeBridge` seam (production
    `JniBaresipBridge` declares the exact `external` JNI entry points a
    pinned build must export; JVM tests inject a fake bridge):
    idempotent `initialize`, repeated-startup retry after failure,
    `addAccount`/`updateAccount`/`removeAccount` (removal deregisters
    natively per the bridge contract), `register(refresh, attemptId)`,
    `shutdown()` + re-initialize, unknown-account errors, native code
    passthrough for denied registration (e.g. 403).
  - Capabilities + revision reported **from the loaded implementation**:
    capability bitmask from the bridge; zeroed capabilities and null
    revision until the library actually loads. `loadedNativeRevision()`
    exposes the build's exact self-reported revision string.
  - Pin metadata (honest): `LIBRARY_NAME="baresip"`,
    `SOURCE_REPOSITORY="https://github.com/baresip/baresip"`,
    `PINNED_REVISION=null` — no pinned build is staged yet, so none is
    claimed. The constants are the single place a future VM132 build
    must set the exact revision.
  - Unsupported settings rejected **before** any bridge call (hence
    before network activity): TLS without build TLS, SRTP/DTLS/ZRTP
    without the matching capability, mandatory-encryption with NONE or
    non-TLS, embedded-relay requirement, signaling proxy != NONE, and
    `RELAY_ONLY` without `turnRelay`. Fixed message strings only; no
    account values, hosts, or credentials in errors.
  - Every not-yet-implemented operation returns explicit
    `Result.Unsupported(feature)` (makeCall/answer/decline/hangup →
    AUDIO_CALL or VIDEO_CALL, hold, DTMF, audio route, video ops, camera
    switch, ZRTP SAS, SIP message) or the conservative empty/null/Unknown
    for queries — never a silent `Ok`.
  - Deliberately **not wired** into app startup/engine selection in this
    PR: with no staged `.so`, production construction would only ever
    fail initialization. Wiring belongs with the VM132 build step below
    (and PR #296's factory map if it merges first).
- `BaresipSipEngine.kt`: removed the permanent init-failure cache;
  `ensureInitialized()` now retries `port.initialize` on each sync after a
  failure (repeated startup after failed initialization), success still
  latches. No other engine behavior changed.
- `NativeBaresipPortTest.kt` (new, 13 tests): missing library (explicit
  error, zero bridge calls, zero caps), missing JNI symbols, port-level
  and engine-level retry-after-failed-init, full fake-bridge lifecycle
  (add → register → refresh → update → remove → register-after-remove
  error), denied registration (403 passthrough), registration-event
  forwarding, idempotent init + shutdown/re-init, capability-mask
  mapping, all pre-network rejection cases with bridge-call counts = 0,
  and explicit `Unsupported` for unimplemented ops.

## Evidence run (host JVM only — no native registrar proof, labeled as such)

Gradle 8.11.1 cached dist, `ANDROID_HOME=/tmp/android-sdk`, offline; the
checkout's ignored stub `app/libs/tailscale-bridge.aar` was used as on
#47's branch (CI must use the real gomobile AAR). No APK built locally.

- Narrow: `:app:testDebugUnitTest --tests NativeBaresipPortTest
  --tests BaresipSipEngineTest --tests DiagnosticPrivacyTest`
  → BUILD SUCCESSFUL; 149 tests, 0 failures (NativeBaresipPort 13,
  BaresipSipEngine 119, DiagnosticPrivacy 17).
- Full affected module: `:app:testDebugUnitTest` → BUILD SUCCESSFUL;
  101 suites, 1710 tests, 0 failures/errors/skipped.
- Guards: `scripts/check_dep_guard.py` PASS (0 violations);
  `python3 -m unittest scripts.test_engine_boundary
  scripts.test_dep_guard scripts.test_check_packaged_classes` → 22 OK.

## Acceptance vs #43

- [~] Native init + account create/update/register/remove against a
  **pinned, attributed** libbaresip build: lifecycle implemented against
  the bridge seam with guarded loading behind the adapter and out of the
  base payload (met as adapter code); **unmet as a real pinned native
  binding** — no pinned `.so`/JNI shim matching EvenSteven exists yet.
- [x] Capabilities from the loaded implementation (zeroed until loaded;
  mask-mapped after), unsupported settings rejected pre-network with
  explicit errors, explicit errors/`Unsupported` for missing operations.
- [~] Regression proof: host-JVM proof covers missing library, repeated
  startup after failed init, denied registration (fake bridge 403),
  refresh/deregistration sequencing at the port seam. **Unmet:** actual
  binding vs an isolated registrar and its exact native revision — not
  run, not fabricated. The fake bridge's revision string in tests is a
  test fixture, not a native revision.

## Exact blocker and the step that completes it

A pinned libbaresip Android build whose JNI exports match
`JniBaresipBridge`'s declared `external` functions (or a revised shim
signature), built on VM132 from a recorded upstream revision of
`https://github.com/baresip/baresip` (+ `libre`), attributed (GPL source
offer matching `SOURCE_REPOSITORY`/`PINNED_REVISION` constants here),
staged **outside** the base payload (feature delivery/flavor per
AGENTS.md modularity rules). Then: set `PINNED_REVISION`, load the `.so`
in a VM132-built APK, and run the lifecycle (register, refresh,
deregister, denied 403) against VM123 `sip-test-pbx` or a local isolated
registrar, recording sanitized counts + `loadedNativeRevision()`. The
historical tutpro-ABI `.so` files noted above are a starting point for
the C shim source, but their revision must be pinned first.

## Unsure / not verified

- The JNI signatures in `JniBaresipBridge` are uncompiled against any
  real build (no NDK build was attempted); a VM132 shim may require
  signature adjustments, which is precisely why they sit behind the
  bridge seam.
- Native event callbacks (registration state incl. denied-registration
  events) are plumbed through `attachEventListener` but no production
  callback source exists until the shim lands; registration success is
  therefore synchronous-`Ok`-only in this slice.
- `applyCodecPreferences` is a documented no-op (Unit API, no bridge op
  yet); codec preference application remains unimplemented.
- Whether PR #296's factory map should gain a BARESIP entry backed by
  `NativeBaresipPort()` once a build is staged — left to that wiring step.

## Files changed

- `app/src/main/java/org/evensteven/phone/sip/baresip/NativeBaresipPort.kt` (new)
- `app/src/main/java/org/evensteven/phone/sip/baresip/BaresipSipEngine.kt`
  (init-retry only)
- `app/src/test/java/org/evensteven/phone/sip/baresip/NativeBaresipPortTest.kt` (new)
- `FINDINGS.md` (new, this file)

## How a reviewer can check differently

- Re-run the narrow/full Gradle commands above and inspect
  `app/build/test-results/testDebugUnitTest/TEST-*.xml`.
- Flip `FakeBridge(registerCode = 403)` expectations or the loader lambda
  in `NativeBaresipPortTest` to confirm counts/errors invert.
- Confirm no base-payload change: `git diff --stat` shows no `jniLibs`,
  Gradle, or catalog edits; `check_dep_guard.py` still passes.
- On VM132: build the pinned shim, stage the `.so` outside the base,
  point a debug build at VM123, and verify registration/refresh/
  deregistration + denied registration with `loadedNativeRevision()`
  printed (sanitized) — the proof this PR explicitly does not claim.
---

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

---

# Issue #27 host-side residual — unavailable-line error display slice (2026-12-18)

Branch: `fix/issue27-unavailable-line-error` off `origin/main` d06a403c
(recorded base SHA d06a403cbd97f9a09332602bed3aa20d568a73bb).
No device/emulator actions in this slice; device placement proof stays with the
device lanes. No push/PR/merge (lead does after verification).

## What I did

1. **Audit first** (see next section): the routing/eligibility half of #27 is
   already on main. The remaining host-side gap was display-level coverage.
2. **Pure extraction in `LinePickerDialog.kt`** (no behavior change):
   - `LinePickerContent` / `linePickerContent(lines, filterKind)` now own the
     picker's visible-SIM, enabled-SIP and empty-state-message decisions. The
     composable consumes them; before, the same expressions were inline and only
     device/androidTest could observe them.
   - `StrictRouteErrorDisplay` / `strictRouteErrorDisplay(message)` now own the
     strict-error dialog's title/message/confirm-action selection. The dialog
     consumes it; the `RouteError` → message mapping still lives in
     `UnifiedCallCoordinator.formatRouteError` (Android Context bound).
3. **New host tests** (JVM, no Robolectric):
   - `app/src/test/.../ui/LinePickerDialogContentTest.kt` (10 tests): two active
     SIMs offered and selectable; disabled SIP never offered nor selectable;
     picker-offered set == router-selectable set; SIM/SIP filters and both
     empty-state messages; a picked line disappearing before placement rejects
     with `SimUnavailable` and leaves the other SIM/SIP lines routable;
     emergency still proceeds.
   - `app/src/test/.../ui/StrictRouteErrorDisplayTest.kt` (3 tests): the
     unavailable-line message is shown under `route_error_title` with the exact
     coordinator text and `close` action; title and message are distinct,
     non-blank resources; every `RouteError` variant has its English message
     resource with the expected positional placeholders.
   - `core-routing` `CallRouterTest` (4 added tests): selected SIM removed
     before placement → `Rejected(SimUnavailable(handleId))`, no placement
     decision, other lines still route exactly, force-on emergency still
     proceeds; selected SIP removed → `SipAccountNotFound`, force-on emergency
     proceeds, local-PBX (force-off) emergency blocks without SIM fallback;
     `validateSelectedLine` resets a removed SIP to null while an intact line
     validates unchanged; two active SIMs, selected one removed → null, other
     SIM still validates.

No string resources changed → no locale parity work (English default remains
the only added text, and it is test-only).

## Evidence I ran

VM132 (fleet-android-compiler-02) via `~/.local/bin/vm132-verify.sh`, flock
serialized. Note: the guest's cached `app/libs/tailscale-bridge.aar` is stale for
current main (3-arg `ensureSipRelay`); I staged the 4-arg AAR already present in
another local worktree (`sha256 1f947bea…`, gitignored, never committed) so the
app could compile against main's source.

- Compile: `:core-routing:compileTestKotlin`, `:app:compileDebugUnitTestKotlin`
  → both BUILD SUCCESSFUL (job issue27-compile2).
- Tests (full suites, since the runner cannot pass `--tests` through):
  `:core-routing:test` and `:app:testDebugUnitTest` →
  `TOTAL app tests=1569 failures=0 errors=0 skipped=0`,
  `TOTAL core-routing tests=59 failures=0 errors=0 skipped=0`;
  `CallRouterTest tests=39 failures=0`,
  `LinePickerDialogContentTest tests=10 failures=0`,
  `StrictRouteErrorDisplayTest tests=3 failures=0` (job issue27-full, verdict PASS).

## Already-on-main audit (verified on d06a403c, not re-done here)

- Positive subscription evidence and exclusions (self-managed, disabled,
  non-telephone, own package, sentinels, metadata-unavailable fail-closed):
  `data/src/main/kotlin/.../SimEligibility.kt`, tested by
  `data/src/test/.../SimEligibilityTest.kt` (generic managed calling account,
  disabled account, two active SIMs, metadata absent).
- Permission denial: `SimRepository.load()` returns `RESTRICTED` without
  READ_PHONE_STATE or on SecurityException; device proof is the androidTest
  `SimRepositoryPermissionTest` (device lane, phones unplugged now).
- Strict explicit-handle error: `CallIntentActivity` reports
  `RouteError.SimUnavailable` through the same `lastStrictError` channel;
  device half in androidTest `CallIntentRoutingTest`.
- unique-only `findSim`: `AvailableLinesSnapshot.findSim` / `RoutingSnapshot.findSim`
  use `singleOrNull`; legacy resolution via `resolveLegacy` (SimHandleKeyTest).
- Snapshot-level unavailable routing: `AmbiguousLineTest`, and
  `CallRouterPureExtractionRegressionTest` (unknown SIM → `SimUnavailable`,
  emergency preserved).

## What I am unsure of

- The `RouteError` → string-resource **mapping** is inside
  `UnifiedCallCoordinator.formatRouteError`, outside this slice's file
  ownership. I verified the dialog contract and the resource contents, but no
  host test executes that mapping (it needs a real Android Context; this repo
  has no Robolectric and Compose UI tests are instrumentation-only).
- Whether a `--tests`-filtered run is expected to work through
  `vm132-verify.sh`; it does not (spaces break its log filename), so I ran the
  full module suites.
- The stale guest AAR situation: I did not rebuild the Go bridge; I used the
  already-built matching AAR from a sibling worktree.

## How to check it differently

- Device/instrumentation: run `CallIntentRoutingTest` and
  `SimRepositoryPermissionTest` on the S20/S25 lanes when plugged in; that
  exercises `formatRouteError` → `StrictRouteErrorDialog` end to end.
- Rebuild `tailscale-bridge.aar` from `tailscale-bridge/` Go sources and verify
  the guest cache instead of borrowing a sibling artifact.

## Teammate verification

**VERDICT: AGREE** — independent verifier on a different free model
(`opencode-go/glm-5.3`, session `ses_d76c5dad0ffeDwBcIiP2p6kiBq`), verifying a
different way than the implementer (full-suite green):

- **Equivalence trace:** both extractions mechanically faithful — filtered
  locals byte-identical to base and computed before empty-state conditions;
  `when` branch order/precedence preserved; all 7 filter×snapshot edge cases
  base==new (incl. SIP+both-empty precedence, code-equivalent); collapsed Text
  blocks were byte-identical in base; `strictRouteErrorDisplay` field-for-field
  literal (title/message/close), icon untouched, signatures unchanged, no prod
  callers of the extracted functions outside the composables.
- **Tautology check:** LinePickerDialogContentTest not tautological (literal
  `R.string` expectations; `CallRouter.isLineSelectable` as independent oracle;
  one near-mirror pass-through set-equality flagged as spec pin, not a defect).
  StrictRouteErrorDisplayTest not tautological (DOM-parses real `strings.xml`;
  8-key map cross-checked against `RouteError` + `formatRouteError` exact,
  incl. 0- and 2-placeholder variants). CallRouterTest additions drive untouched
  prod code with literal expectations.
- **Independent VM132 run** (fresh job `verify27-teammaker-glm53`, flock-
  serialized): both tasks BUILD SUCCESSFUL — CallRouterTest 39, new suites
  10+3, TOTAL app 1569/0, core-routing 59/0, exactly reproducing implementer
  counts. Worktree left clean.
- **Hand-trace:** picked SIM removed before placement → `singleOrNull` null →
  `Rejected(SimUnavailable)`, zero placement decisions; other SIM/SIP lines
  route exactly; emergency `911` proceeds via remaining SIM (no silent switch);
  `validateSelectedLine` resets removed line only.
- **Residual doubts (folded into "unsure" above):** 8-key map ↔
  `formatRouteError` correspondence is human-verified only (future variant
  drift won't fail the test); SIP-filter + fully-empty snapshot untested
  (code-equivalent); placeholder types captured by regex but not asserted;
  `formatRouteError` → dialog path remains device/androidTest territory.

Lead verification (Muse Ember): read FINDINGS + full diff (extraction
equivalent on read); independently observed the implementer's VM132 run log
(verdict PASS, XML totals app 1569/core 59). Helper-44 verification-only VM132
run coordinated via board comment on #27 (separate from this verdict).

# Issue #449 — cross-transport (cellular ↔ SIP) swap sequencing: findings

Branch: `fix/issue449-cross-transport-swap` (off `origin/main` 4bbf921f).
No device/emulator used; unit proof only. Device matrix proof is still owed.

## Provenance

- Draft spec and diff from merge-helper job `137-subq-1797608079`
  (`137-subq-1797608079-FINDINGS.md` + `patch-449-bugs.diff`, 513 lines,
  6 files), generated on a VM137 seat against an `es-e2ee04e4` export.
- The diff was ported to current `origin/main` 4bbf921f, not blind-applied:
  `git apply --check -v` passed all 6 files; coordinator hunks landed with
  offsets (+3 … +28 lines) but exact context. All symbols the patch touches
  (`cellularCallManager.snapshot`, `toggleHold`, `setSipHold`,
  `holdPending`/`isOnHold`, `HoldSignalResult`, `route_err_sip_busy`,
  `decision.isEmergency`) were re-checked against current main.

## Implemented (3 confirmed bugs)

1. **Cross-transport busy** (`SipCallGuards`, `UnifiedCallCoordinator`)
   - `isBusyForIncoming(sipActiveExists, crossTransportActiveExists = false)`:
     default keeps every single-transport call site byte-identical.
   - Incoming SIP while a cellular leg is live is busy-declined.
   - Outgoing cellular holds an active SIP leg first (emergency exempt;
     a refused hold blocks the dial with `route_err_sip_busy`).
   - Outgoing SIP requests a cellular hold before the INVITE goes out.
2. **Composer primary** (`UnifiedCallComposer.compose`)
   - When exactly one leg is `ON_HOLD`, the non-held leg is primary, so the
     next Swap targets the other leg. Equal hold states keep the old order.
   - Regression: after Swap #1 the held cellular leg stayed primary, Swap #2
     re-ran `CELLULAR_HOLD_SIP_UNHOLD` and left both legs ACTIVE.
3. **Swap sequencing** (`UnifiedCallActionPlanner.CrossTransportSwapPolicy`,
   `UnifiedCallCoordinator`)
   - SIP→cellular: SIP hold is issued first; cellular is toggled only on
     confirmed `onSipLocalHoldChanged(hold = true)`. Timeout/rollback
     (`resolveHoldExpiry`) cancels the swap and leaves cellular untouched.
   - Cellular→SIP: SIP resumes only after Telecom reports the cellular leg
     `ON_HOLD` (snapshot collector); the collector is snapshot-driven so
     `CellularCallManager` needs no new hook.
   - Leg end auto-resumes the held leg on the other transport.

## Policy choices (kept from the draft; documented, not accidental)

- Incoming SIP during a cellular call is **busy-declined**, not answered by
  holding cellular. Least invasive and matches the existing SIP busy path.
- Outgoing SIP while cellular is active **requests** the cellular hold
  (Telecom hold is asynchronous) rather than refusing the dial. SIP is never
  *resumed* until cellular reports `ON_HOLD`.
- The auto-resume does not distinguish a user hold from a swap hold: the SIP
  model carries no hold-origin marker. A stricter variant would need a
  `mergeStagedPrimaryCallId`-style marker.
- `pendingCellularToggleAfterSipHold` stores a call id only as a non-null flag;
  it is cleared on the hold signal and on timeout rollback.
  (Superseded by the #462 review follow-up below: continuations now live in
  `CrossTransportHoldTracker`, scoped to the tracked legs.)

## Evidence run (VM132, offline Gradle, SDK `es-main-616/job-sdk`)

- Staged `app/libs/tailscale-bridge.aar` from the canonical diag377v2 AAR,
  `sha256 94cfc86e…9ab0` (same AAR as the post-train regression run).
- `:app:testDebugUnitTest --tests '*UnifiedCallComposerTest' --tests '*CrossTransportSwapRegressionTest'`
  → EXIT=0.
- `:app:testDebugUnitTest` (full app module) → EXIT=0; XML totals
  **tests=1559 failures=0 errors=0 skipped=0 suites=88**.
- New suites: `CrossTransportSwapRegressionTest` 8/8 pass,
  `UnifiedCallComposerTest` 91/91 pass (4 added by #449).

## What I am unsure of

- Compile-verified and unit-verified only. The real Telecom hold timing,
  busy-decline UX and the SIM↔SIP matrix legs (B4/B5) need device/PBX proof;
  unit fakes cannot show RTP never overlaps on both legs.
- The snapshot collector resumes a SIP leg held by the user when the last
  cellular leg ends (see policy note above).
- `pendingCellularToggleAfterSipHold` is cleared by any hold expiry in
  `resolveHoldExpiry`, not only the swap's own SIP leg. Single pending hold per
  call makes this unlikely to matter, but it is broader than strictly needed.
  (Fixed in follow-up: expiry/confirmations now scope to the tracked leg.)
- The outgoing-SIP path holds any non-held cellular primary, not only an
  ACTIVE one; `toggleHold()` on a ringing leg is a Telecom no-op/refusal in
  practice, but this was not exercised.

## How a reviewer can check differently

1. Apply `patch-449-bugs.diff` to a fresh `es-e2ee04e4` unpack; hunk headers
   should land in the regions the AGREE report cites (incoming gate, swap,
   clear path).
2. Re-read the coordinator hunks in order: hold-before-toggle, confirm-before-
   second-leg, rollback-cancels-swap, auto-resume-on-end.
3. Device/PBX lens: run matrix legs B4/B5 with `es-pbx trace on` and confirm no
   timestamp window has RTP on both legs simultaneously after two swaps.

## #462 review follow-up (HOLD at 42b4333, board 16:08Z)

Note on stacking: intermediate commit `4bfc8ac2` (claimed caveat-#1 follow-up)
landed the same reentrant-confirmation fix as a single-purpose
`CrossTransportSwapLatch`. This commit supersedes that mechanism with the
general tracker below (same arm-before-issue / both-confirmation-paths /
scoped-expiry invariants, plus pending-hold gating, timeouts and outgoing
rollback the latch did not cover); the latch and its test are removed, their
sequences covered by `CrossTransportHoldTrackerTest`.

Review HOLD points, all folded into this follow-up commit on
`fix/issue449-cross-transport-swap`:

1. **Never act before confirmed.** `CrossTransportSwapPolicy.sipPrimaryStep`
   no longer toggles cellular on `sipHoldPending`: a pending hold (including
   held-but-resume-pending) returns the new `WAIT_SIP_HOLD` step. The
   coordinator registers the continuation and touches cellular only when the
   hold is confirmed (`hold = true`); expiry, refusal, or a confirmed resume
   aborts the swap with cellular untouched, and a late confirmation after
   expiry is a no-op.
2. **Outgoing holds get rollback/timeout.** Continuations now live in
   `CrossTransportHoldTracker` (new, pure/clock-seamed like
   `PendingHoldRequests`): register-before-issue, scoped to the tracked legs,
   shared 5 s `CONFIRM_TIMEOUT_MS` window, consumed exactly once.
   - Outgoing cellular: contingent on the SIP hold. Confirmation (async or
     reentrant) clears it; expiry or a confirmed resume rolls back the placed
     cellular dial (baseline cellular leg is never touched). Refused hold /
     unplaced dial cancels the contingency.
   - Outgoing SIP: contingent on the cellular hold. Observed `ON_HOLD`
     clears it; timeout cancels the pending/active SIP dial and restores the
     cellular baseline. Start-failure exits cancel the contingency and resume
     a cellular leg whose toggle already took effect. Emergency-like PBX
     dials (`bypassTelecomForEmergency`) stay exempt from the contingency
     (never delay/cancel an emergency dial on a hold), mirroring the
     outgoing-cellular emergency exemption; the toggle is still best-effort.
   - Cellular-primary swap: same timeout; SIP never resumes on timeout, for
     another leg, or on a late manual hold after expiry.
3. **Coordinator-level tests.** `CrossTransportHoldTrackerTest` (26 tests)
   drives the tracker in coordinator order through unconfirmed-hold abort,
   timeout rollback (both outgoing directions), reentrant confirmation,
   wrong-leg signals, and double-register; `CrossTransportCoordinatorOrderingTest`
   (7 tests, source-regression precedent) pins that the coordinator feeds the
   tracker from both SIP confirmation paths, `resolveHoldExpiry`, the snapshot
   collector, and registers before issuing in swap + both outgoing paths.
4. **Claimed caveat #1 (same-site, fixed).** A reentrant confirmation settles
   in `runHoldIssue`'s `ConfirmedWhileInFlight` branch, not via
   `onSipLocalHoldChanged`; that branch now feeds
   `onSipHoldConfirmed` too, and swap/outgoing registrations precede the
   hold issue so the reentrant path completes them exactly once.

Different-model recheck (Beam Contributor, read-only): AGREE on all HOLD
points and caveat #1. It flagged one blocking defect — a secondary-only SIP
cancel skipped cellular resume because `clearSipActiveCall` auto-resume only
fires on primary-leg end — fixed by scoping the manual resume to
"primary did not end without a survivor"; its three weak-pin notes were
also tightened. Non-blocking residuals it noted (emergency exemption,
timeout scheduler noticing consumption only after its 5 s delay) are
unchanged by design.

Evidence (VM132, offline, diag377v2 AAR `94cfc86e…9ab0`):

- Targeted `:app:testDebugUnitTest --tests '*UnifiedCallComposerTest'
  --tests '*CrossTransportSwapRegressionTest'
  --tests '*CrossTransportHoldTrackerTest'
  --tests '*CrossTransportCoordinatorOrderingTest'` on this code →
  **BUILD SUCCESSFUL** (jobs `es-h44-462a`, `es-h44-462b` after recheck fixes;
  91 + 9 + 26 + 7 by suite count).
- Full `:app:testDebugUnitTest` on the pre-recheck-fix snapshot →
  **BUILD SUCCESSFUL**, XML **tests=1593 failures=0 errors=0 skipped=0
  suites=90** (job `es-h44-462full`).
- Targeted + full rerun at pushed head `1f04374f` (rebased onto `4bfc8ac2`;
  code identical to the `es-h44-462b` tree except this FINDINGS note):
  targeted **BUILD SUCCESSFUL**, XML **tests=133 failures=0 errors=0
  skipped=0 suites=4** (job `es-h44-462c`); full **BUILD SUCCESSFUL**, XML
  **tests=1593 failures=0 errors=0 skipped=0 suites=90** (job
  `es-h44-462cfull`). This addendum is a FINDINGS-only commit on top of that
  tested head.

## #462 follow-up 2 (residuals after 1f04374f)

- **Residual 2 (second Swap tap while a SIP hold is pending) is FIXED at
  `1f04374f`.** `sipPrimaryStep` returns `WAIT_SIP_HOLD` for any
  `sipHoldPending` (including held-but-resume-pending), so a tap never
  toggles cellular directly; a repeated tap's `register` returns the
  existing token (no second continuation, deadline not extended), the
  confirmation consumes it exactly once, and the timeout consumes it with
  zero toggles. Pinned by
  `sipPrimary_holdPending_waitsForConfirmation`,
  `sipPrimary_heldButPending_waitsForConfirmation`,
  `sipSwap_doubleRegisterWhilePending_singleToggle` and
  `sipSwap_timeout_abortsWithoutToggling`. Chosen semantics: a second tap
  while pending is a no-op that joins the in-flight request until its
  confirmation or the shared 5 s timeout; it is not a toggle-back.
- **Residual 3 (cellular leg ends or is replaced while the SIP hold is
  pending) was still open for `SIP_HOLD_THEN_CELLULAR_TOGGLE`:**
  `onCellularSnapshot` only cleared cellular-keyed entries, and the
  executor toggled whatever cellular call was current at confirmation.
  Fixed same-site in this follow-up commit:
  - `CrossTransportHoldTracker.onCellularSnapshot` drops a SIP-primary
    swap continuation when the observed cellular primary is null or a
    different call id;
  - `executeCrossTransportActions` revalidates
    `current?.callId == action.cellularCallId` before `toggleHold()`
    (closes the confirmation/snapshot race) and logs a skip otherwise.
  New tests: 3 tracker cases (tracked leg vanished, another leg primary,
  same leg keeps pending) + 1 ordering pin (executor revalidates).

Evidence at this head (VM132, offline, diag377v2 AAR `94cfc86e…9ab0`,
staging tree reconciled to the exact branch content):

- Targeted `:app:testDebugUnitTest --tests '*CrossTransportSwap*'
  --tests '*UnifiedCallComposerTest' --tests '*PendingHoldRequestsTest'
  --tests '*CrossTransportHoldTrackerTest'
  --tests '*CrossTransportCoordinatorOrderingTest'` →
  **BUILD SUCCESSFUL**, XML **tests=154 failures=0 errors=0 skipped=0
  suites=5** (composer 91, swap-policy 9, tracker 29, ordering 8,
  pending-holds 17).
- Full `:app:testDebugUnitTest` → **BUILD SUCCESSFUL**, XML
  **tests=1597 failures=0 errors=0 skipped=0 suites=90**.

Still owed: device/PBX matrix proof (B4/B5) as above; outgoing-SIP toggling
a non-ACTIVE cellular primary remains unexercised on real Telecom.

## #462 follow-up 3 (residual after c51e6d8d)

- **Residual 3 on the outgoing-cellular rollback path is FIXED.**
  `executeCrossTransportActions` for `ROLLBACK_CELLULAR_DIAL` hung up any
  current cellular primary that merely differed from the baseline, without
  checking it was the contingent dial it was rolling back: a dialed leg that
  ended or was replaced before rollback could hang up an unrelated call.
  Two coordinated changes:
  - `CrossTransportHoldTracker.onCellularSnapshot` binds a
    `SIP_HOLD_FOR_CELLULAR_DIAL` continuation to the leg it actually placed.
    Registration precedes `TelecomManager.placeCall`, so the id is unknown
    at creation; the first observed non-baseline primary in
    `DIALING`/`CONNECTING` is that leg. Binding is one-shot (a replacement
    never retargets the rollback) and only outgoing phases qualify (a
    ringing or answered unrelated call is never bound).
  - The rollback executor hangs up only when
    `current.callId == action.cellularCallId` AND it differs from
    `baselineCellularCallId`; a mismatch logs
    `cross_transport_rollback_cellular_dial_skipped` and touches nothing.
    Matching-leg behavior (hangup, log, strict busy error) is unchanged.
  New tests: 3 tracker cases (dialed leg binds for rollback targeting, a
  replacement after binding never retargets, baseline/incoming snapshots
  never bind) + 1 ordering pin (executor revalidates the tracked id before
  hangup). Would-fail-on-old-code: the two binding tests assert a non-null
  tracked id the old tracker could never produce, and the ordering pin
  asserts a comparison the old executor did not contain (the
  baseline/incoming test is a guard pin that also passes on old code).

Evidence at this head (VM132, offline, diag377v2 AAR `94cfc86e…9ab0`):

- Targeted `:app:testDebugUnitTest --tests '*CrossTransport*'
  --tests '*UnifiedCallComposerTest' --tests '*PendingHoldRequestsTest'` →
  **BUILD SUCCESSFUL**, XML **tests=158 failures=0 errors=0 skipped=0
  suites=5** (composer 91, swap-policy 9, tracker 32, ordering 9,
  pending-holds 17).
- Full `:app:testDebugUnitTest` → **BUILD SUCCESSFUL**, XML
  **tests=1601 failures=0 errors=0 skipped=0**.

Residual limits: binding depends on having observed the dial's
`DIALING`/`CONNECTING` snapshot. If StateFlow conflation hides every such
emission, the id stays unbound and rollback skips (conservative: never hangs
an unrelated leg, but may leave the contingent dial up). An unrelated
outgoing dial appearing in the same window before ours is ever observed
could be bound instead; the window is the 5 s confirm window and the app
places one dial at a time, so this is a narrow uncertainty, not a tested
case.
---

## Issue #18 - VoIP message database reopen regression test

- Branch `fix/issue18-voip-db-reopen-test`, base `origin/main`
  `7d2e4ce34adced37b999630002202436e66cd0b1` (authored on `d054de2e`, fast-forwarded
  before the evidence run; the intervening commits are SMS proof packaging only).
- Scope: test only. **No storage move, no production code change, no dependency
  change.**
- Test: `app/src/androidTest/java/org/evensteven/phone/messaging/VoipMessageRepositoryReopenTest.kt`
  (`AndroidJUnit4`, instrumented).

### Why androidTest (not Robolectric)

`grep -ri robolectric` over `gradle/libs.versions.toml` and every `*.gradle`/`*.gradle.kts`
in the tree finds nothing: the repo has no Robolectric dependency and no pinned version to
reuse. Adding a brand-new test dependency needs a product-lead/board decision, so per the
slice instruction the test goes in the existing `app/src/androidTest` source set
(androidx.test ext-junit 1.2.1, core 1.6.1, runner 1.6.2), which already compiles.
`CallLogRealSqliteMigrationTest` is a plain-JVM sqlite-jdbc test of the call-log schema; it
cannot construct `VoipMessageRepository`, whose storage is an Android `SQLiteOpenHelper`,
so its pattern does not transfer without Robolectric.

### What the test proves

- The repository is pointed at a disposable database file: a `ContextWrapper` overrides
  `getApplicationContext()` and `getDatabasePath()` to a per-run `cacheDir` directory, so
  the real `evensteven_voip_messages.db` is never touched.
- Populate: account A and account B record inbound messages from the same peer
  (`100@pbx.example`), plus A outgoing SENT and FAILED ("SIP 408 timeout") messages; B uses
  `VOIP_SMS_GATEWAY`. Thread keys differ (account-scoped), A shows 3 rows / B 1, unread
  total 2.
- Close the `SQLiteOpenHelper` (reflection on the repository's private `dbHelper`; test-only,
  no production seam added) and construct a fresh repository on the same file: 2
  conversations, unread total 2, and ids/threads/directions/`is_read`/status/`error_detail`/
  transport all intact.
- Append after reopen, `markThreadRead` one thread, close and reopen a third time: 4 rows in
  A, unread total 1 (A 0 / B 1).
- Raw read-only `SQLiteDatabase.openDatabase` at the end: `PRAGMA user_version` = 1 and 5
  rows.

### Evidence (VM132, fleet-android-compiler-02)

Job `helper44-issue18-reopen-r2`, tree staged from the branch worktree, AAR diag377v2
`94cfc86ebb149ccccab1e3e7b739ff876e9476ef8907bf96b2aa975893459ab0`.

- `:app:assembleDebugAndroidTest` -> BUILD SUCCESSFUL in 1m 40s; `app-debug-androidTest.apk`
  produced.
- `:app:testDebugUnitTest` -> BUILD SUCCESSFUL in 57s; **1539 tests, 0 failures, 0 errors,
  0 skipped**.

### Unsure / owed

- No device or emulator on VM132, so the instrumented test is compiled but not executed.
  Device lane owes a run, e.g. `./gradlew :app:connectedDebugAndroidTest
  -Pandroid.testInstrumentationRunnerArguments.class=org.evensteven.phone.messaging.VoipMessageRepositoryReopenTest`
  on an owned device/emulator.
- The `|` thread-key delimiter collision remains theoretical and is not exercised here.
- The reflection seam depends on the private field name `dbHelper`; a repository refactor
  must update the test. A `@VisibleForTesting close()` would remove the reflection but is a
  production change and was deliberately not made.

### How an independent checker verifies differently

- Re-clones the branch and confirms the diff is only the new androidTest file plus this
  FINDINGS section.
- Runs `:app:assembleDebugAndroidTest` from a clean tree, then executes the class on a
  device/emulator (the part this host cannot do) and confirms no real VoIP database file
  changes.
- Re-runs the full `:app:testDebugUnitTest` and compares the 1539-test baseline.

### Rebase onto current main (2026-12-18, helper-44)

- Branch rebased from `14d5043b` (base `7d2e4ce3`) onto `origin/main`
  `087bc745` (merge of #462). Only conflict: this FINDINGS file (EOF append
  vs main's appended sections) — union-resolved, main sections kept plus the
  #18 section above. Rebased head `2767868c`; diff vs main is only the new
  androidTest file + this section. No production code touched.
- VM132 discriminator (identical tree, two AARs): job `es-h44-493a` with the
  shared runner's diag377v3 override **FAILED** at `:app:compileDebugKotlin`
  (`BundledTailnetBridge.kt:31 Unresolved reference 'ensureSocksRelay'` —
  current main calls a symbol diag377v3 lacks; infra staging, not this PR).
  Rerun `es-h44-493b` with the merge lane's main472 AAR (`42f69610…`, swapped
  in 21:35Z) preferring runner: **BUILD SUCCESSFUL** —
  `:app:assembleDebugAndroidTest` produced `app-debug-androidTest.apk`
  (`sha256 1e9a55b6…`), `:app:testDebugUnitTest` XML **tests=1596
  failures=0 errors=0 skipped=0 suites=89**.
- This note is a FINDINGS-only commit on top of the discriminated head.
  Prior checker AGREE was at the pre-rebase head; fresh CLEAR at the new
  head is owed (merge/review lane).
- Still owed: instrumented execution on a device/emulator (unchanged).

### Storage separation slice (2026-12-19, helper-44)

Branch `refactor/issue18-message-store-contract` off `origin/main` `d2916ea1`.
Scope: conversation storage behind a transport-free `:core-messaging`
contract; SQLite stays in `:app` as adapter only. No DB name/version/schema
change, no new permissions, no dependency added to any module.

- New `:core-messaging` surface (`VoipMessageStore.kt`): `VoipMessageStore`
  interface (record/update/read/delete/migrate + synchronous
  `conversationList()`/`unreadTotal()` snapshots; only `:core-model` types,
  no Android/coroutines/SIP) and pure `VoipMessageFactory`
  (incoming/outgoing construction with injected `timestampMs` + `newId`;
  normalize/thread-key delegated to `VoipMessageThreading`, so stored
  thread-key format is unchanged).
- `:app` adapter: `VoipMessageRepository` now `: VoipMessageStore`. Class
  name, `DB_NAME`/`DB_VERSION` pin, private `dbHelper` field, SQLite schema
  and StateFlow surface (`conversations`, `totalUnreadCount`,
  `messagesVersion`) are unchanged, so existing callers, the companion
  statics and the reopen test above compile/run unchanged. Record
  construction delegates to the factory; the adapter supplies
  `System.currentTimeMillis()` / `UUID.randomUUID()` and resolves a null
  `timestampMs` to now. Adapter-only extras (provider cursor/history,
  status queries) stay concrete-only, outside the contract.
- Boundary guard extended in the existing tool
  (`scripts/check_core_messaging.py`): contract/factory declarations must
  exist in `:core-messaging`, and the adapter must implement
  `VoipMessageStore`. Mutation tests added to
  `scripts/test_check_core_messaging.py` (missing contract, dropped
  `: VoipMessageStore`).
- Design deviation from the seat sketch: no observable sub-interface with
  StateFlow in `:core-messaging` (keeps the module coroutines-free);
  flows remain the adapter's presentation surface, snapshots are the
  contract surface.
- Evidence (es-ship, VM19400 builder): `:core-messaging:test` BUILD
  SUCCESSFUL (40 tests, 0 failures, incl. 7 new `VoipMessageFactoryTest`);
  combined online run `:core-messaging:test
  :app:testDebugUnitTest --tests '*VoipMessage*'
  :app:assembleDebugAndroidTest` BUILD SUCCESSFUL in 4m 23s (app targeted
  4/0, androidTest APK assembled); boundary checker 0 violations +
  `test_check_core_messaging.py` 14/14 OK. Offline (`--offline`) app runs
  fail before tests on both es-ship builders and VM132: zxing-android-
  embedded 4.3.0 (`596b4e95`, on main since 2026-12-19 13:23Z) is absent
  from builder caches — infra cache-miss, classified by identical-tree
  runs on three builders; the online run above warmed the cache.
- Still owed: instrumented reopen execution on an emulator/device
  (unchanged); PR freeze exception requested (architecture slice for
  main, coordinate merge lane).

## Issue #492 follow-ups — `Refreshing` never re-affirms a failed registration

Branch `fix/issue492-refreshing-503` off `origin/main` c686d373.

The primary #492 guard already landed on main as PR #495 (`fd042c32`):
`Refreshing` with a current code >= 400 is no longer REGISTERED.

### Follow-up 1 (`a5473f1c`) — sticky SIP error across `Refreshing`

A later `Refreshing` callback that no longer carries `errorInfo` could still
re-affirm a stale "SIP Online" after a >=400 failure.

- New pure `RegistrationEvidence(registered, lastErrorCode)`:
  `Ok` sets `registered` and clears the error; `Failed`/`Refreshing`
  keep the last >=400 code sticky; `Cleared`/`None` drop both;
  `Progress` changes nothing.
- `refreshingRegistrationState` refuses REGISTERED when
  `lastErrorCode >= 400`, so `Progress -> Failed(503) -> Refreshing(503)`
  and `Failed(503) -> Refreshing(0)` stay `ERROR` until a real `Ok`;
  an already-registered clean background refresh still maps
  REGISTERED, and a never-registered refresh stays REGISTERING.
- `LinphoneEngine` keeps one evidence entry per account, reset on
  account add/remove.

### Follow-up 2 (this commit) — sticky failure with NO SIP code

Rechecker residual: a `Failed` callback with no SIP code (transport failure /
captive portal, code 0) left `RegistrationEvidence` unchanged, so
`Ok -> Failed(0) -> Refreshing(0)` re-affirmed REGISTERED - a false "SIP
Online" window on a dead uplink.

- `RegistrationEvidence` gains `failedSinceOk`: ANY `Failed` callback sets it;
  only `Ok` clears it (`Cleared`/`None` reset everything, `Progress` keeps it).
  `Refreshing` still keeps a >=400 `lastErrorCode` sticky.
- `refreshingRegistrationState` treats `failedSinceOk` like the >=400 gate:
  `Ok -> Failed(0) -> Refreshing(0)` is ERROR, never REGISTERED; a clean
  background refresh (no Failed since Ok, no >=400 sticky) is still
  REGISTERED, and a never-registered refresh stays REGISTERING.
- `registrationFailureDetail` gains an optional `stickyCode`: when the current
  callback carries no SIP code but a >=400 failure is sticky, the detail shows
  `SIP 503` (plus the #365 Tailscale remedy for io/503) instead of the generic
  "Registration failed". Default 0 keeps every other caller's rendering
  unchanged.
- Pinned by tests: `Ok->Failed(0)->Refreshing(0)` not REGISTERED;
  `Failed(0)->Ok->Refreshing(0)` REGISTERED; `Ok->Failed(503)->Refreshing(0)`
  ERROR with `registered=true` (rechecker gap); `Progress` keeps the gate;
  `Cleared` resets it; sticky-code detail surfacing.

Evidence (VM132 host JVM, offline, flock-serialized; AAR `42f69610…` from PR
#472 because the older `diag377v2 94cfc86e…` predates `ensureSocksRelay`
required by current main #52 Slice A and cannot compile it):

- Follow-up 1: targeted `RefreshingRegistrationStateTest` tests=9
  failures=0; full `:app:testDebugUnitTest` tests=1615 failures=0.
- Follow-up 2: targeted `RefreshingRegistrationStateTest` (14) +
  `RegistrationFailureDetailTest` (9) + `LinphoneRegistrationFieldsTest` (8),
  31 tests, 0 failures; full `:app:testDebugUnitTest`
  tests=1621 failures=0 errors=0 skipped=0 (BUILD SUCCESSFUL).

### Rebase onto main `84eb24ba` (owner-lane fix, PR #533)

Rebased `fix/issue492-refreshing-503` (`cde1d8c8`) onto `origin/main`
`84eb24ba`. Only `FINDINGS.md` conflicted; both sections were kept (main's
newest first, this #492 section last). `LinphoneEngine.kt` and both test files
auto-merged. Main still has only the primary `Refreshing` code >= 400 guard
(`registeredAccountIds`); it has no `lastErrorCode` / `failedSinceOk` /
`stickyCode` logic, so this PR is not redundant.

Re-run on VM132 after rebase (flock-serialized, AAR `42f69610…`,
`es-main-616` SDK): targeted
`RefreshingRegistrationStateTest` (14) + `RegistrationFailureDetailTest` (9) +
`LinphoneRegistrationFieldsTest` (8) = 31 tests, 0 failures; full
`:app:testDebugUnitTest` **tests=1626 failures=0 errors=0 skipped=0**
(suites=92, BUILD SUCCESSFUL). Counts grew from 1621 because main's newer
tests are now included.

Unsure / owed: VM138 `linphone__socks-turn-only__captive-portal`
re-verify is still owed (device/emulator lane, not run here). Expected
after this change: `SIP Offline (0/1)` and 0 leaks throughout the
Progress/Failed 503/Refreshing sequence.

## Issue #59 shared conference contract (media-neutrality audit gap)

Source: merge-helper `in/135-subq-1797614233-FINDINGS.md` ("Audit #59 -
three-way SIP conference neutrality audit"), verdict bullet 5 = FAIL/gap: no
shared contract test runs the same conference assertions against both
adapters, no Linphone conference test exists, and the Baresip
`Capabilities.conf = true` branch had no test. Relevant fix proposals: F3
(explicit Baresip capability + test) and F4 (shared contract).

Closed host-side, with no device and no native Linphone run:

- New `ConferenceCapabilityContractTest` runs one contract against both
  engines' host-testable surfaces: `canConference()` is false, unsupported
  merge/remove are refused, and a refusal leaves the transport and the live
  call untouched. Baresip runs for real over `FakeBaresipPort` twice (`conf`
  false and true). Linphone cannot be constructed on the host JVM (its
  constructor builds the native core), so its seat pins the same answers from
  `LinphoneEngine.kt` source: the single literal `canConference` override and
  the empty/unknown-key guards returning false before
  `core.addToConference`/`core.removeFromConference`. Precedent:
  `EngineSwitchSynchronizationTest` source regressions and the pure
  `linphoneRegistrationFields` helper.
- `BaresipSipEngine` now states `canConference(): Boolean = false` explicitly
  instead of inheriting the port default, so the answer cannot drift with
  `Capabilities.conf` (the JNI shim never sets `CAP_CONF`, and the port has no
  conference operation).
- Coordinator parity is pinned too: the merge tile is derived from
  `canConference()`, the merge attempt is gated by it and returns before
  `mergeIntoConference`, and `mergeConference()` contains no engine switch,
  factory lookup or concrete engine type.
- `LinphoneEngine.canConference()` is pinned as-is (hardcoded false with its
  device-proof rationale); no engine-switching fallback exists.

Evidence (VM132 host JVM, offline, flock-serialized, AAR `42f69610...`,
android-36 SDK `es-main-616/job-sdk`, base `1bf7a1c0`):

- Targeted: `ConferenceCapabilityContractTest` 6 + `BaresipSipEngineTest` 129
  + `RealInterfaceConformanceTest` 3 = 138 tests, 0 failures.
- Full: `:app:testDebugUnitTest` tests=1655 failures=0 errors=0 skipped=0
  (suites=96); `:sip-api:test` tests=200 failures=0 errors=0 skipped=0
  (suites=12). `:engine-baresip:test` has no Kotlin unit tests.
- Mutation check (not committed): Baresip `canConference` returning
  `port.capabilities().conf` and Linphone returning true made exactly the two
  capability seats fail (6 tests, 2 failed), so the contract is not vacuous.

Unsure / not claimed:

- Linphone conference SDK semantics (local mixing vs conference server, leg
  addressability) remain unverified on device; no native Linphone test was
  run or faked.
- `Capabilities.conf` has no port operation behind it; the `conf = true`
  branch is now tested to still refuse, not to merge.
- The coordinator checks are source regressions because
  `UnifiedCallCoordinator` needs an Android runtime.

## #532 end-reason surfacing (slice 2, Refs #532)

Inventory at `8260101b` (after #543 slice 1): both engines already report
`onCallEnded(key, reason)` as free text. The linphone adapter builds
`"SIP <code> <phrase>"` from `Call.errorInfo` on End/Error but a bare
`Released` overwrote it with the generic core message. The baresip adapter
forwards the pinned shim's dialog-close text verbatim (documented as
`"486 ..."`, `"487 ..."` or plain text) and emits `"Call ended"` from its
`reconcileEnd` query, which has no reason. The coordinator dropped the text
entirely: it chose `sipEnds.ended(key) ?: DisconnectCause.REMOTE` and called
`markDisconnected(cause)`, producing Telecom's empty
`(REMOTE) Label/Description/Reason`. #543 had already added the
upgrade-rejection event (`onSipVideoUpgradeRejected`) and the 488 video
audio-redial, but the rejection text was not structured and the optimistic
video toggle was never reverted.

Mechanism per engine (honest availability):

- linphone: `errorInfo.protocolCode` + `phrase` are available on End, Error
  and still on Released; now mapped by the pure `callEndReasonText` used by
  all three paths. `ErrorInfo` exposes no SIP `Server` header.
- baresip: the reason is only the shim string passed to
  `onCallEnded(callId, epoch, reason)`; a blank reason now becomes
  "Call ended". `dialogState` reports alive/ended only, so `reconcileEnd`
  cannot recover a code. `setVideoEnabled`/`respondToRemoteVideoUpgrade`
  port refusals are native error codes, NOT SIP responses, and are
  surfaced as `onSipVideoUpgradeRejected` with the text
  `"video update failed (native error N)"` (only for an upgrade request).
- server header: unavailable app-side on both engines; `SipEndReason.server`
  is filled only if the text itself embeds `Server: ...`.

Changes: new pure `SipEndReason` parser in `sip-api` (code/phrase/server +
final-response/busy/media-rejection classification);
`SipCallTransitions.endedSipCode` delegates to it, plus
`shouldSurfaceOutgoingRejection` (never-connected outgoing call, final
non-busy response) and `videoUpgradeFailed` (revert the optimistic toggle,
never terminal). The coordinator fills Telecom Label/Description/Reason
from the parsed final response, shows `sip_call_rejected` for other final
rejections, keeps `sip_video_not_supported_line` (+ code) for the 488 video
redial, and reverts video state on `onSipVideoUpgradeRejected`. All new
strings are in EN + the 17 supported locales (machine-translated, native
review owed).

Follow-up review fixes (same slice):
- `videoUpgradeFailed` reverted `localVideoEnabled` to
  `remoteVideoEnabled`; on a remote-video call a refused LOCAL upgrade
  re-claimed the camera as ON right after `emitVideoState` reported it OFF
  (subset regression vs main). It now restores the pre-toggle local flag
  captured by the coordinator (`null` capture -> OFF) and never copies the
  remote flag into local; `isVideoCall` stays `local || remote`.
- A synchronous rejection (baresip port refusal, linphone `update` rc
  failure) runs `onSipVideoUpgradeRejected` inside the engine call, and the
  coordinator then overwrote the applied revert with its optimistic
  snapshot. The toggle now arms a sequence token before the engine call,
  the rejection callback bumps it, and the optimistic write (plus speaker
  switch) is committed only while the token is still current. The async
  StreamsRunning verdict path is unchanged.
- A locally-canceled/hung-up outgoing call carrying a final response
  (487 for our CANCEL, or a 4xx racing the hangup) is no longer surfaced as
  "Call rejected" nor audio-redialed: the coordinator passes its local end
  cause into the surfacing decision.

Evidence (VM132, offline, flock-serialized, SDK `es-main-616/job-sdk`):
- Staged AAR: the prescribed `42f69610...` does not export the
  `RelayEventCallback`/`ensureSocksTurnRelay` API current main compiles
  against (`BundledTailnetBridge.kt` unresolved references), so the newest
  compatible lab AAR `a48d5af7...` was used for this build only.
- Full `:app:testDebugUnitTest` + `:sip-api:test` + `:engine-baresip:test`
  green after the follow-up: app tests=1681 failures=0 errors=0 skipped=0
  (suites=99), sip-api tests=216 failures=0 errors=0 skipped=0
  (suites=14), engine-baresip has no Kotlin unit tests; `:core-model:test`
  green; `scripts/check_locale_parity.py` and `scripts/check_sip_api.py`
  PASS. Targeted SipCallTransitions (161), CrossTransportCoordinatorOrdering
  (10), CallEndReasonText (2) and BaresipSipEngine (139) suites green.
- New pins: remote-video-active refused local upgrade keeps
  `remoteVideoEnabled=true`, `isVideoCall=true`, `localVideoEnabled=false`;
  coordinator ordering pins prove the engine call precedes a
  sequence-guarded optimistic commit, the rejection bumps the token before
  applying the captured-flag revert, and exactly one user notice is emitted
  per rejection. The first pin fails against `ab219213` (old code copied the
  remote flag into local); the ordering pins fail against its unguarded
  post-engine write.

### Follow-up 3: video-toggle rejection bookkeeping

Rechecker caveats: the rejection callback carries no attempt token; a late
rejection bumped/reinserted the sequence after call end; a duplicate emitted
a second notice and reverted again; the locallyEnded suppression had no
behavioral pin.

Mechanism: new pure `SipVideoToggleTracker` (app service) replaces the
coordinator's `videoToggleSeq`/`preToggleLocalVideo` maps.
- One monotonic sequence per call. `begin` captures the pre-toggle local flag
  and whether a verdict is owed (`toggleVideo.nextEnabled`, or
  `respondToVideoUpgrade.canAccept` - engines only reject upgrades).
- `consumeRejection` is exact-once: it accepts only the newest attempt of an
  active call that owes a verdict. A duplicate, a rejection after call end,
  or a rejection for a plain video-off/declined toggle returns null: no
  sequence insertion, no revert, no notice. The coordinator early-returns
  before touching any state.
- `commit` resolves an attempt that owes no verdict. An upgrade attempt keeps
  its capture until the asynchronous StreamsRunning/End verdict: that
  verdict arrives after the optimistic commit, so clearing on commit would
  silently drop it (the reason the naive "clear on successful commit" was
  not used). `clearSipActiveCall` clears the call, so nothing leaks past end.
- Honest limit: with two outstanding upgrade attempts that both expect a
  verdict, the older rejection can consume the newer attempt (the callback
  cannot tell them apart). It restores the newer attempt's captured flag -
  never an invented state - so at worst the newer verdict is lost and one
  extra notice is shown. Every other stale case is attributed safely
  because every new attempt bumps the sequence, and an attempt that owes no
  verdict is never consumed.

Tests: new `SipVideoToggleTrackerTest` (6 pins: late-after-end leaves no
attempt/sequence, duplicate consumed once, stale rejection cannot invalidate
a newer in-flight toggle, synchronous rejection invalidates the in-flight
commit, async rejection restores the capture, non-upgrade never consumes).
`CrossTransportCoordinatorOrderingTest` now pins that the rejection has no
unconditional sequence/capture mutation and early-returns when the tracker
returns null, plus call-end clearing. `SipCallTransitionsTest` pins
`locallyEnded=true` for both `shouldSurfaceOutgoingRejection` (487/488) and
`shouldRedialAudioAfterVideoReject` (which now takes `locallyEnded`, so the
redial guard is testable at the pure layer).

Evidence (VM132, offline, same staged AAR `a48d5af7...`, re-verified with
`javap` that it exports `ensureSocksTurnRelay` + `RelayEventCallback`):
- Targeted tracker + ordering + SipCallTransitions: 178 tests, 0 failures.
- Full `:app:testDebugUnitTest` + `:sip-api:test` + `:engine-baresip:test`:
  app tests=1688 failures=0 errors=0 skipped=0, sip-api tests=216
  failures=0 errors=0 skipped=0.
- Would-fail proof: the updated ordering pins run against `132e0589`
  source fail 2/11 (`sipVideoRejectionIsNotOverwrittenByTheOptimisticToggle`,
  `sipCallEndClearsThePendingVideoToggle`).

Unavailable / not claimed:
- No SIP code is available from baresip's `dialogState`; the exact 488 from
  the P1 capture still depends on the shim's reason text.
- Structured #489 seen/events JSON (code, reason, request type, rejected
  m-lines) is not implemented here; #489 has no production capture yet.
- liblinphone's Error state remains terminal for the call (#543 behavior
  unchanged); the upgrade survives only on the settled-StreamsRunning
  verdict path.
- Device proof is owed to the phone lanes (claude-s20/s25): a real voip.ms
  488 to a video INVITE and a mid-call upgrade rejection.

## #532 follow-up 4: in-call strict-error surface (helper44, Refs #532)

Bug (141-subq close-check): InCallActivity did not collect `lastStrictError`, so
PR577's StrictRouteErrorDialog rendered only in MainActivity - invisible exactly
mid-call (rejection / failed video upgrade / cross-transport rollback busy while
the call screen is up).

Mechanism (app/src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt,
+15 lines, MainActivity untouched outside in-call context):
- Collect: `val strictError by app.callCoordinator.lastStrictError.collectAsState()`
  inside setContent, next to the other coordinator collects.
- Render: `strictError?.let { errorMsg -> StrictRouteErrorDialog(message = errorMsg,
  onDismiss = { app.callCoordinator.consumeStrictError() }) }` inside EvenStevenTheme,
  after the `primary == null` render guard closes - outside the PixelInCallScreen
  branch - so the dialog rides the activity even while the call screen branch is
  skipped.
- consume/dismiss semantics identical to MainActivity.kt:1568: the dismiss lambda
  captures only `EvenStevenApp` (no activity), calls the same shared
  `consumeStrictError()`, which nulls `_lastStrictError` (UnifiedCallCoordinator.kt).
  One dismiss therefore closes the surface everywhere; a consumed error reads null
  after rotation/config change (no re-show); StateFlow conflates identical values so
  one error instance shows one dialog while non-null and dismiss consumes once.
  No coordinator change, no second dialog system (reuses components.StrictRouteErrorDialog).
- Call end while dialog up: the existing LaunchedEffect(primary == null) finish()
  path tears the activity down with the dialog in it; no activity capture in the
  dismiss lambda, so teardown cannot crash or leak.

Single-surface choice: both activities render from the same single coordinator
error state; only the foreground surface is visible (InCallActivity singleTask on
top, MainActivity paused behind it). Dismiss in either goes through the same
consumeStrictError(), so exactly one dismiss closes the dialog everywhere; no
per-activity dedupe or focus gating was added, matching MainActivity's unconditional
precedent (it renders whenever the error is present). Honest residual: while
InCallActivity is up, a rejected video upgrade can show both the #42
VideoFailureBanner (InCallScreen.kt:1188, plain sip_video_not_available, auto-clears
on recovery/new attempt) and this dialog (code/phrase-bearing message) - different
issues' surfaces, both derived from the same single error instance; the banner was
left untouched (out of scope).

Tests: new host pin class
app/src/test/java/org/evensteven/phone/ui/incall/InCallStrictErrorSurfaceTest.kt
(5 pins). Labeled honestly: source-ordering pins per CrossTransportCoordinatorOrderingTest
precedent - InCallActivity needs an Android runtime and this module ships JUnit for
host tests only; no pure state logic was extractable minimally without inventing a
second dialog model. Pins: collect inside setContent before the render site; reuse of
components.StrictRouteErrorDialog with message/onDismiss wiring; dismiss matches
MainActivity's single-surface consume and consumeStrictError nulls the shared flow;
dialog block outside the primary guard with flow-derived visibility only (no
rememberSaveable local dialog state, no AlertDialog second system); the call-end
finish() path unchanged.

Evidence (es-ship run on the builder, staged AAR a48d5af7015d sha-verified,
-x :app:verifyDebug16kNativeInputs per stub-AAR precedent; SDK/flock handled by
es-ship):
- Targeted: `gradle --console=plain :app:testDebugUnitTest --tests
  org.evensteven.phone.ui.incall.InCallStrictErrorSurfaceTest
  -x :app:verifyDebug16kNativeInputs` -> BUILD SUCCESSFUL in 59s,
  app tests=5 failures=0 errors=0 skipped=0.
- Full regression: `gradle --console=plain :app:testDebugUnitTest
  -x :app:verifyDebug16kNativeInputs` -> BUILD SUCCESSFUL in 2m26s,
  app tests=1753 failures=0 errors=0 skipped=0 (MainActivity/dialog tests green,
  incl. MainNavigationStateTest plan pins).

Emulator visual proof: OWED to the phone/emulator lanes (no phone steps in this
slice; claude-s20/s25 own the phones): mid-call video-toggle rejection shows the
dialog on InCallActivity with code/phrase; dismiss consumes once; rotation after
consume shows nothing; call end while dialog up tears down cleanly.

## #643 in-call screen rotation unlock (helper44, Refs #643)

Inventory at origin/main a119f5d172dab32b3c00b61ad6cd592f009704d2 (fetched
2026-12-19 ~21:15Z; issues-b checklist anchors re-verified at same head):
- Manifest app/src/main/AndroidManifest.xml:131-139 InCallActivity:
  excludeFromRecents=true / exported=false / launchMode=singleTask /
  screenOrientation="portrait" (:136) / showOnLockScreen / showWhenLocked /
  turnScreenOn; no configChanges anywhere in the app (repo-wide grep zero hits).
- The lock is the only orientation policy repo-wide: grep screenOrientation =
  1 hit (the lock itself); setRequestedOrientation / onConfigurationChanged /
  configChanges = zero hits in main sources; no layout-land resources (in-call
  UI is Compose-only; res/ has no -land qualifiers), no docs mention.
- Recreate-on-rotation hazards traced (why no-recreate is the hard requirement):
  - InCallActivity.onDestroy() :412 setSipVideoWindows(null, null) unbinds the
    engine video windows on teardown; rebind happens only after the new instance
    composes PixelInCallScreen's LaunchedEffect (InCallScreen.kt:206-213) with
    fresh TextureViews (AndroidView factories :288-293 remote, :1117-1122
    preview). The unbind->rebind window is a video-surface gap with dropped
    frames until rebind; the call itself survives recreate (audio path, Telecom
    EvenStevenInCallService binding, app.callCoordinator singleton flows all
    unaffected) but render does not resume seamlessly - exactly what #643's
    "rotation must never drop/end the call" forbids risking.
  - Compose state on recreate: rememberSaveable survives (showKeypad :80,
    dtmfText keyed by callId :86); remember{} resets lose the recording-consent
    dialog (:79) and pendingVideoAction mid camera-permission flow (:88-90);
    onCreate savedInstanceState!=null skips handleActionIntent (:58) so an
    ACTION_ANSWER racing the recreate is dropped (onNewIntent covers later
    intents only); strict-error dialog is flow-derived so no re-show (comment
    :365 already anticipates rotation).
- Landscape-readiness inventory (InCallScreen.kt PixelInCallScreen): remote video
  TextureView fillMaxSize (:293) full-screen adapts; preview PiP fixed
  104x148dp TopEnd (:1109-1122) stays a portrait-aspect window; control tiles
  weight(1f) reflow (PixelControlTile.kt:51, 58dp circles); hangup Button
  fillMaxWidth(0.56f) height 60dp; DTMF keys weight(1f) height 48dp rows
  spacedBy(12dp) widen in landscape; avatar 136dp centered via weight spacers;
  incoming buttons weight(1f) height 64dp; AlertDialogs reflow. Host-side
  verdict: landscape simply reflows - no fixed-width overflow found; vertical
  crowding on short landscape screens and the portrait-aspect PiP are cosmetic.
- Existing tests: InCallStrictErrorSurfaceTest (PR640 merged, on main) and
  CrossTransportCoordinatorOrderingTest source-pin style with dual-path File
  fallback; no test read AndroidManifest before this change; nothing pinned the
  portrait lock (so removing it breaks no pin).

Decision rationale: lane tasking fixes rather than closes (the issue's
close-if-intentional fork was not taken; issues-b A/B checklist stays open with
product-lead - this implements Fork B minimally host-side).
- screenOrientation="fullSensor": Android semantics - the device sensor
  determines any of the four orientations regardless of what the device supports
  by default, and the sensor is used even if the user locked sensor-based
  rotation. Covers portrait+landscape both directions, including the emulator
  matrix lock legs (0 portrait / 1 landscape / 3 reverse landscape) on devices
  that do not default to all four. Not in Android 16's ignored-value list for
  smallestWidth>=600dp screens (targetSdk 36) unlike portrait/landscape/
  reverse*/sensorPortrait/sensorLandscape/user*.
- configChanges="orientation|screenSize|screenLayout": docs note - orientation
  must ship screenLayout and screenSize for API 13+ because screen layout and
  screen size change portrait<->landscape. Declaring them means the activity
  does NOT recreate mid-call: no unbind/rebind window, remember{} states kept,
  ACTION_ANSWER race gone, video surfaces keep their TextureView instances and
  the engine keeps rendering into them across the rotate. keyboardHidden
  omitted deliberately: hardware-keyboard slide is out of the issue's scope and
  the rotation family is fully covered by the trio.
- No layout changes: inventory found no breakage, so none adapted; limits
  documented instead. Diff = 2 manifest lines + 1 test class (~100 lines,
  well under freeze).

Mechanism (files/lines): app/src/main/AndroidManifest.xml:131-139 -
screenOrientation "portrait"->"fullSensor" (:136), +android:configChanges=
"orientation|screenSize|screenLayout" (:134). New pin class
app/src/test/java/org/evensteven/phone/ui/incall/InCallRotationLockTest.kt
(3 pins): fullSensor present and portrait lock gone in the InCallActivity
block; configChanges declared with orientation+screenSize+screenLayout tokens;
InCallActivity never re-locks at runtime (no setRequestedOrientation /
SCREEN_ORIENTATION_PORTRAIT in source). No logic extracted, so no pure
orientation-policy tests beyond the manifest/source pins.

Tests host-side on builder VM19400 (es-ship run, stub-AAR precedent
-x :app:verifyDebug16kNativeInputs):
- Targeted: gradle --console=plain :app:testDebugUnitTest --tests
  org.evensteven.phone.ui.incall.InCallRotationLockTest
  -x :app:verifyDebug16kNativeInputs -> BUILD SUCCESSFUL 1m24s,
  app tests=3 failures=0 errors=0 skipped=0, exit 0.
- Full regression: gradle --console=plain :app:testDebugUnitTest
  -x :app:verifyDebug16kNativeInputs -> BUILD SUCCESSFUL 2m4s,
  app tests=1792 failures=0 errors=0 skipped=0, exit 0.
- Play gate #2 merged release manifest: gradle :app:processReleaseMainManifest
  then python3 scripts/check_play_manifest.py
  app/build/intermediates/merged_manifest/release/processReleaseMainManifest/
  AndroidManifest.xml -> "Verified release package, SDK floor, debug flags, call
  screening service and 28 permissions", exit 0; grep of the merged release
  manifest shows fullSensor+configChanges on InCallActivity. Permissions
  unchanged (28), no SDK/permission/role/store/delivery change -> no other
  Play-facing impact to record.

Unsure: (1) visual landscape verdict (PiP aspect, control-deck crowding on
short landscape, engine-side video TextureView aspect scaling) is emulator/
device proof - L6/P8 both directions rerun + portrait regression per the
issues-b fork-B checklist, owed to the emulator lane; (2) reverse portrait
(180 deg) now rotates the UI upside down when the phone is upside down -
fullSensor superset accepted deliberately; product-lead A/B call still open
on the issue; (3) rotation during RINGING / on the lock screen is allowed by
fullSensor - judged sensible for in-call; (4) engine unbind/rebind paths are
not exercised host-side because configChanges avoids recreate entirely, which
is the point of the no-recreate contract.

Emulator rotation proof owed emulator lane (state in PR body) - no emulators
run in the leads VM per lane rules.

# Issue #625 — TLS clock-skew classification ("your phone's date is wrong"), never weaken checks

Branch: `fix/issue625-tls-clock-errors` (off `origin/main` 32640958). Refs #625
(not Closes: emulator/device clock proof owed to the #598 matrix). No phone or
emulator steps in this slice; host-JVM tests on the builder only.

Already on main before this branch (commit 2ca17fe6, inspected at head):
`Socks5TlsDialer` classifies `CertificateExpired`/`CertificateNotYetValid`/
`CertificateDateInvalid` (verification unchanged, still fail-closed),
`FailureCategory.labelRes` -> `cert_date_wrong` in EN + all 18 locales
(English placeholder text everywhere; machine translation owed, review noted),
plus `Socks5TlsDialerClassificationTest`. That commit left `labelRes` without a
production caller and did not touch LinphoneEngine/baresip/relay surfaces.

## Inventory at origin/main head (32640958)

- Registration failure detail plumbing: `registrationFailureDetail(...)` in
  `app/src/engineFull/java/org/evensteven/phone/sip/LinphoneEngine.kt:2532`
  renders `SIP <code> <phrase>` (+ #365 Tailscale remedy hint, + #492 stickyCode);
  table tests `RegistrationFailureDetailTest`. Existing pins assert io errors
  surface as `SIP 503 io error` (phrase "io error", protocolCode 503).
- `AccountStatus(id, state, detail)` detail flows raw into
  `SettingsLinesSections.kt:273-276` (`state.labelRes • detail`) and into
  `RouteError.SipAccountNotOnline.detail` -> `formatRouteError`
  (`UnifiedCallCoordinator.kt:795-799`, message-send gate 1477) -> localized
  `route_err_sip_offline` `%2$s`. Nothing localizes detail text today.
- Call-end reasons: `SipEndReason.parse` (`sip-api`) engine-neutral;
  `LinphoneEngine.endReasonText` uses `Call.errorInfo` protocolCode/phrase
  (`callEndReasonText`), baresip forwards shim dialog-close text verbatim.
- Relay events: Go bridge `RelayEventCallback.OnRelayMediaFailed(key, reason)`
  -> `BundledTailnetBridge` -> `TailnetBridge.RelayEventListener` ->
  `SocksTurnRelayController.onRelayMediaFailed` -> coordinator
  `onSocksTurnRelayMediaFailed(relayKey, reason)` ->
  `engine.terminateRelayCallsOnFailure(relayKey, reason)`. Today reasons are
  fixed codes (`turn-allocate-failed`, `turn-rebind-failed`, `sip-leg-lost`, ...);
  raw x509/TLS error text reaches Kotlin only through `emitLog` -> SIP-log lines
  (`tailscale-bridge/sip_relay.go:1725,1811,1822` log `err.Error()`; the
  io_error path never carries error text).
- Strings: `cert_date_wrong` = "Your phone's date is wrong" already in EN + all
  18 locales (values + values-{ar,be,de,es,et,fa,fi,iw,ja,lt,lv,ru,ug,uk,
  zh-rCN,zh-rHK,zh-rSG,zh-rTW}); `route_err_*`/`reg_*` patterns inventoried;
  locale count 18 + EN. No new string needed by this slice (machine-translation
  review still owed for the placeholder-English locales, noted on the PR).
- `RelayTlsRootPoolGuard` (feature-api): grep at head shows ZERO production
  callers; only `feature-api/src/test/.../RelayTlsRootPoolGuardTest.kt`. History:
  single commit b23adc1e (WikiSteve, 2026-12-18) "contract guard ... turns that
  field regression into a unit-test failure" (#53). Its
  `ExpiredRootIncluded`/`NotYetValidRootIncluded` verdicts compare root validity
  vs `RootPolicy.nowMillis` (wall now).

## What liblinphone 5.4.129 actually surfaces host-side (the mapping-site question)

Read from linphone-sdk master (5.4.129 AAR javap + belle-sip/liblinphone source
at github.com/BelledonneCommunications/linphone-sdk):

- `ErrorInfo` Java API: `getProtocolCode/getPhrase/getReason/getSubErrorInfo/
  getWarnings/getRetryAfter` (javap org.linphone.core.ErrorInfo). `Reason` enum
  has NO certificate value (javap org.linphone.core.Reason: None..SasCheckRequired
  only).
- REGISTER over TLS with cert failure: belle-sip channel error ->
  `transaction_handle_channel_error` -> refresher `process_io_error`
  (`belle-sip/src/refresher.c`) calls the refresher listener with
  `(503, "io error", willRetry)`; `SalRegisterOp::registerRefresherListener`
  (`liblinphone/src/sal/register-op.cpp`) then
  `sal_error_info_set(&op->mErrorInfo, SalReasonUnknown, "SIP", 503, "io error",
  nullptr)` and `register_failure(op)`. Host-side: Failed + errorInfo
  protocolCode=503 phrase="io error" reason Unknown; `sub_sei` null.
- INVITE/call leg: `SalCallOp::processIoErrorCb` (transaction INIT)
  `sal_error_info_set(..., SalReasonIOError, "SIP", 503, "I/O error", nullptr)`;
  early-state transaction termination `503 "I/O error"`; timeout 408 "Request
  timeout"/"no ACK received". No cert-specific text anywhere in ErrorInfo.
- `belle_sip_io_error_event` carries only source/transport/host/port
  (`belle-sip/include/belle-sip/listener.h` + `src/belle_sip_internal.h`): no
  error message field, so the mbedTLS verify text never crosses into
  `Account.errorInfo`/`Call.errorInfo`/subErrorInfo. The cert/date detail stays
  in native logs only.
- EvenSteven keeps verification fully on: `core.verifyServerCertificates(true)`,
  `core.verifyServerCn(true)` (`LinphoneEngine.kt:222-223`) ->
  `Sal::setTlsProperties` verifyExceptions `BELLE_TLS_VERIFY_NONE` (no
  exceptions = fail closed on any reason). baresip shim `verify_server = true`
  (`engine-baresip/src/main/cpp/jni_baresip_shim.c:615`).

Conclusion: for LinphoneEngine SIP-TLS there is NO Kotlin-side mapping site that
can see a certificate-date cause today — liblinphone surfaces cert failures as
generic `503 io error`/`503 I/O error` indistinguishable from any IO error.
Classifying on that text would false-positive every transport failure.
Native-side owed, precisely: belle-sip/liblinphone would have to carry the TLS
verify reason (e.g. subErrorInfo reason/phrase or a dedicated LinphoneReason) up
to `Account.errorInfo`/`Call.errorInfo`; until then the clock hint cannot fire on
LinphoneEngine registration/call-end surfaces without weakening or guessing.
Emulator proof owed (#598 matrix cell "TLS certificates: clear user message").
baresip: registration FAIL events carry native `bevent` text as detail
(`jni_baresip_shim.c:343 emit_registration(..., text)`), so OpenSSL date-shaped
verify text WOULD reach `AccountStatus.detail` and is classified by the shared
text classifier below (belt-and-braces; native text shapes unverified on device,
owed #598).

## Implemented (this branch)

1. `sip-api/.../CertDateClockSkew.kt` (new, pure): one shared classifier.
   `classifyThrowable` walks causes for
   `CertificateExpiredException`/`CertificateNotYetValidException` then message
   markers; `classifyText` covers JVM security message shapes and the Go x509
   equivalents (`x509: certificate has expired or is not yet valid: current
   time X is before Y` -> NOT_YET_VALID, `... is after Y` -> EXPIRED, verified
   against golang/go crypto/x509/verify.go CertificateInvalidError Detail
   strings), OpenSSL shapes (`certificate has expired` / `certificate is not
   yet valid`). Mixed causes without the discriminating phrase stay null (no
   guess). `classifyValidity` window table. Verification never weakened:
   classification only; every input still fails closed upstream.
   Tests: `sip-api/.../CertDateClockSkewTest` 10/10 green
   (`gradle :sip-api:test --tests ...CertDateClockSkewTest`, TOTAL tests=10
   failures=0).
2. Registration-detail surfaces render the localized hint. `SettingsLinesSections.kt`
   (line-status `state.labelRes • detail`): date-shaped detail renders
   `cert_date_wrong` localized + ` (underlying short error)` instead of the bare
   text. `UnifiedCallCoordinator.formatRouteError` SipAccountNotOnline
   detailSuffix and the message-send gate NotOnline suffix: same treatment with
   `appContext.getString(R.string.cert_date_wrong)` inside `route_err_sip_offline`
   `%2$s`. Non-date details byte-identical to before.
3. Relay root-pool date classification wired into production (guard decision,
   see below): `app/.../network/RelayRootPoolDateSkew.kt` reads the relay root
   pool PEM (`SipTrustStore.ensure` output handed to the Go bridge) and maps
   `RelayTlsRootPoolGuard` date verdicts to `CertDateCause`;
   `EmbeddedTailscaleManager.ensureSipRelay` calls it before the leg dials and
   logs category-only (`relayRootPoolDateSkewLogLine`, never hosts/PEM/key).
   Verification untouched: the bridge still verifies every leg and still fails
   closed; the classification only names the clock-skew cause.
4. Shared classifier is engine-neutral (`sip-api`), so `engine-baresip` and
   future relay-event mapping can use it without an app-module dependency;
   `Socks5TlsDialer`'s landed companion classifier is left untouched (its tests
   pin its exact markers).

## Dead guard decision (RelayTlsRootPoolGuard) — executed: WIRE, not delete

Evidence at head: zero production callers (grep above), single-author commit
b23adc1e 2026-12-18 test-only contract guard for #53/#503. Its date verdicts
(`ExpiredRootIncluded`/`NotYetValidRootIncluded` vs wall now) are exactly the
clock-skew causes for relay TLS legs (date-skewed roots fail every chain
fail-closed with bare `x509: certificate signed by unknown authority`-class
errors), so deleting would throw away the only existing wall-now root-date
classification; leaving it unwired keeps ambiguous dead code. Wired as in (3):
production caller `relayRootPoolDateCause` at the relay root-pool prep, plus
host-JVM tests. Owner (WikiSteve) notified via PR description; no FINDINGS
mention of the guard existed before this section.

## Tests (host JVM, builder VM19400 via es-ship run)

- `gradle --console=plain :sip-api:test` -> BUILD SUCCESSFUL, sip-api tests=231
  failures=0 (incl. new CertDateClockSkewTest 10).
- `gradle --console=plain :app:testDebugUnitTest --tests
  org.evensteven.phone.network.RelayRootPoolDateSkewTest` -> app tests=5
  failures=0 (hand-built DER fixtures mirror the guard's own TestPki; RSA modulus
  >=512 bits required by CertificateFactory).
- `gradle --console=plain :app:testDebugUnitTest --tests
  org.evensteven.phone.ui.StrictRouteErrorDisplayTest` -> 3/3 green (route-error
  string/placeholder pins unchanged).
- Full `:app:testDebugUnitTest` rerun on this branch: app tests=1796,
  failures=1 errors=0 — the single failure is a stale builder-side
  `DebugRelaySkewTmp` scratch class from my own debugging (file deleted from the
  branch; builder worktree copy not re-synced by es-ship), not branch code.
  Clean rerun owed before merge; targeted suites above are the evidence here.
- `python3 -I scripts/check_locale_parity.py` failures=0 (warnings preexisting).

## Proof owed / unsure

- Emulator/device clock matrix (#598): SIP-TLS cert-date on LinphoneEngine
  surfaces as generic `503 io error` today -> native-side owed (belle-sip/
  liblinphone ErrorInfo chain); baresip native detail text shapes unverified;
  SOCKS+TURN relay legs: Go must pass date errors through
  `OnRelayMediaFailed(reason)`/ensure-return codes before Kotlin can classify
  at `terminateRelayCallsOnFailure` (native-side owed, precisely: classify
  `x509: certificate has expired or is not yet valid` + `is before/is after` in
  the bridge and emit a dedicated reason code).
- Locale machine-translation for `cert_date_wrong` (English placeholder in all
  18 locales from 2ca17fe6) review owed; this slice adds no new string.
- The `FailureCategory.labelRes` wiring from 2ca17fe6 still has no production
  caller (dialer unconsumed by engines per its own scope note); not touched
  here to avoid churn — flagged for the engine-consumption slice.

## Rebase onto current main (2026-12-20 re-verify, helper44)

Rebased from old base `origin/main 32640958` onto fresh `origin/main 00bb569c0`
(merge of #666); PR commit fb24464e4 -> af7dd2a30 (content unchanged apart from
merge resolutions) plus this note commit.

Conflict files + resolution: FINDINGS.md was the only content conflict — main's
newer `## #643 in-call screen rotation unlock` section vs this #625 section;
resolved keep both sides, ours appended. `UnifiedCallCoordinator.kt` auto-merged
main's #60 recording-notification repost job (+14 lines) beside this slice's
formatRouteError / message-send-gate hunks (both sides verified present);
`EmbeddedTailscaleManager.kt`, `SettingsLinesSections.kt` and the new
classifier/test files auto-applied clean — main touched none of them between
the bases (`git diff --stat 32640958 origin/main --` empty for those paths;
FINDINGS.md +108, UnifiedCallCoordinator.kt +14 only).

Redundancy vs main's landed equivalent (2ca17fe6, already ancestor of the old
base): `Socks5TlsDialer.classifyCertificateDateCause` is private to the app
module's SOCKS5 dialer leg, `FailureCategory.labelRes` -> `cert_date_wrong`
(SipAccount.kt) has zero production callers, plus
`Socks5TlsDialerClassificationTest`. Between 32640958 and 00bb569c0 no further
clock classification landed (log grep cert|clock|skew|date empty apart from an
unrelated docs commit). This slice's sip-api `CertDateClockSkew` shared
classifier serves engine modules that cannot see the app-module dialer and
wires surfaces 2ca17fe6 did not touch (registration detail, connection-failure
render sites, relay root-pool prep); `Socks5TlsDialer` left untouched per item 4
above — no duplicated wiring site. Marker overlap exists (JVM cause walk plus
not yet valid / not valid until / notbefore / expired / notafter), but this
classifier is stricter: mixed markers -> null and Go discriminating phrases
"is after"/"is before" checked before the marker scan, while main's bare
"before "/"after " substring match is broader and order-dependent. Reported;
nothing deleted, nothing duplicated.

AAR for current main: es-ship staged its store version for this tree's
tailscale-bridge (tree 0b087ea34386…, build script d4f3d1ba289f…) built from
current main's bridge sources (this branch does not touch tailscale-bridge);
staged `app/libs/tailscale-bridge.aar` sha256
6edf6821e8ab4d16ff85773daf59db02d6fa5cd54f4b75589dc0817b8982c022, API
re-verified by javap: native `Tsbridge.ensureSipRelay(String, long, String,
String)` 4-arg Long matches main's call sites (BundledTailnetBridge 4-arg,
caCertPath plumbed). Outdated 42f69610 / diag377v2 not used. Compile proof: all
suites below BUILD SUCCESSFUL.

Clean full rerun on a FRESH builder tree (VM132 pve2; new es-run rem
issue625-rebase-aaab0958 synced today, no stale scratch class; branch grep for
DebugRelaySkewTmp hits only this section's history line):
- Targeted: `gradle --console=plain :sip-api:test --tests
  org.evensteven.phone.sip.CertDateClockSkewTest` -> TOTAL sip-api tests=10
  failures=0; `gradle --console=plain :app:testDebugUnitTest --tests
  org.evensteven.phone.network.RelayRootPoolDateSkewTest --tests
  org.evensteven.phone.ui.StrictRouteErrorDisplayTest
  -x :app:verifyDebug16kNativeInputs` -> TOTAL app tests=8 failures=0 (5+3).
- Full: `gradle --console=plain :app:testDebugUnitTest` -> BUILD SUCCESSFUL,
  TOTAL app tests=1819 failures=0 errors=0 skipped=0;
  `gradle --console=plain :sip-api:test` -> BUILD SUCCESSFUL, TOTAL sip-api
  tests=231 failures=0 errors=0 skipped=0 (incl. CertDateClockSkewTest 10).
  The prior 1796-tests/1-failure stale-scratch rerun above is superseded.
- Locale parity: `python3 -I scripts/check_locale_parity.py` failures=0,
  warnings=37 preexisting (cert_date_wrong pre-existing from 2ca17fe6; no new
  string in this slice, just parity confirmed).

## #749 — DTMF method verdict + no fake-entered digits (helper44)

Base `origin/main` dd5ccb619. Per-engine method (code trace at head):
- Linphone: RFC 2833 `telephone-event` RTP via `call.sendDtmf` (rc==0 gate in
  `sendDtmfOnce`); `telephone-event`/`cn`/`red`/`t140` utility payloads are
  preserved untouched by codec-preference application, so DTMF offers are
  not stripped by user codec prefs. No SIP INFO path exists.
- Baresip: `port.sendDtmf` behind the same `sendDtmfOnce` policy; production
  native port capability `dtmf` defaults false, so it refuses explicit
  Unsupported (never silent Ok) until a pinned libbaresip build stages it.
- Gates in order: UI `canSendDtmf` (ACTIVE only) -> buffer append ->
  coordinator `sendSipDtmf` (`dtmfTargetCall` ACTIVE-only + `DtmfPolicy`
  normalize 0-9 * # A-D) -> engine `sendDtmfOnce` (held refusal digit-free).
- Silent-drop found + fixed: the keypad appended the digit to the visible
  buffer BEFORE the void coordinator send, so refused/failed digits looked
  entered while nothing transmitted (matches the S25 UI-PASS/PBX-silence
  evidence shape). Coordinator `sendDtmf` now returns Boolean (SIP engine
  result propagated; cellular manager result propagated — see below) and
  the buffer appends only on true. Refusals remain digit-free logged at
  each gate (unchanged lines).
- Checker follow-up (seat 143-ember-1797799706 DISAGREE, accepted): the
  first cut returned unconditional `true` on the cellular branch, discarding
  `CellularCallManager.sendDtmf` internal refusals (no-primary / callId
  mismatch / non-ACTIVE) and tone-player failures — fake-entered remained
  possible on cellular. Fixed: `CellularCallManager.sendDtmf` and
  `CellularDtmf.send` (telecom-sim) now return Boolean (false on every
  refusal / invalid digit / play exception; the exception is still swallowed
  for tone-state safety, just no longer reported as success) and the
  coordinator returns the manager result verbatim. Cellular true = gates
  passed + tone player accepted the press (no transmission confirmation
  exists on that path, unlike SIP rc==0) — received, never assumed. Pins:
  3 new `CellularDtmfTest` acceptance cases + source pin now also asserts
  CELLULAR propagation and the absence of the discard-and-true pattern.
- Startup nuance (checker §2a, no code change): nothing in-repo explicitly
  enables `telephone-event` at startup — its offer relies on the Linphone
  SDK default while codec-preference application provably never disables
  utility payloads. Only a real-leg/emulator SDP capture proves the offer;
  listed under Owed.
- Verification (es-ship builder, this tree, after checker follow-up):
  targeted OnHold+Transitions BUILD SUCCESSFUL app tests=199 failures=0;
  :telecom-sim:test CellularDtmfTest tests=12 failures=0 (9 pre-existing +
  3 new acceptance pins); full :app:testDebugUnitTest BUILD SUCCESSFUL
  app tests=1977 failures=0 errors=0 skipped=0
  (-x verifyDebug16kNativeInputs stub precedent; builder journal corruption
  stacks are known infra noise, exit 0 with totals).
- Owed: S25 real-leg PBX decode evidence per digit (device lane via
  claude-s25, calls-only rules) + emulator legs; pinned-libbaresip DTMF
  accept semantics. #58 hold-refusal pins unchanged/green in full suite.

## #678 landscape incoming call Answer/Decline off-screen (helper44, Refs #678)

Board claim 02:22Z helper44 #678 confirmed. Issue: landscape incoming call -
full-screen Answer/Decline controls off-screen/unreachable (R3b/R3c missed-call
evidence, PR657 proof lane video-sub657 FINDINGS gate item PARTIAL-FAIL; audit
seat vertical clipping budget InCallScreen.kt root content Column ~:338-345,
answer/decline buttons :919-925/:944-951 colors :920/:946 at current
main 30c59ba1).

Inventory at origin/main 30c59ba13a9290408a325e3de552c788e6827b4b (fetched
2026-12-20 ~02:25Z; PR657 rotation unlock merged, InCallActivity fullSensor +
configChanges orientation|screenSize|screenLayout :132-140):
- Root content Column (PixelInCallScreen) fillMaxSize + statusBarsPadding +
  navigationBarsPadding + padding(horizontal=24.dp, vertical=16.dp),
  horizontalAlignment Center, NOT scrollable (only stats dialog :1206 verticalScroll
  repo-wide in file) -> fixed-height children overflow clip at the bottom when
  their sum exceeds the short landscape window (sw411dp phone landscape window
  height 411dp; content best case ~347dp after insets + 32dp padding).
- Incoming presentation (phase INCOMING branch :869-955): SIP answer-with-video
  Button fillMaxWidth height 58dp (:894), Decline/Answer Row spacedBy(16.dp)
  weight(1f) height 64dp each (:923-925/:949-951) inside Column spacedBy(12.dp)
  padding bottom 20dp; above it badge Row (:352+), Spacer 28dp (:606), caller
  identity headlineLarge maxLines 2 (:621), remoteNumber titleMedium (:737),
  timer, pulsing avatar Box 156dp pulse + 136dp Surface (:764-830) with weight
  spacers around it, conference/participants/recording rows conditional.
- Overflow arithmetic (worst incoming SIP video offer, cellular badges, 2-line
  name, number, pulsing avatar): badges ~32 + spacer 28 + name 80 + number 28 +
  spacers + timer 24 + avatar 156 + buttons 58+12+64+20+12 ~ 520dp fixed before
  weights shrink to 0 -> excess over ~347dp content pushes the bottom controls
  off-screen; matches audit "+115dp excess audio cellular / incoming minimum +5dp
  before insets, with pulsing avatar +156dp ... off-screen".
- Active-call deck avoids clipping by (a) auto-hide grid -> hidden state keeps
  only Mute + hangup (~186dp deck), (b) live-video stage replaces the avatar block
  with a single weight spacer (showVideoStage && remoteVideoLive branch :763-765),
  (c) weight(1f) tiles reflow horizontally. Runtime proof R1c/R3d: active-call
  landscape deck in-bounds tappable. Reuse: the incoming compact presentation
  adopts (b) exactly - avatar block replaced by the same weight-only placeholder.
- Adaptive helpers already in repo: BoxWithConstraints compact predicates
  (MainActivity.kt:723/905/1039 maxWidth<308.dp || fontScale>=1.2f pattern with
  threshold comments), LocalConfiguration precedent InCallScreen.kt:1215
  fully-qualified, verticalScroll precedents dialogs/lists; no WindowSizeClass
  anywhere (grep zero). No maxHeight precedent -> BoxWithConstraints maxHeight
  wrapper is the existing pattern extended, not a parallel system.
- Existing layout tests: InCallRegressionTest (pure InCallLogic pins, no Compose
  UI infra), InCallRotationLockTest manifest/source pins, InCallStrictErrorSurfaceTest
  source pins; module ships JUnit host tests only (no Robolectric/Compose UI
  test deps) -> highest testable layer host-side is the extracted pure predicate
  plus source-presence pins.

Mechanism (files/lines, current main numbering may shift by the wrapper):
- app/src/main/java/org/evensteven/phone/ui/incall/InCallScreen.kt: root content
  Column (:357) wrapped in BoxWithConstraints(fillMaxSize) :341; compactIncoming =
  phase INCOMING && landscape (LocalConfiguration orientation) &&
  InCallLogic.compactIncomingPresentation(windowHeightDp=maxHeight.value,
  fontScale) :345-354. Portrait (landscape=false) never compacts; active calls
  (phase gate) untouched even in landscape - the deck branch keeps every fixed
  height (pinned by test activeCallDeckHeightsUntouchedByCompactGate).
- Compact sites gated `compactIncoming`: spacer 28->8dp (:606), caller identity
  maxLines 2->1 (:621), remoteNumber row hidden (:737), detailBadge chip hidden,
  pulsing avatar block replaced by the live-video-stage weight-only placeholder
  (:763-767 comment #678), answer-with-video Button height 58->48dp (:894), Decline/
  Answer height 64->52dp (:925/:951), incoming buttons Column gains
  verticalScroll(rememberScrollState()) belt-and-braces only when compact
  (:874-880) so windows too short even for compact stay reachable by scroll.
- app/src/main/java/org/evensteven/phone/ui/incall/InCallLogic.kt: pure
  compactIncomingPresentation(landscape, windowHeightDp, fontScale) =
  landscape && (windowHeightDp < COMPACT_INCOMING_MAX_WINDOW_HEIGHT_DP=520f ||
  fontScale >= 1.2f) + facade delegate; threshold 520dp separates landscape phones
  (window height <= ~480dp compact) from tablets/portrait (>=600dp spacious);
  fontScale arm mirrors the MainActivity compact predicate precedent but stays
  landscape-gated so portrait large-font behavior is unchanged.
- Landscape-reachability reasoning: compact budget worst case (SIP video offer,
  badges, 2-line->1-line name, timer, buttons 48+12+52+20) ~244dp fixed vs ~347dp
  landscape content -> ~100dp margin keeps Answer+Decline (+Answer-with-video)
  on-screen at sw411dp landscape and small-height landscape down to ~260dp
  content; below that the scroll fallback keeps them reachable. Hangup is not
  rendered during INCOMING (deck is the else branch) so no hangup site needed
  in-scope; active-call deck hangup :1108+ untouched per brief (runtime evidence:
  active landscape deck in-bounds).
- Portrait behavior unchanged: predicate false (landscape=false) at every
  height/font scale (pinned portraitNeverCompactsAtAnyHeightOrFontScale); phase
  gate false for active; every compact site is `|| compactIncoming` /
  `!compactIncoming` additive on existing conditions.

Tests host-side on builder VM19400 (es-ship run, stub-AAR precedent
-x :app:verifyDebug16kNativeInputs; tailscale-bridge AAR staged sha-by-name
43591ec3...-d4f3d1ba... = current main tree+script hash, aar.key verified,
file sha256 8bc2ba679d12...):
- Targeted: gradle --console=plain :app:testDebugUnitTest --tests
  org.evensteven.phone.ui.incall.InCallLandscapeIncomingTest
  -x :app:verifyDebug16kNativeInputs -> BUILD SUCCESSFUL, app tests=9
  failures=0 errors=0 skipped=0, exit 0 (9 pins: 4 pure-predicate matrix +
  threshold const + 5 source-presence incl. deck-untouched).
- Full regression: gradle --console=plain :app:testDebugUnitTest
  -x :app:verifyDebug16kNativeInputs -> BUILD SUCCESSFUL 15s, app tests=1828
  failures=0 errors=0 skipped=0, exit 0 (baseline 1819 + 9 new).
- Environmental note: builder Gradle journal-1/file-access.bin CorruptedCacheException
  stack printed at daemon flush on both runs, BUILD SUCCESSFUL exit 0 both times
  with full totals - pre-existing builder cache state, not caused by this diff
  (first run without --offline resolved the zxing offline-cache miss by network).

Diff: InCallScreen.kt + InCallLogic.kt + new InCallLandscapeIncomingTest.kt,
~120 changed lines total, well under the ~400 line freeze; active-call deck
untouched.

Unsure: (1) visual verdict (compact incoming landscape layout, avatar dropped,
small-height edge scroll) is emulator/device proof - R3b/R3c rerun (incoming
landscape answer controls reachable) + portrait regression rerun owed to the
emulator lane per issue; (2) reverse landscape 270 same height compact predicate
symmetric by height not direction - untested at runtime; (3) fontScale>=1.2f
landscape compaction on tall windows changes incoming look for large-font users
in landscape only, judged per MainActivity precedent; (4) secondary-banner /
conference rows still add fixed height in compact - scroll fallback covers,
visual proof owed.

## Rebase onto current main (2026-12-20 re-verify, helper44)

Rebased from old base `origin/main 30c59ba13` onto fresh `origin/main 562d448e7`
(merge of #672; 35 files +1240/-3 between the bases); PR commit 8f8fad447 ->
af241a19b (content unchanged apart from merge resolutions) plus this note commit.

Conflict files + resolution: FINDINGS.md was the only content conflict (UU) -
main's newer `# Issue #625 ...` section vs this #678 section, both appended at
the old EOF; resolved keep both sides, this #678 section last (main's #625
section first, markers dropped, no other edits). The PR's other three paths
auto-applied clean: main touched none of InCallScreen.kt / InCallLogic.kt /
InCallLandscapeIncomingTest.kt between the bases (`git log --oneline
30c59ba13..origin/main -- <those paths>` empty; blobs identical old base vs
origin/main 657fda9b / e9c8b18; rebased files byte-identical to the branch
blobs f494ce48 / 60b3f01a / ea3e18f0), so main's newer InCallScreen/InCallLogic
changes since 30c59ba13: none exist to preserve.

Redundancy vs main: no equivalent landed between the bases or at fresh main -
`git grep compactIncoming origin/main` zero hits; incall blobs unchanged since
the old base, so the off-screen landscape incoming issue persists on main;
PR657 rotation unlock was already ancestor of the old base. Nothing duplicated.

AAR for current main: es-ship staged its store version for this tree's
tailscale-bridge (tree 43591ec32c0a..., build script d4f3d1ba289f... - same
staged name as the implementer run; this branch does not touch tailscale-bridge
and the rebased HEAD tree equals current main's), staged
`app/libs/tailscale-bridge.aar` sha256
8bc2ba679d1295d5924e4385cf610e03bd682cee3c7a7ba29cd65f959cc81afd verified on
builder 19400's store; compile proof: suites below BUILD SUCCESSFUL.

Clean rerun on a FRESH tree (VM132 pve2 root disk 100% full, 164K avail -
`es-ship run --on 132 ...` failed No space left on device; clean rerun moved to
VM19400 pve-steveslaptop, the implementer's builder, same es-ship tool
`--on 19400`; per-run Gradle-home scratch cleared once after a JVM SIGSEGV
crash run superseded below):
- Targeted: `es-ship run --on 19400 -- gradle --console=plain --rerun-tasks
  :app:testDebugUnitTest --tests org.evensteven.phone.ui.incall.InCallLandscapeIncomingTest
  -x :app:verifyDebug16kNativeInputs` -> exit 0 after 230 s, BUILD SUCCESSFUL,
  TOTAL app tests=9 failures=0 errors=0 skipped=0 (9 pins).
- Full: `es-ship run --on 19400 -- gradle --console=plain --rerun-tasks
  :app:testDebugUnitTest -x :app:verifyDebug16kNativeInputs` -> exit 0 after
  271 s, BUILD SUCCESSFUL in 2m 2s, TOTAL app tests=1836 failures=0 errors=0
  skipped=0. --rerun-tasks forced fresh execution because the builder reused
  up-to-date state from the first rerun (TOTAL none ran now); stub precedent
  `-x :app:verifyDebug16kNativeInputs` kept per brief, reported.
- Superseded: first 19400 run failed `:app:processDebugMainManifest` Cannot
  snapshot resultsFile, and a `--rerun-tasks` full rerun crashed JVM SIGSEGV at
  :data:compileKotlin (hs_err_pid306547) on the corrupted per-run Gradle-home
  journal; after `rm -rf` of that run dir's `.gradle-home` scratch both reruns
  above are clean with full totals. Builder journal `file-access.bin`
  CorruptedCacheException stacks printed at daemon flush on every run (572
  lines on the full run) - pre-existing builder cache state (template
  $E/.gradle-home), BUILD SUCCESSFUL exit 0 with full totals; not caused by
  this diff. No --offline: first-run network resolved the zxing offline-cache
  miss as in the implementer run.

## #595 — accept pending remote video upgrade instead of racing it (helper44)

Base: `origin/main` 769405374 (patch authored by seat 137-ember on the same
base; hypothesis confirmed by static trace, FINDINGS of seat 139-super on
stale base 562d448 superseded by this re-implementation).

- Linphone `setVideoEnabled`: when enabling while the call is in
  `UpdatedByRemote` with video in remoteParams but not currentParams, call
  `acceptUpdate(params)` and arm `pendingVideoUpgradeKeys` (StreamsRunning
  verdict resolves it) instead of a fresh `call.update()` that collides with
  the deferred re-INVITE (rc=-1). "Video enabled/disabled (re-INVITE)" now
  logs only when the upgrade was actually sent (rc==0 / accept path).
- Baresip: `CallEntry.pendingRemoteVideoUpgrade` tracked from
  `Event.VideoState.incomingVideoOffer`; enabling video while pending routes
  to `port.respondToVideoUpgrade(nativeId, true)` with identical Result
  surfacing. Production native port still returns Unsupported until a pinned
  baresip build stages accept semantics — documented, never faked.
- Coordinator `onSipVideoUpgradeRejected`: no longer assigns
  `_lastStrictError` (wrong Strict-routing dialog); the #532
  `VideoFailureBanner` via `videoUpgradeFailed` (revert to pre-toggle
  capture) is the sole notice and clears with the call.
- Tests: `SipCallTransitionsTest.videoUpgradeFailed_localVideoOff_staysOffNoFalseVideoOn`,
  `CrossTransportCoordinatorOrderingTest` strict-count 1->0,
  `BaresipSipEngineTest.setVideoEnabledAcceptsPendingRemoteVideoUpgradeInsteadOfFreshUpdate`.
- Owed: emulator legs 5590<->5592 + phone proof (caller offers video,
  callee answers audio, caller taps Video, callee accepts, both directions);
  pinned-libbaresip `respondToVideoUpgrade` accept semantics.
- #708 builder re-verify (helper44, es-ship VM19400): configuration matrix
  absent/bare/true/false/invalid + fdroid combos + inherited gradle.properties
  cases all correct (feature-push-google count 0/1 as expected, rejects rc=1).
  Artifact builds BLOCKED at verify time: VM132 disk 0 GB free, VM19400 fell
  below es-ship 8 GiB floor mid-work (plus corrupted template Gradle journal);
  matched-manifest/dependency/hash artifact proof remains owed on a builder
  with space — docs patch itself needs no artifact change.
- Builder verification (coordinator, es-ship): targeted
  SipCallTransitions+CrossTransportCoordinatorOrdering BUILD SUCCESSFUL
  app tests=183 failures=0; full :app:testDebugUnitTest on VM19400 BUILD
  SUCCESSFUL app tests=1853 failures=0 errors=0 skipped=0. (Builder Gradle
  journal cache corruption stacks are pre-existing infra noise; exit 0.)
- Rebase re-verify (helper44 seat patch applied onto main 298519e95):
  targeted SipCallTransitions+CrossTransportCoordinatorOrdering BUILD
  SUCCESSFUL app tests=187 failures=0; full :app:testDebugUnitTest BUILD
  SUCCESSFUL app tests=1890 failures=0 errors=0 skipped=0 (es-ship).

## #714 landscape on-hold deck never reappears (helper44 lane, Refs #714)

Issue (read via GitHub API, body used as-is - the S2 evidence folder
`leads/video/work/matrix/residuals-270-resume/calls/S2/` is not reachable from
this seat): in landscape, after Hold, three stage-tap reveals over 24s all
dumped **zero** Keypad/Mute/Speaker/Hold/Resume/End nodes; pre-hold landscape
reveals DID show the deck (Mute/Keypad); the portrait on-hold dump shows
Resume; hold itself works (CSeq32 `Subject: Call on hold` sendonly + banner).
Related #643 (rotation unlock, merged), #678 (landscape incoming, merged PR681).

Inventory at origin/main 4d91bcb5098db9e22fac05e3edf02fab0e1ab165 (fresh
clone, 2026-12-20):
- InCallScreen.kt PixelInCallScreen: controlsShown =
  InCallLogic.controlsPanelVisible(showVideoStage, a11y, controlsVisible,
  keypadVisible, call.isOnHold) :242-245; auto-hide LaunchedEffect
  (3s `CONTROLS_AUTO_HIDE_MS`) :246-256; stage-tap reveal
  `noteControlsInteraction()` on the video-stage overlay :333-336;
  root content Column fillMaxSize + insets + padding, NOT scrollable :377-388;
  avatar/video-off block :800-872; bottom deck :896-1145.
- InCallLogic.kt: `autoHideSuppressedByMode(keypadVisible, callOnHold) =
  keypadVisible || callOnHold` :183-184 (hold already suppresses auto-hide);
  `controlsPanelVisible` :192-200; `compactIncomingPresentation` #678
  :532-537. `UnifiedCallInfo.isOnHold` is derived (localHold HELD /
  PENDING_RESUME / UNCERTAIN+ON_HOLD / remoteHold), core-model
  UnifiedCallInfo.kt:100-106.
- #643 changed only the manifest (fullSensor + configChanges), no layout.
  #678 wrapped the root Column in BoxWithConstraints and added a compact
  INCOMING presentation with a scroll fallback for the answer buttons; its
  phase gate is `call.phase == CallPhase.INCOMING` (InCallScreen.kt:350), so
  it never applies to ON_HOLD. It does not touch the deck branch.

Root cause (layout budget, not the auto-hide predicate): Mute and the End
button are composed unconditionally inside the deck Surface
(InCallScreen.kt:1013-1025 mute, :1122-1142 hangup) - no visibility predicate
can remove them. They were absent from the dump, so the deck subtree had no
usable size. The root Column is not scrollable and the deck is its LAST child:
a Column measures non-weighted children in order with the remaining height,
so once the children above the deck exceed the window the deck is measured
with maxHeight ~0 and collapses (tiles keep width but height 0 -> no usable
accessibility nodes).
The held state is exactly what pushes it over in a short landscape window:
(a) hold suppresses auto-hide (InCallLogic.kt:183-184), so the FULL deck grid
(keypad/route/hold/video rows) stays composed instead of the ~186dp hidden
deck; (b) `remoteVideoActive` is false on hold (InCallLogic.kt:116-121), so
the avatar + "video is off" placeholder block is restored (+~170dp) where a
live-video active call had only a weight spacer. Pre-hold landscape reveal:
header ~160dp + hidden deck ~186dp ≈ 346dp vs ~347dp content - the deck's
first row is still reachable, matching the evidence "Mute/Keypad visible".
On hold: header ~160 + avatar block ~170 + full deck ~286 ≈ 616dp vs ~347dp -
the deck gets ~0 and every node disappears. Portrait (~800dp) fits, matching
"Resume present" there. The reveal tap does set controlsVisible=true and
hold already pins controlsShown=true; the deck simply has nowhere to go.

Mechanism (minimal, extends the existing #678 fallback - no parallel deck):
- InCallLogic.kt:546-557 new pure `heldLandscapeScroll(landscape, phase,
  onHold) = landscape && (onHold || phase == ON_HOLD)` + facade delegate
  :859-865. No height threshold: a window that fits has a zero scroll range
  and looks unchanged; ON_HOLD covers a pending hold whose isOnHold is still
  false, remoteHold covers a held call whose phase is still ACTIVE.
- InCallScreen.kt:356-375 computes `heldLandscape` and `contentScroll`, and a
  LaunchedEffect keyed on (heldLandscape, controlsInteraction, maxValue)
  animates to the deck on entering hold and on every stage-tap reveal (the
  reveal counter is reused, so taps now actually reveal the held deck).
- InCallScreen.kt:383-386 attaches `Modifier.verticalScroll(contentScroll)`
  to the root content Column only when heldLandscape - the same fallback
  #678 uses for the incoming buttons - so the deck is COMPOSED at full height
  (all nodes, including Resume and End), not merely "visible".
- InCallScreen.kt:796/798/800/872/893 gate every vertical
  `Spacer(Modifier.weight(1f))` with `!heldLandscape`: a weighted child under
  an unbounded scroll height is undefined. The horizontal weight spacer in
  the deck video row (:1137) is untouched.
- Auto-hide timing and suppression unchanged (3s constant, same predicate
  inputs). Portrait and non-held calls render with exactly the old modifier
  chain (`if (heldLandscape) ... else Modifier`, spacers ungated).

Tests host-side on this seat (es-ship/VM132/VM19400 are NOT present in this
seat; local Gradle 8.11.1 + SDK 36 toolchain used, one build at a time via the
seat lock - the mandated builder path is a NEED, see job FINDINGS):
- The staged tailscale-bridge.aar from the es-ship store is unavailable here,
  so :app was compiled against a local classes-only stub AAR
  (org.evensteven.tsbridge.{Tsbridge,StatusCallback,RelayEventCallback} API
  surface only, gitignored app/libs/tailscale-bridge.aar, native bridge never
  invoked by unit tests). The real AAR sha-verify by compiling remains owed on
  a builder.
- Targeted: `gradle --console=plain --no-daemon :app:testDebugUnitTest
  --tests org.evensteven.phone.ui.incall.InCallLandscapeOnHoldTest
  -x :app:verifyDebug16kNativeInputs` -> BUILD SUCCESSFUL in 3m31s, 9 tests,
  0 failures, 0 errors, 0 skipped (XML totals).
- Full: `gradle --console=plain --no-daemon :app:testDebugUnitTest
  -x :app:verifyDebug16kNativeInputs` -> BUILD SUCCESSFUL in 30s (incremental)
  119 test classes, 1897 tests, 0 failures, 0 errors, 0 skipped (baseline on
  this main plus this branch's 9).

Diff: InCallLogic.kt +28, InCallScreen.kt +30/-6, new
InCallLandscapeOnHoldTest.kt (9 pins: 4 predicate/facade + 5 source wiring).

Unsure: (1) the final visual verdict (held landscape deck on-screen after the
auto-scroll, portrait regression) is emulator proof and stays owed to the
emulator lane - S2 rerun per the issue; no emulator/device runs here.
(2) The exact reason uiautomator omits zero-height nodes is inferred from the
dump's "absent, not off-screen" wording, not reproduced here; the fix removes
the squeeze regardless by composing the deck at intrinsic height.
(3) Scroll position on resuming/rotating back is not pinned; it resets with
the modifier leaving the tree.

Rebase re-verify (owner rebase onto FRESH origin/main 0c9cc245d, base was
5cfdce09e, PR head 78e05e120 -> rebased 228ac1377 + this note): conflict
only FINDINGS.md (main's #595 section and this #714 section both append at
end) - resolved keeping both, #714 last; code files auto-merged clean.
Redundancy check: main has zero incall commits 5cfdce09e..0c9cc245d and
`git grep heldLandscape origin/main` empty - no equivalent held-deck scroll
fix landed, nothing duplicated; PR diff vs new base unchanged (+336/-6, 4
files). Builder rerun on the rebased tree via es-ship (VM19400, staged store
AAR de8e00f559715de66d114e5e57c0e44ab50800ca-d4f3d1ba289f7d44f4c448c874ce16e4502775d94f4a02a35a2cdd2dca29b3b9.aar,
sha-named tree == origin/main tailscale-bridge de8e00f5..., compile-verified):
targeted `gradle --console=plain --no-daemon :app:testDebugUnitTest --tests
org.evensteven.phone.ui.incall.InCallLandscapeOnHoldTest
-x :app:verifyDebug16kNativeInputs` -> BUILD SUCCESSFUL exit 0 in 1m17s, app
tests=9 failures=0 errors=0 skipped=0; full `gradle --console=plain
--no-daemon :app:testDebugUnitTest -x :app:verifyDebug16kNativeInputs` ->
BUILD SUCCESSFUL exit 0 in 19s (incremental after targeted), app tests=1899
failures=0 errors=0 skipped=0, 119 classes, fresh XMLs. -x
:app:verifyDebug16kNativeInputs stub precedent kept, reported; builder
journal CorruptedCacheException stacks are known infra noise, exit 0 with
totals.

## #642 — camera re-enable verdict + settled codec badge (helper44)

Base `origin/main` eb663095f (patch authored by seat 137-beam on db93f484,
re-implemented/applied by coordinator on current main). Direction verdicts
from code trace:
- Linphone camera ON (no pending remote update): `setVideoEnabled` builds
  sendrecv video params with camera enabled and sends `call.update(params)`
  (rc-checked); success arms `pendingVideoUpgradeKeys` so the settled
  StreamsRunning transition is the verdict; failure resets the camera flag
  and surfaces `onSipVideoUpgradeRejected` — no false "Video enabled" log.
  So re-INVITE intent IS sent host-side; wire delivery was unprovable in the
  L3 capture because PBX SIP logging went silent for all endpoints.
- Baresip camera ON: `port.setVideoEnabled(nativeId, true)`, or
  `respondToVideoUpgrade(nativeId, true)` when a remote offer is pending
  (#595 routing); native error surfaces as rejection. Native accept
  semantics unverifiable without a pinned libbaresip build.
- Codec chip lag (L2): badge now derives from settled params
  (`connectedBadge`) at `emitVideoState`/StreamsRunning and updates via
  `videoState(codecName)` with coordinator fallback to settled stats,
  instead of the pre-upgrade audio snapshot.
- Verification (es-ship builder, coordinator): targeted
  SipCallTransitions+EngineBinding BUILD SUCCESSFUL app tests=184
  failures=0; full :app:testDebugUnitTest BUILD SUCCESSFUL app tests=1913
  failures=0 errors=0 skipped=0 (-x verifyDebug16kNativeInputs stub
  precedent; builder journal corruption stacks are known infra noise).
- Owed: PBX-logging retest (L3 wire confirmation) + emulator legs with
  working PBX capture; pinned-libbaresip accept semantics.

## #689 — RemoteControl monotonic TTL/lockout hardening, follow-up (helper44 lane, seat 141-ember-1797763544)

Base: fresh clone, `origin/main` = `0c9cc245d836a3202d1928297db01d8b85d78c7d`
(recorded before branching `fix/issue689-monotonic-ttl`). Issue read via
unauthenticated GitHub REST API (`curl https://api.github.com/repos/Token-Furnace/EvenSteven/issues/689`,
because `gh` is not installed on this host — see NEED below).

### Key inventory finding: core fix already on main
`git log` on the two files shows `a4c169dc fix(remotecontrol): monotonic
guard/limiter TTL clocks (#689)` is already an ancestor of current main
(issue still open; that commit says "Refs #489/#689", not Closes). It already
implemented: injected monotonic `elapsedMs` (last constructor param, default
`System.nanoTime()/1_000_000`, pure-JVM — feature-api is `java-library`, no
Android imports; repo precedent for the seam shape is app-side
`SystemClock::elapsedRealtime` passed as `() -> Long` e.g. UnifiedCallCoordinator
PendingSipOutgoing/PendingHoldRequests, SmsCompleteMessageIntake elapsedTime);
nonce (120s) + idempotency (300s) expiries on monotonic; rate-limiter lockout
on monotonic with `retryAfterMs` as monotonic remaining duration; wall clock
retained ONLY for the 30s signature-timestamp skew check; token refill left
on `clockMs` (already clamps backward jumps). Callers inventory at head: NO
production instantiation of either class anywhere (grep over app/feature-*/sms-*/
core-* — only the two feature-api test suites construct them), so no `:app`
run needed and NO production wiring was added (rc-integrate owns wiring;
skew-hint UX remains deferred per issue).

### Gap this follow-up closes (the optional defense the issue/sketch named)
- `RemoteControlEnvelopeGuard.evictExpired` was head-only FIFO drain. Correct
  only while insertion order == expiry order. Now full-drain: scans whole
  bounded queues (iterator remove), evicting any entry with
  `expiresAtMonoMs <= monoNow` (nonce: also removes from `nonceSet`;
  idempotency: removes map entry only if referentially same entry). Overflow
  eviction unchanged. Cost O(bounded entries) per evaluate; negligible vs
  signature verification.
- RateLimiter KDoc only: documents that wall-translated display instant is
  `clockMs() + retryAfterMs` computed by caller at presentation time (API
  shape unchanged, bare duration).

### Tests added (existing suites/fake-clock harness extended, no new harness)
- `skewCheckStaysWallBasedRegardlessOfMonotonicState`: stale wall timestamp
  skew-rejected with monotonic ~frozen; forward wall jump (+1h, monotonic
  frozen) skew-rejects a previously accepted envelope (skew before
  idempotency/nonce); in-window wall timestamp accepted after +1day monotonic.
- `expiredEntriesEvictedEvenWhenInsertionOrderInverted`: A inserted mono=1000
  (exp 1100), B inserted mono=0 after regression (exp 100); at mono=500 B's
  idempotency + nonce are evicted despite live head A, A still replay-protected.
  Mutation-checked: with evictExpired temporarily reverted to head-only, this
  test FAILS (`AssertionError at ...Test.kt:631`, 1 failed) — then restored.

### Evidence (exact commands, this host)
Tooling deviation, stated plainly: `es-ship`, `gh`, `furnace-h` and any
vm132-verify script are ABSENT on this seat (checked `/opt/leads`, PATH,
`~/.local/bin`); push also fails `fatal: could not read Username`. So the
pure-JVM module was verified with the pre-existing `/opt/tools/gradle`
(no packages installed, TMPDIR pinned to job tmp/). Coordinator should
re-verify on an es-ship builder before merge.
- Baseline targeted (pre-change): `:feature-api:test --tests "...EnvelopeGuardTest" --tests "...RateLimiterTest"` BUILD SUCCESSFUL, 35+25=60 tests 0 failures.
- Post-change targeted: BUILD SUCCESSFUL in 47s, EnvelopeGuardTest tests=37, RateLimiterTest tests=25, failures=0 errors=0 skipped=0 (62 total).
- Full module: `:feature-api:test` BUILD SUCCESSFUL, TOTAL tests=585 failures=0 errors=0 skipped=0 (31 suites; prior main was 583 + 2 new).
- `:app` not run: no app caller touches these APIs (grep above); feature-api is pure JVM.

### Unsure / NEED
- NEED (coordinator): push branch `fix/issue689-monotonic-ttl` + open PR
  `Refs #689` (not Closes) — no credentials/`gh`/door on this seat; patch
  exported to seat root. NEED es-ship builder re-verify (targeted + full
  :feature-api:test) since es-ship absent here.
- Unsure: whether reviewers want O(n) full scan vs head-only performance
  argument for 10k-entry queues (bounded; signature verify dominates).
- Production wiring + skew hint stay rc-integrate's, deliberately untouched.
  Issue remains open on main because a4c169dc used Refs; closing is
  coordinator's call once this lands.

Rebase re-verify (owner rebase onto FRESH origin/main 099d1acad, base was
0c9cc245d, PR head 924e73360 -> rebased 38c8b5d34 + this note): conflict only
FINDINGS.md (main's newer #714/#642 sections and this #689 section both append
at end) - resolved keeping both, #689 last; code files auto-merged clean.
Main's newer feature-api changes since 0c9cc245d inspected first
(`git diff 0c9cc245d..099d1acad -- remotecontrol` empty; feature-api =
smspersistence #609 ordering only, UnifiedCarrierMessageStore ±18/+85 test)
and preserved untouched: `git diff origin/main..HEAD --name-only` touches only
the PR's 4 files. Redundancy check: main has zero remotecontrol commits
0c9cc245d..099d1acad and `evictExpired` at origin/main is still the head-only
peekFirst drain - no equivalent full-drain eviction landed meanwhile, nothing
duplicated; PR change kept as-is. Resolved diff is semantically identical to
pre-rebase head 924e73360 (the prior AGREE-checked head): feature-api patch
byte-identical (`git diff 0c9cc245d 924e73360 -- feature-api` ==
`git diff 099d1acad HEAD -- feature-api`), FINDINGS +/- lines identical, only
hunk context/base blob shifted by main's appended sections.
Builder rerun on the rebased tree via es-ship (auto-picked VM19400, freest;
VM132 disk 0 GB free): targeted `gradle --offline --console=plain
:feature-api:test --tests org.evensteven.remotecontrol.RemoteControlEnvelopeGuardTest
--tests org.evensteven.remotecontrol.RemoteControlRateLimiterTest` BUILD
SUCCESSFUL exit 0, EnvelopeGuardTest tests=37 failures=0 errors=0 skipped=0,
RateLimiterTest tests=25 failures=0 errors=0 skipped=0 (62 total, 0 failures);
full `gradle --offline --console=plain :feature-api:cleanTest :feature-api:test`
BUILD SUCCESSFUL exit 0, TOTAL feature-api tests=590 failures=0 errors=0
skipped=0, 31 suites fresh XMLs (builder journal CorruptedCacheException stacks
are known infra noise, exit 0 with totals). feature-api is pure JVM, app
untouched -> no AAR needed, no :app run. The prior NEED (es-ship builder
re-verify) is fulfilled by this rerun.

## #714 nested-scroll crash: INCOMING + early remote hold in landscape (helper44, Refs #714)

Defect reference: merged PR #719 review `/merge-helper/in/pr719-dafdf3a2ce-r1.md`
VERDICT DEFECTS 1 (AGREE-checked by 137-glyph). Fresh branch
`fix/issue714-nested-scroll` off CURRENT origin/main `099d1acad6d4b904ed2dfe89ca75b9371ccdf584`
(fetched this run; matches coordinator check; main tip had moved past the PR's
merge `eb663095` via #723/#724/#725 - code locations re-verified below, all
still current).

### Mechanism chosen

Shape A (the finding's preferred minimal shape): `heldLandscapeScroll` returns
false for `phase == INCOMING`, so the outer held-deck scroll never composes for
an incoming call and the incoming presentation keeps the #678 inner scroll +
compact layout untouched. Held deck scroll (outer) still applies to
ACTIVE/ON_HOLD/etc. - `landscape && phase != CallPhase.INCOMING && (onHold ||
phase == CallPhase.ON_HOLD)` (InCallLogic.kt:572). Composed sites in
InCallScreen.kt unchanged: outer `if (heldLandscape)
Modifier.verticalScroll(contentScroll) else Modifier` (:386), inner
`if (compactIncoming) Modifier.verticalScroll(rememberScrollState()) else
Modifier` (:905).

Why not "outer suppressed exactly when compactIncoming" (Shape B): B keeps the
outer scroll armed for INCOMING+remoteHold in a TALL landscape window
(compactIncoming=false), which scrolls the incoming screen's root column with
the #678 spacers stripped (`!heldLandscape`) - incoming would no longer keep
its #678 presentation, and the exclusion would live at one composed site
instead of the predicate every gate shares (spacers, reveal). Shape A's phase
partition is checkable in one place and provably leaves INCOMING byte-identical
to `onHold=false` incoming.

Reachability (re-verified on current main): `UnifiedCallInfo.isOnHold` folds
`remoteHold` in at any phase (core-model/.../UnifiedCallInfo.kt:100-106), and
`SipCallTransitions` stores early remote hold while phase is still INCOMING
(app/.../service/SipCallTransitions.kt:131-133 `CallPhase.INCOMING, DIALING,
RINGING, CONNECTING -> current.copy(remoteHold = onHold)`, covered by
`earlyRemoteHoldTakesEffectOnlyOnConnection`). `compactIncoming` =
`call.phase == CallPhase.INCOMING && compactIncomingPresentation(landscape, h,
fs)` (InCallScreen.kt:350-355) fires in short landscape windows
(h < 520dp) or fontScale >= 1.2f - any height/font combination included. Pre-fix
both same-axis scrolls composed -> outer Scroll measures content with
maxHeight = Infinity -> inner `checkScrollableContainerConstraints` throws
IllegalStateException; the only behavior delta of the fix is exactly this
state (INCOMING + onHold=true + landscape): pre-fix outer armed, post-fix off.

### Mutual-exclusion proof (all phases x height x font)

outer-active <=> landscape=true AND phase!=INCOMING AND (onHold OR phase==ON_HOLD);
inner-active <=> phase==INCOMING AND landscape=true AND (h<520 OR fs>=1.2).
outer AND inner => phase!=INCOMING AND phase==INCOMING - contradiction, independent
of height/font/hold. Stronger: outer-active => phase!=INCOMING => the incoming
branch (`if (call.phase == CallPhase.INCOMING) {`) is not composed at all, so
the inner Column (and its scroll) is absent from the tree, not merely
disabled. Portrait: outer needs landscape=true, inner needs
landscape=true (compactIncomingPresentation) - both false at any h/fs.
Ancestor chains: inner scroll sits inside the root Column; root scrolls only
under outer-active, which excludes inner-active - at most one same-axis
verticalScroll ancestor chain active in every state. Third scroll in the file,
the stats-dialog Column (:1273), renders in its own dialog window outside the
root Column chain; LinePickerDialog/settings scrolls are other screens/dialogs.

### Spacer audit (weights under any active scroll)

Root-column vertical weight spacers are all gated `if (!heldLandscape)
Spacer(Modifier.weight(1f))` (:796/:798/:800/:872/:893) - off exactly when the
outer scroll arms, so no weighted child under the outer scroll's unbounded
height. With Shape A, INCOMING+remoteHold now has heldLandscape=false, so those
spacers turn back ON while the outer scroll is off - root is bounded then, and
weights distribute normally (same as pre-#714 incoming). The inner scroll's
unbounded height: every weight() inside the incoming-controls Column traced -
:952 Decline Button and :978 Answer Button `Modifier.weight(1f)` are horizontal
weights inside `Row(fillMaxWidth, spacedBy(16.dp))` (:937-939) whose width is
bounded by the inner Column's fillMaxWidth; heights are fixed
(`height(if (compactIncoming) 52.dp else 64.dp)`, AnswerWithVideo
`:height(if (compactIncoming) 48.dp else 58.dp)` fixed dp) - no vertical weight
inside the inner Column, justified safe under Infinity maxHeight, and
identical to the already-shipped #678 onHold=false compact state. Remaining
file weights (:537/:572/:607/:652/:714/:1137/:1139/:1425/:1518/:1559) re-checked
on current main: all horizontal inside bounded Rows (width fillMaxWidth),
unaffected by vertical Infinity; :1137/:1139 deck video-row horizontal spacers
stay ungated as pinned.

Preserves: landscape Answer/Decline reachable (#678 compact + inner scroll
fallback untouched), held Resume/End reachable (#714 outer scroll + reveal
LaunchedEffect unchanged for ON_HOLD/ACTIVE/early-hold RINGING etc.),
portrait byte-identical (predicate short-circuits on landscape=false before
the phase test; spacers/reveal/scroll identical for every portrait state),
auto-hide timing/suppression untouched (no edit near
CONTROLS_AUTO_HIDE_MS/autoHideSuppressedByMode). No existing test expectation
changed: `landscapeNonHeldCallKeepsOldLayout` (onHold=false) and the source pins
all pass unchanged; the intentional INCOMING semantics change is exactly
heldLandscapeScroll(true, INCOMING, true) true->false, the defect state.

### Tests (builder VM19400 via es-ship run, staged store AAR sha-named tree
origin/main tailscale-bridge de8e00f5... full staged name
`de8e00f559715de66d114e5e57c0e44ab50800ca-d4f3d1ba289f7d44f4c448c874ce16e4502775d94f4a02a35a2cdd2dca29b3b9.aar`
== the rebase precedent AAR; staged copy app/libs/tailscale-bridge.aar sha256
66934f0bbfa4b9fd942ac032663fefbf041d94e42965c7c2f08eb6bf0f0a75f1
compile-verified by both BUILD SUCCESSFUL runs - sha-verify by compiling done)

Targeted `es-ship run -- gradle --offline --console=plain :app:testDebugUnitTest
--tests org.evensteven.phone.ui.incall.InCallLandscapeOnHoldTest` -> BUILD
SUCCESSFUL exit 0 in 3m21s, TOTAL app tests=11 failures=0 errors=0 skipped=0
(XML 11 testcases incl. new `incomingPhaseNeverArmsTheOuterScrollEvenWhenRemoteHeld`
(INCOMING x onHold={false,true} -> false; ON_HOLD both holds true;
ACTIVE+remoteHold true; DIALING/RINGING/CONNECTING early remote hold true;
portrait INCOMING held false; full onHold=true partition lock every phase except
INCOMING) and new `outerAndInnerScrollConditionsCanNeverBothBeTrue` (exact
composed expressions + partition texts at InCallScreen.kt) plus the 9 pre-existing
pins). Full `es-ship run -- gradle --offline --console=plain --no-daemon
:app:testDebugUnitTest -x :app:verifyDebug16kNativeInputs` -> BUILD SUCCESSFUL
exit 0 in 29s, TOTAL app tests=1940 failures=0 errors=0 skipped=0, 123 classes
(fresh XMLs timestamp 13:34:02; InCallLandscapeOnHoldTest 11/11,
InCallLandscapeIncomingTest 9/9 both 0/0/0/0; -x verifyDebug16kNativeInputs stub
precedent kept, reported; builder journal CorruptedCacheException stacks are
known infra noise, exit 0 with totals). Pre-change main full-suite count not
re-run on this branch base (main tip moved past the 1913 baseline recorded in
the #642 section); branch adds exactly 2 tests over the pre-change tree.

### Owed / unsure

Emulator visual proof for the fixed state (INCOMING + early remoteHold in a
short landscape window renders without IllegalStateException, Answer/Decline
reachable) remains owed - emu5560 is currently claimed by another lane, do NOT
touch it; S2-rerun style hierarchy dump per issue #714 when a lane frees up.
Pure predicate matrix is host-side JUnit only; Compose layout execution
(Robolectric/UI) not runnable in this module per the #678/#714 pin-layer
precedent. Scroll position on rotation/resume not pinned (pre-existing unsure
item from the merged PR).

Rebase re-verify (owner rebase onto FRESH origin/main 018fc2f7b, base was
099d1acad, PR head b7beec74 -> rebased 072dd782c + this note): conflict only
FINDINGS.md (main's newer #689 RemoteControl section and this #714 nested-scroll
section both append at end) - resolved keeping both, #714 nested section last;
code files auto-merged clean (`git diff b7beec74 HEAD -- app/src/main/.../InCallLogic.kt app/src/test/.../InCallLandscapeOnHoldTest.kt` empty).
Main's newer incall changes since 099d1acad inspected first
(`git diff --name-only 099d1acad..018fc2f7b` empty for incall/InCall; 22 files
total, none incall) so nothing beyond FINDINGS to preserve;
`git diff origin/main..HEAD --name-only` touches only the PR's 3 files, +229/-1
same as pre-rebase. Redundancy check: origin/main `heldLandscapeScroll` still
`landscape && (onHold || phase == CallPhase.ON_HOLD)` (InCallLogic.kt:552-557) -
no equivalent INCOMING exclusion landed meanwhile (incall diff empty since
merge-base 099d1acad), nothing duplicated; PR change kept as-is. Resolved diff
semantically identical to pre-rebase head b7beec74 (prior green head): code
files byte-identical, FINDINGS +/- lines identical, only hunk context/base blob
shifted by main's appended sections. Mutual-exclusion invariant re-pinned green
by outerAndInnerScrollConditionsCanNeverBothBeTrue on the rebased tree: outer
scroll :386 gated `heldLandscape` (excludes INCOMING) so outer-true implies
phase != INCOMING -> incoming branch :897 not composed; inner scroll :905 inside
`if (call.phase == CallPhase.INCOMING)` :897 gated `compactIncoming`
(phase==INCOMING first) so inner-true implies phase == INCOMING -> outer
predicate false; #678 inner scroll only in INCOMING untouched. Builder rerun on
the rebased tree via es-ship (auto-picked VM19400 freest; VM132 disk 0 GB free;
staged store AAR sha-named tree for current main, es-ship staging handled
app/libs): targeted `es-ship run -- gradle --console=plain
:app:testDebugUnitTest -x verifyDebug16kNativeInputs --tests
org.evensteven.phone.ui.incall.InCallLandscapeOnHoldTest --tests
org.evensteven.phone.ui.incall.InCallLandscapeIncomingTest` BUILD SUCCESSFUL
exit 0 in 2m28s, TOTAL app tests=20 failures=0 errors=0 skipped=0
(InCallLandscapeOnHoldTest XML 11 testcases incl. both new pins once each,
InCallLandscapeIncomingTest XML 9); full `es-ship run -- gradle --console=plain
--no-daemon :app:testDebugUnitTest -x verifyDebug16kNativeInputs` BUILD
SUCCESSFUL exit 0 in 28s (29 s wall), TOTAL app tests=1946 failures=0 errors=0
skipped=0 (old-head baseline 1940 + main's 6 newer tests; branch still adds
exactly its 2 tests over the pre-change tree). -x verifyDebug16kNativeInputs
stub precedent kept, reported; first offline attempt hit builder-cache-cold
com.journeyapps:zxing-android-embedded:4.3.0 offline miss (verifyDebug16kNativeInputs,
then checkDebugAarMetadata; TOTAL none ran, exit 1 both) - rerun without
--offline resolved online, reported; builder journal CorruptedCacheException
stacks are known infra noise, exit 0 with totals.

## #481 — loopback-peer-refused cell wiring (helper44)

Base `origin/main` 2dcfd6b6b (seat patch authored on b783c98, applied clean).
Runner now wires the #491 loopback proof: `probe_loopback_refusal` evidence
bundle parsing requires foreign-probe `refused` AND same-UID `allowed`
control (stub refusal is blocked, never a false pass), exposed as
`{linphone,baresip}__{tailnet-only,socks-turn-only}__loopback-peer-refused`
cells via `--commands`; README documents the four commands. Auditor
positive controls already on main unchanged.

- Verification (es-ship builder, coordinator): `python3 -m unittest discover
  -s scripts -p 'test_net_matrix*.py'` -> Ran 26 tests, OK (22 in the two
  named modules + 4 discovery-only). No production code touched.
- Owed (emulator lane, emu slots coordinated — not run here): the four
  loopback-peer-refused cells with real APK+relay listening
  (`peer_probe.json` with UID2000 refused + same-UID allowed evidence),
  plus all other NOT-RUN/BLOCKED cells in `scripts/net_matrix/RESULTS.md`.
  Debug fixture headless provisioning for `useEmbeddedTailscale` /
  `mediaRelayPolicy` / `turnRelay*` remains missing in net_matrix.

## #755 — Dead SIP TLS transport must not show "Online • OK" (helper44)

Base `origin/main` 2940db1f6 (seat implemented off dd5ccb619; 4-commit
series re-applied cleanly by coordinator, no conflicts). Test-first:
`db0059c28` seam tests -> `bd22607e1` policy -> `7a988b4ed` Linphone ->
`f7befa6b3` Baresip (+ checker E1/E2 fix cc02a09c6). Diff 7 files
+1089/-7 (production ≈409 incl. KDoc, tests ≈590; test-first acceptance
accounts for the split).

- Pure seam `TransportLivenessPolicy` (sip-api, #625/#689 shape), consumed
  identically by both engines: `KEEPALIVE_INTERVAL_MS=30_000` (quarter of
  the 120s expiry, below NAT idle timeouts), `DEAD_AFTER_MS=60_000` (2
  missed windows, still < expiry), explicit `TransportFailure` inputs
  (SOCKET_ERROR/KEEPALIVE_FAILURE/REGISTER_TIMEOUT) force DEAD at any
  recency (policy capability — neither engine passes one today; both
  detect DEAD by staleness only), never-registered = UNKNOWN (never claims
  alive), first re-register immediate then the historical 3/6/12/20/30s
  ladder (single source now — the full engine's private array deleted),
  `honestRegistrationState(REGISTERED, DEAD) -> ERROR` +
  detail "connection lost", and `deadEpisodeHoldsHonestError` (below).
- Linphone: SDK-native keepalive stays (CRLF period 15s, pre-existing) but
  surfaces no failure on the embedded-relay loopback leg, so a policy tick
  probes `refreshRegister()` every 30s per established account (last
  successful registration = Ok callback, elapsedRealtime anchor); DEAD
  while core says Ok publishes honest ERROR once per episode via the same
  `onRegistrationChanged` path the UI reads. Pure verdict fn
  `linphoneKeepaliveTickAction` + `LinphoneKeepaliveTickTest` (6).
  `scheduleTransientRecovery` first attempt now immediate (was 3s) —
  acceptance-2 promptness; MAX_AUTO_RECOVERY_ATTEMPTS=6 so attempts 1..6
  reach 0/3/6/12/20/30s (total window unchanged 71s).
- Checker follow-up (seat 141-deepseek-1797803433 DISAGREE, accepted,
  commit cc02a09c6): E1 — dead-episode suppression previously cleared on
  ANY registration callback, so the tick's own probe induced
  Refreshing/Progress callbacks that mapped back to REGISTERED
  ("Online")/REGISTERING and flapped the honest ERROR. Fixed both
  engines: suppression clears ONLY on establishing success (Linphone Ok,
  Baresip REGISTERED); while dead-reported,
  `deadEpisodeHoldsHonestError` holds REGISTERED/REGISTERING-mapped
  callbacks to ERROR/"connection lost" at publish. E2 — ladder off-by-one
  (30s rung unreachable at MAX=5) fixed by MAX=6 above. Pins: policy hold
  matrix (2 tests), Baresip probe-REGISTERING hold (1 test); Linphone
  glue remains pure-fn-tested only (honestly stated, no Robolectric).
- Baresip: no native keepalive hook in port seam (`Feature`/`Capabilities`
  checked) -> port-level: same policy via `port.register(refresh=true)`
  through the #50 delayedScheduler/eventPoster seam, lazy-armed at first
  established registration (never-registered engines schedule zero work).
  Stated limitation: native `keepAliveIntervalSec` (25s default) is
  carried to the shim but unobservable from this repo.
- UI: "Online • OK" = REGISTERED + detail "OK" (SettingsLinesSections);
  engines now publish ERROR/"connection lost" for known-dead transports —
  no UI/strings change needed, engine-neutral by construction.
- RED-on-base (seat, recorded): test commit alone ->
  `:sip-api:test` EXIT=1 compileTestKotlin FAILED, 52x Unresolved
  reference 'TransportLivenessPolicy'.
- Verification (es-ship builder, coordinator tree, after checker fix):
  targeted :sip-api:test 268/0 + :engine-baresip:test 10/0 +
  LinphoneKeepaliveTickTest 6/0; full :app:testDebugUnitTest BUILD
  SUCCESSFUL app tests=1983 failures=0 errors=0 skipped=0;
  `python3 -I -m unittest discover -s scripts -p
  'test_sip_api_boundary.py'` 17/0 (CI boundary fix: no bare engine class
  names in sip-api comments). (-x verifyDebug16kNativeInputs stub
  precedent.) Fresh different-model AGREE check on this head still owed
  before queueing (prior check was DISAGREE on the pre-fix head).
- Owed, NOT claimed: BASICS B5 emulator cells (idle 2/5/15/45min
  screen-off backgrounded -> ring <=3s, PBX contact port stable), then
  S20/S25 cells after the 20:20Z freeze lifts. Watch-items for B5: 30s
  REGISTER probe fleet load unmeasured; post-Doze "Error • connection
  lost" flash on wake is intended-but-visible.

## #529 — Camera-switch tile: #489 testTag + gating pins (helper44)

Base `origin/main` eebcb292a. Honest scope first: the tile itself already
shipped via the #489 integration (#507) — `PixelInCallScreen` deck tile
("Flip", `R.string.switch_camera` in all locales), gated
`localVideoEnabled && canSwitchCamera`, tap → coordinator →
`engine.switchCamera()`, plus PiP-preview tap. The issue's installed-build
evidence predates that merge. What remained, done here (9 files +291/-8):
- testTag aligned to the #489 catalog shape `incall_switch_camera_tile`
  (was `incall_switch_camera`): InCallScreen + 5 catalog/doc id renames
  (catalog_parity.py expectations, ui-catalog.md/.json, incall-incoming
  partial, mini_catalog fixture).
- Pure predicate `shouldShowSwitchCameraTile` (top-level + `InCallLogic`
  object delegates, the established pattern) extracted from the inline
  condition; SIP-only gating stays at the call site inside the deck.
- Pins: InCallRegressionTest matrix (4-case + call overload incl. held)
  and new InCallSwitchCameraTileTest (6 source pins: #489 tag shape,
  label-from-strings, gate-inside-SIP-deck, tap wiring
  tile→activity→coordinator→engine, Linphone enumeration mechanism,
  Baresip honest-false mechanisms).
- Per-engine mechanisms (traced, unchanged by this slice): Linphone
  native — `switchCamera()` rotates `core.videoDevice` over
  `videoDevicesList` minus StaticImage, false when <2 (name-substring
  "front" guess exists only in initial `selectPreferredFrontCamera`);
  Baresip port-level — `Feature.CAMERA_SWITCH` + ops exist, engine
  returns false + category-only log on closed/!video/Unsupported/Error,
  capability-gated `canSwitchCamera`; no production port impl yet.
- Seat 134-super traced+implemented (loop timeout, tree harvested);
  coordinator fixed 3 seat compile defects (missing object delegates,
  unescaped `${result.*}` literals in pins, baresip source paths from
  app-module cwd) — each reproduced on builder before fixing.
- Verification (es-ship builder, this tree): targeted
  InCallSwitchCameraTileTest+InCallRegressionTest 134/0; full
  :app:testDebugUnitTest BUILD SUCCESSFUL app tests=2020 failures=0
  errors=0 skipped=0; conformance `test_catalog_parity.py` 27/0.
  (-x verifyDebug16kNativeInputs stub precedent.)
- Owed, NOT claimed: instrumented two-camera proof (device/emulator
  lane): tile node `incall_switch_camera_tile` in uiautomator dump,
  tap flips capture device, remote side sees preview change. No
  phone/emulator actions taken (freeze).

## #21 — :engine-baresip dependency-direction docs (arch-core docs subagent)

- docs/ENGINE-BARESIP.md added (`# :engine-baresip — dependency direction`,
  repo docs style), linked from README.md:78-83 (dependency-direction
  paragraph) and README.md:175-182 (issue-#21 prerequisite line). Both
  directions named exactly: consumers `:app` (implementation behind
  `if (!engineFree)`, app/build.gradle.kts:364-366; baresip ServiceLoader
  provider registered fail-closed in app/src/engineFull resources, merged by
  packaging merges app/build.gradle.kts:316; settings include guarded
  settings.gradle.kts:81-83) and dependencies `:core-model`, `:sip-api`
  (SipEngine port + VoipEngineListener), `:core-routing`
  (engine-baresip/build.gradle.kts:17-21; pure java-library kotlin.jvm, no
  Android/Linphone/native loading in module; native staging opt-in
  -PbaresipNative gated !engineFree && baresipNative, app/build.gradle.kts:255-262).
- Prerequisite PRs linked, each verified merged via `gh pr view --json
  title,state,mergedAt` (Token-Furnace/EvenSteven) before linking: #549
  engine-free build variant (merged 2026-12-19), #469 baresip boundary
  token/docs gap, #478 sip-api callback ordering/ownership contract; kept
  #399/#402/#405 sip-api slices and #400/#418 moves. Titles + merged dates in
  docs/ENGINE-BARESIP.md prerequisite table; only merged PRs linked.
- scripts/check_engine_baresip.py:17 docstring whitelist wording fixed to
  :core-model + :sip-api + :core-routing (ALLOWED_PROJECTS :46-50), text
  only, no logic change: check still PASS; scripts.test_check_engine_baresip
  + scripts.test_engine_free 26/0 OK.
- README.md:154-159 milestone wording fixed minimally (was flagged stale): an
  absent engine choice keeps Linphone as default today; selecting BARESIP
  without the staged native library fails closed at initialize
  (RegistrationState.ERROR, "initialize failed: -4301") instead of falling
  back to Linphone (ccpump #793 correction: the localized unavailable
  error is the engineFree/no-factory case only). Old "still uses Linphone for every
  SIP call until the staged build is selected" contradicted the fail-closed
  discovery (SipEngineFactoryRegistry absentDefault + no-fallback,
  EvenStevenApp discovery comment).
- Flagged stale and FIXED in this PR (text-only commit 3afc8253; code
  identical) — an earlier draft of this entry wrongly said NOT touched
  (ccpump #793 c1-r2):
  app/src/main/java/org/evensteven/phone/sip/SipEngineFactoryRegistry.kt:6-7
  "Production wires only the engines this build actually bundles (today:
  Linphone — see EvenStevenApp)" is stale because both
  LinphoneSipEngineFactoryProvider and
  org.evensteven.phone.sip.baresip.BaresipSipEngineFactoryProvider register
  in engineFull (app/src/engineFull/resources/META-INF/services/
  org.evensteven.phone.sip.SipEngineFactoryProvider); the rest of that KDoc
  (second engine joins [factories] only together with a real implementation
  and factory; absent persisted choice -> absentDefault Linphone today) is
  accurate.

## #751 — Built-in Tailscale card honest OFF state (helper44)

Base `origin/main` 32d63b9ba (seat implemented off 7a91fcee; patch applied
clean, catalog regenerated). Diff 26 files +292/-103 (19 localepar files
are one string each).
- Leak confirmed at derivation: `embeddedTailscaleStatusText`
  (SettingsSectionLogic) had no embeddedEnabled input; STOPPED + system
  VPN connected returned SYSTEM_CONNECTED(argument = systemTailscaleIp)
  — the 100.103.x system address entered card state; dot/icon also went
  green from `state.systemConnected` alone. Lab6012 line derivation was
  already honest and is untouched.
- Fix: derivation gains `embeddedEnabled` — disabled always yields
  OFF_SYSTEM_VPN (system VPN present) or OFF (existing `access_state_off`)
  with null argument, winning over every embedded state incl. stale
  RUNNING; `systemVpnAddress` is accepted but never placed in the result.
  Enabled paths unchanged (CONNECTED carries only the embedded IP).
  Card dot/icon/text/error-color all derive from the single derived kind.
  New string `ts_embedded_off_system_vpn` = "Off (system VPN in use)" in
  EN + all 18 locales (machine translations, plain).
- Tests test-first (seat commits a4605b8b/2e364364 RED on base:
  compileDebugUnitTestKotlin unresolved embeddedEnabled/OFF kinds):
  SettingsSheetRegressionTest matrix (disabled×all-states -> OFF kinds
  null-arg; enabled RUNNING -> embedded ip even with system address
  present) + TailscaleCardOffGuardTest source pins. Seat-local Gradle
  (stub tailscale AAR sha256 4703f2ce…, labeled stub; real-builder
  sha-verify owed): targeted 69/0, full :app:testDebugUnitTest 2043/0
  (140 classes) (-x verifyDebug16kNativeInputs stub precedent).
  Coordinator re-verified on merged tree: locale parity failures=0,
  build_ui_catalog --check errors=0 (entries=627), check_testtags 0.
- Owed: real-builder (es-ship, currently down) compile/sha-verify;
  S20/S25 visual proof (switch OFF + system VPN on -> "Off (system VPN
  in use)", no 100.103.x, dot not green; toggle ON -> embedded address
  only). Wording note: "Off (system VPN in use)" under the card title
  (not literal "Built-in Tailscale: OFF ..." prefix); enabled+STOPPED
  keeps the pre-existing subtitle wording by design.

## #624 HOLD rework — arch-core slice: runtime gate + sanitizer fixes (lane arch-core, 2026-12-21)

Base: PR #624 head branch `feat/issue489-event-stream` @ `b007abf8594c4fa141371ff16231c97016a25178` (fetched; branch `feat/issue624-gate-sanitizer` based on it, local only, 11 commits). Ruling: Steve debug ruling on #624 HOLD + ccpump c3 (`in/pr624-b007abf859-c3-r1.md`, checked AGREE by 133-glyph).

- Gate rework (one app/one build, runtime master switch OFF by default as single source of truth): `EvenStevenEventStreamGate.enabled(prefEnabled)=prefEnabled`, single arg; `BuildConfig.DEBUG` removed from every gate-path consult — `EvenStevenApp.kt` init gateProvider install, `UnifiedCallCoordinator.kt` (3 gate consults + collector/bind `if (BuildConfig.DEBUG)` wrappers removed so collectors register in every variant; per-emission gate consult silences when off), `EvenStevenCallEventStream.kt` constructor `debugBuild` param removed, `attachRendererWindows` now runtime-switch-gated (`if (!isEnabled()) return`), `EvenStevenEvents.kt` gateProvider default fail-closed `{false}`, `compiledInDebug` removed (zero in-tree callers), setter seam re-synced. Pref default OFF: `AppSettings.kt`/`SettingsSnapshotMapper.kt` false (data commit 096f37b0, tests flipped assertTrue->assertFalse per ruling).
- Session/API-driven auto-enable per #507 (merged 13b655ba): `RemoteControlSessionManager.onEventStreamAutoEnable` fires true ONLY idle->active session open (production caller of `onSessionOpened` = `RemoteControlIntegration.ManagerHooks.onAuthenticatedRequest:83` only — post-guard notifyingHandler `RemoteControlAppServer.kt:135-138`, Ed25519 GuardOutcome.Accepted branch only per check 138/143 census) and false on last `onSessionClosed`, idle `expireSession`, `stopAll`; `EvenStevenApp.onCreate` wires it to `SettingsRepository.setDebugEventStreamEnabled` — the same seam as uiapi's visible toggle; setter persists pref, updates state, re-syncs `EvenStevenEvents.setEnabled(isGateEnabled())` so flip-off silences the very next emission; auto-off when session ends or pref turned off (per-emission consultGate/onFrame/press/text gateProvider checks).
- Sanitizer fixes per ccpump c3: scheme rules BEARER/BASIC before CREDENTIAL with scheme-word lookahead `(?!bearer(?=\s+\S)|basic(?=\s+\S))` so CREDENTIAL no longer eats the scheme word; `maskEmails` before LONG_TOKEN; tests strengthened 15->26 (`Authorization: Bearer abc123` contains neither abc123 nor `Bearer abc123`; JWT payload/sig segments masked under Bearer; long local/domain/multi-label emails fully masked neither half; Basic credentials masked; case variants; nested schemes; email-in-bearer; punctuation adjacency; `password=bearer123` still masked via word-boundary lookahead). Residual (pre-existing, not counted by c3): non-ASCII bearer tokens leak (ASCII token classes), `Bearer:abc123` colon-no-space unchanged (word boundary), multi-word credential values mask first word only.
- Structural guard `scripts/check_event_stream_gate.py` (CI leg added; FEATURE-MATRIX row): no build-type token (`BuildConfig|debugBuild|isDebugBuild|DEBUG_BUILD`) in gate files incl comments; GATE_FILES = diagnostics gate files + coordinator + SettingsRepository + RemoteControlSessionManager + InCallEventSites + dispatcher ringbuffer file (check feedback f4f7cd4f). EvenStevenApp.kt excluded by design (non-stream BuildConfig uses :138 SipDiag logcat mirror, :216 trust-store lab CA, build flags) — manual grep clean for gate logic.
- Verification (es-ship, pve builders, temp-lease ok, no refusals): `:feature-api:test` TOTAL 808 failures=0 errors=0 skipped=0 (SanitizerTest class 26/0); `:app:testDebugUnitTest` TOTAL 2120 failures=0 errors=0 skipped=0 (BUILD SUCCESSFUL 5m25s; one compile fix emptyList inference); `:data:test` TOTAL 173 failures=0 errors=0 skipped=0. Guards: dep-guard PASS 0 violations (base closure modules checked 20); push-android-boundary 0 violations; `python3 -m unittest discover -s scripts -p 'test_*.py'` Ran 1061 tests OK; check_event_stream_gate clean exit 0 (self-tests 6 OK). Offline gradle unusable (AGP 8.10.1 not in offline cache) — online runs, noted.
- Release-variant proof nothing emits when off: gate predicate pure runtime single-arg (no variant term possible); off-by-default data/defaults + dispatcher drop-when-disabled (double-checked `enabled` before sink.emit) + per-emission consults => release build with switch off emits nothing; with switch on emits exactly debug behaviour. JVM tests run under testDebugUnitTest only (testReleaseUnitTest not configured/run) — variant coverage by static argument, noted honestly per check.
- Seat jobs: seat2 v2 gate-pattern audit 143-iceman all six checks PASS no ruling violations, checked 133-ember AGREE-with-caveats (corroborated via base census+line-shift forensics; patch unavailable to checker — attachment process gap), check-of-check 138-super UNSURE (no access) -> scored usable; scored good/usable per flow. seat1 v2 sanitizer adversarial 141-lightning dead (>1h, gradle BUILD FAILED in-seat, no FINDINGS.md) -> open risk: adversarial probe of reworked sanitizer not independently delivered; covered by strengthened in-tree tests 26/0 and ccpump-required assertions.
- Open risks / owed: uiapi owes the person-at-phone visible toggle + catalog on their branch (seam `SettingsRepository.setDebugEventStreamEnabled` documented in EvenStevenEvents KDoc :21-22 and EvenStevenApp :374-376; zero UI callers today — grep); InCallEventSites direct `dispatcher.press/text` paths bypass gateProvider but are gated via dispatcher.enabled which the setter re-syncs (check: few-instruction flip window, single-threaded, not a violation); guard excludes EvenStevenApp/RemoteControlIntegration by design; crash mid-session leaves pref true persisted until next session-end transition (boot shows toggle ON — person-at-phone visible); historical FINDINGS #532 bullet "no production capture yet" now stale under one-app-one-build (capture possible once switch on) — left untouched, other lane's entry.

## #750 Part B Slices 1+2 — videoEnabled persistence + catalogue + eligibility (helper44)

Base `origin/main` 5826cc67b. Design from super inventory (134-super
DESIGN.md). Diff 12 files +471/-41. No UI (Slices 3-5 follow).
- `SipAccount.videoEnabled` (core-model, in-memory default true =
  today's behavior; toString includes it). Persistence in
  SipAccountRecords: write puts the key; read — explicit key wins
  (non-Boolean explicit -> policy-review path, never silent opt-in);
  MISSING key (legacy rows) defaults to
  `!AudioOnlyProviderPolicy.isAudioOnlyProviderDomain(domain)`
  (voip.ms -> false, every other/blank -> true). No migration pass or
  marker: first explicit write fixes the value, untouched rows stay
  unrewritten. Slice 3 editor MUST set new unknown-provider accounts
  explicitly OFF (in-memory default true is not the editor default).
- Single classifier moved verbatim sip-api -> core-model
  (`org.evensteven.phone.model.AudioOnlyProviderPolicy`); sip-api
  re-exports via typealias (no logic dup, no :data->:sip-api edge);
  SipCallTransitions delegate unchanged in shape. Same normalization
  (scheme/port/bracket strip, voip.ms + subdomains).
- `VideoCapabilityPolicy` (sip-api): UNSUPPORTED iff audio-only rule;
  SUPPORTED never returned (supportedDomains empty, documented);
  UNKNOWN otherwise (never unsupported). Pure `videoButtonEligibility`:
  no video account -> HIDDEN; not-capable selected line ->
  GREY(NOT_VIDEO_LINE) (wins over OFFLINE); capable but offline ->
  GREY(OFFLINE); else VISIBLE.
- Seat 133-deepseek test-first (93a94e26 RED: unresolved
  AudioOnlyProviderPolicy in core-model test compile) + feat 5a35138d,
  loop timeout after suites green; tree harvested, coordinator review.
- Verification (es-ship REAL builder, restored mid-slice): :core-model
  17/0, :data 180/0 (SipAccountRecordsTest 26), :sip-api 310/0
  (VideoCapabilityPolicyTest 4, VideoButtonEligibilityTest 6),
  :app:testDebugUnitTest 1989/0 (-x verifyDebug16kNativeInputs stub
  precedent; count vs seat's 2043 reflects #792 engine-baresip test
  moves landing on main meanwhile). Locale parity failures=0,
  catalog --check errors=0 (627), testtags 0.
- Owed: Slice 3 (editor checkbox/info sheet), Slice 4 (dialpad/in-call
  gating, needs #784 merged), Slice 5 (contacts/call-log buttons +
  refusal turn-off flow); emulator/device proof per surface.

## #750 Part B Slice 3 — editor video checkbox + Why-no-video sheet (helper44)

Base `fix/issue750-video-feature-core` @4f3cf8de8 (#802, stacked PR).
Seat 135-deepseek wrote tests+inventory then loop-timed-out before
implementing; coordinator implemented natively to the seat's pinned API.
Diff vs #802 tip: 24 files +649/-47 (19 localepar files are 7 strings each).
- Pure presentation in SettingsSectionLogic: `sipVideoControlPresentation`
  (UNSUPPORTED -> info-only, save false; UNKNOWN new -> OFF checkbox;
  SUPPORTED new -> ON; existing keeps stored), `defaultVideoEnabledForNewAccount`,
  `applySipPreset` gains `videoEnabledDefault` seeded from the effective
  domain's capability, `unsupportedVideoProviderName` ("VoIP.ms" via the
  single classifier, else null), `recordedVideoRejectionAnswer()` =
  SipEndReason(488).display ("488 Not Acceptable Here", derived not copied).
- Editor (SettingsAccountDialogs): form state seeded by the presentation
  rule (preset re-pick re-seeds via the same rule); live capability from
  the domain field as typed. Checkbox row (`settings_sip_account_video_checkbox`,
  reuses R.string.video) when supported/unknown; info button
  (`settings_sip_account_video_info_button`) + caption otherwise. Sheet:
  title (existing sip_video_not_available), why-body with provider name,
  recorded answer, "This is a %1$s limitation, not EvenSteven", support
  message box + Copy (clipboard + messages_copied toast, copy/close
  testTags), portal line. No e-mail anywhere. Save: unsupported -> false
  always; else switch state.
- Strings: 7 new keys EN + all 18 locales (machine translations; clipboard
  label reuses the sheet title string after a hardcoded-pure parity hit).
- Catalog: 4 new entries (checkbox/info/copy/close) in
  settings-accounts-network partial; shifted refs updated for editor
  insertions; regenerated (+4 entries vs base; errors=0).
  RED-on-base recorded (test commit alone: unresolved
  presentation symbols on builder). Verification (es-ship real builder):
  targeted video-control+settings classes 78/0 earlier in slice; full
  :app:testDebugUnitTest 1998/0; locale parity failures=0; catalog
  --check errors=0; testtags 0 violations.
- Owed: Slice 4 (dialpad/in-call visibility+grey, needs #784 merged),
  Slice 5 (contacts/call-log buttons, refusal turn-off + support sheet
  reuse), emulator/device proof per surface. Editor domain-flip note:
  capability recomputes live from the typed domain; toggling back from
  an unsupported domain restores the form-state value seeded at open.
## #750 Part A — strict-routing popup removed, grey lines + inline reason (helper44)

Base `origin/main` 518bb70e5. Steve ruling (in/STRICT-ROUTING-ui.md Part A);
Part B (per-account Video feature) explicitly follow-up, not in this PR.
Diff 38 files +986/-265 (19 locale files are string deletions/additions;
production Kotlin ≈470 lines incl. KDoc, tests ≈590).
- Dialog gone everywhere: `StrictRouteErrorDialog`/`StrictRouteErrorDisplay`
  deleted (LinePickerDialog.kt), MainActivity collection+rendering removed,
  `route_error_title` ("Call blocked (Strict routing)") removed from EN +
  all locales. No user-facing "Strict routing" text remains in strings.
- Shared notice renamed `lastStrictError`→`lastCallError`
  (consume/reportCallError) — internal only; in-call it now renders the
  non-modal `InCallNoticeBanner` (consume-once semantics preserved, #532).
  Carrier `route_err_*` strings retained, now shown inline.
- Pure availability seam (DialpadDecision.kt): `sipLineAvailability`
  (enabled+REGISTERED; #755 honest ERROR greys), `simLineAvailability`
  (IN_SERVICE/UNKNOWN enabled; OUT_OF_SERVICE→no-service, AIRPLANE_MODE,
  SIM_ABSENT causes), `selectedLineAvailability`, `dialpadDualAvailability`,
  `dialpadReasonFor` (emergency-forced bypass preserved; untrimmed-blank
  number semantics preserved). UNKNOWN SIM = enabled fail-safe (presence
  has always meant callable; CallRouter still refuses vanished handles).
- Availability source: `SimLineDescriptor.serviceState` (new
  `SimServiceState`, default UNKNOWN) populated in SimDiscovery from real
  `TelephonyManager.getServiceState` (API33+ per-subscription; pre-33
  createForSubscriptionId) + Settings.Global airplane read; any failure →
  UNKNOWN. EMERGENCY_ONLY/POWER_OFF map OUT_OF_SERVICE.
- Surfaces wired: dialpad pill + dual SIM/SIP buttons grey live
  (`DialpadReasonLine`, testTag `dialpad_reason_line`, polite live region +
  merged contentDescription for TalkBack), SIP audio/video buttons gated,
  reason refresh on dialpad open (`refreshSims()`), line-pick/typing clears
  failure label. Race: Blocked result keeps dialpad OPEN, sets inline
  failure label ("Couldn't start the call: X went offline"), consumes the
  shared notice locally, greys buttons — no modal, no call screen.
- CallRouter untouched (no routing files in diff; no-reroute safety intact —
  CallPlacementResult.Blocked semantics unchanged, presentation only).
- Seat 138-deepseek implemented (died provider status_400 mid-test-run;
  tree harvested, coordinator-reviewed hunk by hunk). es-ship was DOWN
  throughout (client FileNotFoundError es-ship-slot.sh; board alarm posted)
  so verification ran seat-side (133-deepseek, VM133): SDK36 fetched into
  job tmp, classes-only STUB tailscale AAR built from the Tsbridge API
  surface (sha256 0a664c0a…; NOT the real gomobile AAR).
- Verification (seat, stub-AAR path): targeted 6 classes (availability 19,
  decision regression 92, removal pins 7, display 3, incall surface 5,
  navigation 45) = 171 tests 0 failures; full :app:testDebugUnitTest
  2058 tests 0 failures (140 suites); locale parity failures=0 (13
  pre-existing rtl warnings); sip-api boundary 17/0; catalog parity 27/0.
  (-x :app:verifyDebug16kNativeInputs per stub precedent.)
- Follow-ups (explicit, not in this PR): Part B per-account Video
  feature; contacts/call-log-redial/in-call-add-call grey surfaces;
  always-ask LinePicker greying (dialog deletion only landed here);
  external-intent full prefill handling (CallIntentActivity rename only —
  existing open-Main-with-number behavior retained, notice now inline).
- Owed: real-builder compile/sha-verify when es-ship returns; emulator
  cells (offline-SIP grey+reason, no-service-SIM grey+reason, tap-grey
  starts no call/no dialog, race flip inline), then S20/S25 via lanes.
  Do not queue until fresh AGREE on this head.

## #750 Part B Slice 4 — dialpad + in-call video gating (helper44, stacked on #784)

Base `fix/issue750-strict-routing-ui` @1eb4b3422 (Part A; stacked PR).
Seat 141-deepseek inventory-only (loop timeout, zero edits); coordinator
implemented natively. Diff vs #784 tip: 13 files +186/-53 (code) + catalog.
- `SipLineDescriptor.videoEnabled` from `SipAccount.videoEnabled`
  (UnifiedCallComposer); `IncomingAccountSnapshot.videoEnabled`
  (fail-closed false default) pinned by BOTH engines at INVITE time
  (Linphone `incomingAccountSnapshot(meta)`, Baresip captured account);
  `UnifiedCallInfo.videoEnabled` mapped from snapshot (legacy fallback:
  repository account, else false).
- Pure `dialpadVideoButtonEligibility(lines, mode, selectedLineId)` in
  DialpadDecision: dual mode evaluates the Part A SIP pick (first
  registered enabled SIP else first enabled); selected-line mode
  evaluates the selected descriptor (SIM selection never capable).
  Emergency forcing unchanged (eligibility applies uniformly; the
  emergency SIM path never uses the SIP video button).
- Dialpad wiring: HIDDEN -> video buttons not composed (both dual and
  selected-SIP skins); GREY -> composed disabled; VISIBLE -> as before.
  Reason precedence in the single inline line: dial-failure label >
  video-grey reason (NOT_VIDEO_LINE -> existing `sip_video_not_supported_line`;
  OFFLINE -> Part A `dialpad_line_offline` with the pick's label) >
  Part A line reason. No new strings.
- In-call: `shouldShowAnswerWithVideo` and
  `shouldShowIncomingVideoUpgradeBanner` primitives gain fail-closed
  `videoEnabled=false` default; call overloads pass
  `call.videoEnabled` (snapshot-pinned). Existing regression tests opt
  in explicitly and pin the false cases.
- Tests test-first: DialpadVideoGatingTest (7: hidden both modes, dual
  pick online/capable, dual pick not-video, dual offline, selected
  matrix, SIM-selected grey, disabled-account hidden, missing-line
  safe) RED on base (unresolved symbols), then GREEN. Verification
  (es-ship real builder): targeted gating+regression 227/0; full
  :app:testDebugUnitTest 2038/0; locale parity failures=0; catalog
  --check errors=0 (626 entries after ref repairs); testtags 0.
- Owed: Slice 5 (contacts/call-log video buttons + refusal turn-off
  flow); emulator/device proof per surface (button hidden with no
  video account, grey offline, grey SIM-selected, answer-with-video
  absent on video-disabled account).

## #750 Part B Slice 5 — contacts/recents video buttons + refusal turn-off (helper44, stacked)

Base `fix/issue750-video-gating` @367250f01 (Slice 4; stacked PR).
Seat 141-deepseek inventory-only (loop timeout, zero edits); coordinator
implemented natively. Diff vs Slice 4 tip: ~28 files +274/-24 code.
- Contacts: `ContactLineOption.videoEnabled` from the descriptor;
  `ContactCardPresentation.contactVideoEligibility(option, lines)` pure
  (SIM options always HIDDEN); per-SIP-row video IconButton
  (`contact_card_sip_video_button`) composed per eligibility (HIDDEN
  absent, GREY disabled, VISIBLE enabled) -> `onCallVideoViaLine`
  (MainActivity: placeCall withVideo=true). Action rows for SIM lines
  unchanged.
- Recents: pure `recentsVideoEligibility(record, lines)` (SIP record +
  resolvable descriptor only; SIM/null/deleted-account -> HIDDEN);
  per-record video IconButton (`recents_sip_video_button`) by the
  favorite/call actions, same gating; `lines`+`onCallVideo` params
  defaulted (empty snapshot hides everywhere) and wired in MainActivity
  (placeCall withVideo=true on the record's line).
- Refusal: VideoFailureBanner gains actions on UPGRADE_REJECTED —
  "Turn video off for this account" (`in_call_video_turn_off_button`,
  new string x19) -> coordinator `turnOffVideoForCall` (persists
  videoEnabled=false for the call's account, clears this call's failure
  banner; snapshot pin of the CURRENT call untouched per #49) and
  Copy-support (`in_call_video_copy_support_button`) shown only when a
  parsed SIP detail exists (provider answered) -> clipboard + toast of
  `supportMessageForCall` (provider name: unsupportedVideoProviderName
  ?: raw domain host; recorded 488 via SipEndReason). The two helpers
  moved canonical to sip-api VideoCapabilityPolicy.kt; Slice 3's
  SettingsSectionLogic functions now delegate (tests unchanged).
- Tests test-first (RED compile on stacked base recorded for the
  derivations): VideoButtonSurfacesTest (7: option carry-through,
  contacts matrix, SIM hidden, no-video-account hidden, recents
  matrix, SIM/deleted hidden). Verification (es-ship real builder):
  targeted surfaces+gating+regression 227/0 earlier in slice (pre-fix
  test bug corrected), full :app:testDebugUnitTest 2045/0; locale
  parity failures=0; catalog errors=0 (629 entries; +3 entries,
  shifted refs repaired); testtags 0.
- Owed: emulator/device proof per surface (contacts video button
  hidden/grey/visible states, recents SIP-record button, refusal
  turn-off persists + banner clears, copy message pastes). Merge order:
  #784 -> #826 -> this PR.
