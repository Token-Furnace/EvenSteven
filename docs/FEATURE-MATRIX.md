# Optional-feature matrix per build variant (issue #24)

What is actually in each build, driven by the Gradle properties below
(all landed; `googlePush` landed in #727, Refs #708). Carrier SIM texting
is part of the normal app (#1299 merge): `:sms-inbound/:sms-persistence/
:sms-provider` link always, the RoleManager-eligible permissions and
components live in `app/src/main/AndroidManifest.xml`, and there is no
SMS flavor, switch or ship build any more.

## Properties

| Property | Default | Effect |
|---|---|---|
| `abiSplits` | `false` (case-insensitive `true`) | Split outputs + universal APK; versionCodes `base*10+offset` (armeabi 1, arm64 2, universal 0). Off: `abiFilters` on the universal APK only. Outputs only — no new variants. |
| `fdroidWithoutAmr` | `false` | `BuildConfig.FDROID_WITHOUT_AMR`; 16 KiB gate stops requiring `libmsamr.so`; `AMR_CODEC` reported omitted. **Does not remove the library** — CI/recipe `rm` does that. |
| `withoutEmbeddedTailscale` | `false` | `BuildConfig.WITHOUT_EMBEDDED_TAILSCALE`; when `true` the gomobile bridge AAR, its source set, and the 16 KiB `libgojni.so` requirement are all omitted (CI selector `TS_STANDARD`/`TS_FDROID`, default bundled). |
| `googlePush` (#708 / #727) | absent/`false` = OFF | bare/empty or `=true` (any case) = ON — documented bare opt-in preserved; any other value rejected at configuration. `BuildConfig.GOOGLE_PUSH`; `:feature-push-google` module + `firebase-messaging` confined under `if (googlePush)`. `fdroidWithoutAmr=true` + Google ON rejected before building (incl. inherited `gradle.properties`). |
| `shellOnly` | absent | Presence-based (`-PshellOnly=false` still triggers): excludes `:app`, `:feature-api`, `:screening-core`, `:data`, `:sip-api`, `:telecom-sim`, `:engine-baresip`, `:sms-*` from the build. |

## Variants producible

| Combo | `:app` variants |
|---|---|
| (none) — Play / lab | `debug`, `release` |
| `-PgooglePush` / `-PgooglePush=true` | no new `:app` variant; adds `:feature-push-google` dep + `BuildConfig.GOOGLE_PUSH=true` (Google off by default) |
| `-PshellOnly` | `:app` absent; `:shell` `debug`/`release` |

Signing: `signingConfigs.release` exists only when `keystore.properties`
is present on the builder; otherwise release outputs are unsigned (CI).
Debug builds use the AGP debug signer.

## Feature × variant

| Feature | Play release | F-Droid recipe build | Non-Play SMS ship | Lab debug | Shell-only |
|---|---|---|---|---|---|
| AMR codec | Vendored (`libmsamr.so` both ABIs) but not registered by SDK 5.4.129, so not offered | Omitted (recipe deletes lib + sets property; filter hides AMR) | Vendored, not registered/offered | Vendored, not registered/offered | None (`:app` excluded) |
| G.729 codec | Bundled (`libmsbcg729.so` both ABIs) | Built into the SDK from source (`ENABLE_G729`) | Bundled | Bundled | None |
| SMS role proof (carrier SIM texting) | **Bundled** in every `:app` build (modules link always, permissions and role-eligible components in the main manifest; `SMS_ROLE_PROOF` always reported bundled) | Bundled (modules link always) | Bundled | Bundled | None (`:app` excluded) |
| Embedded Tailscale | Bundled by default (CI `TS_STANDARD`; `aarless` omits AAR+bridge) | Bundled, built from source by recipe (CI `TS_FDROID`) | Bundled | Bundled | None |
| Linphone engine | Bundled (SDK 5.4.129) | Bundled (source-built by recipe) | Bundled | Bundled | None |
| Baresip engine (`:engine-baresip`) | Module linked, factory registered fail-closed; native payload not built/packaged by default | Same | Same | Same | Module excluded |
| Push (UnifiedPush/ntfy) | Bundled (`:feature-push` unconditional), runtime toggles default off | Same | Same | Same | Not on shell classpath |
| Google push (FCM) | Absent | Absent (recipe sets no push property; `fdroidWithoutAmr=true` + Google ON rejected before building) | Only with `-PgooglePush` (bare/true), outside F-Droid | Only with `-PgooglePush` (bare/true), outside F-Droid | Not on shell classpath |
| Recording | In-app, consent-gated, default off; baresip refuses | Same | Same | Same | None |
| Call screening | Bundled (`:screening-core` + service); role opt-in at runtime | Same | Same | Same | Excluded |

Registry truth at runtime (`FeatureManager`): bundled features reconcile
to `INSTALLED` (→`READY` on start); omitted ones report
`ABSENT`/`NOT_BUNDLED` and can never install (`installable=false`
everywhere today). Engines are never property-excludable while `:app`
builds; engine selection is runtime-only and never silently substitutes
(no fallback on an unavailable engine).

## CI legs (`.github/workflows/android-ci.yml`)

| Leg | Exercises |
|---|---|
| Unit tests (all modules incl. `:feature-api:test` and the carrier-SMS tests that moved from the proof flavor) | debug unit tests, unflavored |
| `assembleDebug … assembleRelease bundleRelease lintRelease` | Play/lab variants + bundle; the carrier-SMS release surface is part of the normal release gates |
| F-Droid smoke (`rm libmsamr.so` + `-PfdroidWithoutAmr=true` + distribution check) | AMR-omitted release |
| Shell-only `assembleRelease` + deps/manifest/APK/AAB checks | standalone shell actually built under `-PshellOnly` |
| `check_sms_release_gate.py` | no SMS flavor leftovers; the RoleManager-eligible surface stays role-guarded |
| `check_event_stream_gate.py` | event-stream gate path carries no build-type term (#624 HOLD: runtime master switch only) |

Not legs (by design): signed release (lab-only keystore), full F-Droid
recipe source build (see `docs/FDROID-RECIPE.md` rehearsal), SMS ship
AAB (`bundleSmsRoleProofRelease` — no AAB channel decided), standard
release with `-PabiSplits=true` (bundletool already grades AAB splits).

## Known mismatches / unknowns

- `fdroidWithoutAmr` is a reporting flag: it does not remove its payload
  by itself (AMR removal is the CI/recipe `rm`); the capability report can
  say "omitted" while the APK still contains the payload.
  `withoutEmbeddedTailscale` is functional: `true` removes the AAR
  dependency, the bridge source set, and the 16 KiB gojni requirement
  at build time (verifiers then forbid instead of require).
- `libmsamr.so` is packaged in standard/direct builds, but SDK 5.4.129 does
  not register it (no public plugin-load API), so AMR/AMR-WB are not offered
  even though the library is present. `AudioCodecOffering.filterForBuild`
  hides AMR per ABI/variant, and `LinphoneEngine` removes any AMR payload
  from the core in a profile that must not offer it (fdroidWithoutAmr or an
  ABI without the vendored plugin). This is the honest #1186 outcome, not a
  claim that the plugin is loadable.
- Baresip native packaging path (`libbaresip.so` staging into the APK) is
  opt-in via `-PbaresipNative`: it adds the gitignored
  `engine-baresip/src/main/jniLibs/` (output of `scripts/build-baresip.sh`)
  to the app variant's jniLibs. The default and Play base stays `.so`-free
  (AGENTS.md modularity) and an engine-free build never reads it. No CI
  step builds or stages the payload, so CI artifacts remain `.so`-free.
- The F-Droid recipe pins an older revision and builds without
  `abiSplits` (base versionCode) — see `docs/FDROID-RECIPE.md`.
- `shellOnly` leaves `:feature-push`, `:core-routing`, `:core-messaging`
  included even though `:shell` does not depend on them.
