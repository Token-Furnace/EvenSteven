# Google push research + build/test matrix (slice 7, arch-core)

Optional Google (FCM) push transport behind the `PushProvider` seam
(`:feature-push-google`, package `org.evensteven.phone.googlepush`).

## Build matrix

| Build | `-PgooglePush` | `:feature-push-google` | Firebase/GMS artifacts |
|---|---|---|---|
| free/default (CI, F-Droid, Play) | absent or `=false` | not included (`settings.gradle.kts` guard) | none — `scripts/check_dep_guard.py` proves it (exit 0, `Google (FCM) artifacts confined to: :feature-push-google`) |
| google variant | bare (empty value) or `=true` (any case) | included; `app` depends on it inside `if (googlePush)` | `com.google.firebase:firebase-messaging` only, confined to the module |
| invalid value | e.g. `=banana`, `=1` | rejected at configuration (`settings.gradle.kts` throws; identical parsing in `app/build.gradle.kts`, pinned by `scripts/test_feature_flags.py`) | n/a |
| F-Droid combination | `fdroidWithoutAmr=true` + Google ON (incl. inherited via `gradle.properties`) | rejected at configuration before building | n/a |

Switch semantics are value-based (#708): absent/`false` = OFF, bare/`true` = ON
(the documented bare opt-in is preserved), anything else fails fast.
Migration: pre-#708, `-PgooglePush=false` selected ON by presence; it now
selects OFF.

Firebase options are plain Gradle properties (`-PgooglePushAppId`, `-PgooglePushApiKey`,
`-PgooglePushProjectId`, `-PgooglePushSenderId`, optional `-PgooglePushStorageBucket`),
never committed; without them `GooglePushConfig.availability` is
`UNAVAILABLE_CONFIGURED` and the provider reports `NeedsConfiguration` — never a fake success.

## Verification matrix (slice 7)

| Leg | Command | Expected |
|---|---|---|
| dep guard (free) | `python3 scripts/check_dep_guard.py .` | PASS 0 violations |
| guard suite | `python3 -m unittest discover -s scripts -p 'test_*.py'` | all green |
| push boundary | `python3 scripts/check_push_android.py .` | 0 violations (no FCM service outside its owner module) |
| default Gradle | `gradle --offline :feature-push:test :feature-push-android:testDebugUnitTest :app:testDebugUnitTest` | PASS; default classpath has no `com.google.firebase` / `com.google.android.gms` |
| google variant | `gradle -PgooglePush -PgooglePushAppId=… :feature-push-google:assembleDebug :app:assembleDebug` (online) | PASS |
| =false OFF (#708 repro→fix) | `gradle -PgooglePush=false :feature-push-google:help` | FAILS `project 'feature-push-google' not found` (module excluded); `:app:generateDebugBuildConfig` yields `GOOGLE_PUSH = false` |
| invalid rejected (#708) | `gradle -PgooglePush=banana :app:help` | FAILS `Invalid -PgooglePush value 'banana': …` at configuration |
| F-Droid combo rejected (#708) | `gradle -PgooglePush -PfdroidWithoutAmr=true :app:help` | FAILS `-PgooglePush (bare/true) is incompatible with -PfdroidWithoutAmr=true: …` at configuration |
| inherited properties (#708 C2) | `googlePush=false` / `fdroidWithoutAmr=true` / `googlePush=true` written into `gradle.properties` (recipe route), CLI combined inversely | `=false` inherited → module excluded + `GOOGLE_PUSH=false`; inherited-fdroid + CLI bare and inherited-true + CLI-fdroid → both rejected incompatible |
| F-Droid recipe artifact (#708 C4) | inherited `fdroidWithoutAmr=true` + `gradle :app:assembleRelease` | BUILD SUCCESSFUL (unsigned); merged release manifest passes `check_push_android --merged-manifest` (0 violations) and `check_play_manifest` (rc0); `releaseRuntimeClasspath` has no firebase/gms; dex `googlepush` classes = 0, UnifiedPush present. Linphone-SDK-internal firebase refs come from the prebuilt AAR here; the recipe removes them in its Linphone source build — that leg stays with the #6 clean-buildserver gate and is not claimed |
| unexpected-component fixtures (#708 C3) | inject a push-namespace receiver, a rogue non-owner `FirebaseMessagingService`, and an `SEND_SMS` permission into merged-manifest copies | all FAIL rc1 (exactly-one-receiver; “FCM messaging service must not merge”; play-permissions baseline `ValueError`); unmodified manifest passes rc0 |
| provider contract | `:feature-push:test` | contract suite green (lifecycle parity both shapes, wake delivery, host pins) |

Device legs (Doze, killed process, reboot, network change) are slice-9 emulator work; the JVM
suite proves the provider seam itself.
