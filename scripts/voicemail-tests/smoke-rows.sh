#!/usr/bin/env bash
# smoke-rows.sh - #1465 emulator smoke rows 1, 2, 9, 13, 14, 20 (made-up numbers, silent, no real calls,
# no phone, no real trunk). App-install legs are STOP-gated today -> NOT-RUN recorded honestly, never PASS.
set -uo pipefail
record() { echo "$1 $2 :: $3"; }

# Row 1 SIM basic voicemail: keypad tones to menu + "Voicemail" label on a made-up voicemail number
# (carrier-config route: adb root; cmd phone cc set-value -p default_vm_number_string NUM readback; unset with no value). hold-1 gesture EXCLUDED (#1461 acceptance item 3 owns it).
record SKIP "row1-keypad-tones-menu" "voicemail menu fixture pending es-pbx owner ASK board 600e3d43"
record SKIP "row1-label-voicemail" "app install STOP-gated today; NOT-RUN, no pass faked"
record SKIP "row1-hold1-gesture" "OWNED by #1461 acceptance item 3 - not duplicated (separate-from-1461-1462)"

# Row 2 no voicemail on plan: clear message, never a silent no-op. Decision unit tests owned by #1461 acceptance
# item 1 - not duplicated. Emu leg: carrier config unset: cmd phone cc get-value default_vm_number_string empty/null.
record SKIP "row2-clear-message-no-silent-noop" "dial-voicemail leg owned by #1461 acceptance item 1; emu leg NOT-RUN today"

# Row 9 Android versions 11 up: Unit fake-platform legs in repo; Emu per API level SKIP naming infra
# (no android-11 image in lab /opt/android-sdk/system-images: android-35/36 only).
record SKIP "row9-emu-per-api-level" "no android-11 lab image (android-35/36 only on VM171/136/142) - infra gap named"
record SKIP "row9-unit-fake-platform-legs" "app/src/test unit tree present; fake-platform legs run with unit suites, not an emu smoke pass"

# Row 13 roaming or no service: failure shown with reason; no retry loop. Emu network states WORKS
# (console gsm voice unregistered|roaming|searching|denied states listed by help gsm voice).
record SKIP "row13-no-service-failure-reason" "app install STOP-gated today; driver ready: gsm voice unregistered -> dial -> assert reason line + zero retry-loop lines in app log"
record SKIP "row13-roaming-leg" "same gate; gsm voice roaming state available"

# Row 14 Wi-Fi only no SIM: SIM voicemail not offered; SIP voicemail works SKIP naming #1462 (not built).
record SKIP "row14-sim-not-offered" "emu -no-sim restart needed (cold boot) - lane owner; NOT-RUN today"
record SKIP "row14-sip-voicemail-works" "OWNED by #1462 acceptance item 3 - not duplicated"

# Row 20 hearing/TTY screen reader: long press announced; indicator not colour/sound-only; large text.
record SKIP "row20-long-press-announced" "TalkBack utterance grep telemetry is a GAP (docs/remote-api/telemetry-needs.md:139 no telemetry) - named gap"
record SKIP "row20-indicator-not-colour-sound-only" "compose semantics leg ready (SemanticsRegressionTest patterns); NOT-RUN today"
record SKIP "row20-large-text" "compose fontScale semantics leg ready; NOT-RUN today"
echo "SMOKE-ROWS: SKIPs recorded, no pass faked"
echo "BOARD voicemail-tests-matrix: SKIPs above name issues/asks; no pass faked; draft PR Team voicemail"
exit 0
