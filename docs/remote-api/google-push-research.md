# Google push research + build/test matrix (slice 7, arch-core)

Optional Google (FCM) push transport behind the `PushProvider` seam
(`:feature-push-google`, package `org.evensteven.phone.googlepush`).

## Build matrix

| Build | `-PgooglePush` | `:feature-push-google` | Firebase/GMS artifacts |
|---|---|---|---|
| free/default (CI, F-Droid, Play) | absent | not included (`settings.gradle.kts` guard) | none — `scripts/check_dep_guard.py` proves it (exit 0, `Google (FCM) artifacts confined to: :feature-push-google`) |
| google variant | present | included; `app` depends on it inside `if (googlePush)` | `com.google.firebase:firebase-messaging` only, confined to the module |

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
| provider contract | `:feature-push:test` | contract suite green (lifecycle parity both shapes, wake delivery, host pins) |

Device legs (Doze, killed process, reboot, network change) are slice-9 emulator work; the JVM
suite proves the provider seam itself.
