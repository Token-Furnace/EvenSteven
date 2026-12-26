# EvenSteven — data-flow inventory (draft, issue #4)

Draft for maintainer review. This inventory was derived only from the source
tree in this copy (pinned at `f3fc9ad320f357fc458c59e31f84320ed2750746`); it is
not a merged-manifest or on-device capture. Every row carries a file:line or
manifest citation. Rows that the tree cannot answer are marked **UNKNOWN**
with what would resolve them (see §9). Nothing here invents an endpoint.

## Method and counts

- Permissions: every `android.permission.*` string in
  `app/src/main/AndroidManifest.xml`. **31** `<uses-permission>` entries
  (lines 6–59), plus **8** service-binding `android:permission=` strings
  (lines 141, 174, 180, 201, 214, 290, 300, 357) = **38** distinct verbatim strings, all listed in §1.
- HTTP(S) hosts: case-insensitive regex
  `https?://([A-Za-z0-9.\-]+)(?::\d+)?` over text files in `app/src/main`
  plus `scripts/*.sh` (the method encoded in
  `scripts/test_data_flow_inventory.py`). That finds **18** hosts:
  `creativecommons.org` (licence page of one suggested spam list; opens in the
  browser when the user taps it, the app sends nothing there),
  `curl.se`, `developer.android.com` (documentation links in a code comment,
  never contacted), `github.com`
  (also the caption model, §2, redirected to `release-assets.githubusercontent.com`), `huggingface.co` (licence notice of the Nemotron model, never contacted), `listahu.org`, `raw.githubusercontent.com` (both only
  for spam lists the user adds, #958), `letsencrypt.org`, `ntfy.example.com`, `ntfy.sh`,
  `phoneblock.net` (§2 PhoneBlock key check; contacted only when the user pastes their own key and taps Check), `repo1.maven.org` (developer build-script download of the pinned QNN runtime AAR, never by the app), `reports.aitokenfurnace.com` (§2),
  `schemas.android.com`, `softwarecenter.qualcomm.com` (developer build-script Qualcomm header download, never by the app), `voip.ms`, `www.apache.org` (Apache licence text of the shipped sherpa notice, never contacted), `www.aitokenfurnace.com` (public
  privacy policy + contact form, owner decision 2026-12-18). (The `https://host[:port]` format literal moved to
  `:feature-push` with `PushModels.kt` in #19 slice 2, outside this scan
  scope; see the §2 `host` row. `unifiedpush.org` moved with
  `RaiseToForegroundService.kt` to `:feature-push-android` in #19 slice 2,
  also outside the `app/src/main` scan scope; see the §2 row.)
  `scripts/*.sh` contributes
  `github.com`, only inside developer build-script clone URLs
  (`scripts/build-baresip.sh:65-67`, fetched by `clone_pinned` at build time,
  never by the app at runtime), plus the pinned-artifact downloads of
  `scripts/build-sherpa-qnn.sh` (`repo1.maven.org`, `softwarecenter.qualcomm.com`,
  fetched at build time by the release wiring, never by the app). A supplemental crude scan that also reads binary `.so` files
  finds one more string, `android.googlesource.com`, in
  `libmsamr.so`; it is listed in §2 as a non-source-text finding, not a
  contacted endpoint.
- Storage: `SharedPreferences` / SQLite / `filesDir` names taken from code
  (§3). A grep for `datastore|androidx.room|@Database|@Entity` over
  `app/src/main/java` returns no matches.
- Analytics/crash: searched `app/src/main`, `app/build.gradle.kts`, and
  `gradle/libs.versions.toml` for analytics/crash/Firebase/GMS identifiers
  (§6).

## 1. Permissions, grouped by purpose

Leaves = leaves the device when the feature is used. "Local" means the
permission's data is read/used on-device (it may still be sent onward by a
call, see §2–§5).

| Group | Permission (verbatim) | Purpose in this tree | Leaves device? | Citation |
|---|---|---|---|---|
| Network and connectivity | `android.permission.INTERNET` | SIP/RTP, direct-ntfy SSE, embedded Tailscale sockets | Yes — to user-configured SIP server, ntfy server, STUN, tailnet peers (§2) | `app/src/main/AndroidManifest.xml:6`; `feature-push/src/main/kotlin/org/evensteven/phone/push/DirectNtfyClient.kt:61` |
| Network and connectivity | `android.permission.ACCESS_NETWORK_STATE` | Network-recovery callback; refresh SIP registrations when a network appears | No (local state) | `app/src/main/AndroidManifest.xml:7`; `app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt:166-175` |
| Network and connectivity | `android.permission.ACCESS_WIFI_STATE` | Hold a Wi-Fi lock during SIP calls | No | `app/src/main/AndroidManifest.xml:8`; `app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt:141-153` |
| Microphone, audio and Bluetooth | `android.permission.RECORD_AUDIO` | Microphone capture for calls; requested at first need — call placement (#1105), never at startup | Yes — call audio to the other party/provider (§5) | `app/src/main/AndroidManifest.xml:9`; `ui/src/main/java/org/evensteven/phone/ui/MainPermissionDecisions.kt`; `app/src/main/java/org/evensteven/phone/ui/MainActivity.kt`; `engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt:1645` |
| Microphone, audio and Bluetooth | `android.permission.MODIFY_AUDIO_SETTINGS` | Audio routing/mode for calls (via the SIP engine) | No | `app/src/main/AndroidManifest.xml:11` |
| Microphone, audio and Bluetooth | `android.permission.BLUETOOTH_CONNECT` | Connect Bluetooth audio devices; requested on Android 12+ | No (device stays with the headset/Android audio stack) | `app/src/main/AndroidManifest.xml:12`; `ui/src/main/java/org/evensteven/phone/ui/MainPermissionDecisions.kt:15-17`; `engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt:1828-1845`; `SipAudioDevicePolicy.kt:28-39` |
| Camera and video | `android.permission.CAMERA` | Camera capture for outgoing/accepted video calls; requested on demand only | Yes — video to the other party when video is sent | `app/src/main/AndroidManifest.xml:10`; `ui/src/main/java/org/evensteven/phone/ui/MainPermissionDecisions.kt:48-49`; `engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt:1242`, `:1269`, `:1282-1296` |
| Phone, SIM and telephony | `android.permission.READ_PHONE_STATE` | Read call-capable SIM/phone accounts and subscription slot/label so the right line can be shown/used | No (labels/handles stay on-device) | `app/src/main/AndroidManifest.xml:26`; `app/src/main/java/org/evensteven/phone/data/SimDiscovery.kt:44-64`; `app/src/main/java/org/evensteven/phone/data/SimRepository.kt:38` |
| Phone, SIM and telephony | `android.permission.CALL_PHONE` | Place cellular calls via Telecom | Yes — dialled number goes to Android/carrier when a cellular call is placed | `app/src/main/AndroidManifest.xml:27`; `app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt:298` |
| Phone, SIM and telephony | `android.permission.ANSWER_PHONE_CALLS` | Answer cellular calls as default phone app | No (call media handled by Android/carrier) | `app/src/main/AndroidManifest.xml:30`; `ui/src/main/java/org/evensteven/phone/ui/MainPermissionDecisions.kt:11` |
| Phone, SIM and telephony | `android.permission.MANAGE_OWN_CALLS` | Self-managed VoIP `ConnectionService` for SIP calls (separate from cellular) | No (signalling/media leave via §2 SIP rows) | `app/src/main/AndroidManifest.xml:33`; `app/src/main/AndroidManifest.xml:157-164` |
| Contacts and call log | `android.permission.READ_CONTACTS` | Contact names/numbers/photos for search, caller ID, favourites | No — read from the on-device contacts provider; names may appear in call UI/notifications locally | `app/src/main/AndroidManifest.xml:25`; `app/src/main/java/org/evensteven/phone/ui/ContactsTab.kt:150-188`; `app/src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt:671`, `:737-748` |
| Contacts and call log | `android.permission.READ_CALL_LOG` | Read Android system call history (only exercised as default phone app) | No | `app/src/main/AndroidManifest.xml:28`; `app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt:469`; `ui/src/main/java/org/evensteven/phone/ui/MainPermissionDecisions.kt:27-34` |
| Contacts and call log | `android.permission.WRITE_CALL_LOG` | Delete call-log entries the user selects (system records) | No (deletion is local to the device's call-log provider) | `app/src/main/AndroidManifest.xml:29`; `app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt:219-224` |
| Notifications, wake and boot | `android.permission.POST_NOTIFICATIONS` | Incoming/ongoing call and message notifications (Android 13+) | No — posted locally; content may be shown on the lock screen (§7) | `app/src/main/AndroidManifest.xml:15`; `ui/src/main/java/org/evensteven/phone/ui/MainPermissionDecisions.kt:12-14`; `app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt:230` |
| Notifications, wake and boot | `android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | User-confirmed direct battery-exemption dialog so incoming SIP calls can ring while the phone sleeps (Doze) | No — system dialog only; nothing leaves the device | `app/src/main/AndroidManifest.xml:20` |
| Notifications, wake and boot | `android.permission.USE_FULL_SCREEN_INTENT` | Full-screen incoming-call UI | No | `app/src/main/AndroidManifest.xml:21`; `app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt:344` |
| Notifications, wake and boot | `android.permission.WAKE_LOCK` | Keep device awake for calls/notifications | No | `app/src/main/AndroidManifest.xml:13` |
| Notifications, wake and boot | `android.permission.VIBRATE` | Vibration patterns for alerts | No | `app/src/main/AndroidManifest.xml:14`; `app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt:232` |
| Notifications, wake and boot | `android.permission.RECEIVE_BOOT_COMPLETED` | Restart SIP foreground service after boot / package replaced, if configured | No | `app/src/main/AndroidManifest.xml:22`; `app/src/main/java/org/evensteven/phone/service/BootReceiver.kt:17-21` |
| Foreground services | `android.permission.FOREGROUND_SERVICE` | Base permission for the SIP foreground service | No | `app/src/main/AndroidManifest.xml:36`; `app/src/main/AndroidManifest.xml:179-183` |
| Foreground services | `android.permission.FOREGROUND_SERVICE_PHONE_CALL` | Foreground service during phone calls | No | `app/src/main/AndroidManifest.xml:37`; `app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt:65` |
| Foreground services | `android.permission.FOREGROUND_SERVICE_CAMERA` | Foreground service during video calls | No | `app/src/main/AndroidManifest.xml:38`; `app/src/main/AndroidManifest.xml:183`; `app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt:571-583` |
| Foreground services | `android.permission.FOREGROUND_SERVICE_SPECIAL_USE` | Keep SIP registered for incoming calls (idle foreground service) | No | `app/src/main/AndroidManifest.xml:39`; `app/src/main/AndroidManifest.xml:183`; `app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt:77-79` |
| Foreground services | `android.permission.FOREGROUND_SERVICE_MICROPHONE` | Active calls only: keeps the microphone of the call working while the app is off screen or the screen is off | No | `app/src/main/AndroidManifest.xml:41` |
| Foreground services | `android.permission.FOREGROUND_SERVICE_DATA_SYNC` | Not requested: removed from the merged manifest (the Linphone library asks for it) | No | `app/src/main/AndroidManifest.xml:43` |
| Carrier SMS/MMS (default-SMS role) | `android.permission.RECEIVE_SMS` | Inbound carrier SMS via the protected `SMS_DELIVER` broadcast; role-gated entry (`SmsDeliveryEligibilityReceiver`) | Stays on the phone until the user replies/shares; sent only as a text through the carrier when sent (§4), never to us | `app/src/main/AndroidManifest.xml:55` |
| Carrier SMS/MMS (default-SMS role) | `android.permission.READ_SMS` | Read/verify the system `Sms.Inbox` rows the app inserted (exact-query verification before claiming inserted) | Stays on the phone; local reads only, never to us | `app/src/main/AndroidManifest.xml:56` |
| Carrier SMS/MMS (default-SMS role) | `android.permission.SEND_SMS` | Outgoing carrier texts split and sent via `SmsManager.sendTextMessage` on the selected SIM subscription only | Sent only as a text through the carrier when the default-SMS role is held, never to us | `app/src/main/AndroidManifest.xml:57` |
| Carrier SMS/MMS (default-SMS role) | `android.permission.RECEIVE_MMS` | Inbound MMS via `WAP_PUSH_DELIVER` entry shape | Stays on the phone until sent onward as a text through the carrier, never to us | `app/src/main/AndroidManifest.xml:58` |
| Carrier SMS/MMS (default-SMS role) | `android.permission.RECEIVE_WAP_PUSH` | WAP-push delivery entry for MMS | Stays on the phone, local delivery entry only, never to us | `app/src/main/AndroidManifest.xml:59` |
| Service binding (sender guard, carrier SMS) | `android.permission.BROADCAST_SMS` | Sender guard on the `SmsDeliveryEligibilityReceiver`, so only the platform delivers `SMS_DELIVER` | Stays on the phone; guards delivery only, never to us | `app/src/main/AndroidManifest.xml:290` |
| Service binding (sender guard, carrier MMS) | `android.permission.BROADCAST_WAP_PUSH` | Sender guard on the `MmsDeliveryEligibilityReceiver` for `WAP_PUSH_DELIVER` | Stays on the phone; guards delivery only, never to us | `app/src/main/AndroidManifest.xml:300` |
| Service binding (sender guard, respond) | `android.permission.SEND_RESPOND_VIA_MESSAGE` | Sender guard on `RespondEligibilityService` (`RESPOND_VIA_MESSAGE`) | Stays on the phone; the reply leaves only as a text through the carrier send path when held, never to us | `app/src/main/AndroidManifest.xml:357` |
| Service binding (not `<uses-permission>`) | `android.permission.BIND_INCALL_SERVICE` | Restricts the default-phone `InCallService` to the system | No | `app/src/main/AndroidManifest.xml:164`; `app/src/main/AndroidManifest.xml:143-154` |
| Service binding (not `<uses-permission>`) | `android.permission.BIND_TELECOM_CONNECTION_SERVICE` | Restricts the self-managed VoIP `ConnectionService` to the system | No | `app/src/main/AndroidManifest.xml:185`; `app/src/main/AndroidManifest.xml:157-164` |
| Service binding (not `<uses-permission>`) | `android.permission.BIND_SCREENING_SERVICE` | Restricts the `CallScreeningService` to the system Telecom binder | No | `app/src/main/AndroidManifest.xml:198`; `app/src/main/AndroidManifest.xml:169-177` |
| Service binding (not `<uses-permission>`) | `android.permission.BIND_JOB_SERVICE` | Restricts the daily spam-list refresh job to the system job scheduler | No | `app/src/main/AndroidManifest.xml:158` |

Notes on permissions **not** in the main manifest (verified absent there):
no location permission. Carrier SMS permissions are declared above (the
#1299 merge moved the proof flavour's surface into the normal app; the
optional `smsRoleProof` flavour no longer exists).
Library-merged permissions reported by Play tooling
(`scripts/play-permissions.txt:1-29` — 28 `android.permission.*` entries
plus the custom `org.evensteven.phone.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`;
e.g. `ACCESS_NOTIFICATION_POLICY`, `BLUETOOTH`,
`CHANGE_WIFI_MULTICAST_STATE` are **not** declared in the main manifest above
(`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` is main-declared, row above) and must
be rechecked against a merged manifest — **UNKNOWN** U4 in §9.

### Declared components scoped in this inventory

Manifest-declared activities/services/receivers/providers not covered
elsewhere above, each with its data scope (`scripts/check_data_flow.py`
requires every manifest component to be mentioned here):

| Kind | Component | Scope | Citation |
|---|---|---|---|
| activity | `CallIntentActivity` (`.ui.CallIntentActivity`) | Exported `tel:`/`sip:`/`sips:` CALL-intent entry with strict routing checks; the caller must hold `CALL_PHONE`; the dialled URI is handled locally and routed per policy, nothing is sent by this activity itself | `app/src/main/AndroidManifest.xml:114` |
| activity | `InCallActivity` (`.ui.incall.InCallActivity`) | Active-call UI (`showWhenLocked`, `turnScreenOn`); local display only | `app/src/main/AndroidManifest.xml:132` |
| service | `EvenStevenInCallService` (`.telecom.EvenStevenInCallService`) | Default-phone `InCallService` UI for cellular calls (`BIND_INCALL_SERVICE`); call state/details stay on-device | `app/src/main/AndroidManifest.xml:143` |
| service | `VoipConnectionService` (`.telecom.VoipConnectionService`) | Self-managed VoIP `ConnectionService` for SIP calls (`BIND_TELECOM_CONNECTION_SERVICE`); signalling/media leave via the §2 SIP rows | `app/src/main/AndroidManifest.xml:157` |
| service | `ScreeningCallScreeningService` (`.telecom.ScreeningCallScreeningService`) | Call-screening role service (issue #35, `BIND_SCREENING_SERVICE`); caller presentation metadata is evaluated locally | `app/src/main/AndroidManifest.xml:169` |
| service | `SpamListRefreshJob` (`.spamlist.SpamListRefreshJob`) | Daily download of the spam lists the user added (#958); not scheduled while there is none | `app/src/main/AndroidManifest.xml:145` |
| activity | `MainActivity` (`.ui.MainActivity`) | Launcher/dialer UI entry; local display and permission requests only | `app/src/main/AndroidManifest.xml:67` |
| activity | `EmergencyFallbackActivity` (`.ui.EmergencyFallbackActivity`) | Dialog surface for a refused or failed emergency call: shows the coordinator's emergency-fallback reason locally; its button opens the system dialer via `ACTION_DIAL` only — this activity never places a call itself | `app/src/main/AndroidManifest.xml:248` |
| service | `SipForegroundService` (`.service.SipForegroundService`) | Foreground service for registration/incoming/ongoing calls (typed; see `docs/FOREGROUND-SERVICE-TYPES.md` §9 U6 note) | `app/src/main/AndroidManifest.xml:179` |
| receiver | `BootReceiver` (`.service.BootReceiver`) | Boot/package-replaced receiver; restarts SIP registration only when configured | `app/src/main/AndroidManifest.xml:185` |
| receiver | `UnifiedPushReceiver` (`.push.UnifiedPushReceiver`) | UnifiedPush distributor callbacks; handles registration/wake material per §2 push row | `feature-push-android/src/main/AndroidManifest.xml:20-31` |
| service | `NpuCaptionsService` (`.service.npu.NpuCaptionsService`) | Live-caption engine in the app's own `:npu` process; call audio and text stay on the phone; not in engine-free and F-Droid builds | `app/src/main/AndroidManifest.xml:261` |
| service | `RaiseToForegroundService` (`.push.RaiseToForegroundService`) | Brings the push path to foreground importance so a background wake can start the SIP service (Android 12+); local only | `feature-push-android/src/main/AndroidManifest.xml:33-39` |
| receiver | `CallActionReceiver` (`.service.CallActionReceiver`) | Not exported; receives local notification call actions (answer/decline/hangup) only | `app/src/main/AndroidManifest.xml:197` |
| receiver | `LabRingModeReceiver` (`.service.LabRingModeReceiver`) | Exported debug-only lab/adb hook for per-account ring settings (#844): `LAB_SET_RING_MODE` / `LAB_GET_RING_MODE` are handled only in DEBUG builds and ignored (logged) in release; reads/writes the local ring preferences and writes a local readback file. Selectors: `all` = every SIP account and SIM line (explicit operator choice); `all-lab` = SIP accounts only, never a SIM line, and logs `lab_ring_all_lab_sip_only` because no lab flag exists in account data; every expansion logs `lab_ring_expand key=... -> sip=[...] sim=[...]` | `app/src/main/AndroidManifest.xml:204`; `app/src/main/java/org/evensteven/phone/service/LabRingModeReceiver.kt`; `app/src/main/java/org/evensteven/phone/ring/LabRingExpansion.kt` |
| service | `FirebaseMessaging` (`org.linphone.core.tools.firebase.FirebaseMessaging`) | **Removal-only** merger instruction (`tools:node="remove"`): Linphone's optional Firebase service is never merged into the build (zero-GMS); no Firebase endpoint is contacted (§2) | `app/src/main/AndroidManifest.xml:202` |
| provider | `InitializationProvider` (`androidx.startup.InitializationProvider`, shell manifest) | **Removal-only** merger instruction (`tools:node="remove"`): AndroidX Startup initializer excluded from the standalone shell package so no library work starts before feature selection; CI verifies the packaged shell contains no provider | `shell/src/main/AndroidManifest.xml:34` |
| provider | `FileProvider` (`androidx.core.content.FileProvider`) | MMS picture cache sharing inside the app only (`authorities ${applicationId}.mmspdu`, not exported, grantUriPermissions); the cached bytes never leave the app's own flows | No — local cache file handed to this app's own surfaces | `app/src/main/AndroidManifest.xml:306-312` |
| receiver | `MmsResultReceiver` (`org.evensteven.phone.sms.eligibility.MmsResultReceiver`) | MMS send/download result receiver, not exported, explicit intents only | Local | `app/src/main/AndroidManifest.xml:314` |
| receiver | `SmsReportReceiver` (`org.evensteven.phone.sms.SmsReportReceiver`) | SENT/DELIVERED reports of carrier texts, by explicit intent only (#41), not exported | Local (report rows stay app-private) | `app/src/main/AndroidManifest.xml:316` |
| receiver | `CarrierSmsReplyReceiver` (`org.evensteven.phone.sms.eligibility.CarrierSmsReplyReceiver`) | In-app carrier reply broadcast (`org.evensteven.phone.sms.CARRIER_REPLY`), not exported | Local | `app/src/main/AndroidManifest.xml:319-324` |
| activity | `ComposeEligibilityActivity` (`org.evensteven.phone.sms.eligibility.ComposeEligibilityActivity`) | Entry-shape compose: `SENDTO`/`VIEW` messaging schemes plus the #1152 picture-share filter; inspects and hands to the app's compose UI, nothing leaves before Send | Body/recipient leave only via the user's Send through the carrier path (§4) | `app/src/main/AndroidManifest.xml:326-352` |

## 2. Network endpoints actually contacted or referenced

| Category | Endpoint / host | What is sent / when | Leaves device? | Citation |
|---|---|---|---|---|
| User-configured SIP server | The domain (and outbound proxy) typed into / chosen per SIP account; no single fixed host | SIP REGISTER (username/auth, Contact, expiry `60–120s`), INVITE/message signalling and RTP media to that server/peer; re-registration and reconnect in background | Yes — to the chosen server and call peer | `engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt:839`; `engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt:1004` |
| Built-in SIP provider presets (defaults only; user-editable) | `192.168.1.10` (Local PBX), `pbx.ts.net` (Tailscale PBX), `sip.linphone.org`, `atlanta1.voip.ms`, `sip.telnyx.com`, `example.pstn.twilio.com`, `sip.onsip.com`, `callcentric.com`, `sipgate.de`, `fritz.box`, `sip.ovh.net`, `sip.zadarma.com`, `sipnet.ru`, `vpbx.mangosip.ru`, `sip.brastel.ne.jp`; Q-PBX and Custom start blank | Preset fills the account domain field; nothing is contacted merely by the preset existing | Only if the user saves/enables that account | `core-model/src/main/kotlin/org/evensteven/phone/model/SipEnums.kt:58-181` (`ProviderPreset`, moved from app `SipAccount.kt` in #11 slice 2; per-preset `defaultDomain` lines every 7–8 lines from 68) |
| STUN (public-address discovery) | `stun.zadarma.com` | Set on the Linphone NAT policy (`DIRECT_WITH_STUN` media-NAT mode) when the account is neither plugin-relayed nor local/tailnet; the STUN service can see the device's IP/port | Yes — IP/port to that STUN service | `engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt:851-875` (`:871`); `PRIVACY.md:15` |
| Spam number lists (optional, none by default) | `https://raw.githubusercontent.com`, `https://listahu.org`, or an https address the user typed | Plain GET of the list after the user accepts the publisher's terms, then daily; no caller number, contact or account data is sent. The publisher sees the IP address. Numbers are checked on the phone; the copy stays in `filesDir/spam-lists` | Yes — the download request | `app/src/main/java/org/evensteven/phone/spamlist/SpamListCatalog.kt:30`; `app/src/main/java/org/evensteven/phone/spamlist/SpamListStore.kt:1` |
| NPU caption model archive (optional, off by default; supported NPU phones, #834) | `https://github.com`, redirected to `https://release-assets.githubusercontent.com` | One GET of the pinned `.tar.bz2` archive with HTTP Range resume (424–443 MB, archive SHA-256 checked), only after the licence screen agrees and captions consent; unpack verifies every pinned file SHA-256 before the model directory is moved into place; Retry resumes. Java's default User-Agent names the Android version and phone model. No audio, text, numbers or app identifiers | Yes — IP, archive request, User-Agent to that host | `app/src/main/java/org/evensteven/phone/service/npucaption/NpuModelPack.kt` (address constants); `app/src/main/java/org/evensteven/phone/service/npucaption/NpuModelProvisioner.kt` (openHttp) |
| Direct ntfy push (optional, off by default) | Default `https://ntfy.sh`; otherwise the user-entered ntfy server URL (any `http(s)` host) | Long-lived GET SSE stream to `<server>/<topic>/sse`; `Authorization: Bearer …` header only if a token is set; User-Agent `EvenSteven/1.2` | Yes — topic, bearer token (if set), IP to that server | `app/src/main/java/org/evensteven/phone/ui/settings/SettingsDialogs.kt:281`; `feature-push/src/main/kotlin/org/evensteven/phone/push/PushModels.kt:65-82`; `feature-push/src/main/kotlin/org/evensteven/phone/push/PushModels.kt:117-120`; `feature-push/src/main/kotlin/org/evensteven/phone/push/DirectNtfyClient.kt:61-71` |
| UnifiedPush push (optional, off by default) | Distributor-supplied endpoint (no host is hard-coded); distributor discovered by the UnifiedPush REGISTER intent query in `:feature-push-android` (the `com.tailscale.ipn` package query in `:app` covers System Tailscale detection only, see that row) | Registration token/endpoint exchanged with the installed distributor; if RFC 8599 is enabled the endpoint is also placed in the SIP Contact parameters sent to the SIP registrar | Yes — endpoint/topic material to the chosen distributor, and to the SIP server if RFC 8599 is on (default off) | `feature-push-android/src/main/AndroidManifest.xml:13-16`; `feature-push-android/src/main/java/org/evensteven/phone/push/UnifiedPushProtocol.kt:34-73`; `feature-push/src/main/kotlin/org/evensteven/phone/push/PushModels.kt:127`; `app/src/main/java/org/evensteven/phone/data/SettingsRepository.kt:252-256` |
| Embedded Tailscale (optional, off by default) | User-entered control URL, or blank (blank = tsnet library default; comment says "official Tailscale, or pass Headscale URL") | Device identity/authentication and tailnet coordination via the bundled `tsnet` bridge; SIP relayed over the tailnet to the account domain | Yes — to the chosen control plane / tailnet peers | `app/src/main/java/org/evensteven/phone/data/SettingsRepository.kt:181-186`; `app/src/main/java/org/evensteven/phone/network/EmbeddedTailscaleManager.kt:271-272`; `tailscale-bridge/bridge.go:191` |
| System Tailscale app detection | Package `com.tailscale.ipn` (manifest `<queries>`); detection reads installed/IP state only in this app | This app can launch the separate Tailscale app and detects `100.64.0.0/10` / `*.ts.net` addresses to disable public STUN | No data sent by this app to that package; the other app's own flows are **UNKNOWN** here | `app/src/main/AndroidManifest.xml:53`; `app/src/main/java/org/evensteven/phone/network/TailscaleMonitor.kt:122-155` |
| Embedded-Tailscale SIP relay (loopback) | `127.0.0.1:<ephemeral port>` between liblinphone and tsnet | Local relay sockets; the loopback leg is plaintext TCP even for TLS accounts (#377) and the bridge terminates TLS there, dialling the remote over tsnet with verified TLS (lab CA pool when staged, else system roots; never insecure), then applies the same SIP/SDP framing and RTP relaying as the TCP path | Local hop stays on-device (plaintext only inside the app process on loopback); remote leg is the user-configured SIP row above, TLS-verified | `engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt:800-807`; `tailscale-bridge/sip_relay.go:503`; `tailscale-bridge/sip_relay.go:530`; `tailscale-bridge/bridge.go:452` |
| VoIP-message transport | Sends via the configured SIP account's engine (SIP MESSAGE / chat room) | Message body/recipient to the SIP server/peer; stored locally (§3) | Yes — to the configured SIP service | `core-messaging/src/main/kotlin/org/evensteven/phone/messaging/VoipMessageGateway.kt:59`; `core-messaging/src/main/kotlin/org/evensteven/phone/messaging/VoipMessageGateway.kt:79-101`; `engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt:315-323` |
| voip.ms 3CX direct messaging (optional, per line, off until a token is configured) | `https://voip.ms/api/3cx/msg` (fixed endpoint in source) | POST JSON `{from,to,text,media_urls}` with `Authorization: Bearer <token>`; body/recipient leave to voip.ms only when this transport is chosen for a long text/picture; the token is stored encrypted like the SIP password (§3) and never logged | Yes — to voip.ms, only on an explicit provider send | `app/src/main/java/org/evensteven/phone/messaging/VoipMsDirectPort.kt:27,186` |
| PhoneBlock key check (optional, #1365 guided setup) | `https://phoneblock.net/phoneblock/api/test` (host `phoneblock.net`; PhoneBlock's public OpenAPI `/test` key-check endpoint, `DEFAULT_BASE_URL` `/phoneblock/api` + `/test`) | Guided setup Check sends the user's own PhoneBlock API key as `Authorization: Bearer <key>` plus `Accept: application/json` and `User-Agent: EvenSteven/1.0.0 (Android)` on a GET to `/phoneblock/api/test`, only when the user pastes their own key — copied from their PhoneBlock account settings per the on-screen guide (create a free PhoneBlock account at phoneblock.net, log in, Open Settings, Create token, API token type, copy the personal key starting with `pbt_`) — and taps Check with a non-blank field; consent is the explicit paste of the user's own key in this publisher-supported third-party setup (Open Settings opens PhoneBlock's own `settings#createToken` page in the browser; the app never registers an account with PhoneBlock and sends no registration or external messages). The check confirms the key works before it is stored: `/test` answers plain `ok`, success requires HTTP 200 with a body trimming to `ok`, 401 Invalid, 429 backoff note, anything else fail-closed Error; `userName` is always null so no account name is exposed. No phone numbers, contacts, message content or call data is sent; redirects are not followed; the key is never logged, never copied into a result or error message and never included in a thrown exception (diagnostics log constant tokens only). The request shape is pinned by synthetic tests only — fake `HttpURLConnection`, no real accounts, outreach, live keys, registration or external messages | Yes — the key, IP/port and User-Agent to PhoneBlock, the publisher `phoneblock.net` (attribution: "Uses the PhoneBlock service by phoneblock.net. EvenSteven is not affiliated with PhoneBlock."), only on an explicit Check tap with a pasted non-blank key; the stored key is an Android Keystore-encrypted blob in a dedicated prefs file, never in settings, plain SharedPreferences or logs | `app/src/main/java/org/evensteven/phone/screening/PhoneBlockClient.kt:10-16` (`:48-98`, `:57`, `:59`, `:122-124`); `app/src/main/java/org/evensteven/phone/ui/settings/PhoneBlockSettingsSection.kt:47` (`:174-178`, `:190-197`); `app/src/main/java/org/evensteven/phone/ui/settings/LinesAndSettingsSheet.kt:585-597`; `app/src/main/res/values/strings.xml:739-740`; `app/src/main/java/org/evensteven/phone/data/PhoneBlockKeyStore.kt:19-27`; `app/src/test/java/org/evensteven/phone/screening/PhoneBlockClientTest.kt:89-108` |
| Private problem reports (optional, only in builds with a report client certificate) | `reports.aitokenfurnace.com` (fixed host in source, HTTPS, TLS client certificate) | POST `/v1/challenge` without data, then POST `/v1/reports` with JSON `{submissionId,text}` plus an optional third key `email` when the user gave a contact e-mail (omitted entirely when none): the reviewed text, an ID computed from it (from the text alone, or from text and e-mail together), the public half of a per-install Android Keystore key made at the first Send, and a signature. Server side: the e-mail goes in its own column exactly as sent, never redacted, never echoed back, deleted with the report, used only to answer; stored up to 30 days, recovery copies 7 days more, no network address stored by the Worker; Cloudflare's firewall log may keep blocked requests with their address up to 31 days | Yes: to our Cloudflare Worker, only when the user taps Send on the reviewed text; no automatic retry or background send. The GitHub path instead opens the pre-filled new-issue page in the browser, public under the user's account name; a report too long for the address bar is copied whole to the clipboard and that page opens with only the title and a short paste-here body. Builds without the certificate (F-Droid, source, CI) have no Send button, no e-mail field and never contact it | `app/src/main/java/org/evensteven/phone/report/ReportIntake.kt`; `HttpsReportTransport.kt`; `ReportInstallKey.kt` |
| In-app privacy notice (Settings) | Local raw asset (`res/raw/privacy_notice.txt`, byte-identical to `docs/PRIVACY-NOTICE-DRAFT.md`) plus the public policy page on tap | Dialog displays the stored notice (mirrors the public policy, source of truth at the URL); the Open button fires an `ACTION_VIEW` intent to `https://www.aitokenfurnace.com/projects/evensteven/privacy/` in the browser (failure toast if no browser handles it). The notice text also carries the site Contact Us URL as plain text (not fetched by the app) | Yes — browser request to that host only when the user taps Open | `app/src/main/java/org/evensteven/phone/ui/settings/SettingsDialogs.kt:493`, `:503-540`; `LinesAndSettingsSheet.kt:173`, `:531`, `:659-660`; `SettingsAppearanceSections.kt:378`, `:393` |
| SOCKS5 signaling proxy (optional, per account) | User-entered proxy host/port/username/password per SIP account; no fixed host | Account fields exist in source and the password is stored in the encrypted accounts database; a pure-Kotlin SOCKS5 codec/handshake and route spec refuse bad or unsupported configurations, but whether the Linphone path traverses, clamps, or drops the hop is **UNKNOWN** (U11) — never silently fall back to a direct route in the spec | Conditional — only if a SOCKS5 account is configured and the engine applies it | `core-model/src/main/kotlin/org/evensteven/phone/model/SipAccountData.kt:18-23`; `eventlog/src/main/kotlin/org/evensteven/phone/eventlog/accounts/SipAccountRow.kt:56`; `core-model/src/main/kotlin/org/evensteven/phone/model/SipEnums.kt:185-188`, `sip-api/src/main/kotlin/org/evensteven/phone/sip/SignalingRoute.kt:133`, `:212-221` |
| TURN / relay-only media policy | User-entered TURN host/port/username/password/realm per SIP account (fields exist since #337; no fixed host) | `MediaRelayPolicy` (OFF/RELAY_PREFERRED/RELAY_ONLY) plus the endpoint fields are stored per account (password in the encrypted accounts database). Non-SOCKS `RELAY_ONLY` is refused fail-closed unless the engine/port claims native TURN relay capability (`NativeBaresipPort.kt:540` gates on `caps.turnRelay`); SOCKS5 + `RELAY_ONLY` resolves TURN above the port (`MediaRelayGuard.resolveTurn`, host = the account's `turnRelayHost`) and admits via the plugin `socksTurnRelayProvider`, media relayed through the local loopback plugin leg with engine STUN/ICE disabled (`SocksTurnRelayPolicy.kt:14-27`) | Conditional — the user-entered TURN host is contacted only through the plugin/relay paths above; never a silent direct fallback | `core-model/src/main/kotlin/org/evensteven/phone/model/SipEnums.kt:36-40`; `core-model/src/main/kotlin/org/evensteven/phone/model/SipAccountData.kt:27`, `:34-38`; `sip-api/src/main/kotlin/org/evensteven/phone/sip/MediaRelayGuard.kt:94-155`; `sip-api/src/main/kotlin/org/evensteven/phone/sip/SocksTurnRelayPolicy.kt:14-27`; `app/src/engineFull/java/org/evensteven/phone/sip/baresip/NativeBaresipPort.kt:540` |
| Embedded-Tailscale login link | Runtime-supplied `loginUrl` from the tsnet bridge (no fixed host in source) | Opened in an external browser on tap | Yes — browser-side, when tapped | `app/src/main/java/org/evensteven/phone/network/EmbeddedTailscaleManager.kt:473-485` |
| Firebase / Google push | **None found as a contacting endpoint.** Linphone's Firebase service is explicitly removed from the merged manifest; Firebase/GMS groups are excluded in Gradle | — | No | `app/src/main/AndroidManifest.xml:202-204`; `app/build.gradle.kts:268-269`; `feature-push-android/src/main/java/org/evensteven/phone/push/PushNotificationManager.kt:14` |
| VoIP.ms / Linphone provisioning API | **None found in source text.** `sip.linphone.org` and `atlanta1.voip.ms` appear only as preset SIP domains (§2 preset row); the `voip.ms` HTTP host above is the 3CX message endpoint, not provisioning | — | **UNKNOWN** whether the native Linphone SDK contacts a provisioning/account-assistant service at runtime (U2) | `core-model/src/main/kotlin/org/evensteven/phone/model/SipEnums.kt:76-89`; `engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt:127` |
| Update checks | **None found** in `app/src/main` (grep for update-check/package-install/download-APK patterns returned no app-code matches) | — | **UNKNOWN** store-side update channel (U3) | Method grep over `app/src/main/java` (see §9 U3) |
| HTTP host found by grep but **not** an endpoint | `schemas.android.com` | XML namespace URI in manifest/resources; never fetched | No | `app/src/main/AndroidManifest.xml:2-3` |
| HTTP host found by grep but **not** an endpoint | `ntfy.example.com` | Example placeholder in a settings hint string (all locales) | No | `app/src/main/res/values/strings.xml:349` |
| HTTP host found by grep but **not** an endpoint | `unifiedpush.org` | Documentation comment link to the UnifiedPush Android spec; now in `:feature-push-android` (outside the `app/src/main` scan scope) | No | `feature-push-android/src/main/java/org/evensteven/phone/push/RaiseToForegroundService.kt:14` |
| HTTP host found by grep but **not** an endpoint | `host` (literal `https://host[:port][/basePath]`) | Generic format description in a code comment; the code accepts any user-entered host (direct-ntfy row above). Now in `:feature-push` (outside the `app/src/main` scan scope) | No | `feature-push/src/main/kotlin/org/evensteven/phone/push/PushModels.kt:61-63` |
| HTTP host found by grep but **not** an endpoint | `curl.se` | Provenance URL of the bundled Mozilla root list (`assets/ca/mozilla-cacert.pem` header and `assets/ca/BUNDLE-INFO.json`); fetched only by the developer script `scripts/update-ca-bundle.py`, never by the app | No | `app/src/main/assets/ca/BUNDLE-INFO.json` |
| HTTP host found by grep but **not** an endpoint | `letsencrypt.org` | Provenance URLs of the SIP trust supplement roots (`assets/ca/BUNDLE-INFO.json`); fetched only by `scripts/update-ca-bundle.py`, never by the app | No | `app/src/main/assets/ca/BUNDLE-INFO.json` |
| HTTP host found by grep but **not** an endpoint | `github.com` | Upstream source-attribution constant for the baresip native port (`https://github.com/baresip/baresip`); a compile-time provenance string, never fetched at runtime. (The scan also picks `github.com` up from developer build-script clone URLs in `scripts/build-baresip.sh:65-67`, fetched by `clone_pinned` at build time only) | No | `app/src/engineFull/java/org/evensteven/phone/sip/baresip/NativeBaresipPort.kt:290`; `scripts/build-baresip.sh:65-67` |
| HTTP hosts found by grep but **not** endpoints | `huggingface.co`, `www.apache.org` | Links inside the shipped notices of the caption model and the sherpa-onnx licence (#834); plain text, the app never contacts them | No | `app/src/main/assets/licenses/nemotron-NOTICE.txt:2`; `app/src/main/assets/licenses/sherpa-onnx-APACHE-2.0.txt:4` |
| Binary-only string (outside the text test scope) | `android.googlesource.com` | String embedded in `app/src/main/jniLibs/arm64-v8a/libmsamr.so` and `armeabi-v7a/libmsamr.so` (AMR plugin); no source-text reference | **UNKNOWN** — resolve by native-library string audit / runtime capture (U5) | `app/src/main/jniLibs/arm64-v8a/libmsamr.so` (binary string); crude binary grep only |

The push wake-up stack (the direct-ntfy and UnifiedPush rows above, the
`UnifiedPushReceiver` / `RaiseToForegroundService` component rows in §1, and
the `#19 slice 2` method notes) landed in
[#331](https://github.com/WikiSteve/EvenSteven/pull/331),
[#360](https://github.com/WikiSteve/EvenSteven/pull/360),
[#454](https://github.com/WikiSteve/EvenSteven/pull/454),
[#552](https://github.com/WikiSteve/EvenSteven/pull/552),
[#562](https://github.com/WikiSteve/EvenSteven/pull/562),
[#597](https://github.com/WikiSteve/EvenSteven/pull/597),
[#670](https://github.com/WikiSteve/EvenSteven/pull/670) and
[#726](https://github.com/WikiSteve/EvenSteven/pull/726).

## 3. On-device storage

| Store (file/feather name from code) | Kind | What is stored | Encrypted? | Citation |
|---|---|---|---|---|
| `evensteven_settings` | SharedPreferences (`MODE_PRIVATE`) | Theme/dynamic colour, dialpad/routing and audio-codec preferences, selected line, auto-start-on-boot, custom-ringback path/name, embedded-Tailscale enabled/hostname/control URL, push enabled/mode/wake-choice/distributor package/UnifiedPush endpoint/ntfy server URL + topic/RFC 8599 & Web Push flags, UnifiedPush token, local screening policy (enabled/reject-unknown/reject-withheld/foreign prefixes/explicit deny/allow), SIP engine choice raw, force-emergency-SIM, glyph enabled, SMS saved-senders-only, selection bookkeeping flags (has-ever-selected, FSI-explainer dismissed), recording-consent flag | No (plain preferences) | `app/src/main/java/org/evensteven/phone/data/SettingsRepository.kt:81`; `app/src/main/java/org/evensteven/phone/data/SettingsRepository.kt:303`; `app/src/main/java/org/evensteven/phone/data/SettingsRepository.kt:211-262`; `app/src/main/java/org/evensteven/phone/data/SettingsRepository.kt:264-275`; `app/src/main/java/org/evensteven/phone/data/SettingsRepository.kt:277-310`; `app/src/main/java/org/evensteven/phone/data/SettingsRepository.kt:365-371`; `app/src/main/java/org/evensteven/phone/data/SettingsRepository.kt:406` |
| `evensteven_sms_screening` | SharedPreferences (`MODE_PRIVATE`, separate file) | SMS-screening policy fields (enabled/reject-unknown/reject-withheld/foreign prefixes/explicit deny/allow/keyword rules), encoded by `SmsScreeningConfigCodec` | No (plain preferences) | `app/src/main/java/org/evensteven/phone/data/SettingsRepository.kt:54`, `:73`, `:343`, `:375` |
| `evensteven_settings` (same file, shell module) | SharedPreferences (shared with the full app) | Theme mode only (`theme_mode`) | No | `shell-settings/src/main/java/org/evensteven/shell/settings/ShellPreferences.kt:17-33` |
| `accounts.db` (`noBackupFilesDir/accounts/`) | SQLCipher (Room) database | SIP account records, message relays, voip.ms tokens and DIDs, Tailscale auth key, ntfy auth token, Web Push keys. The older `evensteven_sip_accounts` preferences file is imported once after an upgrade, never changed, and left on disk | Yes — whole database; random key wrapped by Android Keystore AES-256-GCM alias `evensteven_accounts_key_v1` | `eventlog/src/main/kotlin/org/evensteven/phone/eventlog/accounts/SipAccountsDatabase.kt`; `eventlog/src/main/kotlin/org/evensteven/phone/eventlog/accounts/AccountsKeyManager.kt` |
| `evensteven_sim_prefs` | SharedPreferences (`MODE_PRIVATE`) | User-set custom names for SIM lines only (`sim_name_<line>`) | No | `app/src/main/java/org/evensteven/phone/data/SimRepository.kt:33`; `app/src/main/java/org/evensteven/phone/data/SimRepository.kt:65-70` |
| `feature_state` | SharedPreferences (`commit()` write-ahead store) | Feature-manager records (installation state per optional feature), encoded by the pure `FeatureRecordCodec` | No (plain preferences) | `app/src/main/java/org/evensteven/phone/feature/AppFeatureWiring.kt:36-54`, `:53`, `:179` |
| `recordings/` under `filesDir` | Files (private app dir) | Consent-gated call recordings (`rec-<callId>-<ts>.wav`), created only on an explicit recording tap with consent + `RECORD_AUDIO` + engine support; deletable from the in-call UI | No (private files, not separately encrypted) | `data/src/main/kotlin/org/evensteven/phone/data/RecordingConsent.kt:19`, `:27-36`; `app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt:606-618`, `:645-678`, `:702-707` |
| `callhistory/callhistory.db` under `noBackupFilesDir` | SQLCipher database (#851) | Tables `sip_call_logs`, `sip_call_transcript_meta`, `sip_call_transcript_segments` (text of both sides of a captioned SIP call and engine details; kept until the call record is deleted), `favorites`, `caller_labels`, `merged_call_seq`, and `screened_calls` (#957: transport, start time and reason of a blocked call; no number). The old plaintext `evensteven.db` is never read and is deleted once this store opens | Yes: whole database, random key wrapped by Android Keystore alias `evensteven_callhistory_key_v1` | `app/src/main/java/org/evensteven/phone/data/CallHistoryStore.kt`; `app/src/main/java/org/evensteven/phone/data/CallHistorySchema.kt`; `app/src/main/java/org/evensteven/phone/data/LegacyCallHistoryFiles.kt` |
| `models/moonshine/` under `filesDir` | Files (private app dir) | Caption model left by versions with the Moonshine engine; no longer used or downloaded; removed by Delete speech model or clearing storage | No (public model) | `app/src/main/java/org/evensteven/phone/ui/settings/CaptionsUnavailableSettings.kt:70` |
| `voip_messages.db` (`noBackupFilesDir/messages/`) | SQLCipher (Room) database | Tables `voip_messages` (thread key, account id, remote address/display name, body, direction/status/transport, timestamp, read flag, error detail, send-attempt mark) and `merged_conv_seq`. An older plaintext `evensteven_voip_messages.db` and its provider pictures are carried over: the texts are copied, the encrypted copy is reopened and compared, then the old database is deleted; pictures stay in `provider_media` | Yes — whole database; random key wrapped by Android Keystore AES-256-GCM alias `evensteven_messages_key_v1` | `eventlog/src/main/kotlin/org/evensteven/phone/eventlog/messages/VoipMessagesDatabase.kt`; `eventlog/src/main/kotlin/org/evensteven/phone/eventlog/messages/VoipMessagesKeyManager.kt` |
| `provider_media/` under `filesDir` | Files (`ProviderMediaStore`) | Provider-message pictures: one folder per message (SHA-256(messageId) first 16 hex) holding `index.json` (account id, since, items) plus one `.bin` file per arrived picture; outgoing pictures complete from the start | No (private app files) | `app/src/main/java/org/evensteven/phone/EvenStevenApp.kt:315`; `app/src/main/java/org/evensteven/phone/messaging/ProviderMediaStore.kt:13-74` |
| `tsnet-state/` under `filesDir` | Files (tsnet state directory) | Embedded Tailscale node state (`Dir` passed to `tsnet.Server`) | Managed by tsnet; contents **UNKNOWN** from Kotlin source | `app/src/main/java/org/evensteven/phone/network/EmbeddedTailscaleManager.kt:88`; `tailscale-bridge/bridge.go:191` |
| `custom_ringback/` under `filesDir` | Files | User-selected ringback audio copied to `ringback.<ext>` | No | `app/src/main/java/org/evensteven/phone/service/CustomRingbackManager.kt:28-34` |
| `sip-lab-ca.pem` under `filesDir` | File (debug builds only) | Optional lab root CA pinned when the file is present in a debug build | No | `engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt:163-171` |
| Android system stores (not app-owned files) | Contacts provider, call-log provider | Contacts (name/number/photo URI/id) read on-device; system call-log entries read, and selected entries deleted, on-device | System-managed | `app/src/main/java/org/evensteven/phone/ui/ContactsTab.kt:150-188`; `app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt:354-370`; `app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt:219-224` |
| Backup | — | `android:allowBackup="false"` in the main (and shell) manifest | — | `app/src/main/AndroidManifest.xml:58`; `shell/src/main/AndroidManifest.xml:12` |
| DataStore | **None found** | Grep over `app/src/main/java` for DataStore returned no matches. Room is used only for the SQLCipher databases in `:eventlog` | — | Method grep (see §9 note); storage actually used is listed above |

Retention/deletion behaviour evidenced in code and the existing policy:
the recents list shows at most 300 merged entries
(`app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt:130`, `:134`, `:145`),
there is no automatic expiry of the local databases, **Clear SIP** deletes
all local SIP call-log rows
(`app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt:195`;
wired at `app/src/main/java/org/evensteven/phone/ui/MainActivity.kt:1176`),
individual messages/conversations and call records can be deleted
(`app/src/main/java/org/evensteven/phone/messaging/VoipMessageRepository.kt:163-169`),
and removing a SIP account does not delete messages/history
(`app/src/main/res/values/strings.xml:213`; `PRIVACY.md:29`).
EvenSteven does not save call audio for a later write-up; audio saved by an
older version is deleted when the new version first starts
(`app/src/main/java/org/evensteven/phone/service/SavedCallAudioRemoval.kt`).

## 4. Telephony, SMS and contacts access points

| Access point | Data touched | Local or leaves? | Citation |
|---|---|---|---|
| SIM/phone-account discovery | Call-capable phone accounts, subscription id/slot/display label/tint, account label/component/id | Local (handles/labels); placing a cellular call sends the number to Android/carrier | `app/src/main/java/org/evensteven/phone/data/SimDiscovery.kt:44-64`; `app/src/main/java/org/evensteven/phone/data/SimDiscovery.kt:72-79` |
| Cellular call placement/answering | Phone-account handle, dialled URI, call state via Telecom/InCallService | Number/call to Android/carrier; media handled by the telephony stack | `app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt:507`, `:632`, `:655`; `app/src/main/AndroidManifest.xml:143-154` |
| System call log read | Number, cached name, type, date, duration, phone-account component/id for cellular entries | Local | `app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt:469` |
| System call log delete | Selected system entry ids | Local deletion from the shared system call log (affects other dialers reading it) | `app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt:219-224`; `app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt:203-215`; `PRIVACY.md:11` |
| Contacts read | Display name, number, photo URI, contact id; phone-lookup by number for caller ID | Local | `app/src/main/java/org/evensteven/phone/ui/ContactsTab.kt:150-188`; `app/src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt:671`, `:737-748` |
| Contacts write (user-initiated intents only) | View/edit contact intents, insert-contact intent with number/name the user supplies | Handed to the system contacts app on user action | `app/src/main/java/org/evensteven/phone/ui/contacts/ContactCardSheet.kt:187-196` |
| Carrier SMS/MMS in the main app (#1299 merge: the proof flavour's surface is part of the normal app) | Inbound SMS arrives via the protected `SMS_DELIVER` broadcast, is strictly reassembled (multipart parts keyed by subscription/sender/reference, 24h expiry), stored complete in app-private `sms-delivery-proof-v1.db` **and** inserted into the system `Sms.Inbox` provider (READ=0, verified by exact query; no delete path exists); outgoing texts are split and sent via `SmsManager.sendTextMessage` on the selected SIM subscription only, with a row in the system SMS provider; MMS is sent and fetched through the carrier and stored in the system MMS provider (`MmsLive.kt`). Texts from blocked senders stay in the private database only; MMS is not screened. Nothing is sent over IP by the SMS feature. Android grants the SMS permissions with the default-SMS role (`ProofSmsRoleSupport.kt` requests it). Carrier retention is outside this tree (U6) | Body/recipient leave via the mobile carrier when the default-SMS role is held; local copies stay per §3 note below | `app/src/main/AndroidManifest.xml:47-59`, `:285-360`; `app/src/main/java/org/evensteven/phone/sms/AndroidInboundSmsAdapter.kt:52-69`; `app/src/main/java/org/evensteven/phone/sms/AndroidSmsProviderGateway.kt:43-65`, `:127-135`; `app/src/main/java/org/evensteven/phone/sms/AndroidSmsSender.kt:97`; `sms-inbound/src/main/kotlin/org/evensteven/smsinbound/InboundSmsAssembly.kt:82-99`; `app/src/main/java/org/evensteven/phone/sms/eligibility/AndroidSmsDeliveryRuntime.kt:69-70` |
| SIP/VoIP messages (distinct from carrier SMS) | SIP MESSAGE/chat body, remote address/name, account id, timestamps — sent via the SIP engine and stored in `voip_messages.db` | Body leaves to the SIP service/peer; copy stays local | `app/src/main/java/org/evensteven/phone/messaging/VoipMessageRepository.kt:18-19`; `engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt:298-304` |
| SMS proof modules | Pure-Kotlin assembly/persistence/prover contracts under `sms-inbound`, `sms-persistence`, `sms-provider`; linked always in every `:app` build (#1299 merge, plain `implementation()`) | resolved for every build now (always linked) | `app/build.gradle.kts` (`implementation(project(":sms-inbound"))` and siblings); `sms-inbound/src/main/kotlin/org/evensteven/smsinbound/InboundSmsAssembly.kt:12-24` |

## 5. Microphone, camera and Bluetooth usage points

| Sensor/radio | Usage point | Leaves device? | Citation |
|---|---|---|---|
| Microphone | `core.setMicEnabled(!muted)` on mute toggle; microphone foreground-service type declared for calls | Yes — transmitted call audio when unmuted/in a call | `engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt:1645`; `app/src/main/AndroidManifest.xml:33` |
| Microphone | First-need request at call placement includes `RECORD_AUDIO` (#1105); startup ask no longer includes it | — | `app/src/main/java/org/evensteven/phone/ui/MainActivity.kt`; `ui/src/main/java/org/evensteven/phone/ui/MainPermissionDecisions.kt` |
| Camera | `call.isCameraEnabled` set on video toggle/accept; `core.videoDevice` switched; camera permission checked before video, requested on demand | Yes — video frames to the call peer when camera is enabled | `engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt:1242`; `:1269`; `:1282-1296`; `:1314`; `ui/src/main/java/org/evensteven/phone/ui/MainPermissionDecisions.kt:48-49` |
| Camera | Video capture/display enabled on the Linphone core; front camera pre-selected; automatic video initiation/acceptance policy disabled | Yes, as above, only when the user enables/accepts video | `engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt:226-233` |
| Bluetooth audio | Bluetooth listed as an audio-route/device type; sound devices reloaded and selection retried for Bluetooth routes; `BLUETOOTH_CONNECT` requested on Android 12+ | No (audio goes to the user's headset via Android) | `sip-api/src/main/kotlin/org/evensteven/phone/sip/SipAudioDevicePolicy.kt:28-39`; `engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt:1828-1845`; `ui/src/main/java/org/evensteven/phone/ui/MainPermissionDecisions.kt:15-17` |
| Bluetooth (scanner/peripheral) | **None found** — no Bluetooth scanning/pairing API use in the searched source; Bluetooth is used as an audio route only | — | Method grep over `app/src/main/java` (see §9 note) |

| Call recording (consent-gated, local only) | Recording can start only from the in-call toggle when the persisted recording-consent pref is on, `RECORD_AUDIO` is granted, and the engine reports support; audio is written by the engine into the private `recordings/` directory (see §3) and never leaves the device from this code path. The baresip adapter refuses recording. Playback/share/export beyond in-app deletion was not found in the searched source (**UNKNOWN**, U13) | No (private app files) | `data/src/main/kotlin/org/evensteven/phone/data/RecordingConsent.kt:8-19`; `app/src/main/java/org/evensteven/phone/data/SettingsRepository.kt:293-294`; `data/src/main/kotlin/org/evensteven/phone/data/SettingsSnapshotMapper.kt:133`; `service/UnifiedCallCoordinator.kt:995-1010`, `:1037`, `:1087`; `sip/LinphoneEngine.kt:1681-1687`; `ui/incall/InCallActivity.kt:70-77`; `sip/baresip/BaresipSipEngine.kt:1276-1281` |

Maintainers must confirm the shipped variant actually wires this feature
before the privacy notice's recording bullet is treated as shipped
behaviour (U6/U13).

Call recording (issue #60, opt-in, default off) exists in the source:
it requires the persisted Settings opt-in plus an explicit per-call
consent dialog plus `RECORD_AUDIO`, writes a `.partial.wav` file inside
private app storage (`filesDir/recordings/`, backups disabled in the
manifest), publishes it atomically on engine-confirmed stop, and stops
on hold/call-end/permission-loss/merge. See `docs/RECORDING.md` for the
gate table and the remaining device-proof items; maintainers should
confirm against the shipped variant (folded into U6).

## 6. Analytics, crash reporting and telemetry — presence or absence

**Absent in the searched source.** Evidence:

| Check | Result | Citation |
|---|---|---|
| Dependency catalogue | Libraries are AndroidX/Compose, coroutines, JUnit, sqlite-jdbc (test), zxing-android-embedded (QR scanner, decodes on the device), and `linphone-sdk-android` only — no analytics/crash SDK listed | `gradle/libs.versions.toml:14-31` |
| Firebase/GMS exclusion | `com.google.firebase` and `com.google.android.gms` groups are excluded from the Linphone dependency | `app/build.gradle.kts:268-269` |
| Manifest merger removal | Linphone's optional Firebase messaging service is removed via `tools:node="remove"` ("Zero GMS") | `app/src/main/AndroidManifest.xml:202-204` |
| Push code comments | Push stack described as zero Google Play Services/Firebase in the UnifiedPush/direct-ntfy code | `feature-push-android/src/main/java/org/evensteven/phone/push/PushNotificationManager.kt:14`; `feature-push-android/src/main/java/org/evensteven/phone/push/UnifiedPushReceiver.kt:8-9` |
| Telemetry claims in UI/comments | Settings screen text claims "100% Telemetry Free • Zero GMS"; engine comment claims zero push telemetry | `app/src/main/java/org/evensteven/phone/ui/settings/SettingsAppearanceSections.kt:390`; `engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt:46` |
| SDK-level behaviour | **UNKNOWN** — the tree cannot prove what the prebuilt `linphone-sdk-android` (`gradle/libs.versions.toml:31`) or `tailscale-bridge.aar` (`app/build.gradle.kts:260`) do at runtime; resolve with an SDK inventory + merged-manifest + traffic capture (U1/U2) | `gradle/libs.versions.toml:31`; `app/build.gradle.kts:260` |

Diagnostics that *do* exist are local: SIP log lines are kept in memory/on
screen, gated to Logcat in debug builds, and only leave the device if the
user copies them to the clipboard (§7).

## 7. Local leak surfaces (logs, clipboard, notifications)

| Surface | What can appear | Citation |
|---|---|---|
| SIP/diagnostic log panel | Log lines (which may include addresses/account labels/numbers per `PRIVACY.md:20`); panel has clear and copy actions; engine `log()` writes to Logcat only in debug builds and otherwise forwards to the in-app listener in memory | `app/src/main/java/org/evensteven/phone/ui/settings/SettingsDialogs.kt:555-611`; `engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt:2522-2525`; `PRIVACY.md:20` |
| Clipboard (user-initiated copy) | SIP log payload ("EvenSteven SIP Log"), UnifiedPush/direct-ntfy endpoint ("Push Endpoint"), SIP message body, contact phone number | `app/src/main/java/org/evensteven/phone/ui/settings/SettingsDialogs.kt:408`; `app/src/main/java/org/evensteven/phone/ui/settings/SettingsDialogs.kt:599-608`; `app/src/main/java/org/evensteven/phone/ui/messages/MessagesTab.kt:326`; `app/src/main/java/org/evensteven/phone/ui/contacts/ContactCardSheet.kt:260` |
| Notifications / lock screen | Incoming-call notifications are `VISIBILITY_PUBLIC` with caller name/number and line label; message notifications show sender and body via `BigTextStyle` | `app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt:283-313`; `app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt:465`, `:499`; `app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt:668` |
| In-call screen on lock screen | In-call activity is `showWhenLocked`/`turnScreenOn` | `app/src/main/AndroidManifest.xml:139-140` |

## 8. Summary: leaves the device vs stays local

- **Leaves, only when the corresponding feature is used:** dialled numbers
  and call media to the carrier/Android telephony stack; SIP signalling,
  authentication, message bodies and media to the user-configured SIP
  server and call peer; device IP/port to `stun.zadarma.com` for
  non-local, non-tailnet accounts; topic/token/IP to the chosen ntfy
  server and endpoint material to the chosen UnifiedPush distributor (and
  to the SIP registrar if RFC 8599 push is enabled); device identity/auth
  to the chosen Tailscale control plane when embedded Tailscale is on;
  browser requests to the privacy-policy and Tailscale-login URLs only
  when the user taps them; the caption model archive from
  `github.com` when the user sets up live captions on a phone with a supported NPU and agrees; caption text to a paired remote-control
  device during its session, if remote control is on (switch-on lab builds only; default
  builds ship no remote control); carrier SMS/MMS (proof flavour only, §4) via
  the mobile carrier when the default-SMS role is held. Citations: §2 rows.
- **Stays local:** contacts and system call-log reads (except deletion of
  selected system entries); local SQLite history/favourites/messages and
  personal caller labels (never uploaded — the label store has no network
  code path, §3 `caller_labels` row);
  SIM custom names; plain settings preferences; Keystore-encrypted SIP
  accounts/secrets; call audio/video with the headset path; in-memory SIP
  logs unless the user copies them. Citations: §3–§7 rows.
- **No account with the app maker is required to open/use the dialer**
  per the existing policy, and no analytics/crash SDK was found in source
  (§6) — the app-maker-account statement is `PRIVACY.md:5`, to be
  reconfirmed for the shipped variant (U6).

## 9. UNKNOWNs for maintainers (explicit)

Nothing below is asserted; each item names what would resolve it.

| ID | Unknown | Why the tree cannot answer it | What would resolve it |
|---|---|---|---|
| U1 | Runtime behaviour of prebuilt SDKs (`linphone-sdk-android`, `tailscale-bridge.aar`, native `.so` plugins): extra endpoints, telemetry, or provisioning calls | Only their declared dependencies/integration points are in source | SDK inventory of the exact release artefacts + merged manifest + network capture on a test build |
| U2 | Whether Linphone contacts a provisioning/account-assistant service (e.g. for `sip.linphone.org` accounts) | No provisioning host in source text; engine created with null config at `engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt:163` | Traffic capture with a preset account; SDK docs/config audit for the shipped SDK version |
| U3 | Update-check behaviour (in-app, F-Droid, or store) | No update-check code found in `app/src/main`; channel lives outside the app source | Release-channel record for the shipped variant; check the delivered build's update path |
| U4 | Library-merged permissions/SDKs in the shipped build (cf. `scripts/play-permissions.txt`) | This inventory covers the main manifest only | Merged-manifest diff for the exact release build (cf. `PLAY-READINESS.md:85-95`) |
| U5 | Purpose/contactability of `android.googlesource.com` strings inside `libmsamr.so` | Binary-only string; no source reference | Native-library strings audit + runtime capture with AMR enabled |
| U6 | Exact shipped variant: engine selection (Linphone vs the candidate baresip adapter), `smsRoleProof` flavour on/off, and whether the consent-gated recording toggle (§5) is wired/enabled in the shipped build | Baresip code states nothing selects it; flavour and recording wiring are build-time/product flags | Release record naming variant/flavour/commit; merged-manifest and APK inventory for that build |
| U7 | Server-side retention/logging by each SIP provider, ntfy/UnifiedPush distributor, STUN operator, and Tailscale/Headscale control plane (including IP-derived approximate location) | Retention is the operator's practice, not in this tree; existing policy already warns it varies (`PRIVACY.md:12-15`) | Each operator's own policy/terms; maintainer review before naming any operator in the notice |
| U8 | Default control-plane hostname used by tsnet when the control URL is blank, and contents of `tsnet-state/` | Default lives inside the Go `tailscale.com` library (`tailscale-bridge/go.mod:7`), not this source | tsnet library version audit + on-device inspection of `tsnet-state/` / capture |
| U9 | BareSIP engine network behaviour if it were ever selected | Adapter is a candidate only; native port is injected | Variant record (U6) plus capture of any build that wires a native port |
| U10 | Whether older call/message rows beyond the visible recents list persist indefinitely in the shipped build, and any OEM backup behaviour despite `allowBackup=false` | Calls: each history source keeps its newest `RECENTS_HISTORY_CAP` (2000) rows for display (#1296); messages keep their own `LIMIT 200`; backup is manifest-disabled, but OEM/store behaviour is external | On-device test on the release candidate; full-backup/scoped-storage check |

| U11 | Whether a configured SOCKS5 signaling proxy is actually traversed, clamped, or dropped by the Linphone engine (§2 SOCKS5 row) | Route fields are logged as 'not applied by this engine' when `droppedOrClampedFields` is non-empty; the Linphone branch was not traced | Engine-branch trace + traffic capture with a SOCKS5 test account |
| U12 | Whether `screening-core` or the screening service makes any network call or stores anything beyond the `evensteven_settings` screening policy (§3) | Module bodies were not audited for network/storage beyond the settings persistence point | screening-core audit + merged-manifest/traffic check on a screening-enabled build |
| U13 | Whether recordings can be played back, shared, or exported from any UI surface, and their retention/deletion beyond the in-app delete path (§5) | Only creation (private `recordings/`) and deletion inside that directory were traced | UI audit of every recordings/ consumer + shipped-variant confirmation (U6) |
| U14 | Semantics/retention of `feature_state` records (which optional features write what, and when records are cleared) | Store location/codec traced (`AppFeatureWiring.kt:36-54`); per-feature record contents not inventoried | Feature-by-feature record audit against the shipped variant |

*End of draft inventory. Companion notice: `docs/PRIVACY-NOTICE-DRAFT.md`
(mirrors the public policy at
<https://www.aitokenfurnace.com/projects/evensteven/privacy/>, owner
decision 2026-12-18). Guard test: `scripts/test_data_flow_inventory.py`.
Clean-install/feature cross-check record: `docs/PRIVACY-AC3-CHECKLIST.md`.*
