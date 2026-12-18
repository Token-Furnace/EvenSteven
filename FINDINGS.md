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
