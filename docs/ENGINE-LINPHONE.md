# :engine-linphone — dependency direction

The Linphone SIP engine lives in the Android-library `:engine-linphone` module
(issue #22): the extraction moved `LinphoneEngine` (liblinphone GPLv3,
SRTP/DTLS/ZRTP, video, audio codecs + libmsamr), its audio-device selection,
`LinphoneSipEngineFactoryProvider` and the engine's remaining Linphone sources
out of `app/src/engineFull` (and the two shared helpers out of `app/src/main`)
into `engine-linphone/src/main/kotlin/org/evensteven/phone/sip/`, package
`org.evensteven.phone.sip` unchanged. It is a `com.android.library` +
`kotlin.android` module (`engine-linphone/build.gradle.kts:1-4`) with namespace
`org.evensteven.phone.sip`, `compileSdk = 36`, `minSdk = 33` (`:6-12`), holding
`LinphoneEngine` + audio-device selection (`SipAudioDevicePolicy`,
`LinphoneEngine.kt:2058-2062`) + `LinphoneSipEngineFactoryProvider` + the
ServiceLoader registration in module resources
`META-INF/services/org.evensteven.phone.sip.SipEngineFactoryProvider`.

Direction (consumers → `:engine-linphone`, then `:engine-linphone` → its own
dependencies):

- `:app` → `:engine-linphone`
- `:engine-linphone` → `:sip-api`
- `:engine-linphone` → `:core-model`
- `:engine-linphone` → `:core-routing`
- `:engine-linphone` → `:feature-api`
- `:engine-linphone` → `org.linphone:linphone-sdk-android` AAR (firebase/gms
  exclusions)

Nothing in `:engine-linphone` depends back on `:app` or any other consumer;
every edge below is pinned lexically by `scripts/check_engine_linphone.py`
(checks 3 project whitelist, check 4 wiring) together with
`scripts/check_engine_free.py`.

## Consumers → :engine-linphone

- `:app` → `:engine-linphone`: `implementation(project(":engine-linphone"))`
  behind the `if (!engineFree)` guard (`app/build.gradle.kts:371-374`), landed
  with the engine-free build variant
  [#549](https://github.com/Token-Furnace/EvenSteven/pull/549). An engine-free
  build compiles without the module.
- ServiceLoader provider registration: the Linphone factory registers
  module-side in
  `engine-linphone/src/main/resources/META-INF/services/org.evensteven.phone.sip.SipEngineFactoryProvider`
  (`org.evensteven.phone.sip.LinphoneSipEngineFactoryProvider`, the file's only
  line), and the app-side `engineFull` services file keeps exactly the baresip
  provider
  (`app/src/engineFull/resources/META-INF/services/org.evensteven.phone.sip.SipEngineFactoryProvider`,
  single line `org.evensteven.phone.sip.baresip.BaresipSipEngineFactoryProvider`).
  The `src/engineFull` source tree is added only `if (!engineFree)`
  (`app/build.gradle.kts:254-261`), and both providers share one ServiceLoader
  resource merged via
  `packaging.resources.merges += "META-INF/services/org.evensteven.phone.sip.SipEngineFactoryProvider"`
  (`app/build.gradle.kts:317-324`, issue #25) instead of failing on the
  duplicate resource path. Discovery stays fail-closed: only engines the build
  actually bundles join the map, a selected-but-absent engine surfaces the
  localized unavailable error (no fallback, no cellular reroute), and an
  absent persisted choice keeps the historical default kind
  (`EngineSelection.currentKind`, Linphone today,
  `sip-api/src/main/kotlin/org/evensteven/phone/sip/EngineSelection.kt:55`).
- The app keeps the ServiceLoader seam
  `EvenStevenApp.discoverSipEngineFactories`
  (`app/src/main/java/org/evensteven/phone/EvenStevenApp.kt:236`): explicit app
  classloader `ServiceLoader.load` (`:240-243`), fail-closed KDoc (`:230-235`).
  Duplicate-kind refusal is fail-closed: providers group by kind
  (`byKind`, `:250`), a kind with more than one provider logs
  "duplicate SIP engine providers for kind=…: refusing discovery" (`:251-255`)
  and is skipped (`discovered.size != 1` → `continue`, `:257-258`) — an
  ambiguous registration surfaces as unavailable, never a silent pick, and
  there is no fallback to another engine. A broken service registration yields
  an empty map, which surfaces the same unavailable path instead of crashing
  startup or half-registering engines (`:232-234`); the registry refuses
  without calling any factory and never substitutes another kind on absence
  or failure (`app/src/main/java/org/evensteven/phone/sip/SipEngineFactoryRegistry.kt:71-89`).
- settings include: `settings.gradle.kts:81-84` includes `:engine-linphone`
  only `if (!providers.gradleProperty("engineFree").isPresent)` (issue #25);
  an engine-free build drops the module, so the app discovers no Linphone SIP
  provider and SIP surfaces stay unavailable.

`:app`'s provider seam constructs the engine from this module
(`LinphoneSipEngineFactoryProvider.create` → `LinphoneEngine` with the context
fields,
`engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneSipEngineFactoryProvider.kt:21-38`):
the module holds the provider with the adapter, so an engine-free build
(`-PengineFree`) compiles no Linphone class and this registration is not
packaged (`:10-15`).

## :engine-linphone → dependencies

`engine-linphone/build.gradle.kts:24-36`:

- `implementation(project(":sip-api"))` — the SipEngine port `LinphoneEngine`
  implements: `org.evensteven.phone.sip.SipEngine` +
  `VoipEngineListener`
  (`engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt:72,74,108`)
  plus the shared SIP policy types moved by the sip-api slices
  [#399](https://github.com/Token-Furnace/EvenSteven/pull/399),
  [#402](https://github.com/Token-Furnace/EvenSteven/pull/402) and
  [#405](https://github.com/Token-Furnace/EvenSteven/pull/405); the callback
  ordering/ownership contract is
  [#478](https://github.com/Token-Furnace/EvenSteven/pull/478).
- `implementation(project(":core-model"))` — shared calling/messaging models
  (`org.evensteven.phone.model.*`, issue #11).
- `implementation(project(":core-routing"))` — routing types such as
  `org.evensteven.phone.routing.SipTarget`.
- `implementation(project(":feature-api"))` — feature bundles
  (`BundledFeatures.bundledFeatures` fed by the engine's fdroidWithoutAmr /
  smsRoleProof seams).
- `api(libs.linphone.sdk)` behind
  `if (!providers.gradleProperty("engineFree").isPresent)` — the
  `org.linphone:linphone-sdk-android` AAR
  (`gradle/libs.versions.toml:12,33`, pinned 5.4.129) with
  `exclude(group = "com.google.firebase")` and
  `exclude(group = "com.google.android.gms")` (`:29-38`), the exclusions copied
  from the app's former declaration; Firebase/GMS-free by construction.
  `api` (not `implementation`) is deliberate: the app manifest's
  `tools:node="remove"` entry for Linphone's FirebaseMessaging service
  needs the SDK classes on the app lint classpath — `implementation`
  brings back the `:app:lintRelease` MissingClass failure (#813 CI).
- `testImplementation(libs.junit)` — host tests only; no Android runtime
  dependency beyond the module's own.

`scripts/check_engine_linphone.py` check 3 whitelists exactly these project
dependencies (`ALLOWED_PROJECTS`, `scripts/check_engine_linphone.py:57`); any
other project dependency fails the boundary check, and check 6 keeps the module
tests host-runnable without `org.linphone`.

## Native payload (by design, variant-gated)

The Linphone SDK `.so` ships **by design in the default variant**: the module
declares the AAR behind the engineFree-absence guard
(`engine-linphone/build.gradle.kts:29-38`), AGP packages an android-library's
`jniLibs` into its consumers, and the app keeps `packaging.jniLibs` legacy
packaging with `useLegacyPackaging = true` and `excludes +=
listOf("lib/x86/**", "lib/x86_64/**")` (`app/build.gradle.kts:313-316`), so
the default APK/AAB carries the arm `.so` by design and no x86/x86_64 payload.
`engineFree` drops module+SDK: the settings include, the app
`implementation` and the module's AAR declaration are all behind the
engineFree guard/absence, so an engine-free build has no Linphone class and no
Linphone `.so` at all. No baresip libs: the module declares no baresip
dependency and `scripts/check_engine_linphone.py` check 2 forbids the
`org.evensteven.phone.sip.baresip` token (parity comments that name baresip in
prose remain, e.g. `LinphoneMediaRatePolicy.kt:23`). No `System.load` in the
module: check 2 forbids `System.load(`/`loadLibrary` native loading in module
sources, and none exists — native loading stays inside the Linphone SDK/AAR
and the app-side baresip port only
(`app/src/engineFull/java/org/evensteven/phone/sip/baresip/NativeBaresipPort.kt:159`).
No native DSL: the module has no `jniLibs.srcDir`/`externalNativeBuild`/
`ndkBuild`/`prefab`/compose DSL (check 3 build shape).

## Video codecs: hardware only (#834)

- Offered: H.264 only, and only when the phone has a hardware encoder and
  decoder of a known video processor. VP8, AV1 and H.263 are software in
  Linphone and are off; H.265 is not offered yet (#834).
- `libevensteven_codecs.so` (built in `:app` for every build with this engine,
  see `app/src/main/cpp/README.md`) makes the SDK open codecs by name. The
  module finds it through `ServiceLoader` (`VideoCodecOpener`) and must install
  it before the SDK is loaded. Without it there is no video.
- `VideoCodecGuard` records what was really opened. A codec that breaks in a
  call counts as working again only after it produced output. If it stays
  broken for 3 s, a direction in use is never seen for 10 s, or the call uses
  another codec, the video ends, the audio continues and the call screen says
  why.
- Debug builds on an emulator only (not compiled into release): H.264 may run
  in software; `setprop debug.evensteven.video.allow_sw off` withdraws that.

## Prerequisite PRs (all merged)

| PR | Title | Merged |
| --- | --- | --- |
| [#549](https://github.com/Token-Furnace/EvenSteven/pull/549) | feat(app): engine-free build variant behind -PengineFree (#25) | 2026-12-19T15:18:10Z |
| [#793](https://github.com/Token-Furnace/EvenSteven/pull/793) | feat(sip): #21 complete :engine-baresip extraction - Linphone-free adapter tests, boundary guards, docs | 2026-12-21T08:38:08Z |
| [#400](https://github.com/Token-Furnace/EvenSteven/pull/400) | refactor(sip): #21 slice1 move BaresipNativePort to :engine-baresip | 2026-12-18T07:40:53Z |
| [#418](https://github.com/Token-Furnace/EvenSteven/pull/418) | refactor(sip): #21 slice2 move BaresipSipEngine to :engine-baresip | 2026-12-18T11:58:02Z |
| [#405](https://github.com/Token-Furnace/EvenSteven/pull/405) | refactor(sip): move SipAudioDevicePolicy to :sip-api (#16 slice 7, stacked on #402) | 2026-12-18T09:40:09Z |
| [#399](https://github.com/Token-Furnace/EvenSteven/pull/399) | refactor(sip): move SOCKS5 codec/handshake to :sip-api (#16 slice 4, stacked on #378) | 2026-12-18T08:06:58Z |
| [#402](https://github.com/Token-Furnace/EvenSteven/pull/402) | refactor(sip): move pure DTMF/encryption/relay policies to :sip-api (#16 slice 5, stacked on #399) | 2026-12-18T09:10:54Z |
| [#478](https://github.com/Token-Furnace/EvenSteven/pull/478) | docs(sip-api): define callback ordering and ownership contract (#16) | 2026-12-18T20:25:55Z |
| [#469](https://github.com/Token-Furnace/EvenSteven/pull/469) | test+docs: close #16 BaresipSipEngine boundary token gap and docs links | 2026-12-18T18:39:53Z |
| [#758](https://github.com/Token-Furnace/EvenSteven/pull/758) | diag(sip): #755 instrumentation to discriminate the open Defect C cause (both engines) | 2026-12-21T02:05:07Z |
| [#250](https://github.com/Token-Furnace/EvenSteven/pull/250) | feat(sip): nullable engine provider factory, fail-closed (#22) | 2026-12-17T21:28:41Z |
| [#393](https://github.com/Token-Furnace/EvenSteven/pull/393) | refactor(sip): #22 move AudioDeviceKind into :sip-api | 2026-12-18T06:27:39Z |

Verified merged via `gh pr view --json title,state,mergedAt` (repo
Token-Furnace/EvenSteven); only merged PRs are linked. [#549](https://github.com/Token-Furnace/EvenSteven/pull/549)
landed the engine-free variant this module's guards and wiring rest on;
[#400](https://github.com/Token-Furnace/EvenSteven/pull/400),
[#418](https://github.com/Token-Furnace/EvenSteven/pull/418) and
[#793](https://github.com/Token-Furnace/EvenSteven/pull/793) are the
`:engine-baresip` extraction that established the module pattern, the shared
ServiceLoader merge wiring (issue #25) and the Linphone-free adapter tests;
[#399](https://github.com/Token-Furnace/EvenSteven/pull/399),
[#402](https://github.com/Token-Furnace/EvenSteven/pull/402),
[#405](https://github.com/Token-Furnace/EvenSteven/pull/405),
[#478](https://github.com/Token-Furnace/EvenSteven/pull/478) and
[#469](https://github.com/Token-Furnace/EvenSteven/pull/469) are the sip-api
policy/callback slices the module's imports and provider contract consume; and
[#758](https://github.com/Token-Furnace/EvenSteven/pull/758) is the freshest
merged PR touching `LinphoneEngine` before this extraction (diag #755
instrumentation, both engines).
