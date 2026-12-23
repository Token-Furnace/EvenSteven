#!/usr/bin/env bash
# wav-proof.sh - #845 lab WAV source + downlink recording E2E on one emulator.
#
# Reuses the app's own documented flow (scripts/lab-wav-verify.sh) and its
# scoring. When the checked-out lab-wav-verify.sh has the one-command
# `run ACCOUNT --dial` harness (worker 2's #845 harness), this delegates to it.
# Otherwise it runs the manual cycle: push the source WAV, arm it for ONE SIP
# account (LAB_SET_AUDIO), place the OUTGOING call to the PBX echo test 600,
# wait for the engine's lab_audio_src active=true line, end the call, pull the
# downlink WAV and correlate it with the source.
#
# Usage:
#   SERIAL=emulator-5598 ACCOUNT=<account-uuid-or-username> \
#     scripts/lab-proof/wav-proof.sh
#   SERIAL=... ACCOUNT=... SRC_WAV=tone.wav scripts/lab-proof/wav-proof.sh
#
# Environment:
#   SERIAL       adb serial (required)
#   ACCOUNT      SIP account UUID or unique SIP username (required)
#   SRC_WAV      source WAV; default: a generated 3 s tone
#   ECHO_NUMBER  PBX echo extension, default 600 (the only accepted target)
#   ADB          adb binary, default adb
#   CALL_SECONDS how long to stay in the call, default 5
#   MIN_CORRELATION  default 0.5
#
# Exit: 0 PASS, 1 FAIL, 2 setup/precondition failed, 3 not runnable here
# (prints exactly what is missing).
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
VERIFY="$ROOT/scripts/lab-wav-verify.sh"
PKG="${APP_PKG:-org.evensteven.phone}"
ADB="${ADB:-adb}"
SERIAL="${SERIAL:-}"
ACCOUNT="${ACCOUNT:-}"
SRC_WAV="${SRC_WAV:-}"
ECHO_NUMBER="${ECHO_NUMBER:-600}"
CALL_SECONDS="${CALL_SECONDS:-5}"
MIN_CORRELATION="${MIN_CORRELATION:-0.5}"

pass() { echo "PASS $*"; }
fail() { echo "FAIL $*"; exit 1; }
setup_fail() { echo "WAV PROOF: SETUP FAILED: $*" >&2; exit 2; }
skip() { echo "WAV PROOF: SKIP: $*"; exit 3; }

adb_() { "$ADB" -s "$SERIAL" "$@"; }
sh_() { adb_ shell "$@"; }

[ -n "$SERIAL" ] || setup_fail "SERIAL is required (the emulator serial, e.g. emulator-5598)"
[ -n "$ACCOUNT" ] || setup_fail "ACCOUNT is required (the armed SIP account UUID or SIP username)"
[ -f "$VERIFY" ] || skip "scripts/lab-wav-verify.sh is not in this checkout yet (it comes with #845; Phase B runs after the merge)"
[ "$ECHO_NUMBER" = "600" ] || setup_fail "only the PBX echo test 600 is a lab WAV target (got '$ECHO_NUMBER')"
command -v "$ADB" >/dev/null 2>&1 || setup_fail "adb not found: $ADB"
[ "$(adb_ get-state 2>/dev/null)" = "device" ] || setup_fail "adb cannot reach $SERIAL"
adb_ shell pm path "$PKG" >/dev/null 2>&1 || setup_fail "$PKG is not installed on $SERIAL"
adb_ shell run-as "$PKG" ls files >/dev/null 2>&1 || \
  setup_fail "$PKG is not a debuggable lab build (run-as refused)"

echo "WAV PROOF serial=$SERIAL account=$ACCOUNT echo=$ECHO_NUMBER"
bash "$HERE/build-line.sh" "$SERIAL"

# Worker 2's harness landed on its branch first; use it whenever present.
if grep -q '^cmd_run()' "$VERIFY"; then
  echo "wav-proof: delegating to scripts/lab-wav-verify.sh run (one-command harness)"
  args=(run "$ACCOUNT" --dial "$ECHO_NUMBER" --talk "$CALL_SECONDS" --threshold "$MIN_CORRELATION")
  [ -n "$SRC_WAV" ] && args+=(--src "$SRC_WAV")
  SERIAL="$SERIAL" ADB="$ADB" "$VERIFY" "${args[@]}"
  rc=$?
  if [ "$rc" = 0 ]; then echo "WAV PROOF: PASS"; else echo "WAV PROOF: FAIL exit $rc"; fi
  exit "$rc"
fi

SCRATCH="$(mktemp -d "${TMPDIR:-/tmp}/lab-wav-proof.XXXXXX")"
trap 'rm -rf "$SCRATCH"' EXIT

if [ -z "$SRC_WAV" ]; then
  SRC_WAV="$SCRATCH/source.wav"
  python3 - "$SRC_WAV" <<'PY'
import math, struct, sys, wave
path = sys.argv[1]
rate = 8000
with wave.open(path, "wb") as w:
    w.setnchannels(1); w.setsampwidth(2); w.setframerate(rate)
    w.writeframes(b"".join(
        struct.pack("<h", int(12000 * math.sin(2 * math.pi * 440 * i / rate)))
        for i in range(rate * 3)))
print(path)
PY
fi
[ -f "$SRC_WAV" ] || setup_fail "source WAV not found: $SRC_WAV"

PUSHED="$(SERIAL="$SERIAL" ADB="$ADB" "$VERIFY" push "$SRC_WAV" proof-source.wav)" || \
  fail "could not push the source WAV"
echo "pushed $PUSHED"
SERIAL="$SERIAL" ADB="$ADB" "$VERIFY" set "$ACCOUNT" proof-source.wav --once proof-downlink.wav || \
  fail "LAB_SET_AUDIO was refused for account $ACCOUNT (see the EvenStevenLabAudio ack above)"

adb_ logcat -c
sh_ am start -a android.intent.action.CALL -d "tel:$ECHO_NUMBER" >/dev/null 2>&1 || \
  fail "could not fire the ACTION_CALL intent for $ECHO_NUMBER"

armed=0
for _ in $(seq 1 120); do
  if adb_ logcat -d -s EvenStevenSip:I 2>/dev/null | grep -q "lab_audio_src.*dialed=$ECHO_NUMBER.*active=true"; then
    armed=1; break
  fi
  sleep 0.5
done
if [ "$armed" != 1 ]; then
  adb_ logcat -d -s EvenStevenSip:I EvenStevenLabAudio:I 2>/dev/null | grep -E "lab_audio" | tail -10
  fail "no lab_audio_src active=true for $ECHO_NUMBER: the armed account was not the line that dialed (select it as the outgoing line) or the call never connected"
fi
pass "lab WAV source armed on the outgoing $ECHO_NUMBER call"

sleep "$CALL_SECONDS"
sh_ input keyevent 6 >/dev/null 2>&1 || true   # KEYCODE_ENDCALL
sleep 3

DEST="$SCRATCH/downlink.wav"
SERIAL="$SERIAL" ADB="$ADB" "$VERIFY" pull proof-downlink.wav "$DEST" >/dev/null || \
  fail "downlink WAV was not written (pull failed)"
SERIAL="$SERIAL" ADB="$ADB" "$VERIFY" clear "$ACCOUNT" >/dev/null 2>&1 || true

SCORE_LINE="$("$VERIFY" correlate "$SRC_WAV" "$DEST")" || true
echo "$SCORE_LINE"
SCORE="$(echo "$SCORE_LINE" | sed -n 's/.*correlation=\([0-9.]*\).*/\1/p')"
[ -n "$SCORE" ] || fail "the scorer printed no correlation: $SCORE_LINE"
python3 - "$SCORE" "$MIN_CORRELATION" <<'PY' || fail "correlation $SCORE below $MIN_CORRELATION"
import sys
sys.exit(0 if float(sys.argv[1]) >= float(sys.argv[2]) else 1)
PY
pass "downlink correlates with the source (correlation=$SCORE >= $MIN_CORRELATION)"
echo "WAV PROOF: PASS"
