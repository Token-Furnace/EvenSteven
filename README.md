# EvenSteven

**One Android dialer. Two SIP engines. The same call tests for both.**

EvenSteven is building a way to switch between **Linphone** and **baresip** without changing how you dial, choose a line, answer a call or use your contacts. The first goal is to build the same app with either engine and compare real calls on the same phones.

EvenSteven is an independent fork of [NovaDialer](https://github.com/noizemind/NovaDialer). Thank you to **noizemind and the NovaDialer contributors** for the unified SIM and SIP dialer this project builds on, and for welcoming our upstream work. WikiSteve maintains this fork under [GPLv3](LICENSE).

## Install only what you use

Our target is a small dialer for contacts and cellular calls. Call screening and
carrier messaging belong in the base app, subject to Android roles. A user who
only wants SIM calling should never have to install a SIP engine or VPN.

The planned Google Play build will use [on-demand feature delivery](https://developer.android.com/guide/playcore/feature-delivery/on-demand)
for Linphone, baresip, embedded Tailscale, advanced recording and optional codecs.
Each feature stays in the same app. Settings should show download size, progress,
cancellation and recovery. Enable the feature only after installation and a
successful startup check. A missing required module must leave that route
unavailable. Never place the call on another route without user approval.

**Today** Linphone and the Tailscale bridge still ship in the `:app` APK
(standard and F-Droid-recipe builds; not in the standalone `:shell`). There is
no module downloader yet. Disabling a feature should stop its work. Native
libraries may remain mapped until process exit. Direct APK and F-Droid builds
must work without Google Play services.

### Which build ships what

F-Droid is not a separate Gradle variant: it is the same `:app` module built
by the recipe in `fdroid/org.evensteven.phone.yml`. The recipe is currently
disabled (`disable: Awaiting first EvenSteven release`) and its full source
build is still unproven in F-Droid's build environment (see "Automated
release checks" below); CI only smoke-tests the no-AMR property on the
standard SDK build. The matrix below describes what each variant in the
tree ships today:

| Feature | Standard `:app` (full direct build) | F-Droid `:app` (recipe build) | Standalone `:shell` (cellular base, no engines) |
|---|---|---|---|
| Linphone engine | Bundled (Maven SDK) | Bundled, built from source by the recipe | None |
| AMR codec | `libmsamr.so` vendored for arm64-v8a/armeabi-v7a, but SDK 5.4.129 does not register it, so AMR/AMR-WB are not offered | Removed in recipe prebuild | None |
| G.729 codec | Required (`libmsbcg729.so`, from pinned bcg729 source) | Built into the source-built SDK | None |
| Tailscale bridge | Bundled (local AAR) | Built from source in the recipe build | None |
| Push (UnifiedPush/ntfy) | UnifiedPush distributor + direct ntfy | Same as standard `:app` | None |
| Firebase/GMS | Excluded (Gradle + manifest) | Excluded; also stripped from source Linphone | Absent |
| SMS/carrier | Cellular calls via Telecom; carrier-SMS modules only in the debug `smsRoleProof` flavor | Same as standard `:app` | None shipped (designated base module only) |
| Screening | Opt-in `CALL_SCREENING` role + in-app policy settings (see below) | Same as standard `:app` | Not included (`-PshellOnly` excludes it) |

Evidence: Linphone `org.linphone:linphone-sdk-android:5.4.129`
(`gradle/libs.versions.toml`, `app/build.gradle.kts`, Maven repository in
`settings.gradle.kts`); F-Droid recipe pins commit
`c266ecae7431416f1d52123d28fe2e7364b8737b`, builds Linphone from source and
redirects its Maven repository to `mavenLocal()`, removes `libmsamr.so`,
strips Firebase from the source Linphone tree, and builds the Tailscale
bridge via `scripts/build-tailscale-bridge.sh`
(`fdroid/org.evensteven.phone.yml`); `libmsamr.so` is packaged (and
required by the pre-build gate) in the standard variant but is not registered
by SDK 5.4.129, so AMR/AMR-WB are not offered there; the F-Droid recipe
removes it and sets `fdroidWithoutAmr`, and the settings filter hides AMR in
that variant too, and `libgojni.so`/`liblinphone.so` are required in both
(`scripts/check-distribution.sh`); Firebase/GMS groups
excluded in `app/build.gradle.kts` and the Firebase service removed at
manifest merge (`app/src/main/AndroidManifest.xml`); push contracts live in
`:feature-push` and the Android adapter (`UnifiedPushProtocol`, receiver,
raise service and notification manager) in `:feature-push-android`; carrier
SMS modules are linked only by the debug-only `smsRoleProof` flavor
(`app/build.gradle.kts`); the shell closure is
`:shell` -> `:shell-ui` -> `:shell-settings` with no permissions, roles or
services in its manifest (`shell/build.gradle.kts`,
`shell/src/main/AndroidManifest.xml`, `scripts/check_shell.py`), and
`-PshellOnly` drops `:app`, `:feature-api`, `:screening-core`, `:data`,
`:sip-api`, `:telecom-sim`, `:feature-push-android`, `:engine-baresip` and
`:sms-*` in `settings.gradle.kts` (`:feature-push-google` likewise, when the
`-PgooglePush` switch is ON: bare/empty or `=true`, any case; absent or
`=false` = OFF).

Dependency direction: `:app` -> `:screening-core` -> `:feature-api` (and
`:app` -> `:feature-api` directly); the `:sms-*` modules also declare
`api(project(":feature-api"))`; `:shell` is independent of `:feature-api`;
`:data` -> `:feature-push` (settings encoding consumes the push contracts:
`PushConfigHelper`, `PushMode`, `PushWakeChoice`).
`:app` -> `:engine-baresip` and `:app` -> `:engine-linphone`, both behind
`if (!engineFree)` (implementation; the baresip ServiceLoader provider
registered fail-closed in `engineFull`, the Linphone provider in the
`:engine-linphone` module), and `:engine-baresip` -> `:core-model`,
`:sip-api`, `:core-routing` (pure JVM: no Android, Linphone SDK or native
loading inside the module); both directions, the guarded wiring and the
baresip opt-in native staging are documented in
[docs/ENGINE-BARESIP.md](docs/ENGINE-BARESIP.md), and the Linphone module's
direction both ways in [docs/ENGINE-LINPHONE.md](docs/ENGINE-LINPHONE.md).

The engine-free variant flips that direction. `-PengineFree` (presence, like
`-PshellOnly`) excludes `:engine-linphone` and `:engine-baresip`
(`settings.gradle.kts`, behind the engineFree-absence guard) plus the engine
app sources (`src/engineFull*`, `src/engineFullTest`, added only
`if (!engineFree)`), so an engine-free `:app` depends on `:feature-api` ports
only; SIP surfaces report the localized unavailable error while cellular
calling, the dial pad, contacts and settings keep working. Prerequisites, all
merged: the variant itself
[#549](https://github.com/WikiSteve/EvenSteven/pull/549), the boundary checker
`scripts/check_engine_free.py`
([#1184](https://github.com/WikiSteve/EvenSteven/pull/1184)), the packaged
check `scripts/check_engine_free_apk.py` and its CI leg (this PR).

The #13 feature-manager slices landed in
[#167](https://github.com/WikiSteve/EvenSteven/pull/167),
[#230](https://github.com/WikiSteve/EvenSteven/pull/230),
[#275](https://github.com/WikiSteve/EvenSteven/pull/275),
[#352](https://github.com/WikiSteve/EvenSteven/pull/352),
[#434](https://github.com/WikiSteve/EvenSteven/pull/434) and
[#451](https://github.com/WikiSteve/EvenSteven/pull/451). Feature records
stay with the same application ID — normally in app-private persisted
storage, with an in-memory fallback only if durable initialization
fails — so user data and the one-app upgrade path are unchanged by
feature disable/enable cycles.

### Call screening (incoming cellular and SIP calls)

Everything is off by default and decided on the phone; only numbers you block
yourself are blocked even while screening is off. For cellular calls
Settings offers the independent Android `CALL_SCREENING` role (explicit
opt-in; granting it leaves the default Phone, SMS and dialer roles
unchanged). SIP calls need no role. Policy: screen incoming calls,
contacts-only (cellular only, silently rejects unsaved callers), reject
withheld numbers, countries that may ring, one-ring scam codes, plus
per-number block/allow lists (mutually exclusive; removing an entry reverses it).
Evaluation order: 48 hours after an emergency call everything rings >
withheld-number rule > explicit block > explicit allow or a number you dialled
in the last 7 days > saved contact >
the remaining rules (contacts-only, scam codes, countries) > allow.
A withheld call carries no number to match, so the block/allow lists do not
apply to it. +1 numbers are told apart by area code; toll-free and unknown
codes ring. The scam codes are the ten area codes in the
[US FTC warning](https://consumer.ftc.gov/consumer-alerts/2014/02/one-ring-cell-phone-scam-can-ding-your-wallet).
Uncertainty fails open: missing role/contacts/caller details, a stale or
revoked role, or a reached deadline lets the call ring instead of rejecting
it. A blocked SIP call is answered 486, so other phones on the same number keep
ringing. Blocked calls stay in Recents with the reason. Outgoing calls are not screened.

## Disclosures for this release

- **ScamCallCheck:** per-line consent + master screening on; automatic lookup sends caller digits only (GET scamcallcheck.com/api/number/{digits}) on eligible incoming calls; no name/message body/timestamp/line ID; the lookup request carries the device platform default User-Agent (Android version and phone model) and the device's source IP reaches scamcallcheck.com. Manual report (call or SMS) opens scamcallcheck.com/number/{digits}#report in browser only after confirm; CANCEL opens no report page and sends nothing for the report — but note an automatic lookup may already have occurred during the call if consent was on.
- **Spam-list publishers:** lists are downloaded/refreshed FROM publishers at fixed HTTPS URLs (see `app/src/main/java/org/evensteven/phone/spamlist/SpamListCatalog.kt:29`); matching happens locally on-device; your calls/messages are not sent to publishers for matching.
- **Blocked texts:** texts from blocked senders are kept in EvenSteven's private Blocked folder/storage, NOT the normal inbox/shared SMS store.

For call history (#15): `:app` -> `:data` -> `:core-model`, where
`:data` is a pure-JVM module holding the Android-free `HistorySnapshot`
publication policy, the system/SIP row mapping (`SystemCallLogMapper`)
and the label/contact join (`CallHistoryJoin`); `:core-model` holds
`UnifiedCallRecord`. Settings, accounts and the SQLite/Cursor adapters
stay in `:app` behind their existing storage contracts. `:core-model` is the
pure-JVM shared-models module consumed by `:app`, `:core-routing`,
`:core-messaging`, and `:data` (see `docs/CORE-MODEL.md`).
The #15 slices landed in
[#211](https://github.com/WikiSteve/EvenSteven/pull/211),
[#303](https://github.com/WikiSteve/EvenSteven/pull/303)
(train #371), [#387](https://github.com/WikiSteve/EvenSteven/pull/387),
[#390](https://github.com/WikiSteve/EvenSteven/pull/390) and
[#410](https://github.com/WikiSteve/EvenSteven/pull/410).
Bundled-vs-omitted capability reporting is implemented at runtime
through `BundledFeatures` (#137/#275): the Gradle flags
(`fdroidWithoutAmr`, `smsRoleProof`, `shellOnly`, `engineFree`) still decide what the
build contains, and the feature manager reports that build-time presence
without downloading modules — real on-demand delivery remains #23.
`-PengineFree` (presence, like `-PshellOnly`) drops `:engine-baresip`, the
Linphone SDK and the engine adapter sources: SIP surfaces report the
localized unavailable error, while cellular calling, the dial pad, contacts
and settings keep working. The default build is unchanged.

## How the engines fit together

```mermaid
flowchart TD
    A["EvenSteven · dial pad, contacts and call controls"]
    A --> B["Android Telecom · SIM calls"]
    A --> C["SipEngine · shared Kotlin API"]
    A -.-> D["SIM screening and SMS · planned"]
    C --> E["LinphoneEngine · current"]
    C -.-> F["BaresipSipEngine · in :engine-baresip"]
    E -.-> G["Shared transport policy · SOCKS5 for SIP TLS, TURN for SRTP"]
    F -.-> G
    G -.-> H["Same device and call tests for both engines"]
```

Solid lines show the current implementation. Dashed lines show planned integration. **Linphone is the wired engine today; the BARESIP factory is registered fail-closed** (its native library is build-staged; unavailable builds surface an explicit error and never fall back). SIM calls stay with Android Telecom. Carrier SMS is separate from the SIP messaging already in the app.

| Milestone | What counts as done |
|---|---|
| [Shared SIP API](sip-api/src/main/kotlin/org/evensteven/phone/sip/SipEngine.kt) | The [call coordinator](app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt) uses one contract for accounts, calls, media, messaging and events. The current implementation is [LinphoneEngine](engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt). |
| Second engine | The [baresip adapter](engine-baresip/src/main/kotlin/org/evensteven/phone/sip/baresip/BaresipSipEngine.kt) implements the same API in JVM tests. Its native binding is build-staged (pinned baresip 4.14.0, #419), so an absent engine choice keeps Linphone as the default today; selecting BARESIP without the staged native library fails closed at initialize (account status `RegistrationState.ERROR`, "initialize failed: -4301") instead of falling back to Linphone; the localized engine-unavailable error is shown only when no BARESIP factory is bundled (engineFree builds). Unsupported features must be explicit. Never silently switch accounts, engines or routes. |
| Shared routing | Prove authenticated SOCKS5 carries SIP over TLS and the selected TURN relay carries two-way SRTP **on the same call**. Reject direct fallback when that route is required. |
| Side-by-side results | Run each build in turn on the same devices. Publish results tied to exact builds for incoming and outgoing calls, idle ringing, Bluetooth, keypad tones, caller identity, recording, three-way audio and cleanup. |

The #16 slices landed in
[#351](https://github.com/WikiSteve/EvenSteven/pull/351),
[#378](https://github.com/WikiSteve/EvenSteven/pull/378),
[#393](https://github.com/WikiSteve/EvenSteven/pull/393),
[#399](https://github.com/WikiSteve/EvenSteven/pull/399),
[#402](https://github.com/WikiSteve/EvenSteven/pull/402),
[#405](https://github.com/WikiSteve/EvenSteven/pull/405),
[#373](https://github.com/WikiSteve/EvenSteven/pull/373) and
[#234](https://github.com/WikiSteve/EvenSteven/pull/234);
the `:engine-baresip` moves landed in
[#400](https://github.com/WikiSteve/EvenSteven/pull/400),
[#418](https://github.com/WikiSteve/EvenSteven/pull/418) and
[#793](https://github.com/WikiSteve/EvenSteven/pull/793) (issue #21 extraction complete; issue stays open for the device upgrade proof).
Prerequisite PRs for the extraction (all merged, verified with
`gh pr view --json title,state,mergedAt`): the engine-free build variant
[#549](https://github.com/WikiSteve/EvenSteven/pull/549), the baresip boundary
token and docs gap [#469](https://github.com/WikiSteve/EvenSteven/pull/469)
and the sip-api callback ordering/ownership contract
[#478](https://github.com/WikiSteve/EvenSteven/pull/478); the sip-api slices
#399/#402/#405 linked above are the rest — see
[docs/ENGINE-BARESIP.md](docs/ENGINE-BARESIP.md).

**Development status** · [Android CI](https://github.com/WikiSteve/EvenSteven/actions/workflows/android-ci.yml) · [Google Play readiness](PLAY-READINESS.md) · [Report an issue](https://github.com/WikiSteve/EvenSteven/issues)

Please remove account details, phone numbers and private logs before filing issues.

## Current Linphone build

### Unified Telephony & Strict Routing
- **One Dialpad, All Lines:** Switch seamlessly between renamed SIM cards (*Personal*, *Work*, etc.) and multiple SIP accounts directly from the dialpad pill, or enable optional dual `Call via SIM` / `Call via SIP` buttons and `"Always ask"` line prompting.
- **4 Dialpad Skins & Full SIP URI Keyboard:** Choose between *Material Pills*, *Minimal Flat*, *Classic Circles*, and *OLED Outline*. Toggle `ABC / 123` on the dialpad to enter full `sip:` / `sips:` URIs (`user@domain`, hostnames, ports) with live URI preview — strictly blocked from ever dialing on a cellular SIM.
- **Strict Fail-Closed Routing (`CallRouter`):** Never silently falls back from SIP to SIM or from one SIM to another. If a SIP account is offline/disabled or a SIM is removed, the call is strictly blocked with a clear explanation.
- **Configurable Emergency Routing:** By default, emergency numbers (`112`, `911`, etc.) always route over cellular. For local PBX extensions, it can be toggled off with explicit confirmation — bypassing Android Telecom on SIP calls so the OS cannot hijack local PBX calls.

### Encrypted SIP Audio, Video & Messaging
- **End-to-End & Media Encryption:** Per-account media encryption selector supporting **SRTP**, **DTLS-SRTP**, and **ZRTP (E2E)** with an optional *"Require encryption"* strict mode, live lock indicator in `InCallActivity`, interactive **ZRTP SAS 4-character verification dialog**, and **SIP over TLS**.
- **SIP Video Calls (Direct & Over Tailscale):** Dedicated **Audio** and **Video** dialpad actions for SIP lines (with on-demand `CAMERA` permission), full-screen remote video + draggable/tappable local camera PiP preview, front/rear camera switching, incoming *"Answer with video"* option, mid-call audio-to-video re-INVITE upgrade/accept/decline, and Android 14/15-compliant dynamic `FOREGROUND_SERVICE_CAMERA` handling.
- **Audio Codec Manager:** Reorder and toggle the SIP speech codecs the
  Linphone core actually registers (`Opus`, `G.722`, `G.729`, `GSM`, `PCMU`,
  `PCMA`, `Speex` on shipped builds) with mandatory `PCMU`/`PCMA` fallback
  protection. `libmsamr.so` (`msamr` + `opencore-amr` + `vo-amrwbenc`) is
  vendored for `arm64-v8a`/`armeabi-v7a`, but SDK 5.4.129 does not register
  it (there is no public plugin-load API), so AMR/AMR-WB are not offered;
  the settings list is filtered per ABI/variant, and the AMR-enable block
  stays dormant until a build registers the plugin. `G.729` comes from
  `libmsbcg729.so` (see the variant matrix above).
- **SIP MESSAGE (RFC 3428 / Asterisk & SIP-SMS):** Dedicated **Messages** tab backed by local SQLite, unified canonical `user@domain` threads, delivery status tracking, long-press Copy / Delete single message, and background notifications.

### Embedded Tailscale (`tsnet`), UnifiedPush / ntfy & System Tailscale Integration
- **Zero-GMS Push Wake-Up (UnifiedPush & Direct ntfy):** Wake SIP reliably for incoming calls without Google Play Services or Firebase. Choose any installed UnifiedPush distributor (*ntfy*, *Sunup*, *NextPush*, *Prism*) or connect directly to your own self-hosted `ntfy` server URL (SSE stream with optional encrypted Bearer token). The push wake-up stack landed in [#331](https://github.com/WikiSteve/EvenSteven/pull/331), [#360](https://github.com/WikiSteve/EvenSteven/pull/360), [#454](https://github.com/WikiSteve/EvenSteven/pull/454), [#552](https://github.com/WikiSteve/EvenSteven/pull/552), [#562](https://github.com/WikiSteve/EvenSteven/pull/562), [#597](https://github.com/WikiSteve/EvenSteven/pull/597), [#670](https://github.com/WikiSteve/EvenSteven/pull/670), [#726](https://github.com/WikiSteve/EvenSteven/pull/726) and [#753](https://github.com/WikiSteve/EvenSteven/pull/753).
  - **RFC 8599 SIP Contact (`pn-prid`):** Optional `pn-provider=unifiedpush;pn-prid=<encoded-url>` URI parameters in `SIP REGISTER` for Kamailio / Flexisip / Asterisk scripts (`unifiedpush` is a custom `pn-provider` extension outside the IANA `apns`/`fcm`/`webpush` registry).
  - **FreeSWITCH / FusionPBX Note:** Leave **RFC 8599 OFF** on FreeSWITCH — FreeSWITCH currently misparses URL-valued `pn-prid` parameters and drops `;transport=tls` ([signalwire/freeswitch#3334](https://github.com/signalwire/freeswitch/issues/3334)). Store the copied UnifiedPush/ntfy endpoint on the PBX instead and wake the phone before `bridge` (see community [FreeSWITCH Lua wake-up example](https://gist.github.com/rajil/584d1cc812bc1007263bed99c7d6ef96) by `@rajil`).
- **Zero-VPN-Slot Embedded Tailscale (`tsnet`):** Connect directly to private Tailnet PBXs (`100.64.0.0/10`, `*.ts.net`) without occupying Android's `VpnService` slot.
- **Full Audio + Video + TLS Relay:** Userspace Go bridge (`tailscale-bridge`) rewrites multi-media SDP (`m=audio` and `m=video`), maintains separate RTP + RTCP relays with explicit `a=rtcp:` negotiation, preserves all SRTP/DTLS/ZRTP SDP attributes, supports transparent `SIP over TLS` tunneling, and self-heals UDP sockets across network transitions.
- **System Tailscale Auto-Detection:** Also detects the system Tailscale VPN app, disables public STUN for direct WireGuard media, and refreshes SIP registrations automatically.

### Experience & Polish
- **Google Pixel-Style In-Call Screen:** Unified Material You call UI for both cellular (`InCallService`) and SIP (`LinphoneEngine`), with proximity sensor blanking, DTMF keypad, audio route switcher, hold/swap/conference merge, **Custom Ringback tones**, and **Nothing Glyph** support.
- **Unified Recents + Fast T9 + Contact Card:** Chronological merge of cellular and SIP call logs (`All / SIM / SIP` filters, batch multi-select delete), multilingual T9 search, and rich Contact Cards.
- **OLED Pitch Black (`#000000`) + Material You:** True pitch-black surfaces with dynamic wallpaper accents.
- **16 built-in VoIP presets plus Custom SIP** Local PBX / LAN, Tailscale PBX, Q-PBX, Linphone.org, VoIP.ms, Telnyx, Twilio, OnSIP, Callcentric, sipgate, FRITZ!Box, OVHcloud, Zadarma, SIPNET, Mango Office, Brastel 050.

---

## Privacy & Security

- **100% Telemetry Free:** Zero analytics, zero crash-reporting SDKs, zero ads; Tailscale `logtail` telemetry is stripped at Go compile time (`-tags=ts_omit_logtail,...`).
- **Zero GMS / Firebase:** `com.google.firebase` and `com.google.android.gms` are excluded at Gradle level; Linphone's optional Firebase service is stripped at manifest merge; `dependenciesInfo` is disabled in APK metadata.
- **Local Encrypted Credentials:** SIP passwords and optional Tailscale Auth Keys are encrypted on-device with **AndroidKeyStore (AES-256-GCM)** and `android:allowBackup="false"`.
- **Direct Connections:** Cellular calls stay inside Android Telecom; SIP traffic goes directly to your configured SIP server or private Tailnet.

---

## Languages

English is the default when Android finds no supported language in your preferences. Use Android’s app language settings where available to choose another language.

The other 18 locales, listed by language tag, are العربية (ar), Беларуская (be), Deutsch (de), Español (es), Eesti (et), فارسی (fa), Suomi (fi), עברית (he), 日本語 (ja), Lietuvių (lt), Latviešu (lv), Русский (ru), ئۇيغۇرچە (ug), Українська (uk), 简体中文 (zh-CN), 繁體中文 (zh-HK), 简体中文 (zh-SG) and 繁體中文 (zh-TW).

---

## Source map

```text
app/src/main/java/org/evensteven/phone/
├── routing/    AndroidEmergencyDetector (app-side adapter implementing core-routing's EmergencyNumberDetector)
├── (module)    :core-routing — CallRouter (pure JVM fail-closed router), SipTarget, RoutingPolicyEngine; see docs/CORE-ROUTING.md
├── telecom/    EvenStevenInCallService, CellularCallManager (3-layer SIP isolation), VoipConnectionService
├── sip/        SipEngine, LinphoneEngine -> :engine-linphone (liblinphone GPLv3, SRTP/DTLS/ZRTP, Video, Audio Codecs + libmsamr)
├── messaging/  VoipMessageRepository (SQLite), VoipMessageGateway (RFC 3428 SIP MESSAGE)
├── push/       PushAppAdapters (PushNotificationManager, receiver/service/protocol live in :feature-push-android)
├── network/    EmbeddedTailscaleManager (tsnet), TailscaleMonitor
├── service/    UnifiedCallCoordinator, SipForegroundService, CustomRingbackManager, NothingGlyphManager
├── data/       SimRepository, SipAccountRepository (AES-256-GCM), SettingsRepository, UnifiedCallLogRepository
└── ui/         MainActivity, DialpadSheet, MessagesTab, LinesAndSettingsSheet, Pixel InCallActivity

tailscale-bridge/
└── bridge.go, sip_relay.go, sdp.go, android_netmon.go, sdp_test.go  -> app/libs/tailscale-bridge.aar
```

---

## Building from Source

Requirements: **JDK 17**, **Android SDK (API 36)**, **Android NDK r27+**, **Gradle 8.14.9**, **Go 1.27.4 & pinned `gomobile` and `gobind`** (required on a clean checkout).

```bash
# Build the required AAR before Gradle (also runs Go tests)
bash scripts/build-tailscale-bridge.sh

# Run Android unit, fuzz, concurrency & 19-locale verification tests
gradle testDebugUnitTest

# Build Debug APK
gradle assembleDebug

# Build R8-minified Release APK
gradle assembleRelease
```

---

## Credits & Open-Source Stack

- Built with **Kotlin**, **Jetpack Compose (Material 3)**, **AndroidX**, and **Android Telecom**.
- SIP/RTP/Video powered by **Linphone SDK (`liblinphone`, GPLv3)** + Belledonne **`msamr`** (`opencore-amr` & `vo-amrwbenc`, Apache 2.0 / GPLv2+).
- G.729 by Belledonne **`bcg729`** (GPLv3).
- Live captions (published builds, off by default) use **[Moonshine](https://github.com/moonshine-ai/moonshine)** speech-to-text, code and English streaming model (MIT, Copyright (c) 2025 Useful Sensors, Inc., dba Moonshine AI), on **ONNX Runtime** (MIT, Copyright (c) Microsoft Corporation). The library also contains Silero VAD (MIT) and data from pyannote speaker-diarization-community-1 ([CC BY 4.0](https://creativecommons.org/licenses/by/4.0/), converted to C++). Notices for these and the other third-party components we identified ship in APKs built with the engine: [`moonshine-engine.txt`](app/src/moonshineFull/assets/licenses/moonshine-engine.txt).
- Embedded userspace mesh powered by **Tailscale `tsnet`** (BSD-3-Clause, `logtail` stripped).
- Combines design and telephony ideas from open-source **Fossify Phone** and **LibreDial**.

## Automated release checks

Android CI runs on pull requests to main or master, pushes to those branches,
version tags, manual dispatch and a weekly schedule. A tag must equal the
Android version name prefixed with `v`. Download the unsigned distribution
artifact from a successful run and run `sha256sum -c SHA256SUMS` inside it.
It contains the standard APK and AAB, a no-AMR smoke APK and the checkout commit.
Signing and publication are separate release decisions; the release process,
versioning and checklist are in [docs/RELEASING.md](docs/RELEASING.md).

To reproduce the draft metadata lint, install fdroidserver 2.4.6 in a virtual
environment and run `bash scripts/lint-fdroid.sh`. The category names are a
snapshot from [fdroiddata](https://gitlab.com/fdroid/fdroiddata/-/blob/master/config/categories.yml).
The no-AMR smoke build uses the normal SDK dependency and exercises the Gradle
property and packaged libraries. The disabled recipe still needs its full
source build in F-Droid's build environment before submission.
