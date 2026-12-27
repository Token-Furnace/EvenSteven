# :engine-baresip — dependency direction

The baresip SIP engine port lives in the pure-JVM `:engine-baresip` module
(issue #21 slices 1-2): [#400](https://github.com/WikiSteve/EvenSteven/pull/400)
moved `BaresipNativePort` here, [#418](https://github.com/WikiSteve/EvenSteven/pull/418)
moved `BaresipSipEngine` here against the `:sip-api` contract and `:core-model`
types, and [#793](https://github.com/WikiSteve/EvenSteven/pull/793) completed
the extraction (Linphone-free adapter tests, boundary guards, docs). It is a plain `java-library` + `kotlin.jvm` module with no Android,
AndroidX, Compose, Linphone SDK, `.aar` or native loading inside it
(`engine-baresip/build.gradle.kts:1-15`; `scripts/check_engine_baresip.py`
checks 1-3: source purity, engine/native token absence, build shape).

Direction (consumers → `:engine-baresip`, then `:engine-baresip` → its own
dependencies):

- `:app` → `:engine-baresip`
- `:engine-baresip` → `:core-model`
- `:engine-baresip` → `:sip-api`
- `:engine-baresip` → `:core-routing`

Nothing in `:engine-baresip` depends back on `:app` or any other consumer;
every edge below is pinned lexically by `scripts/check_engine_baresip.py`
(check 4 wiring, check 3 project whitelist) and
`scripts/check_engine_free.py`.

## Consumers → :engine-baresip

- `:app` → `:engine-baresip`: `implementation(project(":engine-baresip"))`
  behind the `if (!engineFree)` guard (`app/build.gradle.kts:364-366`),
  landed with the engine-free build variant
  [#549](https://github.com/WikiSteve/EvenSteven/pull/549). An engine-free build
  compiles without the module.
- ServiceLoader provider registration: the baresip factory registers in
  `app/src/engineFull/resources/META-INF/services/org.evensteven.phone.sip.SipEngineFactoryProvider`
  (`org.evensteven.phone.sip.baresip.BaresipSipEngineFactoryProvider`, the
  file's only line since the Linphone provider moved into the
  `:engine-linphone` module). The `src/engineFull` source tree
  is added only `if (!engineFree)` (`app/build.gradle.kts:246-254`), and
  both providers share one ServiceLoader resource merged via
  `packaging.resources.merges += "META-INF/services/org.evensteven.phone.sip.SipEngineFactoryProvider"`
  (`app/build.gradle.kts:310-317`, issue #25) instead of failing on the
  duplicate resource path. Discovery stays fail-closed: only engines the
  build actually bundles join the map, a selected-but-absent engine
  surfaces the localized unavailable error (no fallback, no cellular
  reroute), and an absent persisted choice keeps the historical default
  kind (`EngineSelection.currentKind`, Linphone today).
- settings include: `settings.gradle.kts:78-83` includes `:engine-baresip`
  only `if (!providers.gradleProperty("engineFree").isPresent)` (issue #25);
  an engine-free build drops the module, so the app discovers no SIP
  provider and SIP surfaces stay unavailable.

`:app`'s provider constructs the engine from this module
(`BaresipSipEngineFactoryProvider.create` → `BaresipSipEngine` with the
app-side Android port `NativeBaresipDialogPort(NativeBaresipPort())`,
`app/src/engineFull/java/org/evensteven/phone/sip/baresip/BaresipSipEngineFactoryProvider.kt:21-24`):
`:engine-baresip` stays a pure adapter module and cannot construct the
app-side Android port itself, so its provider implementation stays app-side
in `engineFull`; the Linphone provider moved into the `:engine-linphone`
module (`scripts/check_engine_free.py` check 4).

## :engine-baresip → dependencies

`engine-baresip/build.gradle.kts:17-21`:

- `implementation(project(":core-model"))` — shared calling/messaging models
  (`org.evensteven.phone.model.*`, issue #11).
- `implementation(project(":sip-api"))` — the SipEngine port
  `BaresipSipEngine` implements: `org.evensteven.phone.sip.SipEngine` +
  `VoipEngineListener`
  (`engine-baresip/src/main/kotlin/org/evensteven/phone/sip/baresip/BaresipSipEngine.kt:29,32`)
  plus the shared SIP policy types moved by the sip-api slices
  [#399](https://github.com/WikiSteve/EvenSteven/pull/399),
  [#402](https://github.com/WikiSteve/EvenSteven/pull/402) and
  [#405](https://github.com/WikiSteve/EvenSteven/pull/405); the callback
  ordering/ownership contract is
  [#478](https://github.com/WikiSteve/EvenSteven/pull/478).
- `implementation(project(":core-routing"))` — routing types such as
  `org.evensteven.phone.routing.SipTarget` (`BaresipSipEngine.kt:15`).
- `testImplementation(libs.junit)` — host tests only; no Android runtime
  dependency.

`scripts/check_engine_baresip.py` check 3 whitelists exactly these project
dependencies (`ALLOWED_PROJECTS`, `scripts/check_engine_baresip.py:44-48`);
any other project dependency fails the boundary check.

## Native payload staging (opt-in, consumer-side)

`:engine-baresip` is a `java-library`, so AGP never sees its `jniLibs`
(`app/build.gradle.kts:255-262`, issue #44). The staged native payload is
consumed opt-in by `:app` behind `if (!engineFree && baresipNative)`
(`-PbaresipNative`): `jniLibs.srcDir("../engine-baresip/src/main/jniLibs")`
(`app/build.gradle.kts:261`). The default base APK/AAB stays `.so`-free
(AGENTS.md #44 dep-guard), and the module itself performs no native loading
(`loadLibrary` is a forbidden token, check 2): the native library loads
lazily inside the app-side adapter at engine initialize, and a build
without the staged pinned `libbaresip` fails closed at initialize:
`RegistrationState.ERROR` ("initialize failed: -4301") on the account
status, with no fallback to another engine. The registry's localized
engine-unavailable error is shown only when no BARESIP factory is
bundled at all (engineFree builds)
(`app/src/engineFull/java/org/evensteven/phone/sip/baresip/BaresipSipEngineFactoryProvider.kt:12-15`).

## PCM tap for live captions (#834, G1)

The shim registers a `pcmtap` aufilt from `shim_init` after every module, so
the encode hook (NEAR, microphone) runs last in the TX chain and the decode
hook (FAR, peer) runs first in the RX chain (`aureceiver.c` processes its
filter list in reverse order; frames are therefore taken at whatever rate and
format the hook observes, never assumed to be 16 kHz). Hooks copy mono S16LE
frames into lock-free SPSC rings; a Kotlin drain thread in the app-side tap
port pulls them through JNI into the shared `PcmTapQueue`. Nothing is copied
unless the drain enabled the tap for that call; the audio thread never
blocks, allocates, logs or calls JNI. Rings are allocated once per call,
1500 ms per leg at the observed rate; overflow drops the newest whole frame,
is counted, and surfaces as one injected gap so the decoder resets.

The payload revision is `s1-baresip44-005`; `PINNED_REVISION` in
`NativeBaresipPort.kt` must move with it or initialize fails `-4305`.
Building the payload is unchanged (`scripts/build-baresip.sh`), and the `.so`
stays gitignored and opt-in via `-PbaresipNative`.

## Prerequisite PRs (all merged)

| PR | Title | Merged |
| --- | --- | --- |
| [#549](https://github.com/WikiSteve/EvenSteven/pull/549) | feat(app): engine-free build variant behind -PengineFree (#25) | 2026-12-19 |
| [#469](https://github.com/WikiSteve/EvenSteven/pull/469) | test+docs: close #16 BaresipSipEngine boundary token gap and docs links | 2026-12-18 |
| [#478](https://github.com/WikiSteve/EvenSteven/pull/478) | docs(sip-api): define callback ordering and ownership contract (#16) | 2026-12-18 |
| [#399](https://github.com/WikiSteve/EvenSteven/pull/399) | refactor(sip): move SOCKS5 codec/handshake to :sip-api (#16 slice 4, stacked on #378) | 2026-12-18 |
| [#402](https://github.com/WikiSteve/EvenSteven/pull/402) | refactor(sip): move pure DTMF/encryption/relay policies to :sip-api (#16 slice 5, stacked on #399) | 2026-12-18 |
| [#405](https://github.com/WikiSteve/EvenSteven/pull/405) | refactor(sip): move SipAudioDevicePolicy to :sip-api (#16 slice 7, stacked on #402) | 2026-12-18 |
| [#400](https://github.com/WikiSteve/EvenSteven/pull/400) | refactor(sip): #21 slice1 move BaresipNativePort to :engine-baresip | 2026-12-18 |
| [#418](https://github.com/WikiSteve/EvenSteven/pull/418) | refactor(sip): #21 slice2 move BaresipSipEngine to :engine-baresip | 2026-12-18 |
| [#793](https://github.com/WikiSteve/EvenSteven/pull/793) | feat(sip): #21 complete :engine-baresip extraction - Linphone-free adapter tests, boundary guards, docs | 2026-12-21 |

Verified merged via `gh pr view --json title,state,mergedAt` (repo
Token-Furnace/EvenSteven); only merged PRs are linked. The sip-api slices
[#399](https://github.com/WikiSteve/EvenSteven/pull/399),
[#402](https://github.com/WikiSteve/EvenSteven/pull/402) and
[#405](https://github.com/WikiSteve/EvenSteven/pull/405) are also linked from
README.md's #16 slice list; [#549](https://github.com/WikiSteve/EvenSteven/pull/549),
[#469](https://github.com/WikiSteve/EvenSteven/pull/469) and
[#478](https://github.com/WikiSteve/EvenSteven/pull/478) are the engine-free
variant, the baresip boundary token/docs gap and the sip-api callback contract
that this module's wiring and KDoc rest on.
