# Google push option — packaging verdict (push slice 6)

Owner goal (Steve, 2026-12-19): incoming calls wake the phone by the
USER'S CHOICE in settings — always-connected, UnifiedPush (any installed
distributor), own ntfy server, or **Google** where the build has it.
This doc is the release lane's packaging verdict for the Google option.
Sender-side wiring is slice 2; settings UX is slice 8; the provider
interface is slice 7 (arch-core). Evidence: independent research audit
(official Firebase/F-Droid docs fetched 2026-12-19) + a compile-proven
variant implementation on a release-lane branch.

## Verified facts

- **No Play Store publishing required.** Firebase docs: "you are not
  limited to deploying your Android apps through Google Play Store."
  What IS required on the phone: Google Play services (or a Google-APIs
  emulator image). Distribution channel is free.
- **App needs a Firebase project.** Config via `google-services.json` +
  Gradle plugin, **or** manual `FirebaseOptions`/string resources
  (documented manual path). The `firebase-messaging` dependency and
  Play services on device complete the client side.
- **No project ⇒ no token.** Without project values (sender ID etc.)
  there is nothing to initialize from, so no FCM registration/token on
  any device or emulator (reasoned from documented requirements; no
  official sentence grants a project-less token).
- **F-Droid main repo forbids bundled Firebase/GMS** (rejected, not
  merely flagged): "Firebase and GMS are some notable examples of
  non-FOSS libs that are not accepted." A free flavor is the documented
  cure; the Google flavor must be distributed outside F-Droid.
  `NonFreeDep` covers depending on a separate installed non-free app —
  different thing. F-Droid and developer APKs also have different
  signers, so users cannot switch flavors in place.
- **Embedded FCM distributor (verified 2026-12-19, two independent
  seat checks)**: `org.unifiedpush.android:embedded-fcm-distributor`
  3.1.0 lets an app receive FCM pushes with **no firebase-messaging
  SDK, no google-services.json, no Firebase project in-app** —
  registration is a GMS C2DM/WebPush registration authenticated by
  the app server's VAPID key (sender/sub = VAPID public key), and
  the app server POSTs WebPush directly to
  `fcm.googleapis.com/fcm/send/<token>`. No Firebase server key or
  service account exists on this path; whoever holds the VAPID
  private key can send. **Google Play services on the device is
  still required.** Licensing: main Apache-2.0 (since 2026-11-04);
  release tags 3.0.0/3.1.0 LGPL-2.1-or-later; standalone gCompat-UP
  app Apache-2.0. GitHub mirrors are stale/archived — read
  Codeberg/Maven Central. Full evidence in the slice-6A audit.
  This is a **second possible implementation** of the Google
  option; it is not built into EvenSteven today and would need its
  own compile proof + seam decision (slice 7).

## Adopted packaging design (compile-proven)

One new Gradle property, default OFF:

- `-PfcmPush=true` creates flavor `fcm` (dimension `pushScope`, source
  set `app/src/fcm`) exactly like `smsRoleProof`; both dimensions may
  combine (`smsRoleProofFcm…` variants).
- `fcmImplementation` adds `firebase-messaging` (Firebase BOM from the
  version catalog). Default builds gain **no** Firebase dependency and
  no manifest entry; the existing Linphone Firebase/GMS excludes stay.
- `EvenStevenFirebaseMessagingService` (flavor manifest only) forwards
  `onNewToken` → token storage and `onMessageReceived` → the **existing**
  push wake path (`PushNotificationManager.handleIncomingPushWake`) —
  no second wake implementation.
- `EvenStevenFcmInitProvider` initializes `FirebaseApp` from
  BuildConfig strings (untracked Gradle properties); empty values =
  nothing initialized. **No google-services plugin, no
  `google-services.json` needed at build time.**
- BuildConfig mirrors: `FCM_PUSH` + `FIREBASE_APPLICATION_ID/API_KEY/
  PROJECT_ID/SENDER_ID` (empty by default).
- Proof (VM132, 2026-12-19): `:app:assembleFcmRelease -PfcmPush=true`
  **BUILD SUCCESSFUL** (R8, lintVital, packaging; merged manifest
  verified: messaging service + init provider + c2dm permission);
  default `:app:assembleRelease` control also successful (later
  infrastructure daemon-kill during R8 rerun is a builder limit, not
  code). Python gates green (`test_play_policy`,
  `test_check_sms_release_gate`, `test_feature_flags` incl. new
  `FCM_PUSH` pin). **Compile-proven only**: no on-device FCM token
  registration or message delivery has been proven — impossible
  without Steve's project (below); runtime proof is owed after
  project creation.

Integration note: arch-core's `:feature-push-google` module design
(slice 7B, `-PgooglePush`) targets the same property-gated outcome
behind their provider interface. **One implementation ships** — the
flavor design above is compile-proven today; if the module design is
adopted instead, it must clear the same VM132 assemble proof and the
property must gate its dependency identically (default build
Google-free, dep-guard proven). Do not merge both.

## Channel rules

| Channel | Google option |
|---|---|
| Play build | Absent (no property, no dependency, no manifest entry) — unchanged |
| F-Droid recipe build | Absent (recipe sets no push property — recipe properties are enumerated in FEATURE-MATRIX.md; bundling Firebase would be rejected from the main repo) |
| Non-Play ship builds (GitHub/lab) | Available only with `-PfcmPush=true`; published asset needs the Firebase values below plus the SMS-ship signing rules in SMS-NONPLAY-RELEASE.md |
| Emulator (Google APIs image) | Compiles/runs; token registration impossible without project values (firebase-messaging flavor). The embedded-distributor variant is not built; if adopted it would register via GMS C2DM with no project at all |

## Ship-artifact naming and coexistence

FCM-bearing non-Play ship builds follow the existing artifact scheme
flavor-prefixed by AGP (e.g. `app-fcm-arm64-v8a-release.apk` splits,
`app-fcm-release.apk` where published), install as
`org.evensteven.phone` under the same signer rules as
SMS-NONPLAY-RELEASE.md, and combine with the SMS flavor dimensions
(`smsRoleProofFcm...`); when combined with `-PsmsProofShip=true` the
reserved SMS offsets `B*10+5/+6/+7` (RELEASING.md section 1) apply.
**No versionCode offset is reserved for FCM today**: FCM and non-FCM
ship assets at the same version would carry identical codes with
different bits, so do not publish both variants of one version —
bump the version, or reserve FCM offsets first.

## Exactly what Steve must create

1. A Firebase project (console.firebase.google.com). No Play Store
   publishing is involved.
2. An Android app in that project, package `org.evensteven.phone`
   (plus `org.evensteven.phone.smsroleproof` only if FCM must run in
   debug SMS-proof builds, which carry that suffix).
3. The four project values (`mobilesdk_app_id`, `api_key.current_key`,
   `project_id`, `project_number`/sender ID) supplied at build time
   via untracked Gradle properties (`firebaseApplicationId`,
   `firebaseApiKey`, `firebaseProjectId`, `firebaseSenderId`) in
   e.g. `~/.gradle/gradle.properties` on the builder — never
   committed. No `google-services.json` file is needed at build
   time (manual init); copy the values from the Firebase app
   settings if one is downloaded.
4. Enable the Firebase Cloud Messaging API (HTTP v1) in the Google
   Cloud project, and a sender holding service-account credentials
   for it (grant the FCM send role, `roles/firebasemessaging.admin`;
   verify the exact role in Cloud Console IAM at setup time).
   Credentials live on the PBX script/relay side, never in the app. Who sends on an
   incoming call is push slice 2's deliverable; until then the Google
   choice can register and wake-test but no caller can trigger it.
5. If the API key is app-restricted, register the SHA-1 of every
   signer used for distributed builds in the Firebase app settings
   (lab-debug test signer, and the owner release-keystore signer
   for ship builds per SMS-NONPLAY-RELEASE.md signing rules).

Note: steps (1)–(5) are needed only for the firebase-messaging
flavor design above. The embedded-distributor variant (verified
facts) needs **none of them** — no Firebase project, values or
service account; Steve-side work there is instead the sender: a
WebPush-capable app server holding a VAPID key pair (or an
optional own-hosted VAPID gateway such as common-proxies
webpushfcm). Which implementation ships is the slice-7 seam
decision; do not build both.

Until (1)–(3) exist, everything above project creation is verifiable:
variant compiles, defaults stay Google-free, and the settings choice
(slice 8) can list Google as "needs setup" with its test button
reporting that state plainly.
