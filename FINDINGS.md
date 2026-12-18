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
