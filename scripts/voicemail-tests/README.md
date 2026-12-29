# scripts/voicemail-tests - #1465 Standards S1-S11 + emulator smoke rows 1,2,9,13,14,20

Lab PBX and emulator tests for the voicemail use-case matrix in issue #1465.
Made-up numbers only, silent (files only, never audible), no real calls, no phone,
no real trunk: the lab PBX inbound stays DISARMED and every dial target is a lab
61XX/60xx/62x extension or a made-up number. Nothing here installs an APK (signer
rules: build with es-ship, install with the deploy command).

Scope per the dispatch: Standards tests S1-S11 plus emulator smoke rows 1, 2, 9,
13, 14, 20. SEPARATE from the #1461/#1462 voicemail-build job: legs that are exactly
that job's acceptance items are NOT duplicated here - they are named and skipped
(see OWNERSHIP below). Tests for features not built yet (#1463 MWI, #1464 SIM MWI,
#1462 SIP voicemail number, #1466 visual voicemail) are PBX-side checks/fixtures or
SKIP lines naming the issue. A SKIP is never a pass; nothing here fakes a pass.

## Method report (FIRST, per dispatch) - which methods work

Checked 2026-12-27 on emulator-5518 (VM196 es196x2, Android 16, claim board
f6c1663e) and emulator-5590/5596 read-only; PBX surface via es-pbx door verbs only.

| Method | Verdict | Evidence |
|---|---|---|
| emulator SMS `sms send` (text) | WORKS | `adb -s emulator-5518 emu sms send 15551239999 "plain text test"` -> OK; `content query content://sms` Row address=+15551239999 body delivered |
| emulator SMS PDU injection `sms pdu HEX` | VERB EXISTS, delivery NOT verified | `emu sms pdu <hex>` returns OK on 5590/5518/5514 but crafted SMS-DELIVER PDUs (SMSC none/with, fo 0x00/0x04 variants) produced no provider row, no GsmInboundSmsHandler activity on 5518/5514. Console help: "used internally when one emulator sends SMS messages to another instance". Marked (?) per matrix; S9/S10 drivers SKIP the injection leg until a delivery-verified PDU vector or modem-simulator flag is shown (owner: emu infra) |
| voicemail number on emulator | WORKS (carrier-config route), app-label leg pending build | `adb root; cmd phone cc set-value -p default_vm_number_string 5550099` persists, readback `default_vm_number_string STRING "5550099"`; unset back to null afterwards. `tel:voicemail` places a call (Telecom handle tel:voicemail -> ACTIVE). Whether TelephonyManager.getVoiceMailNumber() surfaces it is checked in smoke row 1 with the app label "Voicemail" (needs install, STOP-gated today) |
| PBX DTMF decode RFC 4733 | WORKS at ext 626 | board daee2de8: PBX 626 Read() rfc4733 pt100/8000 singles 0/*/5 decode OK (multi-digit corruption was client-side app FAIL, root cause app); release verify 03f151b5 proves events flow. Asterisk answers telephone-event/8000 fmtp 0-16 |
| PBX MWI (RFC 3842/6665) | UNCONFIRMED read-only | Allow headers advertise SUBSCRIBE/NOTIFY both sides; no MWI transaction observable; res_pjsip_mwi not observable; owner ASK posted (board 600e3d43) |
| PBX SIP INFO DTMF | UNCONFIRMED | INFO in Allow both sides; no INFO transaction observed; app support unverified (Linphone sends RFC2833 RTP events only, LinphoneEngine.kt:3552-3556; baresip DTMF transmit not built) |
| PBX RFC 4458 voicemail URI | UNCONFIRMED | no voicemail mailbox extensions or URI dialplan visible read-only; owner ASK posted |
| PBX History-Info/Diversion | capability advertised | Asterisk `Supported: ... histinfo` verbatim; no headers observed; forwarding fixture behind owner ASK |
| PBX codecs | WORKS today G.711/G.722 only | Asterisk answers/offers PCMU/8000 + G722/8000 + telephone-event only (S8 standard scope); per-codec allow= exts blocked pending owner (board b8b2dc95) |
| emulator network states | WORKS | console `gsm voice unregistered\|home\|roaming\|searching\|denied\|off\|on` states listed by `help gsm voice`; `gsm signal` rssi; row 13 driver uses them on a claimed emulator |
| emulator without SIM | WORKS (restart) | `emulator -help` lists `-no-sim device has no SIM card`; golden AVDs google_apis android-36 only; row 14 driver needs a -no-sim restart (cold boot) - owner: emu lane |
| Android versions per API level | NOT available in lab images | /opt/android-sdk/system-images has android-35, android-36 only on VM171/136/142 -> row 9 Emu per API level SKIP naming infra (no android-11 image); Unit fake-platform legs remain |
| TalkBack on emulator | WORKS (package present) | `pm list packages` shows com.google.android.marvin.talkback on google_apis emulator; utterance-grep telemetry is a GAP (docs/remote-api/telemetry-needs.md:139 marked no telemetry) -> row 20 TalkBack utterance leg SKIP naming gap; Compose semantics legs run |
| PBX SIP MESSAGE between 61XX | labmsg pair verified | board afab2ebd: [labmsg] MessageSend 6186->6187 verified; baseline [lab] Dial Message/ast_msg_queue bodies NEVER delivered; MSG21 staged patch pending owner integration |

## OWNERSHIP (no duplication with #1461/#1462 voicemail-build job)

Skipped legs that belong to the other job's acceptance items, named:
- hold-1 long-press dial voicemail emu smoke = #1461 acceptance item 3 (branch
  fix/1461-1462-voicemail owns it). Row 1 here covers keypad tones to the menu and
  the "Voicemail" label only, never the hold-1 gesture.
- SIP account voicemail number field/call smoke = #1462 acceptance item 3. Row 14's
  SIP-voicemail-works leg skipped naming #1462; row 14's SIM-voicemail-not-offered
  leg needs an emu -no-sim restart (cold boot, lane owner) - SKIP naming infra until then,
  NOT-RUN today; never faked.
- #1461 acceptance items 1-2 (decision unit tests, compose long-press) not touched.

## Standards tests

| ID | Status here | File |
|---|---|---|
| S1 RFC 3842 parser | SKIP naming #1463 (parser tests are #1463 acceptance item 1; MWI not built on main, grep Message-Summary zero) | s1-skip.md |
| S2 RFC 6665/3842 subscribe/NOTIFY | PBX-side fixtures + app SKIP naming #1463; owner ASK 600e3d43 | s2s3-mwi.sh |
| S3 unsolicited NOTIFY / 481 | same | s2s3-mwi.sh |
| S4 RFC 4733 keys to menu | driver ready; menu fixture behind owner ASK; PBX-side 626 decode capability check included; app multi-digit corruption known client-side FAIL (board daee2de8) - assert honestly | s4-dtmf-menu.sh |
| S5 SIP INFO keys | PBX-side INFO fixture only; app support unverified -> app leg SKIP naming S5-standard ("app support not verified" per matrix) | s5-info.sh |
| S6 RFC 4458 URI dial | PBX-side fixture behind owner ASK; app leg SKIP naming #1462 (SIP voicemail number not built) | s6-uri.sh |
| S7 forwarded call History-Info/Diversion | PBX-side fixture behind owner ASK; app log-truthfulness legs runnable on main wiring (SipCallTransitions.kt:153-159) once fixture exists | s7-forward.sh |
| S8 codec playback audible | driver ready G.711/G.722 (PBX offers exactly these); voicemail playback fixture behind owner ASK; emu record WAV pair | s8-codec-playback.sh |
| S9 TS 23.038 DCS groups | Emu PDU injection method (?) per report -> SKIP injection leg naming method-gap; platform-side DCS checks via sms send text where applicable | s9s10-pdu.sh |
| S10 TS 23.040 UDH/TP-PID | same; app strict parse pins exist (AndroidInboundSmsAdapter.kt:218-284 MTI DELIVER/PID 0/TP-SCTS) | s9s10-pdu.sh |
| S11 OMTP TS.46 VVM SMS | app never sends/swallows VV SMS: repo-wide grep VisualVoicemail zero matches on main; role-gate unit naming #1466; Emu leg SKIP naming #1466 | s11-vvm.sh |

## Smoke rows

Row 1 SIM basic voicemail: keypad tones to menu (S4 shared) + "Voicemail" label via
BuiltInNumberNames on a made-up voicemail number (carrier-config route above);
hold-1 gesture excluded (OWNERSHIP).
Row 2 no voicemail on plan: clear message never silent no-op - emu with no number
(unset carrier config); dial-voicemail leg owned by #1461 acceptance -> SKIP naming
#1461; assert only that no silent no-op path exists in logs (never-fake-pass).
Row 9 Android versions: Unit fake-platform legs exist in repo; Emu per API level SKIP
naming infra (no android-11 image).
Row 13 roaming/no service: emu network states WORKS; driver asserts failure shown
with reason + no retry loop from app logs on a claimed emulator (NOT-RUN until app
install unblocked).
Row 14 Wi-Fi only no SIM: SIM voicemail not offered leg; SIP voicemail works leg SKIP
naming #1462.
Row 20 hearing/TTY/screen reader: Compose semantics legs (existing patterns
app/src/androidTest/.../SemanticsRegressionTest.kt); TalkBack utterance leg SKIP naming
telemetry gap; large-text leg via Compose fontScale semantics.

Every driver prints PASS|FAIL|SKIP <CASE> :: <facts> and BOARD lines; exit 0 only when
no FAIL. Nothing is recorded as a pass without a run naming the build.
