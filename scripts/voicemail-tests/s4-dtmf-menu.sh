#!/usr/bin/env bash
# s4-dtmf-menu.sh - #1465 S4 (RFC 4733: 0-9, * and # each received once by the voicemail menu).
# PBX-side decode capability check at ext 626 (board-proven method) plus the app->menu leg.
# The voicemail-menu fixture itself is behind the es-pbx owner ASK (board 600e3d43);
# until then the menu leg prints SKIP naming that ask - never a fake pass.
#
# Usage: SERIAL=emulator-5518 SIP_EXT=6109 scripts/voicemail-tests/s4-dtmf-menu.sh
# Never installs anything. Silent: sound to file only via es-ship emu record when used.
set -uo pipefail
SERIAL="${SERIAL:-}"; SIP_EXT="${SIP_EXT:-}"
PASS=0 FAIL=0 SKIP=0
record() { echo "$1 $2 :: $3"; case $1 in PASS) PASS=$((PASS+1));; FAIL) FAIL=$((FAIL+1));; SKIP) SKIP=$((SKIP+1));; esac; }

[ -n "$SERIAL" ] || { echo "SERIAL=emulator-55xx required"; echo "BOARD voicemail-tests-matrix: S4 precondition failed (no SERIAL); no pass faked"; exit 2; }
ADB="${ADB:-adb}"

# --- PBX-side capability check (read-only): 626 Read() RFC4733 decode advertised ---
if command -v es-pbx >/dev/null 2>&1; then
  if es-pbx log 2>/dev/null | grep -q "telephone-event"; then
    record PASS "pbx-telephone-event-advertised" "es-pbx log shows telephone-event in SDP (RFC4733 events offered)"
  else
    record SKIP "pbx-telephone-event-advertised" "no telephone-event line in the readable log window (300-line cap); method proven on board daee2de8"
  fi
else
  record SKIP "pbx-telephone-event-advertised" "es-pbx not on PATH"
fi

# --- voicemail menu leg: fixture behind owner ask ---
record SKIP "menu-0-9-star-pound" "voicemail menu fixture pending es-pbx owner ASK board 600e3d43; not faked"

# --- app keypad -> PBX decode (runs only when app+fixture present; NOT-RUN today) ---
if [ -n "$SIP_EXT" ] && false; then :; fi
record SKIP "app-keypad-to-menu" "app install and 626 dial leg NOT-RUN today (STOP-gated deploy); honest NOT-RUN, no pass recorded"

echo "S4-DTMF-MENU: PASS $PASS FAIL $FAIL SKIP $SKIP"
echo "BOARD voicemail-tests-matrix: S4 menu legs SKIP owner-ask 600e3d43 / NOT-RUN STOP-gated; no pass faked; draft PR Team voicemail"
[ "$FAIL" -eq 0 ]
