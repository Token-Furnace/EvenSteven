#!/usr/bin/env bash
# wav-hardening.sh - #845 WAV hardening on a PBX-proven emulator bench.
#
#   SERIAL=emulator-5598 ACCOUNT=<sip-account> EMU_VM=171 \
#     scripts/lab-proof/wav-hardening.sh ten|edges|all
#
# Assumes the lab (debug) APK is already installed and ONE real SIP account is
# provisioned in it, selected as the outgoing line, registered to the lab PBX.
# It never installs anything.
#
# ten    CALLS (default 10) complete lab cycles in a row: arm the WAV source
#        with a downlink record path, dial the bare echo test 600, talk, end,
#        pull the recording, score it against the source, and check the crash
#        buffer after every call. Any crash or score below THRESHOLD fails.
# edges  (a) remote hang-up mid-recording (needs es-pbx on this host)
#        (b) cancel while ringing, then the next lab call must still work
#        (c) arm a missing source WAV: refusal, no crash, no file audio
#        (d) arm a corrupt WAV: refusal or clean failure, no crash
#        (e) negative: dial 601 with a valid arm -> NOT_ECHO_TARGET refusal
# all    ten then edges, one summary.
#
# Environment:
#   SERIAL ACCOUNT       required
#   EMU_VM               drive adb through `seatssh EMU_VM` (emulator on
#                        another VM; needs SEATSSH and KH_ROOT)
#   TIP                  build id printed in the report (e.g. 6ffe62f5)
#   APK                  optional APK whose sha256 the installed build must match
#   CALLS TALK THRESHOLD  defaults 10, 6, 0.5
#   VERIFY               lab-wav-verify.sh (default scripts/lab-wav-verify.sh)
#   SEATSSH              seat ssh helper (default: seatssh on PATH)
#   KH_ROOT              folder of per-VM known-hosts folders (required with EMU_VM)
#
# Every case prints one greppable line:
#   PASS|FAIL|SKIP <CASE> :: <facts>
# and BOARD lines ready to paste. Exit 0 only when no FAIL was recorded.
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
VERIFY="${VERIFY:-$ROOT/scripts/lab-wav-verify.sh}"
PKG="${APP_PKG:-org.evensteven.phone}"
ADB="${ADB:-adb}"
SERIAL="${SERIAL:-}"
ACCOUNT="${ACCOUNT:-}"
EMU_VM="${EMU_VM:-}"
TIP="${TIP:-unknown-tip}"
APK="${APK:-}"
CALLS="${CALLS:-10}"
TALK="${TALK:-6}"
THRESHOLD="${THRESHOLD:-0.5}"
SEATSSH="${SEATSSH:-seatssh}"
KH_ROOT="${KH_ROOT:-}"
MODE="${1:-all}"

WORK="$(mktemp -d "${TMPDIR:-/tmp}/lab-wav-hardening.XXXXXX")"
trap 'rm -rf "$WORK"; [ -z "${SRC_PLACEHOLDER:-}" ] || rm -f "$SRC_PLACEHOLDER"; rm -f /tmp/lab-hardening-corrupt.wav' EXIT

PASS=0 FAIL=0 SKIP=0
declare -a BOARD_LINES=()

record() {
  local verdict=$1 name=$2 detail=$3
  case "$verdict" in
    PASS) PASS=$((PASS + 1)) ;;
    FAIL) FAIL=$((FAIL + 1)) ;;
    SKIP) SKIP=$((SKIP + 1)) ;;
  esac
  printf '%s %s :: %s\n' "$verdict" "$name" "$detail"
  BOARD_LINES+=("BOARD $verdict $name :: $detail")
}

adb_() { "$ADB" -s "$SERIAL" "$@"; }

crash_window() {
  adb_ logcat -d -b crash 2>/dev/null |
    grep -m3 -E "FATAL EXCEPTION|SIGSEGV|SIGABRT|Abort message|tombstone" || true
}

# ---------------------------------------------------------------- setup

[ -n "$SERIAL" ] || { echo "wav-hardening: SERIAL is required" >&2; exit 2; }
[ -n "$ACCOUNT" ] || { echo "wav-hardening: ACCOUNT is required" >&2; exit 2; }
[ -f "$VERIFY" ] || { echo "wav-hardening: no $VERIFY (run from the #845 branch)" >&2; exit 2; }

if [ -n "$EMU_VM" ]; then
  [ -n "$KH_ROOT" ] || { echo "wav-hardening: KH_ROOT is required with EMU_VM" >&2; exit 2; }
  WRAPPER="$WORK/adb-vm$EMU_VM"
  {
    echo '#!/usr/bin/env bash'
    printf 'exec %q %q %q ' "$SEATSSH" "$EMU_VM" "$KH_ROOT/$EMU_VM"
    printf '"/opt/android-sdk/platform-tools/adb $*"\n'
  } > "$WRAPPER"
  chmod +x "$WRAPPER"
  ADB="$WRAPPER"
fi

[ "$(adb_ get-state 2>/dev/null)" = "device" ] || { echo "wav-hardening: adb cannot reach $SERIAL" >&2; exit 2; }
adb_ shell run-as "$PKG" ls files >/dev/null 2>&1 ||
  { echo "wav-hardening: $PKG is not a debuggable lab build on $SERIAL" >&2; exit 2; }
if [ -n "$APK" ]; then
  base=$(adb_ shell pm path "$PKG" | sed -n 's/^package://p' | head -1)
  installed=$(adb_ exec-out cat "$base" 2>/dev/null | sha256sum | cut -d' ' -f1)
  wanted=$(sha256sum "$APK" | cut -d' ' -f1)
  [ "$installed" = "$wanted" ] ||
    { echo "wav-hardening: installed APK $installed != $APK $wanted (install it first, never adb install here)" >&2; exit 2; }
fi

FILES="/data/user/0/$PKG/files"
SRC_LOCAL="$WORK/source.wav"
python3 "$(dirname "$VERIFY")/lab-score.py" generate "$SRC_LOCAL" --seconds 3 >/dev/null
SRC_FOR_PUSH="$SRC_LOCAL"
SRC_PLACEHOLDER=""
if [ -n "$EMU_VM" ]; then
  # adb here is remote: `adb push` reads the file on the emulator host, but the
  # harness checks it exists locally first, so the same bytes are staged at the
  # same path on both hosts.
  SRC_FOR_PUSH="/tmp/lab-hardening-source.wav"
  cp "$SRC_LOCAL" "$SRC_FOR_PUSH"
  SRC_PLACEHOLDER="$SRC_FOR_PUSH"
  T=120 "$SEATSSH" "$EMU_VM" "$KH_ROOT/$EMU_VM" "cat > $SRC_FOR_PUSH" < "$SRC_LOCAL" || exit 2
fi

export ADB SERIAL
INSTALLED=$(adb_ shell dumpsys package "$PKG" 2>/dev/null | sed -n 's/.*versionName=//p' | head -1)
echo "WAV HARDENING tip=$TIP installed=${INSTALLED:-unknown} serial=$SERIAL account=$ACCOUNT mode=$MODE calls=$CALLS talk=${TALK}s threshold=$THRESHOLD"

# ---------------------------------------------------------------- helpers

# The receiver is addressed explicitly: an implicit LAB_ action is not
# delivered once the app is in the background on Android 16 (observed here).
wait_ack() {
  local i line
  for i in $(seq 1 60); do
    line=$(adb_ logcat -d -s EvenStevenLabAudio:I 2>/dev/null | grep -m1 "lab_audio_cmd" || true)
    if [ -n "$line" ]; then echo "$line"; return 0; fi
    sleep 0.25
  done
  return 1
}

arm_source() {          # $1 = source name already pushed, $2 = downlink name
  local src=$1 rec=$2 attempt
  # The ack is a logcat line, not a broadcast result: it can be missed when the
  # app is still tearing the previous call down. Two bounded attempts, then the
  # case fails with the readback in the log.
  for attempt in 1 2; do
    adb_ logcat -c >/dev/null 2>&1 || true
    adb_ shell am broadcast -a org.evensteven.phone.LAB_SET_AUDIO \
      -n "$PKG/.lab.LabAudioReceiver" \
      --es account_id "$ACCOUNT" \
      --es src_path "$FILES/lab-audio/$src" \
      --ez loop true \
      --es record_path "$FILES/lab-audio/$rec" \
      --es callee 600 --es direction outgoing >/dev/null 2>&1
    if wait_ack; then return 0; fi
    sleep 2
  done
  return 1
}

clear_audio() {
  adb_ shell am broadcast -a org.evensteven.phone.LAB_CLEAR_AUDIO \
    -n "$PKG/.lab.LabAudioReceiver" --es account_id "$ACCOUNT" >/dev/null 2>&1 || true
}

# Explicit component: the bare ACTION_CALL opens a resolver dialog when more
# than one app handles it, and nothing gets dialed.
dial_600() {
  adb_ shell am start -n "$PKG/.ui.CallIntentActivity" \
    -a android.intent.action.CALL -d tel:600 >/dev/null 2>&1
}

# One call at a time: wait for the engine to release the call (and the record
# file to be finalized) before the next cycle, otherwise the next call is
# refused/never engaged.
wait_call_released() {
  local i now new ch
  for i in $(seq 1 30); do
    adb_ logcat -d -s EvenStevenSip:I 2>/dev/null | grep -q "SIP state: Released" && { sleep 2; return 0; }
    sleep 0.5
  done
  # KEYCODE_ENDCALL is not always delivered to a backgrounded call UI; a
  # remote BYE from the PBX always releases the engine. Only channels that
  # appeared during this cycle are touched.
  if command -v es-pbx >/dev/null 2>&1; then
    now=$(es-pbx calls 2>/dev/null | grep -oE 'PJSIP/[0-9]+-[0-9a-f]+' | sort -u)
    new=$(comm -13 <(printf '%s\n' "${CALL_BASE:-}") <(printf '%s\n' "$now") | grep -v '^$' || true)
    for ch in $new; do
      echo "  release: hanging up leftover $ch on the PBX"
      es-pbx hangup "$ch" >/dev/null 2>&1 || true
    done
  fi
  sleep 2
  return 1
}
dial_601() {
  adb_ shell am start -n "$PKG/.ui.CallIntentActivity" \
    -a android.intent.action.CALL -d tel:601 >/dev/null 2>&1
}
end_call() { adb_ shell input keyevent KEYCODE_ENDCALL >/dev/null 2>&1 || true; }

pull_and_score() {      # $1 record name, $2 dest -> echoes "correlation=X" and returns scorer rc
  local rec=$1 dest=$2 line rc
  "$VERIFY" pull "$rec" "$dest" >/dev/null 2>&1 || return 2
  line=$("$VERIFY" score "$SRC_LOCAL" "$dest" --threshold "$THRESHOLD" 2>&1); rc=$?
  echo "$line"
  return "$rc"
}

one_lab_cycle() {       # $1 case name -> 0/1
  local name=$1 rec="hard-$1.wav" crash engaged score rc pulled
  adb_ logcat -b crash -c >/dev/null 2>&1 || true
  adb_ logcat -c >/dev/null 2>&1 || true
  if ! "$VERIFY" push "$SRC_FOR_PUSH" proof-src.wav >/dev/null 2>"$WORK/err"; then
    record FAIL "$name" "push failed: $(tail -1 "$WORK/err")"; return 1
  fi
  if ! arm_source proof-src.wav "$rec" >/dev/null 2>"$WORK/err"; then
    record FAIL "$name" "arm refused: $(tail -1 "$WORK/err")"; return 1
  fi
  if command -v es-pbx >/dev/null 2>&1; then
    CALL_BASE=$(es-pbx calls 2>/dev/null | grep -oE 'PJSIP/[0-9]+-[0-9a-f]+' | sort -u)
  fi
  dial_600
  sleep "$TALK"
  engaged=$(adb_ logcat -d -s EvenStevenSip:I 2>/dev/null | grep -c "lab_audio_src.*target=600.*active=true" || true)
  end_call
  wait_call_released >/dev/null || true
  pulled=0
  score=$(pull_and_score "$rec" "$WORK/$rec") && pulled=1
  clear_audio
  crash=$(crash_window)
  if [ -n "$crash" ]; then
    record FAIL "$name" "crash: $crash"; return 1
  fi
  if [ "$pulled" != 1 ]; then
    local sip_tail
    sip_tail=$(adb_ logcat -d -s EvenStevenSip:I 2>/dev/null | grep -E "SIP state|lab_audio|INVITE" | tail -4 | tr '\n' ' ')
    record FAIL "$name" "no scored recording (engaged=$engaged): ${score%%$'\n'*} | $sip_tail"; return 1
  fi
  record PASS "$name" "$score engaged=$engaged crash=none"
}

# ---------------------------------------------------------------- ten calls

ten_calls() {
  local i
  for i in $(seq 1 "$CALLS"); do
    one_lab_cycle "TEN-$i"
  done
  local crash
  crash=$(crash_window)
  if [ -n "$crash" ]; then
    record FAIL "TEN-POST" "crash buffer not empty after the loop: $crash"
  else
    record PASS "TEN-POST" "crash buffer empty after $CALLS calls"
  fi
}

# ---------------------------------------------------------------- edge cases

edge_a_remote_hangup() {
  if ! command -v es-pbx >/dev/null 2>&1; then
    record SKIP "EDGE-a" "es-pbx is not on this host, cannot drop the far end"; return
  fi
  local before after chan rec=edge-a.wav crash size
  adb_ logcat -b crash -c >/dev/null 2>&1 || true
  "$VERIFY" push "$SRC_FOR_PUSH" proof-src.wav >/dev/null 2>&1 || { record FAIL "EDGE-a" "push failed"; return; }
  arm_source proof-src.wav "$rec" >/dev/null 2>&1 || { record FAIL "EDGE-a" "arm refused"; return; }
  before=$(es-pbx calls 2>/dev/null || true)
  dial_600
  sleep 4
  after=$(es-pbx calls 2>/dev/null || true)
  chan=$(diff <(printf '%s\n' "$before") <(printf '%s\n' "$after") |
    sed -n 's/^> //p' | grep -oE '[A-Za-z0-9/_.-]+-[0-9a-f]{8,}' | head -1)
  if [ -n "$chan" ]; then
    es-pbx hangup "$chan" >/dev/null 2>&1 || true
  else
    record SKIP "EDGE-a" "no new PBX channel found in es-pbx calls diff"; end_call
    clear_audio; return
  fi
  sleep 4
  crash=$(crash_window)
  "$VERIFY" pull "$rec" "$WORK/$rec" >/dev/null 2>&1
  size=$(stat -c %s "$WORK/$rec" 2>/dev/null || echo 0)
  clear_audio
  if [ -n "$crash" ]; then
    record FAIL "EDGE-a" "crash after remote hangup: $crash"
  elif [ "$size" -le 44 ]; then
    record FAIL "EDGE-a" "recording not finalized/readable after remote hangup (bytes=$size)"
  else
    record PASS "EDGE-a" "remote hangup $chan; recording readable bytes=$size crash=none"
  fi
  one_lab_cycle "EDGE-a-NEXT"
}

edge_b_cancel_ringing() {
  adb_ logcat -b crash -c >/dev/null 2>&1 || true
  "$VERIFY" push "$SRC_FOR_PUSH" proof-src.wav >/dev/null 2>&1 || { record FAIL "EDGE-b" "push failed"; return; }
  arm_source proof-src.wav edge-b.wav >/dev/null 2>&1 || { record FAIL "EDGE-b" "arm refused"; return; }
  dial_600
  sleep 1
  end_call
  sleep 2
  clear_audio
  local crash
  crash=$(crash_window)
  if [ -n "$crash" ]; then
    record FAIL "EDGE-b" "crash after cancel: $crash"; return
  fi
  record PASS "EDGE-b" "cancelled during ringing, no crash"
  one_lab_cycle "EDGE-b-NEXT"
}

edge_c_missing_wav() {
  adb_ logcat -b crash -c >/dev/null 2>&1 || true
  adb_ logcat -c >/dev/null 2>&1 || true
  adb_ shell am broadcast -a org.evensteven.phone.LAB_SET_AUDIO \
    -n "$PKG/.lab.LabAudioReceiver" \
    --es account_id "$ACCOUNT" \
    --es src_path "$FILES/lab-audio/does-not-exist.wav" \
    --ez loop true \
    --es record_path "$FILES/lab-audio/edge-c.wav" \
    --es callee 600 --es direction outgoing >/dev/null 2>&1
  sleep 1
  local ack active crash
  ack=$(adb_ logcat -d -s EvenStevenLabAudio:I 2>/dev/null | grep "lab_audio" | tail -1)
  dial_600
  sleep 4
  active=$(adb_ logcat -d -s EvenStevenSip:I 2>/dev/null | grep -c "lab_audio_src.*active=true" || true)
  end_call
  sleep 1
  clear_audio
  crash=$(crash_window)
  if [ -n "$crash" ]; then
    record FAIL "EDGE-c" "crash: $crash"
  elif [ "$active" != 0 ]; then
    record FAIL "EDGE-c" "missing source still armed file audio (active=$active)"
  else
    record PASS "EDGE-c" "missing source refused, no file audio, no crash (ack: ${ack:-none})"
  fi
}

edge_d_corrupt_wav() {
  adb_ logcat -b crash -c >/dev/null 2>&1 || true
  adb_ logcat -c >/dev/null 2>&1 || true
  head -c 4096 /dev/urandom > "$WORK/corrupt.wav"
  local corrupt_push="$WORK/corrupt.wav"
  if [ -n "$EMU_VM" ]; then
    corrupt_push="/tmp/lab-hardening-corrupt.wav"
    cp "$WORK/corrupt.wav" "$corrupt_push"
    T=120 "$SEATSSH" "$EMU_VM" "$KH_ROOT/$EMU_VM" "cat > $corrupt_push" < "$WORK/corrupt.wav" || true
  fi
  "$VERIFY" push "$corrupt_push" corrupt.wav >/dev/null 2>&1 || { record FAIL "EDGE-d" "push failed"; return; }
  arm_source corrupt.wav edge-d.wav >/dev/null 2>&1
  dial_600
  sleep 6
  end_call
  sleep 2
  local crash observed
  crash=$(crash_window)
  observed=$(adb_ logcat -d -s EvenStevenSip:I EvenStevenLabAudio:I 2>/dev/null |
    grep -E "lab_audio_(src|refused)" | tail -2 | tr '\n' ' ')
  clear_audio
  if [ -n "$crash" ]; then
    record FAIL "EDGE-d" "crash on corrupt WAV: $crash"
  else
    record PASS "EDGE-d" "corrupt WAV: no crash (${observed:-no lab_audio line})"
  fi
}

edge_e_negative_601() {
  adb_ logcat -b crash -c >/dev/null 2>&1 || true
  adb_ logcat -c >/dev/null 2>&1 || true
  "$VERIFY" push "$SRC_FOR_PUSH" proof-src.wav >/dev/null 2>&1 || { record FAIL "EDGE-e" "push failed"; return; }
  arm_source proof-src.wav edge-e.wav >/dev/null 2>&1 || { record FAIL "EDGE-e" "arm refused"; return; }
  dial_601
  sleep 4
  local refused active crash
  refused=$(adb_ logcat -d -s EvenStevenSip:I 2>/dev/null |
    grep -ciE "lab_audio_refused reason=(target_not_echo|not_echo_target)" || true)
  active=$(adb_ logcat -d -s EvenStevenSip:I 2>/dev/null | grep -c "lab_audio_src.*active=true" || true)
  end_call
  sleep 2
  clear_audio
  crash=$(crash_window)
  if [ -n "$crash" ]; then
    record FAIL "EDGE-e" "crash: $crash"
  elif [ "$refused" -ge 1 ] && [ "$active" = 0 ]; then
    record PASS "EDGE-e" "601 refused (NOT_ECHO_TARGET x$refused), no file audio, no crash"
  else
    local sip_tail
    sip_tail=$(adb_ logcat -d -s EvenStevenSip:I 2>/dev/null | grep -E "lab_audio|SIP state" | tail -3 | tr '\n' ' ')
    record FAIL "EDGE-e" "refused=$refused active=$active (wanted refused>=1 active=0) | $sip_tail"
  fi
}

# ---------------------------------------------------------------- main

case "$MODE" in
  ten) ten_calls ;;
  edges) edge_e_negative_601; edge_c_missing_wav; edge_d_corrupt_wav; edge_b_cancel_ringing; edge_a_remote_hangup ;;
  all) ten_calls; edge_e_negative_601; edge_c_missing_wav; edge_d_corrupt_wav; edge_b_cancel_ringing; edge_a_remote_hangup ;;
  *) echo "wav-hardening: mode must be ten|edges|all" >&2; exit 2 ;;
esac

echo
echo "BOARD LINES:"
printf '%s\n' "${BOARD_LINES[@]}"
echo
verdict=PASS
[ "$FAIL" = 0 ] || verdict=FAIL
echo "WAV HARDENING: $verdict pass=$PASS fail=$FAIL skip=$SKIP tip=$TIP serial=$SERIAL"
[ "$FAIL" = 0 ]
