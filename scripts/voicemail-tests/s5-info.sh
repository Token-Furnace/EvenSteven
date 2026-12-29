#!/usr/bin/env bash
# s5-info.sh - #1465 S5 SIP INFO DTMF keys where the server is set to INFO.
# Matrix: "Same keys where the server is set to INFO; app support not verified" -> app leg SKIP naming that.
# PBX-side INFO fixture behind es-pbx owner ASK (board 600e3d43); Linphone sends RFC2833 RTP events only
# (LinphoneEngine.kt:3552-3556), baresip DTMF transmit not built -> app INFO leg cannot run today.
set -uo pipefail
record() { echo "$1 $2 :: $3"; }
record SKIP "s5-info-keys-pbx-side" "PBX INFO fixture pending es-pbx owner ASK board 600e3d43"
record SKIP "s5-info-app-leg" "app SIP INFO support not verified per matrix; Linphone=RFC2833 only, baresip DTMF not built (#749)"
echo "S5-INFO: SKIPs recorded, no pass faked"
echo "BOARD voicemail-tests-matrix: SKIPs above name issues/asks; no pass faked; draft PR Team voicemail"
exit 0
