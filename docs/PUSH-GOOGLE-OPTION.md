# Google push option — packaging verdict (push slice 6)

Owner goal (Steve, 2026-12-19): incoming calls wake the phone by the
USER'S CHOICE in settings — always-connected, UnifiedPush (any installed
distributor), own ntfy server, or **Google** where the build has it.
This doc is the release lane's packaging verdict for the Google option.
Sender-side wiring is slice 2; settings UX is slice 8; the provider
interface is slice 7 (arch-core). Evidence: independent research audit
(official Firebase/F-Droid docs fetched 2026-12-19) + a compile-proven
variant implementation on a release-lane branch.

## Shipped implementation (note, #708 / #727)

The Google push option that actually ships on main is the **`-PgooglePush`
module design** (`:feature-push-google`, push slice 7, arch-core), landed
by #727 (Refs #708), not the `-PfcmPush` flavor design documented below.
Switch semantics are value-based (#708): absent or `=false` = OFF, bare
`-PgooglePush` (empty value) or `=true` = ON (documented bare opt-in
preserved), any other value rejected at configuration, and
`fdroidWithoutAmr=true` + Google ON rejected before building (incl.
inherited `gradle.properties`). The default build contains no
`com.google.firebase` / `com.google.android.gms` artifact
(`scripts/check_dep_guard.py` proves it). Full matrix:
`docs/remote-api/google-push-research.md`.

The `-PfcmPush` flavor design documented in the remainder of this page
(slice 6) was **proposed, never merged to main, and is superseded** by the
`-PgooglePush` module design. Do not build both.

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

## Adopted packaging design (compile-proven, #727 / Refs #708)

One Gradle property, default OFF: `-PgooglePush` (value semantics).

- absent or `-PgooglePush=false` = OFF: the free/default/Play/F-Droid
  build has no `:feature-push-google`, no `com.google.firebase` /
  `com.google.android.gms` artifact, and no FCM manifest entry
  (`scripts/check_dep_guard.py` proves it).
- bare `-PgooglePush` (empty value) or `-PgooglePush=true` = ON (any case,
  `ignoreCase = true`, so `=TRUE` is ON too):
  `:feature-push-google` is included (settings.gradle.kts) and depended on
  by `:app` (app/build.gradle.kts), both gated on the same parsed
  `googlePush` val; `BuildConfig.GOOGLE_PUSH=true`. Firebase options are
  plain untracked Gradle properties
  (`-PgooglePushAppId/ApiKey/ProjectId/SenderId`, optional
  `-PgooglePushStorageBucket`); no google-services plugin, no
  `google-services.json`. Without them the provider reports
  `UNAVAILABLE_CONFIGURED`, never a fake success.
- any other value (e.g. `=banana`, `=1`) is rejected at configuration in
  both settings.gradle.kts and app/build.gradle.kts (identical parsing,
  pinned by `scripts/test_feature_flags.py`).
- `fdroidWithoutAmr=true` + Google ON (incl. inherited via
  `gradle.properties`) is rejected at configuration before building
  (F-Droid forbids bundled Firebase/GMS).

The module declares its own manifest service
(`org.evensteven.phone.googlepush.EvenStevenFirebaseMessagingService`,
`com.google.firebase.MESSAGING_EVENT`) and `:feature-push-android` owns the
receiver/wake funnel; no second wake implementation.

**Compile-proven only**: configuration and dep-guard proven on main. No
on-device FCM token registration or message delivery has been proven —
that needs Steve's Firebase project (see below) and is owed to device
tests. `docs/remote-api/google-push-research.md` carries the full build/
verification matrix and the F-Droid combo rejection.

**Not adopted**: the `-PfcmPush` flavor design (flavor `fcm`,
dimension `pushScope`, `fcmImplementation`) described in the original
slice-6 text below was never merged to main and is superseded by this
module design.

## Channel rules

| Channel | Google option |
|---|---|
| Play build | Absent (no property, no dependency, no manifest entry) — unchanged |
| F-Droid recipe build | Absent (recipe sets no push property — recipe properties are enumerated in FEATURE-MATRIX.md; bundling Firebase would be rejected from the main repo) |
| Non-Play ship builds (GitHub/lab) | Available only with `-PgooglePush` (bare/true); published asset needs the Firebase values below plus the SMS-ship signing rules in SMS-NONPLAY-RELEASE.md |
| Emulator (Google APIs image) | Compiles/runs; token registration impossible without project values (google variant). The embedded-distributor variant is not built; if adopted it would register via GMS C2DM with no project at all |

## Ship-artifact naming and coexistence

The Google variant adds no flavor dimension, so its non-Play ship
artifacts follow the standard scheme (`app-arm64-v8a-release.apk` splits,
`app-release.apk` unsigned where published), install as
`org.evensteven.phone` under the same signer rules as
SMS-NONPLAY-RELEASE.md, and combine with the SMS flavor dimensions
(`smsRoleProof...`). There is no `fcm` flavor and no `smsRoleProofFcm`
variant. When combined with `-PsmsProofShip=true` the reserved SMS
offsets `B*10+5/+6/+7` (RELEASING.md section 1) apply.
**No versionCode offset is reserved for Google push today**: Google and
non-Google ship assets at the same version would carry identical codes
with different bits, so do not publish both variants of one version —
bump the version, or reserve offsets first.

## Exactly what Steve must create

1. A Firebase project (console.firebase.google.com). No Play Store
   publishing is involved.
2. An Android app in that project, package `org.evensteven.phone`
   (plus `org.evensteven.phone.smsroleproof` only if FCM must run in
   debug SMS-proof builds, which carry that suffix).
3. The five project values supplied at build time via untracked Gradle
   properties (`-PgooglePushAppId`, `-PgooglePushApiKey`,
   `-PgooglePushProjectId`, `-PgooglePushSenderId`, optional
   `-PgooglePushStorageBucket`) in e.g. `~/.gradle/gradle.properties`
   on the builder — never committed. No `google-services.json` file is
   needed at build time (manual init); copy the values from the Firebase
   app settings if one is downloaded.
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

Note: steps (1)–(5) are needed only for the shipped Google (`-PgooglePush`)
variant above. The embedded-distributor variant (verified facts, slice 6A
audit) needs **none of them** — no Firebase project, values or
service account; Steve-side work there is instead the sender: a
WebPush-capable app server holding a VAPID key pair (or an
optional own-hosted VAPID gateway such as common-proxies
webpushfcm). The embedded-distributor variant is **not built into
EvenSteven today**; it would need its own compile proof + seam decision.
Do not build both.

Until (1)–(5) exist, everything above project creation is verifiable:
configuration and dep-guard proven on main, defaults stay Google-free,
and the settings choice (slice 8) can list Google as "needs setup" with
its test button reporting that state plainly. On-device FCM token
registration / wake / delivery remain owed to device tests.
