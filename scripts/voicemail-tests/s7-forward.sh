#!/usr/bin/env bash
# s7-forward.sh - #1465 S7 RFC 7044/5806: forwarded call with History-Info or Diversion: log stays truthful;
# malformed headers ignored. Asterisk advertises histinfo (Supported: ... histinfo verbatim in es-pbx log).
# Forwarding fixture behind es-pbx owner ASK (board 600e3d43). App has no History-Info/Diversion parsing on main
# (grep zero) -> "malformed ignored" is trivially true by absence; assert log truthfulness wiring once fixture exists:
# SipCallTransitions.kt:153-159 MISSED/REJECTED/INCOMING; 3xx redirect -> FAILED SipEndReason.kt:33-34 no diversion branch.
set -uo pipefail
record() { echo "$1 $2 :: $3"; }
record SKIP "s7-forward-history-info-log-truthful" "forwarding fixture pending es-pbx owner ASK board 600e3d43"
record SKIP "s7-diversion-log-truthful" "same fixture pending"
record SKIP "s7-malformed-headers-ignored" "app parses none on main (grep zero) - assert-by-absence pin runs with fixture"
echo "S7-FORWARD: SKIPs recorded, no pass faked"
echo "BOARD voicemail-tests-matrix: SKIPs above name issues/asks; no pass faked; draft PR Team voicemail"
exit 0
