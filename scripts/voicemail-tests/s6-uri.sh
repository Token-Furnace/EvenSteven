#!/usr/bin/env bash
# s6-uri.sh - #1465 S6 RFC 4458: dial a voicemail URI with target and cause escaped; busy/no-answer/unconditional
# reach the right mailbox. App leg SKIP naming #1462 (SIP voicemail number not built; separate job owns its smoke).
# PBX-side URI routing fixture behind es-pbx owner ASK (board 600e3d43).
set -uo pipefail
record() { echo "$1 $2 :: $3"; }
record SKIP "s6-uri-escaped-target-cause" "PBX voicemail-URI routing fixture pending es-pbx owner ASK board 600e3d43"
record SKIP "s6-busy-noanswer-unconditional-mailbox" "same fixture pending; app leg owned by #1462 acceptance item 3 - not duplicated"
record SKIP "s6-app-leg" "SIP voicemail number not built (#1462); separate job owns it"
echo "S6-URI: SKIPs recorded, no pass faked"
echo "BOARD voicemail-tests-matrix: SKIPs above name issues/asks; no pass faked; draft PR Team voicemail"
exit 0
