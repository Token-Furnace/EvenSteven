<div align="center">

# EvenSteven

An independent fork of [NovaDialer](https://github.com/noizemind/NovaDialer) by noizemind and contributors. Thank you for the original app and for welcoming our upstream contributions. This project is maintained separately by WikiSteve under [GPLv3](LICENSE).

**Development build.** Linphone powers SIP today. A second engine is in development. See [Google Play readiness](PLAY-READINESS.md) before distributing.

**Unified SIM (GSM / VoLTE / VoWiFi / CDMA) + Encrypted SIP Audio/Video & Messaging Dialer for Android**

[![Version](https://img.shields.io/badge/Version-1.1.9--dev-blue)](#)
[![Android](https://img.shields.io/badge/Android-8.0%2B%20(API%2026--36)-3DDC84?logo=android&logoColor=white)](https://developer.android.com)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.0%20%2B%20Jetpack%20Compose-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![Privacy](https://img.shields.io/badge/Telemetry-Zero%20%7C%20No%20GMS-0B57D0)](#privacy--security)
[![Languages](https://img.shields.io/badge/Languages-19%20Locales%20(incl.%20RTL)-success)](#supported-languages)

*A privacy-first Material You dialer that unifies your cellular SIM cards and SIP / PBX accounts in one place — featuring strict fail-closed routing, SRTP / DTLS-SRTP / ZRTP call encryption, SIP video calls (including over embedded Tailscale `tsnet`), SIP MESSAGE texting, Pixel-style in-call UI, true OLED Pitch Black (`#000000`) theme, and zero telemetry.*

</div>

---

## Community & Support

Please report EvenSteven issues in [this repository](https://github.com/WikiSteve/EvenSteven/issues). Remove account details, phone numbers and other personal information from reports.


---

## Key Features

### Unified Telephony & Strict Routing
- **One Dialpad, All Lines:** Switch seamlessly between renamed SIM cards (*Personal*, *Work*, etc.) and multiple SIP accounts directly from the dialpad pill, or enable optional dual `Call via SIM` / `Call via SIP` buttons and `"Always ask"` line prompting.
- **4 Dialpad Skins & Full SIP URI Keyboard:** Choose between *Material Pills*, *Minimal Flat*, *Classic Circles*, and *OLED Outline*. Toggle `ABC / 123` on the dialpad to enter full `sip:` / `sips:` URIs (`user@domain`, hostnames, ports) with live URI preview — strictly blocked from ever dialing on a cellular SIM.
- **Strict Fail-Closed Routing (`CallRouter`):** Never silently falls back from SIP to SIM or from one SIM to another. If a SIP account is offline/disabled or a SIM is removed, the call is strictly blocked with a clear explanation.
- **Configurable Emergency Routing:** By default, emergency numbers (`112`, `911`, etc.) always route over cellular. For local PBX extensions, it can be toggled off with explicit confirmation — bypassing Android Telecom on SIP calls so the OS cannot hijack local PBX calls.

### Encrypted SIP Audio, Video & Messaging
- **End-to-End & Media Encryption:** Per-account media encryption selector supporting **SRTP**, **DTLS-SRTP**, and **ZRTP (E2E)** with an optional *"Require encryption"* strict mode, live lock indicator in `InCallActivity`, interactive **ZRTP SAS 4-character verification dialog**, and **SIP over TLS**.
- **SIP Video Calls (Direct & Over Tailscale):** Dedicated **Audio** and **Video** dialpad actions for SIP lines (with on-demand `CAMERA` permission), full-screen remote video + draggable/tappable local camera PiP preview, front/rear camera switching, incoming *"Answer with video"* option, mid-call audio-to-video re-INVITE upgrade/accept/decline, and Android 14/15-compliant dynamic `FOREGROUND_SERVICE_CAMERA` handling.
- **Audio Codec Manager + AMR-NB / AMR-WB:** Reorder and toggle SIP speech codecs (`Opus`, `G.722`, `AMR-WB`, `AMR`, `PCMU`, `PCMA`, `Speex`, `GSM`, `iLBC`) with mandatory `PCMU`/`PCMA` fallback protection. Includes compiled `libmsamr.so` (`msamr` + `opencore-amr` + `vo-amrwbenc`) for `arm64-v8a` and `armeabi-v7a`.
- **SIP MESSAGE (RFC 3428 / Asterisk & SIP-SMS):** Dedicated **Messages** tab backed by local SQLite, unified canonical `user@domain` threads, delivery status tracking, long-press Copy / Delete single message, and background notifications.

### Embedded Tailscale (`tsnet`), UnifiedPush / ntfy & System Tailscale Integration
- **Zero-GMS Push Wake-Up (UnifiedPush & Direct ntfy):** Wake SIP reliably for incoming calls without Google Play Services or Firebase. Choose any installed UnifiedPush distributor (*ntfy*, *Sunup*, *NextPush*, *MollySocket*) or connect directly to your own self-hosted `ntfy` server URL (SSE stream with optional encrypted Bearer token).
  - **RFC 8599 SIP Contact (`pn-prid`):** Optional `pn-provider=unifiedpush;pn-prid=<encoded-url>` URI parameters in `SIP REGISTER` for Kamailio / Flexisip / Asterisk scripts (`unifiedpush` is a custom `pn-provider` extension outside the IANA `apns`/`fcm`/`webpush` registry).
  - **FreeSWITCH / FusionPBX Note:** Leave **RFC 8599 OFF** on FreeSWITCH — FreeSWITCH currently misparses URL-valued `pn-prid` parameters and drops `;transport=tls` ([signalwire/freeswitch#3334](https://github.com/signalwire/freeswitch/issues/3334)). Store the copied UnifiedPush/ntfy endpoint on the PBX instead and wake the phone before `bridge` (see community [FreeSWITCH Lua wake-up example](https://gist.github.com/rajil/584d1cc812bc1007263bed99c7d6ef96) by `@rajil`).
- **Zero-VPN-Slot Embedded Tailscale (`tsnet`):** Connect directly to private Tailnet PBXs (`100.64.0.0/10`, `*.ts.net`) without occupying Android's `VpnService` slot.
- **Full Audio + Video + TLS Relay:** Userspace Go bridge (`tailscale-bridge`) rewrites multi-media SDP (`m=audio` and `m=video`), maintains separate RTP + RTCP relays with explicit `a=rtcp:` negotiation, preserves all SRTP/DTLS/ZRTP SDP attributes, supports transparent `SIP over TLS` tunneling, and self-heals UDP sockets across network transitions.
- **System Tailscale Auto-Detection:** Also detects the system Tailscale VPN app, disables public STUN for direct WireGuard media, and refreshes SIP registrations automatically.

### Experience & Polish
- **Google Pixel-Style In-Call Screen:** Unified Material You call UI for both cellular (`InCallService`) and SIP (`LinphoneEngine`), with proximity sensor blanking, DTMF keypad, audio route switcher, hold/swap/conference merge, **Custom Ringback tones**, and **Nothing Glyph** support.
- **Unified Recents + Fast T9 + Contact Card:** Chronological merge of cellular and SIP call logs (`All / SIM / SIP` filters, batch multi-select delete), multilingual T9 search, and rich Contact Cards.
- **OLED Pitch Black (`#000000`) + Material You:** True pitch-black surfaces with dynamic wallpaper accents.
- **16 Built-In Global VoIP Presets:** Local PBX / LAN, Tailscale PBX, Linphone.org, VoIP.ms, Telnyx, Twilio, OnSIP, Callcentric, sipgate, FRITZ!Box, OVHcloud, Zadarma, SIPNET, Mango Office, Brastel 050, plus Custom SIP.

---

## Privacy & Security

- **100% Telemetry Free:** Zero analytics, zero crash-reporting SDKs, zero ads; Tailscale `logtail` telemetry is stripped at Go compile time (`-tags=ts_omit_logtail,...`).
- **Zero GMS / Firebase:** `com.google.firebase` and `com.google.android.gms` are excluded at Gradle level; Linphone's optional Firebase service is stripped at manifest merge; `dependenciesInfo` is disabled in APK metadata.
- **Local Encrypted Credentials:** SIP passwords and optional Tailscale Auth Keys are encrypted on-device with **AndroidKeyStore (AES-256-GCM)** and `android:allowBackup="false"`.
- **Direct Connections:** Cellular calls stay inside Android Telecom; SIP traffic goes directly to your configured SIP server or private Tailnet.

---

## Supported Languages (19 Locales, Full RTL Support)

English · Русский · Українська · Беларуская · 日本語 · Español · Deutsch · Lietuvių · Latviešu · Eesti · Suomi · 简体中文 (CN / SG) · 繁體中文 (TW / HK) · עברית (RTL) · فارسی (RTL) · ئۇيغۇرچە (RTL) · العربية (RTL)

---

## Architecture Overview

```text
app/src/main/java/org/evensteven/phone/
├── routing/    CallRouter (pure JVM fail-closed router), SipTarget, AndroidEmergencyDetector
├── telecom/    EvenStevenInCallService, CellularCallManager (3-layer SIP isolation), VoipConnectionService
├── sip/        LinphoneEngine (liblinphone GPLv3, SRTP/DTLS/ZRTP, Video, Audio Codecs + libmsamr)
├── messaging/  VoipMessageRepository (SQLite), VoipMessageGateway (RFC 3428 SIP MESSAGE)
├── push/       UnifiedPushReceiver, UnifiedPushProtocol, DirectNtfyClient (SSE), PushNotificationManager
├── network/    EmbeddedTailscaleManager (tsnet), TailscaleMonitor
├── service/    UnifiedCallCoordinator, SipForegroundService, CustomRingbackManager, NothingGlyphManager
├── data/       SimRepository, SipAccountRepository (AES-256-GCM), SettingsRepository, UnifiedCallLogRepository
└── ui/         MainActivity, DialpadSheet, MessagesTab, LinesAndSettingsSheet, Pixel InCallActivity

tailscale-bridge/
└── bridge.go, sip_relay.go, sdp.go, android_netmon.go, sdp_test.go  -> app/libs/tailscale-bridge.aar
```

---

## Building from Source

Requirements: **JDK 17**, **Android SDK (API 36)**, **Android NDK r27+**, **Gradle 8.11.1**, **Go 1.27.4 & pinned `gomobile` and `gobind`** (only if rebuilding `tailscale-bridge.aar`).

```bash
# Run Go bridge unit tests
cd tailscale-bridge && go test -v ./...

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
- Embedded userspace mesh powered by **Tailscale `tsnet`** (BSD-3-Clause, `logtail` stripped).
- Combines design and telephony ideas from open-source **Fossify Phone** and **LibreDial**.
